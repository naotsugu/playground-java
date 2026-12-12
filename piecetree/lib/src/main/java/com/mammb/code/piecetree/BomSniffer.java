package com.mammb.code.piecetree;

import java.lang.foreign.MemorySegment;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

import static java.lang.foreign.ValueLayout.JAVA_BYTE;

/**
 * Decides the line-break scheme (and, when possible, the charset) from the head of the file.
 */
public final class BomSniffer {

    private BomSniffer() { }

    /** @param byteOrderMark true when a real BOM was found (charset is certain) */
    public record Result(Charset charset, int bomLength, LineBreaks lineBreaks, boolean byteOrderMark) { }

    /** Returns null when there is no BOM. UTF-32 is not supported (would need a 4-byte unit). */
    public static Result sniffBom(MemorySegment seg) {
        long n = seg.byteSize();
        int b0 = n > 0 ? seg.get(JAVA_BYTE, 0) & 0xFF : -1;
        int b1 = n > 1 ? seg.get(JAVA_BYTE, 1) & 0xFF : -1;
        int b2 = n > 2 ? seg.get(JAVA_BYTE, 2) & 0xFF : -1;
        if (b0 == 0xEF && b1 == 0xBB && b2 == 0xBF)
            return new Result(StandardCharsets.UTF_8, 3, LineBreaks.BYTE, true);
        if (b0 == 0xFE && b1 == 0xFF)
            return new Result(StandardCharsets.UTF_16BE, 2, LineBreaks.UTF16BE, true);
        if (b0 == 0xFF && b1 == 0xFE)
            return new Result(StandardCharsets.UTF_16LE, 2, LineBreaks.UTF16LE, true);
        return null;
    }

    /**
     * BOM-less UTF-16 heuristic: for text that is mostly ASCII, NUL bytes pile up on one parity.
     * (UTF-16 text without BOM that is almost purely CJK has no NULs and cannot be told apart
     * from a legacy 8-bit charset here.) Returns null when the head looks like a byte-oriented file.
     */
    public static Result sniffUtf16WithoutBom(MemorySegment seg) {
        int len = (int) Math.min(seg.byteSize(), 64 * 1024) & ~1;
        if (len < 8) return null;
        int even = 0, odd = 0;
        for (int i = 0; i < len; i++) {
            if (seg.get(JAVA_BYTE, i) == 0) {
                if ((i & 1) == 0) even++; else odd++;
            }
        }
        int pairs = len / 2;
        if (odd > pairs * 0.30 && even < pairs * 0.02)
            return new Result(StandardCharsets.UTF_16LE, 0, LineBreaks.UTF16LE, false);
        if (even > pairs * 0.30 && odd < pairs * 0.02)
            return new Result(StandardCharsets.UTF_16BE, 0, LineBreaks.UTF16BE, false);
        return null;
    }
}
