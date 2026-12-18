package com.mammb.code.piecetree;

import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import com.mammb.code.piecetree.Buffer.ReadBuffer;
import com.mammb.code.piecetree.Buffer.AppendBuffer;

/**
 * Editable view over an immutable original file plus an append-only add buffer.
 *
 * <h2>Structure</h2>
 * A B+Tree with up to N entries per node (default 32). A node is a <em>sequence of weighted
 * entries</em>; this is the same shape for both node kinds:
 * <ul>
 *   <li>every entry has a weight: {@code bytes[i]} and {@code lfs[i]} (bytes / LF units covered);
 *       the arrays live in the base class, so one descent loop serves internal nodes and leaves;</li>
 *   <li>every entry has a payload: an {@link Internal} entry points to a child node, a {@link Leaf}
 *       entry says where its bytes live in a store ({@code start}, {@code lfBefore}, {@code added}).</li>
 * </ul>
 * A {@link Piece} is "payload + weight" of one leaf entry. It is materialized only at the edges
 * (undo history, cut results, add-buffer results) and only through {@code Leaf.piece(i)} /
 * {@code Leaf.setPiece(i, p)}, the counterpart of {@code Internal.child(i)} / {@code setChild(i, c)}.
 *
 * <h2>Cost</h2>
 * <ul>
 *   <li>offset to line, line to offset, read, insert, delete: O(log_N P); a descent is a linear scan
 *       over contiguous {@code long[]}s (4 cache lines for N = 32), 2 to 3 levels for millions of pieces;</li>
 *   <li>continuous typing: the piece ending at the caret grows in place, one addition per level,
 *       nothing allocated, nothing split or merged;</li>
 *   <li>range reads walk leaves sequentially (viewport rendering).</li>
 * </ul>
 * Deletion never merges or borrows between nodes; empty nodes are dropped, and a periodic check
 * repacks the whole tree in O(P) when it has become sparse.
 *
 * <p>All offsets are byte offsets and must be code-unit aligned (1 byte, 2 for UTF-16). Requires a
 * fully loaded {@link DocumentSource}; keep the UI read-only until then. Not thread-safe.
 */
public final class PieceTree {

    public static final int DEFAULT_FANOUT = 32;
    private static final int MAX_HEIGHT = 32;

    /**
     * A contiguous byte range of one of the two immutable stores.
     *
     * @param start    offset inside the store (ORIGINAL: file offset, ADDED: add-buffer offset)
     * @param lfCount  number of LF code units inside the piece
     * @param lfBefore number of LF code units in the store before {@code start}; together with
     *                 {@code lfCount} this maps "k-th LF of the piece" to "(lfBefore + k)-th LF of the store"
     */
    public record Piece(boolean append, long start, long length, long lfCount, long lfBefore) { }

    /** Receives the document's bytes, in order, as views into the stores (used by {@link Saver}). */
    interface SegmentSink {
        void accept(MemorySegment bytes) throws IOException;
    }

    // ---- Nodes ----------------------------------------------------------------------------------

    /**
     * A sequence of {@code count} weighted entries. Arrays have {@code cap + 2} slots because an
     * operation may overfill a node by up to two entries before it is split.
     */
    private abstract static class Node {
        int count;
        final long[] bytes;     // weight: bytes covered by entry i (Internal: its subtree, Leaf: the piece)
        final long[] lfs;       // weight: LF units covered by entry i

        Node(int slots) {
            bytes = new long[slots];
            lfs = new long[slots];
        }

        final long sumBytes() {
            long s = 0;
            for (int i = 0; i < count; i++) {
                s += bytes[i];
            }
            return s;
        }
        final long sumLfs() {
            long s = 0;
            for (int i = 0; i < count; i++) {
                s += lfs[i];
            }
            return s;
        }

        /** Opens a free slot at index i; weights and payload shift right. */
        final void insertSlot(int i) {
            int tail = count - i;
            if (tail > 0) {
                System.arraycopy(bytes, i, bytes, i + 1, tail);
                System.arraycopy(lfs, i, lfs, i + 1, tail);
                shiftPayloadRight(i, tail);
            }
            count++;
        }

        /** Moves the upper half of the entries into a new right sibling and returns it. */
        final Node splitHalf() {
            int keep = (count + 1) >>> 1, mv = count - keep;
            Node right = empty();
            System.arraycopy(bytes, keep, right.bytes, 0, mv);
            System.arraycopy(lfs, keep, right.lfs, 0, mv);
            movePayload(right, keep, mv);
            right.count = mv;
            count = keep;
            return right;
        }

        // The base class owns the weights; subclasses own the payload.
        abstract Node empty();
        abstract void shiftPayloadRight(int i, int tail);
        abstract void movePayload(Node to, int from, int n);
    }

    private static final class Internal extends Node {
        final Node[] child; // payload: child subtree

        Internal(int slots) { super(slots); child = new Node[slots]; }

        Node child(int i) { return child[i]; }

        void setChild(int i, Node c) { child[i] = c; refresh(i); }

        /** Re-reads the weight of entry i from its child (call after the child changed). */
        void refresh(int i) {
            bytes[i] = child[i].sumBytes();
            lfs[i] = child[i].sumLfs();
        }

        @Override Node empty() { return new Internal(bytes.length); }

        @Override void shiftPayloadRight(int i, int tail) { System.arraycopy(child, i, child, i + 1, tail); }

        @Override void movePayload(Node to, int from, int n) {
            System.arraycopy(child, from, ((Internal) to).child, 0, n);
            Arrays.fill(child, from, from + n, null);
        }
    }

    private static final class Leaf extends Node {
        final long[] start;                         // payload: offset of the bytes inside the store
        final long[] lfBefore;                      // payload: LF units in the store before 'start'
        final boolean[] append;                     // payload: false = ORIGINAL, true = ADDED

        Leaf(int slots) {
            super(slots);
            start = new long[slots];
            lfBefore = new long[slots];
            append = new boolean[slots];
        }

        Piece piece(int i) {
            return new Piece(append[i], start[i], bytes[i], lfs[i], lfBefore[i]);
        }

        void setPiece(int i, Piece p) {
            append[i] = p.append();
            start[i] = p.start();
            lfBefore[i] = p.lfBefore();
            bytes[i] = p.length();
            lfs[i] = p.lfCount();
        }

        @Override Node empty() { return new Leaf(bytes.length); }

        @Override void shiftPayloadRight(int i, int tail) {
            System.arraycopy(start, i, start, i + 1, tail);
            System.arraycopy(lfBefore, i, lfBefore, i + 1, tail);
            System.arraycopy(append, i, append, i + 1, tail);
        }

        @Override void movePayload(Node to, int from, int n) {
            Leaf r = (Leaf) to;
            System.arraycopy(start, from, r.start, 0, n);
            System.arraycopy(lfBefore, from, r.lfBefore, 0, n);
            System.arraycopy(append, from, r.append, 0, n);
        }
    }

    /** One undo step: bytes [offset, offset + insertedLen) replaced bytes that were {@code removed}. */
    private record Edit(long offset, List<Piece> removed, List<Piece> inserted) {
        long removedLen() { return sum(removed); }
        long insertedLen() { return sum(inserted); }
        private static long sum(List<Piece> l) {
            long s = 0;
            for (Piece p : l) s += p.length();
            return s;
        }
    }

    // ---- State ----------------------------------------------------------------------------------

    private final DocumentSource doc;
    private final int unit;
    private final Buffer readBuf;
    private final AppendBuffer appendBuf;
    private final int cap;
    private final int slots;
    private final ArrayDeque<Edit> undoStack = new ArrayDeque<>();
    private final ArrayDeque<Edit> redoStack = new ArrayDeque<>();
    private final Node[] pathNode = new Node[MAX_HEIGHT];      // scratch for the typing fast path
    private final int[] pathIdx = new int[MAX_HEIGHT];
    private Node root;
    private int height;                                        // 0 = the root is a Leaf
    private int editsSinceCheck;

    public PieceTree(DocumentSource doc) {
        this(doc, 1 << 20, LineIndex.STRIDE, DEFAULT_FANOUT);
    }

    /** Add-buffer chunk size, checkpoint stride and fanout are tunable mainly so tests can stress them. */
    PieceTree(DocumentSource doc, int addChunkSize, int addStride, int fanout) {
        if (!doc.isLoaded())
            throw new IllegalStateException("document is still loading");
        if (fanout < 4)
            throw new IllegalArgumentException("fanout must be >= 4");
        this.doc = doc;
        this.unit = doc.lineBreaks().unit();
        ReadBuffer orig = new ReadBuffer(doc.segment(), doc.index());
        this.readBuf = orig;
        this.appendBuf = new AppendBuffer(doc.lineBreaks(), addChunkSize, addStride);
        this.cap = fanout;
        this.slots = fanout + 2;
        Leaf first = new Leaf(slots);
        if (doc.size() > 0)
            leafInsert(first, 0, new Piece(false, 0, doc.size(), orig.totalLf(), 0));
        this.root = first;
    }

    // ---- Size and line queries ------------------------------------------------------------------

    public long length() { return root.sumBytes(); }

    public long lineCount() { return root.sumLfs() + 1; }

    public int pieceCount() { long[] st = new long[2]; stats(root, height, st); return (int) st[1]; }

    /** Offset where {@code line} (0-based) starts, or -1 if there is no such line. */
    public long lineStart(long line) {
        if (line < 0 || line >= lineCount()) return -1;
        if (line == 0) return 0;
        long k = line, base = 0;                        // looking for the k-th LF of the whole document
        Node node = root;
        for (int h = height; ; h--) {                   // one loop for both node kinds
            int c = 0;
            while (k > node.lfs[c]) {
                k -= node.lfs[c];
                base += node.bytes[c];
                c++;
            }
            if (h == 0) {
                Leaf l = (Leaf) node;
                long after = store(l.append[c]).offsetAfterLf(l.lfBefore[c] + k);
                return base + (after - l.start[c]);
            }
            node = ((Internal) node).child(c);
        }
    }

    /** Line (0-based) containing {@code offset}; offset == length() gives the last line. */
    public long lineOfOffset(long offset) {
        if (offset < 0 || offset > length()) throw new IndexOutOfBoundsException("offset " + offset);
        if (offset == length()) return root.sumLfs();
        long lf = 0;
        Node node = root;
        for (int h = height; ; h--) {
            int c = 0;
            while (offset >= node.bytes[c]) {
                offset -= node.bytes[c];
                lf += node.lfs[c];
                c++;
            }
            if (h == 0) {
                Leaf l = (Leaf) node;
                return lf + store(l.append[c]).lfBefore(l.start[c] + offset) - l.lfBefore[c];
            }
            node = ((Internal) node).child(c);
        }
    }

    // ---- Reading --------------------------------------------------------------------------------

    public byte[] read(long offset, int len) {
        if (offset < 0 || len < 0 || offset + len > length()) throw new IndexOutOfBoundsException();
        byte[] dst = new byte[len];
        copyOut(root, height, 0, offset, offset + len, dst);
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
        return (a == 0 && !s.isEmpty() && s.charAt(0) == '\uFEFF') ? s.substring(1) : s; // hide BOM
    }

    /** In-order walk of the leaves that touch [from, to); each leaf is a contiguous array scan. */
    private void copyOut(Node node, int h, long base, long from, long to, byte[] dst) {
        long cum = base;
        if (h > 0) {
            Internal in = (Internal) node;
            for (int c = 0; c < in.count && cum < to; c++) {
                long end = cum + in.bytes[c];
                if (end > from) copyOut(in.child(c), h - 1, cum, from, to, dst);
                cum = end;
            }
            return;
        }
        Leaf l = (Leaf) node;
        for (int j = 0; j < l.count && cum < to; j++) {
            long end = cum + l.bytes[j];
            if (end > from) {
                long a = Math.max(from, cum), b = Math.min(to, end);
                store(l.append[j]).copy(l.start[j] + (a - cum), dst, (int) (a - from), (int) (b - a));
            }
            cum = end;
        }
    }

    /** Streams the whole document, in order, as views into the stores (no copy). */
    void streamTo(SegmentSink sink) throws IOException { stream(root, height, sink); }

    private void stream(Node node, int h, SegmentSink sink) throws IOException {
        if (h > 0) {
            Internal in = (Internal) node;
            for (int c = 0; c < in.count; c++) {
                stream(in.child(c), h - 1, sink);
            }
            return;
        }
        Leaf l = (Leaf) node;
        for (int j = 0; j < l.count; j++) {
            sink.accept(store(l.append[j]).view(l.start[j], l.bytes[j]));
        }
    }

    // ---- Editing (public) -----------------------------------------------------------------------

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
        Piece np = appendBuf.append(bytes);
        redoStack.clear();

        Edit top = undoStack.peekFirst();
        if (coalesce && top != null && top.removed().isEmpty() && top.offset() + top.insertedLen() == offset) {
            undoStack.pollFirst();
            List<Piece> ins = new ArrayList<>(top.inserted());
            Piece last = ins.getLast();
            if (canExtend(last, np)) {
                ins.set(ins.size() - 1, extend(last, np));
            } else {
                ins.add(np);
            }
            undoStack.addFirst(new Edit(top.offset(), List.of(), ins));
        } else {
            undoStack.addFirst(new Edit(offset, List.of(), List.of(np)));
        }
        if (!tryExtend(offset, np)) {
            insertPiece(offset, np);
        }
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
        List<Piece> removed = new ArrayList<>();
        if (removeLen > 0) removeRange(offset, offset + removeLen, removed);
        long at = offset;
        for (Piece p : insert) {
            insertPiece(at, p);
            at += p.length();
        }
        if (++editsSinceCheck >= 1024) {
            editsSinceCheck = 0; compactIfSparse();
        }
        return removed;
    }

    // ---- Typing fast path -----------------------------------------------------------------------

    private boolean canExtend(Piece prev, Piece next) {
        return prev.append() && next.append()
            && prev.start() + prev.length() == next.start()
            && appendBuf.sameChunk(prev.start(), next.start());
    }

    private static Piece extend(Piece prev, Piece next) {
        return new Piece(true, prev.start(), prev.length() + next.length(),
            prev.lfCount() + next.lfCount(), prev.lfBefore());
    }

    /**
     * If the entry that ends exactly at {@code off} is the add-buffer data written just before
     * {@code np}, grows it in place. The growth is the same addition on every level, the leaf's
     * own weight included; the payload (start, lfBefore) does not change. No allocation, no recursion.
     */
    private boolean tryExtend(long off, Piece np) {
        Node node = root;
        int depth = 0;
        for (int h = height; h > 0; h--) {
            int c = 0;
            // A boundary offset belongs to the LEFT child, so the entry that ends at 'off' is found.
            while (c < node.count - 1 && off > node.bytes[c]) {
                off -= node.bytes[c];
                c++;
            }
            pathNode[depth] = node;
            pathIdx[depth++] = c;
            node = ((Internal) node).child(c);
        }
        Leaf leaf = (Leaf) node;
        long cum = 0;
        for (int j = 0; j < leaf.count; j++) {
            cum += leaf.bytes[j];
            if (cum > off) return false;
            if (cum == off) {
                if (!leaf.append[j] || leaf.start[j] + leaf.bytes[j] != np.start()
                    || !appendBuf.sameChunk(leaf.start[j], np.start())) return false;
                leaf.bytes[j] += np.length();
                leaf.lfs[j] += np.lfCount();
                for (int d = 0; d < depth; d++) {
                    pathNode[d].bytes[pathIdx[d]] += np.length();
                    pathNode[d].lfs[pathIdx[d]] += np.lfCount();
                }
                return true;
            }
        }
        return false;
    }

    // ---- Insert ---------------------------------------------------------------------------------

    private void insertPiece(long offset, Piece p) {
        Node sib = insertRec(root, height, offset, p);
        if (sib != null) growRoot(sib);
    }

    /** Returns the new right sibling if {@code node} had to split, else null. */
    private Node insertRec(Node node, int h, long off, Piece p) {
        if (h == 0) {
            Leaf l = (Leaf) node;
            int k = 0;
            long cum = 0;
            for (; k < l.count; k++) {
                if (off == cum) break;                                  // boundary before entry k
                if (off < cum + l.bytes[k]) {                           // inside entry k: cut it in two
                    splitEntry(l, k, off - cum);
                    k++;
                    break;
                }
                cum += l.bytes[k];
            }
            leafInsert(l, k, p);
            return l.count > cap ? l.splitHalf() : null;
        }
        Internal in = (Internal) node;
        int c = 0;
        long cum = 0;
        // A boundary offset goes to the LEFT child, so the insert lands right after the previous piece.
        while (c < in.count - 1 && off > cum + in.bytes[c]) { cum += in.bytes[c]; c++; }
        Node sib = insertRec(in.child(c), h - 1, off - cum, p);
        in.refresh(c);
        if (sib != null) { in.insertSlot(c + 1); in.setChild(c + 1, sib); }
        return in.count > cap ? in.splitHalf() : null;
    }

    private void growRoot(Node right) {
        if (height + 1 >= MAX_HEIGHT) throw new IllegalStateException("tree too deep");
        Internal r = new Internal(slots);
        r.count = 2;
        r.setChild(0, root);
        r.setChild(1, right);
        root = r;
        height++;
    }

    // ---- Remove ---------------------------------------------------------------------------------

    private void removeRange(long from, long to, List<Piece> out) {
        Node sib = removeRec(root, height, from, to, out);
        if (sib != null) growRoot(sib);
        while (height > 0 && root.count == 1) { root = ((Internal) root).child(0); height--; }
        if (root.count == 0) { root = new Leaf(slots); height = 0; }
    }

    /**
     * Removes the local range [a, b) (0 <= a < b <= span of node), appending the removed pieces to
     * {@code out}. Children that become empty are dropped. Returns a right sibling only when a
     * piece had to be cut in two and the node overflowed.
     */
    private Node removeRec(Node node, int h, long a, long b, List<Piece> out) {
        if (h == 0) return removeLeaf((Leaf) node, a, b, out);

        Internal in = (Internal) node;
        int n = in.count;
        Node[] kept = new Node[n + 1];
        int m = 0;
        long cum = 0;
        for (int c = 0; c < n; c++) {
            Node child = in.child(c);
            long s = cum, e = cum + in.bytes[c];
            cum = e;
            if (e <= a || s >= b) {
                kept[m++] = child;
                continue;
            }
            if (a <= s && e <= b) {
                // fully covered
                collect(child, h - 1, out);
                continue;
            }
            Node sib = removeRec(child, h - 1, Math.max(a, s) - s, Math.min(b, e) - s, out);
            if (child.count > 0) kept[m++] = child;
            if (sib != null) kept[m++] = sib;
        }
        Arrays.fill(in.child, 0, n, null);
        for (int i = 0; i < m; i++) in.setChild(i, kept[i]);
        in.count = m;
        return m > cap ? in.splitHalf() : null;
    }

    private Node removeLeaf(Leaf l, long a, long b, List<Piece> out) {
        int n = l.count;
        Piece[] kept = new Piece[n + 1];
        int m = 0;
        long cum = 0;
        for (int k = 0; k < n; k++) {
            long s = cum, e = cum + l.bytes[k];
            cum = e;
            Piece p = l.piece(k);
            if (e <= a || s >= b) { kept[m++] = p; continue; }
            long x = Math.max(a, s) - s, y = Math.min(b, e) - s; // cut [x, y) of this piece
            Piece[] parts = cut(p, x, y);                        // {left, removed, right}
            if (parts[0] != null) kept[m++] = parts[0];
            out.add(parts[1]);
            if (parts[2] != null) kept[m++] = parts[2];
        }
        for (int i = 0; i < m; i++) l.setPiece(i, kept[i]);
        l.count = m;
        return m > cap ? l.splitHalf() : null;
    }

    private static void collect(Node node, int h, List<Piece> out) {
        if (h > 0) {
            Internal in = (Internal) node;
            for (int c = 0; c < in.count; c++) collect(in.child(c), h - 1, out);
        } else {
            Leaf l = (Leaf) node;
            for (int j = 0; j < l.count; j++) out.add(l.piece(j));
        }
    }

    // ---- Helpers --------------------------------------------------------------------------------

    private Buffer store(boolean added) { return added ? appendBuf : readBuf; }

    private static void leafInsert(Leaf l, int i, Piece p) {
        l.insertSlot(i);
        l.setPiece(i, p);
    }

    /** Cuts entry k at local offset x into two entries (the leaf grows by one). */
    private void splitEntry(Leaf l, int k, long x) {
        Piece[] parts = cut(l.piece(k), x, x);          // zero-width middle: only left and right matter
        l.setPiece(k, parts[0]);
        leafInsert(l, k + 1, parts[2]);
    }

    /**
     * Cuts piece p into {left [0,x), middle [x,y), right [y,len)}; left / right are null when empty.
     * LF counts come from the store (O(log) via the sparse indexes), never from scanning the piece.
     */
    private Piece[] cut(Piece p, long x, long y) {
        Buffer st = store(p.append());
        long lf0 = x == 0 ? 0 : st.lfBefore(p.start() + x) - p.lfBefore();
        long lf1 = y == x ? lf0 : y == p.length() ? p.lfCount() : st.lfBefore(p.start() + y) - p.lfBefore();
        Piece left = x > 0 ? new Piece(p.append(), p.start(), x, lf0, p.lfBefore()) : null;
        Piece mid = new Piece(p.append(), p.start() + x, y - x, lf1 - lf0, p.lfBefore() + lf0);
        Piece right = y < p.length()
            ? new Piece(p.append(), p.start() + y, p.length() - y, p.lfCount() - lf1, p.lfBefore() + lf1) : null;
        return new Piece[] {left, mid, right};
    }

    // ---- Compaction -----------------------------------------------------------------------------

    private void stats(Node node, int h, long[] st) {          // st[0] = leaves, st[1] = pieces
        if (h > 0) {
            Internal in = (Internal) node;
            for (int c = 0; c < in.count; c++) stats(in.child(c), h - 1, st);
        } else {
            st[0]++;
            st[1] += node.count;
        }
    }

    /** Deletions leave sparse nodes behind; when leaves are mostly empty, repack everything in O(P). */
    private void compactIfSparse() {
        long[] st = new long[2];
        stats(root, height, st);
        if (st[0] > 1 && st[1] < st[0] * (cap / 4)) rebuild();
    }

    private void rebuild() {
        List<Piece> all = new ArrayList<>();
        collect(root, height, all);
        int fill = Math.max(2, cap * 3 / 4);            // leave room so typing does not split at once
        List<Node> level = new ArrayList<>();
        for (int i = 0; i < all.size(); i += fill) {
            Leaf l = new Leaf(slots);
            for (int j = i; j < Math.min(all.size(), i + fill); j++) leafInsert(l, l.count, all.get(j));
            level.add(l);
        }
        if (level.isEmpty()) level.add(new Leaf(slots));
        int h = 0;
        while (level.size() > 1) {
            List<Node> up = new ArrayList<>();
            for (int i = 0; i < level.size(); i += fill) {
                Internal in = new Internal(slots);
                for (int j = i; j < Math.min(level.size(), i + fill); j++) {
                    in.insertSlot(in.count);
                    in.setChild(in.count - 1, level.get(j));
                }
                up.add(in);
            }
            level = up;
            h++;
        }
        root = level.getFirst();
        height = h;
    }

    // ---- Test hooks -----------------------------------------------------------------------------

    /** The pieces in document order. */
    List<Piece> pieces() {
        List<Piece> out = new ArrayList<>();
        collect(root, height, out);
        return Collections.unmodifiableList(out);
    }

    /** Structural check: fanout, cached weights, uniform leaf depth. Returns null if healthy. */
    String checkInvariants() { return check(root, height, true); }

    private String check(Node n, int h, boolean isRoot) {
        if (n.count > cap) return "overfull node: " + n.count;
        if (!isRoot && n.count == 0) return "empty non-root node";
        if (h == 0) {
            if (!(n instanceof Leaf l)) return "expected a leaf at height 0";
            for (int i = 0; i < l.count; i++) if (l.bytes[i] <= 0) return "empty piece";
            return null;
        }
        if (!(n instanceof Internal in)) return "expected an internal node at height " + h;
        for (int c = 0; c < in.count; c++) {
            Node child = in.child(c);
            if (in.bytes[c] != child.sumBytes() || in.lfs[c] != child.sumLfs()) return "stale weight at child " + c;
            String e = check(child, h - 1, false);
            if (e != null) return e;
        }
        return null;
    }
}
