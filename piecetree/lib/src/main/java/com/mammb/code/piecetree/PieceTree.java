package com.mammb.code.piecetree;

import com.mammb.code.piecetree.Piece.Source;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.SplittableRandom;

/**
 * Editable view over an immutable original file plus an append-only add buffer.
 *
 * <p>The sequence of {@link Piece}s lives in a treap keyed implicitly by byte length. Every node
 * caches the byte length and LF count of its subtree, so all of these are O(log P):
 * offset to line, line to offset, insert, delete. P = number of pieces, i.e. it grows with the
 * number of edits, never with the file size. Initially the whole file is one piece.
 *
 * <p>All offsets are byte offsets in the current document and must be code-unit aligned
 * (1 byte, or 2 for UTF-16). Requires a fully loaded {@link DocumentSource} because the first piece
 * needs the total line count; the UI should keep the document read-only until then.
 * Not thread-safe.
 */
public final class PieceTree {

    private static final class Node {
        final Piece p;
        final int prio;
        Node left, right;
        long len, lf;

        Node(Piece p, int prio) {
            this.p = p;
            this.prio = prio;
            pull();
        }

        void pull() {
            len = (left == null ? 0 : left.len) + p.length() + (right == null ? 0 : right.len);
            lf = (left == null ? 0 : left.lf) + p.lfCount() + (right == null ? 0 : right.lf);
        }
    }

    private record Pair(Node a, Node b) { }

    /** One undo step: bytes [offset, offset + insertedLen) replaced bytes that were {@code removed}. */
    private record Edit(long offset, List<Piece> removed, List<Piece> inserted) {
        long removedLen() { return sum(removed); }
        long insertedLen() { return sum(inserted); }
        private static long sum(List<Piece> pieces) {
            long s = 0;
            for (Piece p : pieces) s += p.length();
            return s;
        }
    }

    private final DocumentSource doc;
    private final int unit;
    private final Store original;
    private final AddBuffer add;
    private final SplittableRandom rng = new SplittableRandom(0x9E3779B97F4A7C15L);
    private final ArrayDeque<Edit> undoStack = new ArrayDeque<>();
    private final ArrayDeque<Edit> redoStack = new ArrayDeque<>();
    private Node root;

    public PieceTree(DocumentSource doc) { this(doc, 1 << 20, LineIndex.STRIDE); }

    /** Chunk size and checkpoint stride of the add buffer are tunable mainly so tests can stress them. */
    PieceTree(DocumentSource doc, int addChunkSize, int addStride) {
        if (!doc.isLoaded())
            throw new IllegalStateException("document is still loading");
        this.doc = doc;
        this.unit = doc.lineBreaks().unit();
        Store.Original orig = new Store.Original(doc.segment(), doc.index());
        this.original = orig;
        this.add = new AddBuffer(doc.lineBreaks(), addChunkSize, addStride);
        if (doc.size() > 0) {
            root = new Node(new Piece(Source.ORIGINAL, 0, doc.size(), orig.totalLf(), 0), rng.nextInt());
        }
    }

    // ---- Size and line queries ------------------------------------------------------------------

    public long length() { return root == null ? 0 : root.len; }

    public long lineCount() { return (root == null ? 0 : root.lf) + 1; }

    public int pieceCount() { return collect(root, new ArrayList<>()).size(); }

    /** Offset where {@code line} (0-based) starts, or -1 if there is no such line. */
    public long lineStart(long line) {
        if (line < 0 || line >= lineCount()) return -1;
        if (line == 0) return 0;
        long k = line, base = 0; // k-th LF of the whole document
        Node t = root;
        while (t != null) {
            long leftLf = t.left == null ? 0 : t.left.lf;
            if (k <= leftLf) { t = t.left; continue; }
            k -= leftLf;
            base += t.left == null ? 0 : t.left.len;
            if (k <= t.p.lfCount()) {
                long after = store(t.p.source()).offsetAfterLf(t.p.lfBefore() + k);
                return base + (after - t.p.start());
            }
            k -= t.p.lfCount();
            base += t.p.length();
            t = t.right;
        }
        return -1;
    }

    /** Line (0-based) containing {@code offset}; offset == length() gives the last line. */
    public long lineOfOffset(long offset) {
        if (offset < 0 || offset > length())
            throw new IndexOutOfBoundsException("offset " + offset);
        long lf = 0;
        Node t = root;
        while (t != null) {
            long leftLen = t.left == null ? 0 : t.left.len;
            if (offset < leftLen) {
                t = t.left;
                continue;
            }
            offset -= leftLen;
            lf += t.left == null ? 0 : t.left.lf;
            if (offset < t.p.length()) {
                Store s = store(t.p.source());
                return lf + s.lfBefore(t.p.start() + offset) - t.p.lfBefore();
            }
            offset -= t.p.length();
            lf += t.p.lfCount();
            t = t.right;
        }
        return lf; // offset == length()
    }

    // ---- Reading --------------------------------------------------------------------------------

    public byte[] read(long offset, int len) {
        if (offset < 0 || len < 0 || offset + len > length())
            throw new IndexOutOfBoundsException();
        byte[] dst = new byte[len];
        copyOut(root, 0, offset, offset + len, dst);
        return dst;
    }

    /**
     * Decodes up to {@code maxLines} lines from {@code firstLine} using the document's current
     * charset. At most {@code maxBytes} are read (a cut inside a character shows as U+FFFD).
     */
    public String readLines(long firstLine, int maxLines, int maxBytes) {
        long a = lineStart(firstLine);
        if (a < 0) return "";
        long b = lineStart(firstLine + maxLines);
        long end = Math.min(b < 0 ? length() : b, a + maxBytes);
        end -= (end - a) % unit;
        String s = new String(read(a, (int) (end - a)), doc.charset());
        return (a == 0 && !s.isEmpty() && s.charAt(0) == '\uFEFF') ? s.substring(1) : s;   // hide BOM
    }

    private void copyOut(Node t, long base, long from, long to, byte[] dst) {
        if (t == null || to <= base || from >= base + t.len) return;
        long leftLen = t.left == null ? 0 : t.left.len;
        copyOut(t.left, base, from, to, dst);
        long ps = base + leftLen, pe = ps + t.p.length();
        long a = Math.max(from, ps), b = Math.min(to, pe);
        if (a < b) store(t.p.source()).copy(t.p.start() + (a - ps), dst, (int) (a - from), (int) (b - a));
        copyOut(t.right, pe, from, to, dst);
    }

    // ---- Editing --------------------------------------------------------------------------------

    /**
     * Encodes {@code text} with the document's charset and inserts it.
     * @throws CharacterCodingException if the charset cannot represent the text (the caller decides:
     *                                  refuse, or offer to convert the document)
     */
    public void insertText(long offset, String text, boolean coalesce) throws CharacterCodingException {
        var enc = doc.charset().newEncoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        var bb = enc.encode(CharBuffer.wrap(text));
        byte[] bytes = new byte[bb.remaining()];
        bb.get(bytes);
        insert(offset, bytes, coalesce);
    }

    /** Inserts raw bytes. With {@code coalesce}, continuing typing joins the previous undo step. */
    public void insert(long offset, byte[] bytes, boolean coalesce) {
        checkAligned(offset, bytes.length);
        if (offset > length()) throw new IndexOutOfBoundsException("offset " + offset);
        if (bytes.length == 0) return;
        Piece np = add.append(bytes);
        redoStack.clear();

        Edit top = undoStack.peekFirst();
        if (coalesce && top != null && top.removed().isEmpty() && top.offset() + top.insertedLen() == offset) {
            undoStack.pollFirst();
            List<Piece> ins = new ArrayList<>(top.inserted());
            Piece last = ins.get(ins.size() - 1);
            if (canExtend(last, np)) ins.set(ins.size() - 1, extend(last, np)); else ins.add(np);
            undoStack.addFirst(new Edit(top.offset(), List.of(), ins));
        } else {
            undoStack.addFirst(new Edit(offset, List.of(), List.of(np)));
        }
        spliceIn(offset, np);
    }

    public void delete(long offset, long len) {
        checkAligned(offset, len);
        if (len == 0) return;
        if (offset + len > length()) throw new IndexOutOfBoundsException();
        redoStack.clear();
        List<Piece> removed = replace(offset, len, List.of());
        undoStack.addFirst(new Edit(offset, removed, List.of()));
    }

    public boolean canUndo() { return !undoStack.isEmpty(); }
    public boolean canRedo() { return !redoStack.isEmpty(); }

    public boolean undo() {
        Edit e = undoStack.pollFirst();
        if (e == null) return false;
        replace(e.offset(), e.insertedLen(), e.removed());
        redoStack.addFirst(e);
        return true;
    }

    public boolean redo() {
        Edit e = redoStack.pollFirst();
        if (e == null) return false;
        replace(e.offset(), e.removedLen(), e.inserted());
        undoStack.addFirst(e);
        return true;
    }

    private void checkAligned(long offset, long len) {
        if (offset < 0 || offset % unit != 0 || len % unit != 0)
            throw new IllegalArgumentException("offset and length must be multiples of " + unit);
    }

    /** Replaces [offset, offset + removeLen) with the given pieces; returns what was removed. */
    private List<Piece> replace(long offset, long removeLen, List<Piece> insert) {
        Pair ab = split(root, offset);
        Pair bc = split(ab.b(), removeLen);
        List<Piece> removed = collect(bc.a(), new ArrayList<>());
        Node mid = null;
        for (Piece p : insert) mid = merge(mid, new Node(p, rng.nextInt()));
        root = merge(merge(ab.a(), mid), bc.b());
        return removed;
    }

    /** Inserts one fresh piece, extending the previous ADDED piece when the typing is contiguous. */
    private void spliceIn(long offset, Piece np) {
        Pair ac = split(root, offset);
        Node a = ac.a();
        Piece lp = rightmost(a);
        if (lp != null && canExtend(lp, np)) {
            Node[] popped = new Node[1];
            a = popLast(a, popped);
            np = extend(lp, np);
        }
        root = merge(merge(a, new Node(np, rng.nextInt())), ac.b());
    }

    private boolean canExtend(Piece prev, Piece next) {
        return prev.source() == Source.ADDED && next.source() == Source.ADDED
                && prev.start() + prev.length() == next.start()
                && add.sameChunk(prev.start(), next.start());
    }

    private static Piece extend(Piece prev, Piece next) {
        return new Piece(Source.ADDED, prev.start(), prev.length() + next.length(),
                prev.lfCount() + next.lfCount(), prev.lfBefore());
    }

    // ---- Treap primitives -----------------------------------------------------------------------

    private Store store(Source s) {
        return s == Source.ORIGINAL ? original : add;
    }

    /** Splits into the first {@code off} bytes and the rest; a piece crossing the cut is split in two. */
    private Pair split(Node t, long off) {
        if (t == null) return new Pair(null, null);
        long leftLen = t.left == null ? 0 : t.left.len;
        if (off <= leftLen) {
            Pair s = split(t.left, off);
            t.left = s.b();
            t.pull();
            return new Pair(s.a(), t);
        }
        long plen = t.p.length();
        if (off >= leftLen + plen) {
            Pair s = split(t.right, off - leftLen - plen);
            t.right = s.a();
            t.pull();
            return new Pair(t, s.b());
        }
        long cut = off - leftLen; // strictly inside this piece
        Store st = store(t.p.source());
        long leftLf = st.lfBefore(t.p.start() + cut) - t.p.lfBefore();
        Node left = new Node(new Piece(t.p.source(), t.p.start(), cut, leftLf, t.p.lfBefore()), t.prio);
        Node right = new Node(new Piece(t.p.source(), t.p.start() + cut, plen - cut,
                t.p.lfCount() - leftLf, t.p.lfBefore() + leftLf), t.prio);
        left.left = t.left;  left.pull();    // both halves inherit t's priority, so the
        right.right = t.right; right.pull(); // heap property holds in each result tree
        return new Pair(left, right);
    }

    private static Node merge(Node a, Node b) {
        if (a == null) return b;
        if (b == null) return a;
        if (a.prio >= b.prio) { a.right = merge(a.right, b); a.pull(); return a; }
        b.left = merge(a, b.left);
        b.pull();
        return b;
    }

    private static Piece rightmost(Node t) {
        if (t == null) return null;
        while (t.right != null) t = t.right;
        return t.p;
    }

    private static Node popLast(Node t, Node[] out) {
        if (t.right == null) { out[0] = t; return t.left; }
        t.right = popLast(t.right, out);
        t.pull();
        return t;
    }

    private static List<Piece> collect(Node t, List<Piece> out) {
        if (t == null) return out;
        collect(t.left, out);
        out.add(t.p);
        collect(t.right, out);
        return out;
    }

    /** Test hook: the pieces in document order. */
    List<Piece> pieces() {
        return Collections.unmodifiableList(collect(root, new ArrayList<>()));
    }
}
