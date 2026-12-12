package com.mammb.code.piecetree;

import java.nio.charset.Charset;
import java.util.Arrays;
import java.util.List;

/**
 * Minimal judge: cost = misses and implausible characters per fed byte; the lowest cost wins and
 * ties go to the candidate listed first. Known limitation: charsets whose valid byte ranges
 * overlap heavily (Windows-31J vs GBK vs Big5, EUC-JP vs EUC-KR/GB2312) can both decode without
 * any miss; the confidence then drops to 0.5 so the UI can offer a manual choice.
 */
public final class DefaultCharsetJudge implements CharsetJudge {

    private static final double W_MISS = 1000.0;
    private static final double W_WEIRD = 20.0;

    @Override
    public CharsetGuess judge(List<Charset> cands, boolean[] alive, ProbeStats stats, CharsetGuess.Phase phase) {
        if (stats.fedBytes == 0) {
            // pure ASCII so far
            return new CharsetGuess(cands.getFirst(), 1.0, phase, CharsetGuess.InvalidReport.NONE);
        }
        int best = -1;
        double bestCost = Double.MAX_VALUE, second = Double.MAX_VALUE;
        for (int i = 0; i < cands.size(); i++) {
            if (!alive[i]) continue;
            double cost = (stats.misses[i] * W_MISS + stats.weird[i] * W_WEIRD) / stats.fedBytes;
            if (cost < bestCost) {
                second = bestCost;
                bestCost = cost;
                best = i;
            } else if (cost < second) {
                second = cost;
            }
        }
        if (best < 0) best = 0;
        double confidence = second == Double.MAX_VALUE
            ? 1.0
            : (bestCost == 0 && second == 0)
                ? 0.5
                : 1.0 - bestCost / second;
        var invalid = new CharsetGuess.InvalidReport(
            stats.misses[best],
            Arrays.copyOf(stats.missOffsets[best], stats.missOffsetCount[best]));
        return new CharsetGuess(cands.get(best), confidence, phase, invalid);
    }

}
