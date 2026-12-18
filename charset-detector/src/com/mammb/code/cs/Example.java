package com.mammb.code.cs;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;

/**
 * Example demonstrating integration of {@link CharsetEstimator} into a SWAR newline-indexing loop.
 */
public class Example {

    // Layout for unaligned 8-byte little-endian loads
    private static final ValueLayout.OfLong LE_LONG =
        ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

    private static final long BROADCAST_01 = 0x0101010101010101L;
    private static final long BROADCAST_80 = 0x8080808080808080L;
    private static final long BROADCAST_LF = 0x0A0A0A0A0A0A0A0AL;

    /**
     * Scans a {@link MemorySegment} with a SWAR single-byte newline loop while detecting its charset,
     * restarting with a multi-byte indexer if UTF-16 or UTF-32 is detected.
     *
     * <p>Note: any line offsets recorded while {@code stillDetecting} is {@code true} are speculative
     * and must be discarded if {@link DetectionStatus#ABORT_AND_RESTART_MULTI_BYTE} occurs.
     */
    public void indexChunk(MemorySegment segment, CharsetEstimator estimator) {

        // Pre-check BOM once on the whole file before any parallel chunking
        CharsetGuess bomGuess = estimator.detectBom(segment);
        if (bomGuess != null && bomGuess.unitBytes() > 1) {
            // Jump directly to the 2/4-byte indexer for UTF-16/UTF-32
            runMultiByteIndexer(segment, bomGuess.charset(), bomGuess.unitBytes(), bomGuess.resolvedOffset());
            return;
        }

        // SWAR loop assuming single-byte newlines, paired with a detection session
        CharsetEstimator.Session session = estimator.newSession();
        boolean stillDetecting = (bomGuess == null);

        long offset = (bomGuess != null) ? bomGuess.resolvedOffset() : 0L;
        long limit = segment.byteSize();
        long vectorLimit = limit - 8;

        while (offset <= vectorLimit) {
            long word = segment.get(LE_LONG, offset);

            if (stillDetecting) {
                // SWAR checks for any NUL byte (0x00) and any non-ASCII byte (>= 0x80)
                boolean hasZeroByte = ((word - BROADCAST_01) & ~word & BROADCAST_80) != 0;
                boolean hasHighBit  = (word & BROADCAST_80) != 0;

                DetectionStatus status = session.feedWord(word, offset, hasZeroByte, hasHighBit);
                if (status == DetectionStatus.ABORT_AND_RESTART_MULTI_BYTE) {
                    // Discard speculative single-byte offsets and restart with a multibyte indexer
                    CharsetGuess guess = session.currentBestGuess();
                    runMultiByteIndexer(segment, guess.charset(), guess.unitBytes(), 0L);
                    return;
                } else if (status == DetectionStatus.RESOLVED_SINGLE_BYTE) {
                    // Single-byte charset resolved; skip detection for remaining bytes
                    stillDetecting = false;
                }
            }

            // SWAR newline (0x0A) detection and offset recording
            long xorLf = word ^ BROADCAST_LF;
            long lfMask = (xorLf - BROADCAST_01) & ~xorLf & BROADCAST_80;
            // Extract and record newline offsets from lfMask...

            offset += 8;
        }

        // Process remaining trailing bytes (0..7 bytes)
        while (offset < limit) {
            int b = segment.get(ValueLayout.JAVA_BYTE, offset) & 0xFF;
            if (stillDetecting) {
                DetectionStatus status = session.feedByte(b, offset);
                if (status == DetectionStatus.ABORT_AND_RESTART_MULTI_BYTE) {
                    CharsetGuess guess = session.currentBestGuess();
                    runMultiByteIndexer(segment, guess.charset(), guess.unitBytes(), 0L);
                    return;
                } else if (status == DetectionStatus.RESOLVED_SINGLE_BYTE) {
                    stillDetecting = false;
                }
            }
            // Single-byte newline check...
            offset++;
        }

        CharsetGuess finalCharset = (bomGuess != null) ? bomGuess : session.currentBestGuess();
        // Return finalCharset to caller
    }

    private void runMultiByteIndexer(
        MemorySegment segment, java.nio.charset.Charset charset, int unitBytes, long startOffset) {
        // Line-indexing logic for UTF-16 (2-byte units) or UTF-32 (4-byte units) starting at startOffset
    }
}
