package com.mammb.code.piecetree;

import java.nio.charset.Charset;
import java.util.List;

/**
 * Turns merged probe statistics into a guess. This is the extension point for the real
 * detection logic (frequency models, SJIS vs GBK disambiguation, ...): it is called repeatedly
 * with partial statistics (PROVISIONAL) and once with the complete ones (FINAL).
 */
public interface CharsetJudge {

    /**
     * @param candidates the candidate list, in priority order (index 0 is the default for pure ASCII)
     * @param alive      candidates still being fed (a candidate with hopeless miss rate is pruned)
     */
    CharsetGuess judge(List<Charset> candidates, boolean[] alive, ProbeStats merged, CharsetGuess.Phase phase);
}
