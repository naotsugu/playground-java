package com.mammb.code.cs;

import java.nio.charset.Charset;

/**
 * Pluggable streaming charset detector acting as both a prototype and a per-session state machine.
 */
public interface CharsetDetector {

    /** Returns the charset detected by this implementation. */
    Charset targetCharset();

    /**
     * Minimum code-unit size in bytes (1, 2, or 4).
     * Values other than 1 trigger an abort of single-byte newline scanning once resolved.
     */
    int unitBytes();

    /**
     * Advances the state machine with a single unsigned byte.
     *
     * @param unsignedByte byte value in {@code 0..255}
     * @param offset byte offset in the stream
     * @return {@code true} if this charset remains viable, or {@code false} if an invalid byte eliminates it
     */
    boolean feed(int unsignedByte, long offset);

    /**
     * Fast path for an 8-byte little-endian word whose bytes are all known via SWAR to be ASCII ({@code 0x01..0x7F}).
     * Defaults to byte-by-byte {@link #feed}; ASCII-compatible detectors may override for O(1) handling.
     *
     * @param word 8-byte little-endian word
     * @param offset starting byte offset of the word
     * @return {@code true} if this charset remains viable
     */
    default boolean feedAsciiWord(long word, long offset) {
        for (int i = 0; i < 8; i++) {
            int b = (int) ((word >>> (i * 8)) & 0xFF);
            if (!feed(b, offset + i)) return false;
        }
        return true;
    }

    /** Returns the current confidence score in the range {@code 0..100}. */
    int currentScore();

    /**
     * Returns {@code true} if a definitive pattern has been observed, allowing immediate resolution
     * without waiting for other candidates to be eliminated.
     */
    default boolean isConclusive() {
        return false;
    }

    /** Creates a fresh instance with independent state for a new session. */
    CharsetDetector newInstance();
}
