package com.mammb.code.cs;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

/**
 * Streaming detector for UTF-8.
 * Validates UTF-8 byte sequences (rejecting {@code 0x00}, overlong forms, and surrogates)
 * and weights 3-byte sequences with lead bytes {@code 0xE3..0xE9} for conclusive detection.
 */
public final class Utf8Detector implements CharsetDetector {
    private int expectedContinuation = 0;
    private int firstByte = 0;
    private int multiByteChars = 0;
    private int japaneseChars = 0;

    @Override
    public Charset targetCharset() {
        return StandardCharsets.UTF_8;
    }

    @Override
    public int unitBytes() {
        return 1;
    }

    @Override
    public boolean feedAsciiWord(long word, long offset) {
        // An ASCII byte mid-sequence is invalid UTF-8
        return expectedContinuation == 0;
    }

    @Override
    public boolean feed(int b, long offset) {
        if (b == 0x00) return false;

        if (expectedContinuation == 0) {
            if (b < 0x80) return true;
            if (b >= 0xC2 && b <= 0xDF) {
                expectedContinuation = 1;
                firstByte = b;
            } else if (b >= 0xE0 && b <= 0xEF) {
                expectedContinuation = 2;
                firstByte = b;
            } else if (b >= 0xF0 && b <= 0xF4) {
                expectedContinuation = 3;
                firstByte = b;
            } else {
                return false;
            }
        } else {
            if ((b & 0xC0) != 0x80) return false;
            if (expectedContinuation == 2) {
                if (firstByte == 0xE0 && b < 0xA0) return false;
                if (firstByte == 0xED && b > 0x9F) return false;
            } else if (expectedContinuation == 3) {
                if (firstByte == 0xF0 && b < 0x90) return false;
                if (firstByte == 0xF4 && b > 0x8F) return false;
            }
            if (--expectedContinuation == 0) {
                multiByteChars++;
                if (firstByte >= 0xE3 && firstByte <= 0xE9) japaneseChars++;
            }
        }
        return true;
    }

    @Override
    public int currentScore() {
        if (multiByteChars == 0) return 60;
        return Math.min(98, 75 + multiByteChars + (japaneseChars * 2));
    }

    @Override
    public boolean isConclusive() {
        return japaneseChars >= 4 && expectedContinuation == 0;
    }

    @Override
    public CharsetDetector newInstance() {
        return new Utf8Detector();
    }
}
