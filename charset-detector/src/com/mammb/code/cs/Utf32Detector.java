package com.mammb.code.cs;

import java.nio.charset.Charset;

/**
 * Streaming detector for UTF-32BE or UTF-32LE.
 * Validates 4-byte Unicode scalar values ({@code 0x000001..0x10FFFF}, excluding surrogates).
 */
public final class Utf32Detector implements CharsetDetector {
    private static final Charset UTF_32BE = Charset.forName("UTF-32BE");
    private static final Charset UTF_32LE = Charset.forName("UTF-32LE");

    private final boolean isBigEndian;
    private int acc = 0;
    private int byteIndex = 0;
    private int validCodePoints = 0;
    private int bmpCodePoints = 0;

    public Utf32Detector(boolean isBigEndian) {
        this.isBigEndian = isBigEndian;
    }

    @Override
    public Charset targetCharset() {
        return isBigEndian ? UTF_32BE : UTF_32LE;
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
        if (isBigEndian) {
            acc = (acc << 8) | b;
        } else {
            acc |= (b << (byteIndex * 8));
        }
        if (++byteIndex < 4) return true;

        int cp = acc;
        acc = 0;
        byteIndex = 0;

        if (cp <= 0 || cp > 0x10FFFF || (cp >= 0xD800 && cp <= 0xDFFF)) {
            return false;
        }
        validCodePoints++;
        if (cp <= 0xFFFF) {
            bmpCodePoints++;
        }
        return true;
    }

    @Override
    public int currentScore() {
        if (validCodePoints < 2) return 20;
        return bmpCodePoints >= 2 ? 96 : 85;
    }

    @Override
    public boolean isConclusive() {
        return validCodePoints >= 3 && byteIndex == 0;
    }

    @Override
    public boolean isComplete() {
        return byteIndex == 0;
    }

    @Override
    public CharsetDetector newInstance() {
        return new Utf32Detector(isBigEndian);
    }
}
