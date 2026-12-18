package com.mammb.code.cs;

import java.nio.charset.Charset;

/**
 * Streaming detector for UTF-32BE or UTF-32LE.
 * Validates 4-byte Unicode scalar values ({@code 0x000001..0x10FFFF}, excluding surrogates).
 */
public final class Utf32Detector implements CharsetDetector {
    private final boolean isBigEndian;
    private final int[] buf = new int[4];
    private int index = 0;
    private int validCodePoints = 0;

    public Utf32Detector(boolean isBigEndian) {
        this.isBigEndian = isBigEndian;
    }

    @Override
    public Charset targetCharset() {
        return Charset.forName(isBigEndian ? "UTF-32BE" : "UTF-32LE");
    }

    @Override
    public int unitBytes() {
        return 4;
    }

    @Override
    public boolean feedAsciiWord(long word, long offset) {
        return false; // 8 consecutive non-NUL ASCII bytes cannot occur in valid UTF-32
    }

    @Override
    public boolean feed(int b, long offset) {
        buf[index++] = b;
        if (index < 4) return true;
        index = 0;

        int cp = isBigEndian
            ? (buf[0] << 24) | (buf[1] << 16) | (buf[2] << 8) | buf[3]
            : (buf[3] << 24) | (buf[2] << 16) | (buf[1] << 8) | buf[0];

        if (cp <= 0 || cp > 0x10FFFF || (cp >= 0xD800 && cp <= 0xDFFF)) {
            return false;
        }
        validCodePoints++;
        return true;
    }

    @Override
    public int currentScore() {
        return validCodePoints >= 2 ? 90 : 20;
    }

    @Override
    public boolean isConclusive() {
        return validCodePoints >= 3;
    }

    @Override
    public CharsetDetector newInstance() {
        return new Utf32Detector(isBigEndian);
    }
}
