package com.mammb.code.piecetree;

import java.nio.charset.Charset;

/**
 * Current best guess of the file's charset.
 *
 * @param confidence 0..1; low values mean several candidates fit equally well
 * @param invalid    byte sequences that the chosen charset could not decode (for the user notice)
 */
public record CharsetGuess(Charset charset, double confidence, Phase phase, InvalidReport invalid) {

    public enum Phase {
        /** Decided by a BOM; still verified in the background to report invalid sequences. */
        BOM,
        /** Based on the part of the file scanned so far; may change. */
        PROVISIONAL,
        /** Whole file scanned. */
        FINAL
    }

    /** @param count total number of undecodable sequences; @param firstOffsets file offsets of the first few */
    public record InvalidReport(long count, long[] firstOffsets) {
        public static final InvalidReport NONE = new InvalidReport(0, new long[0]);
    }
}
