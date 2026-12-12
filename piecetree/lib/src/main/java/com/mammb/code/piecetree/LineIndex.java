package com.mammb.code.piecetree;

import java.lang.foreign.MemorySegment;

/**
 * Sparse line index over the immutable original file.
 *
 * <p>The file is divided into chunks that always start at a line start and cover whole lines.
 * Each chunk stores a checkpoint for every {@link #STRIDE}-th line, <em>local to the chunk</em>.
 * Because the checkpoints are chunk-local, a chunk can be indexed independently in a single pass
 * (no global line number is needed while scanning); global line numbers come from a prefix sum.
 *
 * <p>An instance may describe only a completed prefix of the file (progressive loading); in that
 * case {@link #isComplete()} is false and lookups beyond {@link #coveredBytes()} return -1.
 */
public final class LineIndex {

    public static final int STRIDE = 256;

    /** cp[k] = offset of the (k * STRIDE)-th line that starts inside this chunk. */
    public record ChunkIndex(long start, long end, long lineCount, long[] cp) { }

    private final MemorySegment seg;
    private final LineBreaks lb;
    private final ChunkIndex[] chunks;
    private final long[] firstLine;            // firstLine[i] = global number of chunk i's first line
    private final boolean complete;
    private final boolean trailingEmptyLine;   // file is empty or ends with LF => one more (empty) line

    public LineIndex(MemorySegment seg, LineBreaks lb, ChunkIndex[] chunks, boolean complete) {
        this.seg = seg;
        this.lb = lb;
        this.chunks = chunks;
        this.complete = complete;
        this.firstLine = new long[chunks.length + 1];
        for (int i = 0; i < chunks.length; i++) {
            firstLine[i + 1] = firstLine[i] + chunks[i].lineCount();
        }
        long size = seg.byteSize();
        int u = lb.unit();
        this.trailingEmptyLine = complete &&
            (size == 0 || (size % u == 0 && lb.nextLf(seg, size - u, size) >= 0));
    }

    public boolean isComplete() { return complete; }

    /** Bytes from the start of the file whose lines are fully indexed. */
    public long coveredBytes() { return (chunks.length == 0) ? 0 : chunks[chunks.length - 1].end(); }

    /** Number of lines that start inside the covered range (exact even for a partial index). */
    public long knownLines() { return firstLine[chunks.length]; }

    /** Total number of lines; exact only when {@link #isComplete()}. */
    public long lineCount() { return knownLines() + (trailingEmptyLine ? 1 : 0); }

    /** Byte offset where {@code line} starts, or -1 if it is not (yet) covered. */
    public long lineToOffset(long line) {
        if (line < 0) return -1;
        if (line == 0) return 0;
        int n = chunks.length;
        if (line >= firstLine[n]) {
            return (trailingEmptyLine && line == firstLine[n]) ? seg.byteSize() : -1;
        }
        int c = lastAtMost(firstLine, n, line);
        ChunkIndex ch = chunks[c];
        long local = line - firstLine[c];
        long off = ch.cp()[(int) (local / STRIDE)];
        for (long k = local % STRIDE; k > 0; k--) {
            off = nextLineStart(off, ch.end());
        }
        return off;
    }

    /** Line containing {@code offset}, or -1 if the offset is not (yet) covered. */
    public long offsetToLine(long offset) {
        int n = chunks.length;
        if (offset >= coveredBytes()) return complete ? lineCount() - 1 : -1;
        // Largest chunk whose start <= offset (empty chunks share their start with the next one).
        int lo = 0, hi = n - 1;
        while (lo < hi) {
            int mid = (lo + hi + 1) >>> 1;
            if (chunks[mid].start() <= offset) lo = mid; else hi = mid - 1;
        }
        ChunkIndex ch = chunks[lo];
        long[] cp = ch.cp();
        int a = 0, b = cp.length - 1;
        while (a < b) {
            int mid = (a + b + 1) >>> 1;
            if (cp[mid] <= offset) a = mid; else b = mid - 1;
        }
        long line = firstLine[lo] + (long) a * STRIDE;
        long p = cp[a];
        while (true) {                                   // at most STRIDE steps
            long nx = nextLineStart(p, ch.end());
            if (nx > offset || nx >= ch.end()) return line;
            p = nx;
            line++;
        }
    }

    private long nextLineStart(long off, long limit) {
        long q = lb.nextLf(seg, off, limit);
        return (q < 0) ? limit : q + lb.unit();
    }

    /** Largest c in [0, n) with a[c] <= key (a is non-decreasing, key < a[n]). */
    private static int lastAtMost(long[] a, int n, long key) {
        int lo = 0, hi = n - 1;
        while (lo < hi) {
            int mid = (lo + hi + 1) >>> 1;
            if (a[mid] <= key) lo = mid; else hi = mid - 1;
        }
        return lo;
    }
}
