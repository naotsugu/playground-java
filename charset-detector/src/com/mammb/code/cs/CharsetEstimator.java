package com.mammb.code.cs;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Coordinates streaming charset detection across pluggable {@link CharsetDetector} candidates,
 * supporting BOM pre-checks and SWAR-accelerated word feeding.
 */
public class CharsetEstimator {
    private final List<CharsetDetector> prototypes;
    private final Charset fallbackCharset;
    private final long maxDetectionBytes;

    private CharsetEstimator(Builder builder) {
        this.prototypes = List.copyOf(builder.prototypes);
        this.fallbackCharset = builder.fallbackCharset;
        this.maxDetectionBytes = builder.maxDetectionBytes;
    }

    /**
     * Creates an estimator configured with the default detectors:
     * UTF-8, Windows-31J, UTF-16BE, UTF-16LE, UTF-32BE, and UTF-32LE.
     */
    public static CharsetEstimator withDefaults() {
        return new Builder()
            .addDetector(new Utf8Detector())
            .addDetector(new Windows31JDetector())
            .addDetector(new Utf16Detector(true))
            .addDetector(new Utf16Detector(false))
            .addDetector(new Utf32Detector(true))
            .addDetector(new Utf32Detector(false))
            .build();
    }

    public static Builder builder() {
        return new Builder();
    }

    /**
     * Inspects the start of a {@link MemorySegment} for a BOM and returns an immediate guess if found.
     * When parallelizing, calling this once upfront determines whether single-byte or multi-byte
     * line scanning should be used from the start.
     *
     * @return the BOM-based {@link CharsetGuess}, or {@code null} if no BOM is present
     */
    public CharsetGuess detectBom(MemorySegment segment) {
        long size = segment.byteSize();
        if (size >= 4) {
            int b0 = segment.get(ValueLayout.JAVA_BYTE, 0) & 0xFF;
            int b1 = segment.get(ValueLayout.JAVA_BYTE, 1) & 0xFF;
            int b2 = segment.get(ValueLayout.JAVA_BYTE, 2) & 0xFF;
            int b3 = segment.get(ValueLayout.JAVA_BYTE, 3) & 0xFF;
            if (b0 == 0x00 && b1 == 0x00 && b2 == 0xFE && b3 == 0xFF) {
                return new CharsetGuess(Charset.forName("UTF-32BE"), 4, 1.0, true, 4L);
            }
            if (b0 == 0xFF && b1 == 0xFE && b2 == 0x00 && b3 == 0x00) {
                return new CharsetGuess(Charset.forName("UTF-32LE"), 4, 1.0, true, 4L);
            }
        }
        if (size >= 3) {
            int b0 = segment.get(ValueLayout.JAVA_BYTE, 0) & 0xFF;
            int b1 = segment.get(ValueLayout.JAVA_BYTE, 1) & 0xFF;
            int b2 = segment.get(ValueLayout.JAVA_BYTE, 2) & 0xFF;
            if (b0 == 0xEF && b1 == 0xBB && b2 == 0xBF) {
                return new CharsetGuess(StandardCharsets.UTF_8, 1, 1.0, true, 3L);
            }
        }
        if (size >= 2) {
            int b0 = segment.get(ValueLayout.JAVA_BYTE, 0) & 0xFF;
            int b1 = segment.get(ValueLayout.JAVA_BYTE, 1) & 0xFF;
            if (b0 == 0xFE && b1 == 0xFF) {
                return new CharsetGuess(StandardCharsets.UTF_16BE, 2, 1.0, true, 2L);
            }
            if (b0 == 0xFF && b1 == 0xFE) {
                return new CharsetGuess(StandardCharsets.UTF_16LE, 2, 1.0, true, 2L);
            }
        }
        return null;
    }

    /**
     * Creates a lightweight, unshared, lock-free session for use inside a scanning loop.
     */
    public Session newSession() {
        List<CharsetDetector> active = new ArrayList<>(prototypes.size());
        for (CharsetDetector proto : prototypes) {
            active.add(proto.newInstance());
        }
        return new Session(active, fallbackCharset, maxDetectionBytes);
    }

    /**
     * Stateful detection session driven by a single-threaded scanning loop.
     */
    public static final class Session {
        private final List<CharsetDetector> candidates;
        private final Charset fallbackCharset;
        private final long maxDetectionBytes;

        private CharsetGuess resolvedGuess;
        private long processedBytes = 0L;

        private Session(List<CharsetDetector> candidates, Charset fallbackCharset, long maxDetectionBytes) {
            this.candidates = candidates;
            this.fallbackCharset = fallbackCharset;
            this.maxDetectionBytes = maxDetectionBytes;
        }

        /**
         * Feeds an 8-byte little-endian word along with SWAR-computed byte-class flags.
         *
         * @param word 8-byte little-endian word
         * @param offset starting byte offset in the input
         * @param hasZeroByte whether {@code word} contains at least one {@code 0x00} byte
         * @param hasHighBit whether {@code word} contains at least one non-ASCII byte ({@code >= 0x80})
         */
        public DetectionStatus feedWord(long word, long offset, boolean hasZeroByte, boolean hasHighBit) {
            if (resolvedGuess != null) {
                return resolvedGuess.unitBytes() == 1
                    ? DetectionStatus.RESOLVED_SINGLE_BYTE
                    : DetectionStatus.ABORT_AND_RESTART_MULTI_BYTE;
            }

            // Fast path: pure ASCII word containing neither NUL nor high-bit bytes
            if (!hasZeroByte && !hasHighBit) {
                for (int i = candidates.size() - 1; i >= 0; i--) {
                    if (!candidates.get(i).feedAsciiWord(word, offset)) {
                        candidates.remove(i);
                    }
                }
                processedBytes += 8;
                return evaluateState(offset + 8);
            }

            // Slow path: advance byte by byte so resolution triggers an immediate return
            for (int i = 0; i < 8; i++) {
                int b = (int) ((word >>> (i * 8)) & 0xFF);
                DetectionStatus status = feedByte(b, offset + i);
                if (status != DetectionStatus.CONTINUE) {
                    return status;
                }
            }
            return DetectionStatus.CONTINUE;
        }

        /**
         * Feeds a single unsigned byte (e.g., for trailing bytes under 8 bytes or byte-wise scanning).
         */
        public DetectionStatus feedByte(int unsignedByte, long offset) {
            if (resolvedGuess != null) {
                return resolvedGuess.unitBytes() == 1
                    ? DetectionStatus.RESOLVED_SINGLE_BYTE
                    : DetectionStatus.ABORT_AND_RESTART_MULTI_BYTE;
            }

            for (int i = candidates.size() - 1; i >= 0; i--) {
                if (!candidates.get(i).feed(unsignedByte, offset)) {
                    candidates.remove(i);
                }
            }
            processedBytes++;
            return evaluateState(offset + 1);
        }

        private DetectionStatus evaluateState(long currentEndOffset) {
            if (candidates.isEmpty()) {
                return finalizeGuess(fallbackCharset, 1, 0.0, currentEndOffset);
            }
            if (candidates.size() == 1 && processedBytes >= 4) {
                CharsetDetector last = candidates.get(0);
                return finalizeGuess(last.targetCharset(), last.unitBytes(), last.currentScore() / 100.0, currentEndOffset);
            }
            for (CharsetDetector c : candidates) {
                if (c.isConclusive()) {
                    return finalizeGuess(c.targetCharset(), c.unitBytes(), c.currentScore() / 100.0, currentEndOffset);
                }
            }
            if (processedBytes >= maxDetectionBytes) {
                CharsetGuess best = currentBestGuess();
                return finalizeGuess(best.charset(), best.unitBytes(), best.confidence(), currentEndOffset);
            }
            return DetectionStatus.CONTINUE;
        }

        private DetectionStatus finalizeGuess(Charset cs, int unitBytes, double confidence, long offset) {
            this.resolvedGuess = new CharsetGuess(cs, unitBytes, confidence, false, offset);
            return unitBytes == 1
                ? DetectionStatus.RESOLVED_SINGLE_BYTE
                : DetectionStatus.ABORT_AND_RESTART_MULTI_BYTE;
        }

        /**
         * Returns the finalized guess if resolved, or the highest-scoring active candidate
         * (e.g., at EOF or when aggregating across threads).
         */
        public CharsetGuess currentBestGuess() {
            if (resolvedGuess != null) {
                return resolvedGuess;
            }
            if (candidates.isEmpty()) {
                return new CharsetGuess(fallbackCharset, 1, 0.0, false, processedBytes);
            }
            CharsetDetector best = candidates.get(0);
            for (int i = 1; i < candidates.size(); i++) {
                if (candidates.get(i).currentScore() > best.currentScore()) {
                    best = candidates.get(i);
                }
            }
            return new CharsetGuess(best.targetCharset(), best.unitBytes(), best.currentScore() / 100.0, false, processedBytes);
        }
    }

    public static final class Builder {
        private final List<CharsetDetector> prototypes = new ArrayList<>();
        private Charset fallbackCharset = StandardCharsets.UTF_8;
        private long maxDetectionBytes = 65536L;

        public Builder addDetector(CharsetDetector detector) {
            this.prototypes.add(Objects.requireNonNull(detector));
            return this;
        }

        public Builder fallbackCharset(Charset fallbackCharset) {
            this.fallbackCharset = Objects.requireNonNull(fallbackCharset);
            return this;
        }

        public Builder maxDetectionBytes(long maxDetectionBytes) {
            this.maxDetectionBytes = maxDetectionBytes;
            return this;
        }

        public CharsetEstimator build() {
            return new CharsetEstimator(this);
        }
    }
}
