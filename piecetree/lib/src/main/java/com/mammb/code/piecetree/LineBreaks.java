package com.mammb.code.piecetree;

import java.lang.foreign.MemorySegment;
import java.nio.ByteOrder;

import static java.lang.foreign.ValueLayout.*;

/**
 * Line-feed detection that depends only on the code-unit width, never on the charset.
 *
 * <p>Every ASCII-compatible charset (UTF-8, Shift_JIS / Windows-31J, EUC-*, GBK, GB18030, Big5,
 * ISO-8859-x, Windows-125x ...) never emits 0x0A inside a multi-byte character, so a plain byte
 * scan finds exactly the same line starts whichever charset is finally chosen. This is what allows
 * the line index to be built in the same pass as the charset detection.
 *
 * <p>UTF-16 is the exception (LF is 0A 00 or 00 0A). It is selected up front from a BOM or a
 * head sniff; if the final charset ever disagrees, the file has to be scanned again.
 */
public sealed interface LineBreaks permits LineBreaks.ByteLf, LineBreaks.Utf16Lf {

    LineBreaks BYTE = new ByteLf();
    LineBreaks UTF16LE = new Utf16Lf(false);
    LineBreaks UTF16BE = new Utf16Lf(true);

    /** Bytes per code unit. */
    int unit();

    /** Offset of the first LF code unit in [from, to), or -1. {@code from} must be unit-aligned. */
    long nextLf(MemorySegment s, long from, long to);

    /** One LF = one 0x0A byte. SWAR: 8 bytes per iteration. */
    record ByteLf() implements LineBreaks {
        private static final long NL = 0x0A0A0A0A0A0A0A0AL;
        private static final long LOW7 = 0x7F7F7F7F7F7F7F7FL;
        private static final java.lang.foreign.ValueLayout.OfLong LE_LONG =
                JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

        @Override public int unit() { return 1; }

        @Override public long nextLf(MemorySegment s, long from, long to) {
            long i = from;
            for (; i + 8 <= to; i += 8) {
                long x = s.get(LE_LONG, i) ^ NL;                       // LF bytes become 0x00
                long t = ~(((x & LOW7) + LOW7) | x | LOW7);            // 0x80 exactly at zero bytes
                if (t != 0) return i + (Long.numberOfTrailingZeros(t) >>> 3);
            }
            for (; i < to; i++) if (s.get(JAVA_BYTE, i) == '\n') return i;
            return -1;
        }
    }

    /** One LF = one 16-bit code unit 0x000A. A surrogate can never look like it. */
    record Utf16Lf(boolean bigEndian) implements LineBreaks {
        private static final java.lang.foreign.ValueLayout.OfShort LE = JAVA_SHORT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
        private static final java.lang.foreign.ValueLayout.OfShort BE = JAVA_SHORT_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN);

        @Override public int unit() { return 2; }

        @Override public long nextLf(MemorySegment s, long from, long to) {
            var layout = bigEndian ? BE : LE;
            for (long i = from; i + 2 <= to; i += 2) {
                if (s.get(layout, i) == 0x000A) {
                    return i;
                }
            }
            return -1;
        }
    }
}
