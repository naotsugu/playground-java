package com.mammb.code.cs;

import org.junit.jupiter.api.Test;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CharsetEstimatorTest {

    private static final Charset WINDOWS_31J = Charset.forName("windows-31j");
    private static final Charset UTF_32BE = Charset.forName("UTF-32BE");
    private static final Charset UTF_32LE = Charset.forName("UTF-32LE");

    private static final ValueLayout.OfLong LE_LONG =
        ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final long BROADCAST_01 = 0x0101010101010101L;
    private static final long BROADCAST_80 = 0x8080808080808080L;

    private static CharsetGuess detectViaSwar(byte[] bytes) {
        return detectViaSwar(bytes, CharsetEstimator.withDefaults());
    }

    private static CharsetGuess detectViaSwar(byte[] bytes, CharsetEstimator estimator) {
        MemorySegment seg = MemorySegment.ofArray(bytes);
        CharsetGuess bom = estimator.detectBom(seg);
        if (bom != null) {
            return bom;
        }
        CharsetEstimator.Session session = estimator.newSession();
        long offset = 0;
        long limit = seg.byteSize();
        long vectorLimit = limit - 8;
        while (offset <= vectorLimit) {
            long word = seg.get(LE_LONG, offset);
            boolean hasZeroByte = ((word - BROADCAST_01) & ~word & BROADCAST_80) != 0;
            boolean hasHighBit = (word & BROADCAST_80) != 0;
            DetectionStatus status = session.feedWord(word, offset, hasZeroByte, hasHighBit);
            if (status != DetectionStatus.CONTINUE) {
                return session.currentBestGuess();
            }
            offset += 8;
        }
        while (offset < limit) {
            int b = seg.get(ValueLayout.JAVA_BYTE, offset) & 0xFF;
            DetectionStatus status = session.feedByte(b, offset);
            if (status != DetectionStatus.CONTINUE) {
                return session.currentBestGuess();
            }
            offset++;
        }
        return session.currentBestGuess();
    }

    @Test
    void detectsBomsWithCorrectPrecedence() {
        CharsetEstimator estimator = CharsetEstimator.withDefaults();

        CharsetGuess utf32Le = estimator.detectBom(MemorySegment.ofArray(
            new byte[]{(byte) 0xFF, (byte) 0xFE, 0x00, 0x00, 0x61, 0x00, 0x00, 0x00}));
        assertNotNull(utf32Le);
        assertEquals(UTF_32LE, utf32Le.charset());
        assertEquals(4, utf32Le.unitBytes());
        assertEquals(4L, utf32Le.resolvedOffset());
        assertTrue(utf32Le.hasBom());

        CharsetGuess utf32Be = estimator.detectBom(MemorySegment.ofArray(
            new byte[]{0x00, 0x00, (byte) 0xFE, (byte) 0xFF}));
        assertNotNull(utf32Be);
        assertEquals(UTF_32BE, utf32Be.charset());
        assertEquals(4, utf32Be.unitBytes());

        CharsetGuess utf8 = estimator.detectBom(MemorySegment.ofArray(
            new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF, 'a'}));
        assertNotNull(utf8);
        assertEquals(StandardCharsets.UTF_8, utf8.charset());
        assertEquals(1, utf8.unitBytes());
        assertEquals(3L, utf8.resolvedOffset());

        CharsetGuess utf16Be = estimator.detectBom(MemorySegment.ofArray(
            new byte[]{(byte) 0xFE, (byte) 0xFF, 0x00, 0x61}));
        assertNotNull(utf16Be);
        assertEquals(StandardCharsets.UTF_16BE, utf16Be.charset());
        assertEquals(2, utf16Be.unitBytes());

        CharsetGuess utf16Le = estimator.detectBom(MemorySegment.ofArray(
            new byte[]{(byte) 0xFF, (byte) 0xFE, 0x61, 0x00}));
        assertNotNull(utf16Le);
        assertEquals(StandardCharsets.UTF_16LE, utf16Le.charset());
        assertEquals(2, utf16Le.unitBytes());

        assertNull(estimator.detectBom(MemorySegment.ofArray(new byte[]{0x61})));
    }

    @Test
    void detectsPureAsciiAsUtf8ViaFastPath() {
        byte[] ascii = "hello world\nthis is pure ascii text across multiple words\n".repeat(4)
            .getBytes(StandardCharsets.US_ASCII);
        CharsetGuess guess = detectViaSwar(ascii);
        assertEquals(StandardCharsets.UTF_8, guess.charset());
        assertEquals(1, guess.unitBytes());
    }

    @Test
    void detectsJapaneseUtf8AndWindows31J() {
        byte[] utf8 = "日本語の文字コード判定テストです。".getBytes(StandardCharsets.UTF_8);
        CharsetGuess utf8Guess = detectViaSwar(utf8);
        assertEquals(StandardCharsets.UTF_8, utf8Guess.charset());
        assertEquals(1, utf8Guess.unitBytes());

        byte[] sjis = "日本語の文字コード判定テストです。".getBytes(WINDOWS_31J);
        CharsetGuess sjisGuess = detectViaSwar(sjis);
        assertEquals(WINDOWS_31J, sjisGuess.charset());
        assertEquals(1, sjisGuess.unitBytes());

        byte[] halfKana = "ｱｲｳｴｵｶｷｸｹｺ".getBytes(WINDOWS_31J);
        CharsetGuess halfKanaGuess = detectViaSwar(halfKana);
        assertEquals(WINDOWS_31J, halfKanaGuess.charset());
    }

    @Test
    void detectsEuropeanAccentedUtf8WithoutMisclassifyingAsWindows31J() {
        byte[] french = "ééééééééééééééé café naïve résumé".getBytes(StandardCharsets.UTF_8);
        CharsetGuess guess = detectViaSwar(french);
        assertEquals(StandardCharsets.UTF_8, guess.charset());
        assertEquals(1, guess.unitBytes());
    }

    @Test
    void detectsUtf16WhenFirstWordIsAsciiRangeBmpKanji() {
        // Each character has both UTF-16BE bytes in 0x01..0x7F (U+5927 U+4F5C U+5E74 U+6708),
        // followed by ASCII in UTF-16BE.
        byte[] utf16Be = "大作年月\nabcd\n".getBytes(StandardCharsets.UTF_16BE);
        CharsetGuess beGuess = detectViaSwar(utf16Be);
        assertEquals(StandardCharsets.UTF_16BE, beGuess.charset());
        assertEquals(2, beGuess.unitBytes());

        byte[] utf16Le = "大作年月\nabcd\n".getBytes(StandardCharsets.UTF_16LE);
        CharsetGuess leGuess = detectViaSwar(utf16Le);
        assertEquals(StandardCharsets.UTF_16LE, leGuess.charset());
        assertEquals(2, leGuess.unitBytes());
    }

    @Test
    void distinguishesUtf16NewlineLinesFromUtf32() {
        byte[] utf16BeNewlines = "\r\n\r\n\r\n\r\n".getBytes(StandardCharsets.UTF_16BE);
        assertEquals(StandardCharsets.UTF_16BE, detectViaSwar(utf16BeNewlines).charset());

        byte[] utf16LeNewlines = "\r\n\r\n\r\n\r\n".getBytes(StandardCharsets.UTF_16LE);
        assertEquals(StandardCharsets.UTF_16LE, detectViaSwar(utf16LeNewlines).charset());
    }

    @Test
    void detectsUtf32EmojiWithoutConfusingWithUtf16() {
        String emojis = "😀😁😂😃😄😅";
        CharsetGuess beGuess = detectViaSwar(emojis.getBytes(UTF_32BE));
        assertEquals(UTF_32BE, beGuess.charset());
        assertEquals(4, beGuess.unitBytes());

        CharsetGuess leGuess = detectViaSwar(emojis.getBytes(UTF_32LE));
        assertEquals(UTF_32LE, leGuess.charset());
        assertEquals(4, leGuess.unitBytes());
    }

    @Test
    void detectsUtf32AsciiAndJapanese() {
        String text = "Hello 日本語 World\n";
        assertEquals(UTF_32BE, detectViaSwar(text.getBytes(UTF_32BE)).charset());
        assertEquals(UTF_32LE, detectViaSwar(text.getBytes(UTF_32LE)).charset());
    }

    @Test
    void handlesWindows31JLeadByteFollowedByAsciiWord() {
        // '漢' (0x8A 0xBF) then 'A' (lead 0x81 + trail 0x40 '　') split across word boundary
        byte[] data = new byte[]{
            0x61, 0x62, 0x63, 0x64, 0x65, 0x66, 0x67, (byte) 0x81,
            0x40, 0x61, 0x62, 0x63, 0x64, 0x65, 0x66, 0x67
        };
        CharsetGuess guess = detectViaSwar(data);
        assertEquals(WINDOWS_31J, guess.charset());
    }

    @Test
    void prefersCompleteCandidateAtEof() {
        // Trailing incomplete UTF-8 lead byte 0xC3 after ASCII; Windows-31J would also be incomplete
        // if 0xE0, so test 0xE2 0x82 (incomplete 3-byte UTF-8) vs valid Windows-31J 2-byte char (0xE2 0x82 is valid SJIS!).
        byte[] bytes = new byte[]{'a', 'b', 'c', 'd', (byte) 0xE2, (byte) 0x82};
        CharsetGuess guess = detectViaSwar(bytes);
        assertEquals(WINDOWS_31J, guess.charset());
    }

    @Test
    void validatesBuilderArguments() {
        assertThrows(IllegalArgumentException.class,
            () -> CharsetEstimator.builder().maxDetectionBytes(0));
        assertThrows(IllegalArgumentException.class,
            () -> CharsetEstimator.builder().maxDetectionBytes(-1));
    }

    @Test
    void resolvesViaAsciiFastPathAtMaxDetectionBytes() {
        CharsetEstimator estimator = CharsetEstimator.builder()
            .addDetector(new Utf8Detector())
            .addDetector(new Windows31JDetector())
            .maxDetectionBytes(32)
            .build();
        CharsetEstimator.Session session = estimator.newSession();
        long asciiWord = 0x6162636465666768L; // "hgfedcba" in LE
        assertEquals(DetectionStatus.CONTINUE, session.feedWord(asciiWord, 0, false, false));
        assertEquals(DetectionStatus.CONTINUE, session.feedWord(asciiWord, 8, false, false));
        assertEquals(DetectionStatus.CONTINUE, session.feedWord(asciiWord, 16, false, false));
        assertEquals(DetectionStatus.RESOLVED_SINGLE_BYTE, session.feedWord(asciiWord, 24, false, false));
        assertEquals(StandardCharsets.UTF_8, session.currentBestGuess().charset());
        assertEquals(32L, session.currentBestGuess().resolvedOffset());
    }

    @Test
    void rejectsHighSurrogateFollowedByAsciiWordInUtf16() {
        // UTF-16BE high surrogate U+D83D (0xD8 0x3D) followed by 8 ASCII bytes ("abcdefgh")
        byte[] invalidUtf16 = new byte[]{
            (byte) 0xD8, 0x3D, 'a', 'b', 'c', 'd', 'e', 'f', 'g', 'h'
        };
        Utf16Detector detector = new Utf16Detector(true);
        assertTrue(detector.feed(invalidUtf16[0] & 0xFF, 0));
        assertTrue(detector.feed(invalidUtf16[1] & 0xFF, 1));
        long asciiWord = 0x6867666564636261L;
        assertEquals(false, detector.feedAsciiWord(asciiWord, 2));
    }
}
