package com.mammb.code.piecetree;

import java.lang.foreign.MemorySegment;

import static java.lang.foreign.ValueLayout.JAVA_BYTE;

/**
 * Immutable byte storage with a line-feed numbering that is global to the store.
 */
interface Store {

    /** Number of LF code units strictly before {@code offset}. */
    long lfBefore(long offset);

    /** Offset right after the n-th LF (n >= 1) of the store. */
    long offsetAfterLf(long n);

    void copy(long offset, byte[] dst, int dstPos, int len);

    /** Zero-copy view of [offset, offset + len); the range must not span two internal chunks. */
    MemorySegment view(long offset, long len);

    /** The memory-mapped original file; line queries are answered by the (complete) sparse index. */
    final class Original implements Store {
        private final MemorySegment seg;
        private final LineIndex index;

        Original(MemorySegment seg, LineIndex index) {
            if (!index.isComplete()) throw new IllegalStateException("line index is not complete yet");
            this.seg = seg;
            this.index = index;
        }

        // The line containing 'offset' is numbered by the LFs before it, so line number == LF count.
        @Override public long lfBefore(long offset) { return index.offsetToLine(offset); }

        @Override public long offsetAfterLf(long n) { return index.lineToOffset(n); }

        @Override public void copy(long offset, byte[] dst, int dstPos, int len) {
            MemorySegment.copy(seg, JAVA_BYTE, offset, dst, dstPos, len);
        }

        @Override public MemorySegment view(long offset, long len) { return seg.asSlice(offset, len); }

        long totalLf() { return index.lineCount() - 1; }
    }
}
