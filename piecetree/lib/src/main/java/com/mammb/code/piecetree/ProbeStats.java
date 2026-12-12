package com.mammb.code.piecetree;

import java.nio.CharBuffer;

/**
 * Mergeable per-candidate statistics gathered while probing a chunk with CharsetDecoders.
 * Merge in chunk order so that the recorded "first miss offsets" are really the first ones.
 */
public final class ProbeStats {

    static final int MAX_OFFSETS = 16;

    /** Bytes handed to the decoders (only regions that contain non-ASCII bytes). */
    public long fedBytes;
    public final long[] misses;        // malformed / unmappable events per candidate
    public final long[] weird;         // decoded chars that are implausible in real text
    public final long[] nonAscii;      // decoded non-ASCII chars
    final long[][] missOffsets;
    final int[] missOffsetCount;

    public ProbeStats(int candidates) {
        misses = new long[candidates];
        weird = new long[candidates];
        nonAscii = new long[candidates];
        missOffsets = new long[candidates][MAX_OFFSETS];
        missOffsetCount = new int[candidates];
    }

    void miss(int k, long fileOffset) {
        misses[k]++;
        if (missOffsetCount[k] < MAX_OFFSETS) {
            missOffsets[k][missOffsetCount[k]++] = fileOffset;
        }
    }

    void account(int k, CharBuffer decoded) {
        for (int i = decoded.position(); i < decoded.limit(); i++) {
            char c = decoded.get(i);
            if (c < 0x80) continue;
            nonAscii[k]++;
            if (isWeird(c)) weird[k]++;
        }
    }

    /** Placeholder plausibility rule; the real scoring is expected to be replaced (see CharsetJudge). */
    static boolean isWeird(char c) {
        return c <= 0x9F                                  // C1 controls
                || (c >= 0xE000 && c <= 0xF8FF)           // private use
                || (c >= 0xFF61 && c <= 0xFF9F)           // half-width katakana
                || c == 0xFFFD || c == 0xFFFE || c == 0xFFFF;
    }

    public void merge(ProbeStats o) {
        fedBytes += o.fedBytes;
        for (int k = 0; k < misses.length; k++) {
            misses[k] += o.misses[k];
            weird[k] += o.weird[k];
            nonAscii[k] += o.nonAscii[k];
            for (int i = 0; i < o.missOffsetCount[k] && missOffsetCount[k] < MAX_OFFSETS; i++)
                missOffsets[k][missOffsetCount[k]++] = o.missOffsets[k][i];
        }
    }
}
