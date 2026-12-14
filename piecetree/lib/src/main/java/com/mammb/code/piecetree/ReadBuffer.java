package com.mammb.code.piecetree;

import java.lang.foreign.MemorySegment;

import static java.lang.foreign.ValueLayout.JAVA_BYTE;

/**
 * The memory-mapped original file; line queries are answered by the (complete) sparse index.
 */
public final class ReadBuffer implements Buffer {
    private final MemorySegment seg;
    private final LineIndex index;

    ReadBuffer(MemorySegment seg, LineIndex index) {
        if (!index.isComplete())
            throw new IllegalStateException("line index is not complete yet");
        this.seg = seg;
        this.index = index;
    }

    // The line containing 'offset' is numbered by the LFs before it, so line number == LF count.
    @Override
    public long lfBefore(long offset) {
        return index.offsetToLine(offset);
    }

    @Override
    public long offsetAfterLf(long n) {
        return index.lineToOffset(n);
    }

    @Override
    public void copy(long offset, byte[] dst, int dstPos, int len) {
        MemorySegment.copy(seg, JAVA_BYTE, offset, dst, dstPos, len);
    }

    @Override
    public MemorySegment view(long offset, long len) {
        return seg.asSlice(offset, len);
    }

    long totalLf() {
        return index.lineCount() - 1;
    }
}
