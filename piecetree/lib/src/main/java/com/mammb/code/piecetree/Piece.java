package com.mammb.code.piecetree;

/**
 * A contiguous byte range of one of the two immutable stores.
 *
 * @param start    offset inside the store (ORIGINAL: file offset, ADDED: add-buffer offset)
 * @param lfCount  number of LF code units inside the piece
 * @param lfBefore number of LF code units in the store before {@code start}; together with
 *                 {@code lfCount} this maps "k-th LF of the piece" to "(lfBefore + k)-th LF of the store"
 */
public record Piece(Source source, long start, long length, long lfCount, long lfBefore) {

    public enum Source { ORIGINAL, ADDED }
}
