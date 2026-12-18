package com.mammb.code.cs;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

/**
 * Streaming detector for UTF-16BE or UTF-16LE.
 * Validates surrogate pairs, rejects {@code 0x0000}, and scores based on code units with a zero high byte.
 */
public final class Utf16Detector implements CharsetDetector {
    private final boolean isBigEndian;
    private int firstByte = -1;
    private int expectedNulls = 0;
    private int codeUnits = 0;
    private boolean highSurrogatePending = false;

    public Utf16Detector(boolean isBigEndian) {
        this.isBigEndian = isBigEndian;
    }

    @Override
    public Charset targetCharset() {
        return isBigEndian ? StandardCharsets.UTF_16BE : StandardCharsets.UTF_16LE;
    }

    @Override
    public int unitBytes() {
        return 2;
    }

    @Override
    public boolean feedAsciiWord(long word, long offset) {
        if (highSurrogatePending) {
            if (firstByte == -1) {
                // Two 0x01..0x7F bytes cannot form a low surrogate (0xDC00..0xDFFF)
                return false;
            }
            return CharsetDetector.super.feedAsciiWord(word, offset);
        }
        if (firstByte == -1) {
            // 8 bytes in 0x01..0x7F form 4 valid non-surrogate BMP code units (0x0101..0x7F7F)
            codeUnits += 4;
            return true;
        }
        return CharsetDetector.super.feedAsciiWord(word, offset);
    }

    @Override
    public boolean feed(int b, long offset) {
        if (firstByte == -1) {
            firstByte = b;
            return true;
        }
        int charVal = isBigEndian ? ((firstByte << 8) | b) : ((b << 8) | firstByte);
        firstByte = -1;
        codeUnits++;

        if (charVal == 0x0000) return false;

        if (highSurrogatePending) {
            if (charVal >= 0xDC00 && charVal <= 0xDFFF) {
                highSurrogatePending = false;
            } else {
                return false;
            }
        } else if (charVal >= 0xD800 && charVal <= 0xDBFF) {
            highSurrogatePending = true;
        } else if (charVal >= 0xDC00 && charVal <= 0xDFFF) {
            return false;
        }

        // Count only printable/Latin/whitespace single-byte chars, avoiding C0 control values from UTF-32 data
        if ((charVal & 0xFF00) == 0 && isLikelyLatinOrWhitespace(charVal)) {
            expectedNulls++;
        }
        return true;
    }

    private static boolean isLikelyLatinOrWhitespace(int charVal) {
        return charVal >= 0x20 || charVal == '\n' || charVal == '\r' || charVal == '\t' || charVal == '\f';
    }

    @Override
    public int currentScore() {
        if (codeUnits < 2) return 10;
        double ratio = (double) expectedNulls / codeUnits;
        return ratio > 0.2 ? (int) Math.min(96, 75 + ratio * 20) : 40;
    }

    @Override
    public boolean isConclusive() {
        return codeUnits >= 6 && expectedNulls >= 3 && !highSurrogatePending && firstByte == -1;
    }

    @Override
    public boolean isComplete() {
        return firstByte == -1 && !highSurrogatePending;
    }

    @Override
    public CharsetDetector newInstance() {
        return new Utf16Detector(isBigEndian);
    }
}
