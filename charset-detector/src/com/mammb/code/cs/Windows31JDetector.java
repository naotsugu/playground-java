package com.mammb.code.cs;

import java.nio.charset.Charset;

/**
 * Streaming detector for Windows-31J (MS932).
 * Validates lead/trail byte ranges and half-width katakana while rejecting {@code 0x00}.
 */
public final class Windows31JDetector implements CharsetDetector {
    private static final Charset WINDOWS_31J = Charset.forName("windows-31j");
    private int leadByte = -1;
    private int doubleByteChars = 0;
    private int halfWidthKana = 0;

    @Override
    public Charset targetCharset() {
        return WINDOWS_31J;
    }

    @Override
    public int unitBytes() {
        return 1;
    }

    @Override
    public boolean feedAsciiWord(long word, long offset) {
        if (leadByte == -1) return true;
        // A pending lead byte can be completed in O(1) if byte 0 is a valid ASCII-range trail byte (0x40..0x7E)
        int b0 = (int) (word & 0xFF);
        if (b0 >= 0x40 && b0 <= 0x7E) {
            leadByte = -1;
            doubleByteChars++;
            return true;
        }
        return false;
    }

    @Override
    public boolean feed(int b, long offset) {
        if (b == 0x00) return false;

        if (leadByte == -1) {
            if (b < 0x80) return true;
            if (b >= 0xA1 && b <= 0xDF) {
                halfWidthKana++;
                return true;
            }
            if ((b >= 0x81 && b <= 0x9F) || (b >= 0xE0 && b <= 0xFC)) {
                leadByte = b;
                return true;
            }
            return false;
        } else {
            if ((b >= 0x40 && b <= 0x7E) || (b >= 0x80 && b <= 0xFC)) {
                leadByte = -1;
                doubleByteChars++;
                return true;
            }
            return false;
        }
    }

    @Override
    public int currentScore() {
        if (doubleByteChars == 0 && halfWidthKana == 0) return 55;
        // Cap score when only half-width katakana bytes appear, as they overlap with 2-byte UTF-8 sequences
        if (doubleByteChars == 0) return Math.min(72, 58 + halfWidthKana);
        return Math.min(95, 70 + (doubleByteChars * 2) + halfWidthKana);
    }

    @Override
    public boolean isComplete() {
        return leadByte == -1;
    }

    @Override
    public boolean isAsciiNeutral() {
        return leadByte == -1;
    }

    @Override
    public CharsetDetector newInstance() {
        return new Windows31JDetector();
    }
}
