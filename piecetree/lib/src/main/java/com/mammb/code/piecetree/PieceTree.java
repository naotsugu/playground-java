package com.mammb.code.piecetree;

import com.mammb.code.piecetree.Piece.Source;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Editable view over an immutable original file plus an append-only add buffer.
 *
 * <p>The sequence of {@link Piece}s is kept in a B+Tree with up to N entries per node (default 32).
 * Every internal node stores, per child, the byte length and LF count of that child's subtree in
 * two flat {@code long[]} arrays, so a descent is a linear scan over contiguous memory (about
 * four cache lines for N = 32) and the tree is only 2 to 3 levels deep even for millions of
 * pieces. Leaves hold the pieces in struct-of-arrays form (no object per piece).
 *
 * <ul>
 *   <li>offset to line, line to offset, read, insert, delete: O(log_N P)</li>
 *   <li>continuous typing: the piece ending at the caret grows <em>in place</em>
 *       (one add per level, no allocation, no split/merge)</li>
 *   <li>range reads walk the leaves sequentially, which is what viewport rendering needs</li>
 * </ul>
 *
 * <p>Deletion never merges or borrows between nodes; nodes may become sparse and are dropped
 * when empty. A periodic check rebuilds the whole tree in O(P) when it has become too sparse.
 *
 * <p>All offsets are byte offsets and must be code-unit aligned (1 byte, 2 for UTF-16). Requires a
 * fully loaded {@link DocumentSource}; keep the UI read-only until then. Not thread-safe.
 */
public final class PieceTree {

    public static final int DEFAULT_FANOUT = 32;

    // ---- Nodes ----------------------------------------------------------------------------------

    /** Arrays have {@code cap + 2} slots: an operation may overfill a node before it is split. */
    private abstract static class Node {
        int childCount;
        final long[] len;      // internal: subtree bytes of child i / leaf: piece length
        final long[] lf;       // internal: subtree LFs of child i   / leaf: piece LF count

        Node(int slots) { len = new long[slots]; lf = new long[slots]; }

        long sumLen() { long s = 0; for (int i = 0; i < childCount; i++) s += len[i]; return s; }
        long sumLf() { long s = 0; for (int i = 0; i < childCount; i++) s += lf[i]; return s; }
    }

    private static final class Internal extends Node {
        final Node[] children;
        Internal(int slots) {
            super(slots);
            children = new Node[slots];
        }
    }

    private static final class Leaf extends Node {
        final long[] start;
        final long[] lfBefore;
        final boolean[] added;      // false = ORIGINAL, true = ADDED
        Leaf(int slots) {
            super(slots);
            start = new long[slots];
            lfBefore = new long[slots];
            added = new boolean[slots];
        }
    }

    /** One undo step: bytes [offset, offset + insertedLen) replaced bytes that were {@code removed}. */
    private record Edit(long offset, List<Piece> removed, List<Piece> inserted) {
        long removedLen() { return sum(removed); }
        long insertedLen() { return sum(inserted); }
        private static long sum(List<Piece> l) { long s = 0; for (Piece p : l) s += p.length(); return s; }
    }

    // ---- State ----------------------------------------------------------------------------------

    private final DocumentSource doc;
    private final int unit;
    private final Store original;
    private final AddBuffer add;
    private final int cap;
    private final int slots;
    private final ArrayDeque<Edit> undoStack = new ArrayDeque<>();
    private final ArrayDeque<Edit> redoStack = new ArrayDeque<>();
    private Node root;
    private int editsSinceCheck;

    public PieceTree(DocumentSource doc) { this(doc, 1 << 20, LineIndex.STRIDE, DEFAULT_FANOUT); }

    /** Add-buffer chunk size, checkpoint stride and fanout are tunable mainly so tests can stress them. */
    PieceTree(DocumentSource doc, int addChunkSize, int addStride, int fanout) {
        if (!doc.isLoaded()) throw new IllegalStateException("document is still loading");
        if (fanout < 4) throw new IllegalArgumentException("fanout must be >= 4");
        this.doc = doc;
        this.unit = doc.lineBreaks().unit();
        Store.Original orig = new Store.Original(doc.segment(), doc.index());
        this.original = orig;
        this.add = new AddBuffer(doc.lineBreaks(), addChunkSize, addStride);
        this.cap = fanout;
        this.slots = fanout + 2;
        Leaf first = new Leaf(slots);
        if (doc.size() > 0) leafInsert(first, 0, new Piece(Source.ORIGINAL, 0, doc.size(), orig.totalLf(), 0));
        this.root = first;
    }

    // ---- Size and line queries ------------------------------------------------------------------

    public long length() { return root.sumLen(); }

    public long lineCount() { return root.sumLf() + 1; }

    public int pieceCount() { long[] st = new long[2]; stats(root, st); return (int) st[1]; }

    /** Offset where {@code line} (0-based) starts, or -1 if there is no such line. */
    public long lineStart(long line) {
        if (line < 0 || line >= lineCount()) return -1;
        if (line == 0) return 0;
        long k = line, base = 0;                        // k-th LF of the whole document
        Node node = root;
        while (node instanceof Internal in) {
            int c = 0;
            while (k > in.lf[c]) { k -= in.lf[c]; base += in.len[c]; c++; }
            node = in.children[c];
        }
        Leaf l = (Leaf) node;
        int j = 0;
        while (k > l.lf[j]) { k -= l.lf[j]; base += l.len[j]; j++; }
        long after = store(l.added[j]).offsetAfterLf(l.lfBefore[j] + k);
        return base + (after - l.start[j]);
    }

    /** Line (0-based) containing {@code offset}; offset == length() gives the last line. */
    public long lineOfOffset(long offset) {
        if (offset < 0 || offset > length()) throw new IndexOutOfBoundsException("offset " + offset);
        if (offset == length()) return root.sumLf();
        long lf = 0;
        Node node = root;
        while (node instanceof Internal in) {
            int c = 0;
            while (offset >= in.len[c]) { offset -= in.len[c]; lf += in.lf[c]; c++; }
            node = in.children[c];
        }
        Leaf l = (Leaf) node;
        int j = 0;
        while (offset >= l.len[j]) { offset -= l.len[j]; lf += l.lf[j]; j++; }
        return lf + store(l.added[j]).lfBefore(l.start[j] + offset) - l.lfBefore[j];
    }

    // ---- Reading --------------------------------------------------------------------------------

    public byte[] read(long offset, int len) {
        if (offset < 0 || len < 0 || offset + len > length()) throw new IndexOutOfBoundsException();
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

    /** In-order walk of the leaves that touch [from, to); each leaf is a contiguous array scan. */
    private void copyOut(Node node, long base, long from, long to, byte[] dst) {
        long cum = base;
        if (node instanceof Internal in) {
            for (int c = 0; c < in.childCount && cum < to; c++) {
                long end = cum + in.len[c];
                if (end > from) copyOut(in.children[c], cum, from, to, dst);
                cum = end;
            }
            return;
        }
        Leaf l = (Leaf) node;
        for (int j = 0; j < l.childCount && cum < to; j++) {
            long end = cum + l.len[j];
            if (end > from) {
                long a = Math.max(from, cum), b = Math.min(to, end);
                store(l.added[j]).copy(l.start[j] + (a - cum), dst, (int) (a - from), (int) (b - a));
            }
            cum = end;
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
        Piece np = add.append(bytes);
        redoStack.clear();

        Edit top = undoStack.peekFirst();
        if (coalesce && top != null && top.removed().isEmpty() && top.offset() + top.insertedLen() == offset) {
            undoStack.pollFirst();
            List<Piece> ins = new ArrayList<>(top.inserted());
            Piece last = ins.getLast();
            if (canExtend(last, np)) ins.set(ins.size() - 1, extend(last, np)); else ins.add(np);
            undoStack.addFirst(new Edit(top.offset(), List.of(), ins));
        } else {
            undoStack.addFirst(new Edit(offset, List.of(), List.of(np)));
        }
        if (!tryExtend(root, offset, np)) insertPiece(offset, np);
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
        for (Piece p : insert) { insertPiece(at, p); at += p.length(); }
        if (++editsSinceCheck >= 1024) { editsSinceCheck = 0; compactIfSparse(); }
        return removed;
    }

    // ---- Typing fast path -----------------------------------------------------------------------

    private boolean canExtend(Piece prev, Piece next) {
        return prev.source() == Source.ADDED && next.source() == Source.ADDED
            && prev.start() + prev.length() == next.start()
            && add.sameChunk(prev.start(), next.start());
    }

    private static Piece extend(Piece prev, Piece next) {
        return new Piece(Source.ADDED, prev.start(), prev.length() + next.length(),
            prev.lfCount() + next.lfCount(), prev.lfBefore());
    }

    /**
     * If the piece that ends exactly at {@code off} is the immediately preceding add-buffer data,
     * grows it in place: one pass down the tree, one addition per level, nothing allocated.
     */
    private boolean tryExtend(Node node, long off, Piece np) {
        if (node instanceof Leaf l) {
            long cum = 0;
            for (int k = 0; k < l.childCount; k++) {
                cum += l.len[k];
                if (cum == off) {
                    if (!l.added[k] || l.start[k] + l.len[k] != np.start() || !add.sameChunk(l.start[k], np.start()))
                        return false;
                    l.len[k] += np.length();
                    l.lf[k] += np.lfCount();
                    return true;
                }
                if (cum > off) return false;
            }
            return false;
        }
        Internal in = (Internal) node;
        int c = 0;
        long cum = 0;
        while (c < in.childCount - 1 && off > cum + in.len[c]) { cum += in.len[c]; c++; }
        if (!tryExtend(in.children[c], off - cum, np)) return false;
        in.len[c] += np.length();
        in.lf[c] += np.lfCount();
        return true;
    }

    // ---- Insert ---------------------------------------------------------------------------------

    private void insertPiece(long offset, Piece p) {
        Node sib = insertRec(root, offset, p);
        if (sib != null) root = newRoot(root, sib);
    }

    /** Returns the new right sibling if {@code node} had to split, else null. */
    private Node insertRec(Node node, long off, Piece p) {
        if (node instanceof Leaf l) {
            int k = 0;
            long cum = 0;
            for (; k < l.childCount; k++) {
                if (off == cum) break;                                  // boundary before entry k
                if (off < cum + l.len[k]) {                             // inside entry k: cut it in two
                    splitEntry(l, k, off - cum);
                    k++;
                    break;
                }
                cum += l.len[k];
            }
            leafInsert(l, k, p);
            return l.childCount > cap ? splitLeaf(l) : null;
        }
        Internal in = (Internal) node;
        int c = 0;
        long cum = 0;
        // A boundary offset goes to the LEFT child, so the insert lands right after the previous piece.
        while (c < in.childCount - 1 && off > cum + in.len[c]) { cum += in.len[c]; c++; }
        Node sib = insertRec(in.children[c], off - cum, p);
        refresh(in, c);
        if (sib != null) insertChild(in, c + 1, sib);
        return in.childCount > cap ? splitInternal(in) : null;
    }

    private Node newRoot(Node left, Node right) {
        Internal r = new Internal(slots);
        r.children[0] = left;
        r.children[1] = right;
        r.childCount = 2;
        refresh(r, 0);
        refresh(r, 1);
        return r;
    }

    // ---- Remove ---------------------------------------------------------------------------------

    private void removeRange(long from, long to, List<Piece> out) {
        Node sib = removeRec(root, from, to, out);
        if (sib != null) root = newRoot(root, sib);
        while (root instanceof Internal in && in.childCount == 1) root = in.children[0];
        if (root.childCount == 0) root = new Leaf(slots);
    }

    /**
     * Removes the local range [a, b) (0 <= a < b <= span of node), appending the removed pieces to
     * {@code out}. Children that become empty are dropped. Returns a right sibling only when a
     * piece had to be cut in two and the leaf overflowed.
     */
    private Node removeRec(Node node, long a, long b, List<Piece> out) {
        if (node instanceof Leaf l) return removeLeaf(l, a, b, out);

        Internal in = (Internal) node;
        int n = in.childCount;
        Node[] kept = new Node[n + 1];
        int m = 0;
        long cum = 0;
        for (int c = 0; c < n; c++) {
            Node child = in.children[c];
            long s = cum, e = cum + in.len[c];
            cum = e;
            if (e <= a || s >= b) { kept[m++] = child; continue; }
            if (a <= s && e <= b) { collect(child, out); continue; }              // fully covered
            Node sib = removeRec(child, Math.max(a, s) - s, Math.min(b, e) - s, out);
            if (child.childCount > 0) kept[m++] = child;
            if (sib != null) kept[m++] = sib;
        }
        Arrays.fill(in.children, 0, n, null);
        for (int i = 0; i < m; i++) {
            in.children[i] = kept[i];
            in.len[i] = kept[i].sumLen();
            in.lf[i] = kept[i].sumLf();
        }
        in.childCount = m;
        return m > cap ? splitInternal(in) : null;
    }

    private Node removeLeaf(Leaf l, long a, long b, List<Piece> out) {
        int n = l.childCount;
        Piece[] kept = new Piece[n + 1];
        int m = 0;
        long cum = 0;
        for (int k = 0; k < n; k++) {
            long s = cum, e = cum + l.len[k];
            cum = e;
            Piece p = pieceAt(l, k);
            if (e <= a || s >= b) { kept[m++] = p; continue; }
            long x = Math.max(a, s) - s, y = Math.min(b, e) - s;                  // cut [x, y) of this piece
            Piece[] parts = cut(p, x, y);                                         // {left, removed, right}
            if (parts[0] != null) kept[m++] = parts[0];
            out.add(parts[1]);
            if (parts[2] != null) kept[m++] = parts[2];
        }
        for (int i = 0; i < m; i++) put(l, i, kept[i]);
        l.childCount = m;
        return m > cap ? splitLeaf(l) : null;
    }

    private static void collect(Node node, List<Piece> out) {
        if (node instanceof Internal in) {
            for (int c = 0; c < in.childCount; c++) collect(in.children[c], out);
        } else {
            Leaf l = (Leaf) node;
            for (int j = 0; j < l.childCount; j++) out.add(pieceAt(l, j));
        }
    }

    // ---- Node plumbing --------------------------------------------------------------------------

    private Store store(boolean added) { return added ? add : original; }

    private static Piece pieceAt(Leaf l, int i) {
        return new Piece(l.added[i] ? Source.ADDED : Source.ORIGINAL, l.start[i], l.len[i], l.lf[i], l.lfBefore[i]);
    }

    private static void put(Leaf l, int i, Piece p) {
        l.added[i] = p.source() == Source.ADDED;
        l.start[i] = p.start();
        l.len[i] = p.length();
        l.lf[i] = p.lfCount();
        l.lfBefore[i] = p.lfBefore();
    }

    private static void leafInsert(Leaf l, int i, Piece p) {
        int tail = l.childCount - i;
        if (tail > 0) {
            System.arraycopy(l.len, i, l.len, i + 1, tail);
            System.arraycopy(l.lf, i, l.lf, i + 1, tail);
            System.arraycopy(l.start, i, l.start, i + 1, tail);
            System.arraycopy(l.lfBefore, i, l.lfBefore, i + 1, tail);
            System.arraycopy(l.added, i, l.added, i + 1, tail);
        }
        put(l, i, p);
        l.childCount++;
    }

    /** Cuts entry k at local offset x into two entries (leaf grows by one). */
    private void splitEntry(Leaf l, int k, long x) {
        Piece[] two = cut(pieceAt(l, k), x, x + 0);     // zero-width "removed" part is ignored below
        Piece left = two[0], right = two[2];
        put(l, k, left);
        leafInsert(l, k + 1, right);
    }

    /**
     * Cuts piece p into {left [0,x), middle [x,y), right [y,len)}; left / right are null when empty.
     * LF counts come from the store (O(log) via the sparse indexes), never from scanning the piece.
     */
    private Piece[] cut(Piece p, long x, long y) {
        Store st = store(p.source() == Source.ADDED);
        long lf0 = x == 0 ? 0 : st.lfBefore(p.start() + x) - p.lfBefore();
        long lf1 = y == x ? lf0 : y == p.length() ? p.lfCount() : st.lfBefore(p.start() + y) - p.lfBefore();
        Piece left = x > 0 ? new Piece(p.source(), p.start(), x, lf0, p.lfBefore()) : null;
        Piece mid = new Piece(p.source(), p.start() + x, y - x, lf1 - lf0, p.lfBefore() + lf0);
        Piece right = y < p.length()
            ? new Piece(p.source(), p.start() + y, p.length() - y, p.lfCount() - lf1, p.lfBefore() + lf1) : null;
        return new Piece[] {left, mid, right};
    }

    private void refresh(Internal in, int c) {
        in.len[c] = in.children[c].sumLen();
        in.lf[c] = in.children[c].sumLf();
    }

    private void insertChild(Internal in, int i, Node child) {
        int tail = in.childCount - i;
        if (tail > 0) {
            System.arraycopy(in.children, i, in.children, i + 1, tail);
            System.arraycopy(in.len, i, in.len, i + 1, tail);
            System.arraycopy(in.lf, i, in.lf, i + 1, tail);
        }
        in.children[i] = child;
        in.childCount++;
        refresh(in, i);
    }

    private Leaf splitLeaf(Leaf l) {
        int keep = (l.childCount + 1) >>> 1, mv = l.childCount - keep;
        Leaf r = new Leaf(slots);
        System.arraycopy(l.len, keep, r.len, 0, mv);
        System.arraycopy(l.lf, keep, r.lf, 0, mv);
        System.arraycopy(l.start, keep, r.start, 0, mv);
        System.arraycopy(l.lfBefore, keep, r.lfBefore, 0, mv);
        System.arraycopy(l.added, keep, r.added, 0, mv);
        r.childCount = mv;
        l.childCount = keep;
        return r;
    }

    private Internal splitInternal(Internal in) {
        int keep = (in.childCount + 1) >>> 1, mv = in.childCount - keep;
        Internal r = new Internal(slots);
        System.arraycopy(in.children, keep, r.children, 0, mv);
        System.arraycopy(in.len, keep, r.len, 0, mv);
        System.arraycopy(in.lf, keep, r.lf, 0, mv);
        Arrays.fill(in.children, keep, in.childCount, null);
        r.childCount = mv;
        in.childCount = keep;
        return r;
    }

    // ---- Compaction -----------------------------------------------------------------------------

    private void stats(Node node, long[] st) {          // st[0] = leaves, st[1] = pieces
        if (node instanceof Internal in) {
            for (int c = 0; c < in.childCount; c++) stats(in.children[c], st);
        } else {
            st[0]++;
            st[1] += node.childCount;
        }
    }

    /** Deletions leave sparse nodes behind; when leaves are mostly empty, repack everything in O(P). */
    private void compactIfSparse() {
        long[] st = new long[2];
        stats(root, st);
        if (st[0] > 1 && st[1] < st[0] * (cap / 4)) rebuild();
    }

    private void rebuild() {
        List<Piece> all = new ArrayList<>();
        collect(root, all);
        int fill = Math.max(2, cap * 3 / 4);            // leave room so typing does not split at once
        List<Node> level = new ArrayList<>();
        for (int i = 0; i < all.size(); i += fill) {
            Leaf l = new Leaf(slots);
            for (int j = i; j < Math.min(all.size(), i + fill); j++) leafInsert(l, l.childCount, all.get(j));
            level.add(l);
        }
        if (level.isEmpty()) level.add(new Leaf(slots));
        while (level.size() > 1) {
            List<Node> up = new ArrayList<>();
            for (int i = 0; i < level.size(); i += fill) {
                Internal in = new Internal(slots);
                for (int j = i; j < Math.min(level.size(), i + fill); j++) insertChild(in, in.childCount, level.get(j));
                up.add(in);
            }
            level = up;
        }
        root = level.get(0);
    }

    // ---- Test hooks -----------------------------------------------------------------------------

    /** The pieces in document order. */
    List<Piece> pieces() {
        List<Piece> out = new ArrayList<>();
        collect(root, out);
        return Collections.unmodifiableList(out);
    }

    /** Structural check: fanout, cached aggregates, uniform leaf depth. Returns null if healthy. */
    String checkInvariants() { return check(root, 0, new int[] {-1}, true); }

    private String check(Node n, int depth, int[] leafDepth, boolean isRoot) {
        if (n.childCount > cap) return "overfull node: " + n.childCount;
        if (!isRoot && n.childCount == 0) return "empty non-root node";
        if (n instanceof Leaf l) {
            if (leafDepth[0] < 0) leafDepth[0] = depth;
            else if (leafDepth[0] != depth) return "leaves at different depths";
            for (int i = 0; i < l.childCount; i++) if (l.len[i] <= 0) return "empty piece";
            return null;
        }
        Internal in = (Internal) n;
        for (int c = 0; c < in.childCount; c++) {
            Node child = in.children[c];
            if (in.len[c] != child.sumLen() || in.lf[c] != child.sumLf()) return "stale aggregate at child " + c;
            String e = check(child, depth + 1, leafDepth, false);
            if (e != null) return e;
        }
        return null;
    }
}
