package com.mammb.code.piecetree;

import java.lang.foreign.MemorySegment;
import java.util.ArrayList;

/**
 * Append-only buffer for inserted text (stored in the document's charset).
 *
 * <ul>
 *   <li>Chunks never move or shrink, so every Piece that points into the buffer stays valid forever
 *       (this is what makes Undo/Redo copy-free).</li>
 *   <li>One append always lands inside one chunk, so a Piece never spans two chunks.</li>
 *   <li>The line index is extended incrementally on append (a checkpoint after every
 *       {@code stride}-th LF of a chunk) and never rebuilt.</li>
 * </ul>
 * Not thread-safe; owned by one PieceTree.
 */
final class AppendBuffer implements Store {

    private static final class Chunk {
        final byte[] data;
        final MemorySegment seg;
        final long start;          // offset of data[0] in the buffer's address space
        final long lfAtStart;      // LFs in all earlier chunks
        int used;
        long lfLocal;              // LFs inside this chunk so far
        long[] cp = new long[8];   // cp[i] = local offset right after the ((i + 1) * stride)-th LF
        int cpn;

        Chunk(int capacity, long start, long lfAtStart) {
            this.data = new byte[capacity];
            this.seg = MemorySegment.ofArray(data);
            this.start = start;
            this.lfAtStart = lfAtStart;
        }
    }

    private final LineBreaks lb;
    private final int unit;
    private final int chunkSize;
    private final int stride;
    private final ArrayList<Chunk> chunks = new ArrayList<>();
    private long totalLf;

    AppendBuffer(LineBreaks lb, int chunkSize, int stride) {
        this.lb = lb;
        this.unit = lb.unit();
        this.chunkSize = chunkSize - chunkSize % unit;
        this.stride = stride;
    }

    /** Appends bytes (length must be a multiple of the code-unit width) and returns the Piece for them. */
    Piece append(byte[] data) {
        Chunk c = chunks.isEmpty() ? null : chunks.getLast();
        if (c == null || c.data.length - c.used < data.length) {
            long start = c == null ? 0 : c.start + c.data.length;
            c = new Chunk(Math.max(chunkSize, data.length), start, totalLf);
            chunks.add(c);
        }
        long globalStart = c.start + c.used;
        long lfBefore = totalLf;
        int from = c.used;
        System.arraycopy(data, 0, c.data, from, data.length);
        c.used += data.length;

        for (long p = from; ; ) {                       // extend the index over the new bytes only
            long q = lb.nextLf(c.seg, p, c.used);
            if (q < 0) break;
            c.lfLocal++;
            totalLf++;
            if (c.lfLocal % stride == 0) {
                if (c.cpn == c.cp.length) {
                    c.cp = java.util.Arrays.copyOf(c.cp, c.cpn * 2);
                }
                c.cp[c.cpn++] = q + unit;
            }
            p = q + unit;
        }
        return new Piece(Piece.Source.ADDED, globalStart, data.length, totalLf - lfBefore, lfBefore);
    }

    /** True if both offsets live in the same chunk (adjacent pieces may only be merged then). */
    boolean sameChunk(long a, long b) {
        return chunkOf(a) == chunkOf(b);
    }

    private Chunk chunkOf(long offset) {
        int lo = 0, hi = chunks.size() - 1;
        while (lo < hi) {
            int mid = (lo + hi + 1) >>> 1;
            if (chunks.get(mid).start <= offset) {
                lo = mid;
            } else {
                hi = mid - 1;
            }
        }
        return chunks.get(lo);
    }

    @Override
    public long lfBefore(long offset) {
        Chunk c = chunkOf(offset);
        long pos = Math.min(offset - c.start, c.used);
        int lo = 0, hi = c.cpn;                         // lo = number of checkpoints <= pos
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (c.cp[mid] <= pos) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        long p = lo == 0 ? 0 : c.cp[lo - 1];
        long n = (long) lo * stride;
        while (true) {                                  // at most 'stride' LFs of scanning
            long q = lb.nextLf(c.seg, p, pos);
            if (q < 0) break;
            n++;
            p = q + unit;
        }
        return c.lfAtStart + n;
    }

    @Override
    public long offsetAfterLf(long n) {
        int lo = 0, hi = chunks.size() - 1;             // last chunk with lfAtStart < n
        while (lo < hi) {
            int mid = (lo + hi + 1) >>> 1;
            if (chunks.get(mid).lfAtStart < n) {
                lo = mid;
            } else {
                hi = mid - 1;
            }
        }
        Chunk c = chunks.get(lo);
        long local = n - c.lfAtStart;
        long j = local / stride;
        long p = j == 0 ? 0 : c.cp[(int) (j - 1)];
        for (long r = local - j * stride; r > 0; r--) {
            p = lb.nextLf(c.seg, p, c.used) + unit;
        }
        return c.start + p;
    }

    @Override
    public MemorySegment view(long offset, long len) {
        Chunk c = chunkOf(offset);
        return c.seg.asSlice(offset - c.start, len);
    }

    @Override
    public void copy(long offset, byte[] dst, int dstPos, int len) {
        Chunk c = chunkOf(offset);
        System.arraycopy(c.data, (int) (offset - c.start), dst, dstPos, len);
    }
}
