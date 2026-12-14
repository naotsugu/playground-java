package com.mammb.code.piecetree;

import java.lang.foreign.MemorySegment;

import static java.lang.foreign.ValueLayout.JAVA_BYTE;

/**
 * Byte storage with a line-feed numbering that is global to the store.
 */
interface Buffer {

    /**
     * Number of LF code units strictly before {@code offset}.
     */
    long lfBefore(long offset);

    /**
     * Offset right after the n-th LF (n >= 1) of the store.
     */
    long offsetAfterLf(long n);

    void copy(long offset, byte[] dst, int dstPos, int len);

    /**
     * Zero-copy view of [offset, offset + len); the range must not span two internal chunks.
     */
    MemorySegment view(long offset, long len);

}
