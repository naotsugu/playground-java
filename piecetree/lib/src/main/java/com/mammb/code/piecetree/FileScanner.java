package com.mammb.code.piecetree;

import com.mammb.code.piecetree.LineIndex.ChunkIndex;
import java.lang.foreign.MemorySegment;
import java.nio.charset.Charset;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * One parallel pass over the mapped file that builds the sparse line index and, at the same time,
 * gathers the statistics needed to decide the charset.
 *
 * <ul>
 *   <li>Chunks are aligned to line starts, so each chunk is independent (no cross-chunk state).</li>
 *   <li>Workers take chunks in file order; results are published as a contiguous <em>prefix</em>,
 *       so a partial {@link LineIndex} and a provisional {@link CharsetGuess} are always consistent
 *       and the UI can show the top of the file while the rest is still being read.</li>
 * </ul>
 */
public final class FileScanner {

    /** Chunk size : 16 MiB */
    public static final long DEFAULT_CHUNK = 16L << 20;

    /** Callbacks run on a worker thread; hand off to the UI thread and return quickly. */
    public interface Listener {
        void onProgress(CharsetGuess guess, LineIndex partial, double fraction);
        void onComplete(CharsetGuess guess, LineIndex index);
    }

    private record ChunkResult(ChunkIndex index, ProbeStats stats) { }

    private final MemorySegment seg;
    private final long size;
    private final LineBreaks lb;
    private final List<Charset> candidates;
    private final CharsetJudge judge;
    private final boolean bomDecided;
    private final Listener listener;
    private final long chunk;
    private final int n;

    private final AtomicLongArray bounds;            // lazily computed chunk start offsets (-1 = unknown)
    private final AtomicIntegerArray alive;          // 1 = candidate still fed
    private final AtomicInteger next = new AtomicInteger();
    private volatile boolean cancelled;
    private volatile LineIndex finalIndex;

    // guarded by 'this'
    private final ChunkResult[] results;
    private final ProbeStats merged;
    private int ready;
    private long lastNotifyNanos;

    public FileScanner(MemorySegment seg, LineBreaks lb, List<Charset> candidates, CharsetJudge judge,
                       boolean bomDecided, Listener listener, long chunkSize) {
        if (chunkSize % 8 != 0)
            throw new IllegalArgumentException("chunkSize must be a multiple of 8");
        this.seg = seg;
        this.size = seg.byteSize();
        this.lb = lb;
        this.candidates = candidates;
        this.judge = judge;
        this.bomDecided = bomDecided;
        this.listener = listener;
        this.chunk = chunkSize;
        this.n = (int) ((size + chunkSize - 1) / chunkSize);
        this.bounds = new AtomicLongArray(n + 1);
        for (int i = 0; i <= n; i++) bounds.set(i, -1);
        this.alive = new AtomicIntegerArray(candidates.size());
        for (int k = 0; k < candidates.size(); k++) alive.set(k, 1);
        this.results = new ChunkResult[n];
        this.merged = new ProbeStats(candidates.size());
    }

    public void cancel() { cancelled = true; }

    public CompletableFuture<LineIndex> start() {
        if (n == 0) {
            LineIndex idx = new LineIndex(seg, lb, new ChunkIndex[0], true);
            finalIndex = idx;
            listener.onComplete(judge.judge(candidates, aliveSnapshot(), merged, CharsetGuess.Phase.FINAL), idx);
            return CompletableFuture.completedFuture(idx);
        }
        int threads = Math.max(1, Runtime.getRuntime().availableProcessors() - 1);   // leave a core for the UI
        ExecutorService pool = Executors.newFixedThreadPool(threads, r -> {
            Thread t = new Thread(r, "line-scan");
            t.setDaemon(true);
            return t;
        });
        CompletableFuture<?>[] workers = new CompletableFuture<?>[threads];
        for (int i = 0; i < threads; i++) {
            workers[i] = CompletableFuture.runAsync(this::work, pool);
        }
        return CompletableFuture.allOf(workers)
                .whenComplete((v, e) -> pool.shutdown())
                .thenApply(v -> finalIndex);
    }

    private void work() {
        ChunkProbe probe = new ChunkProbe(seg, lb, candidates, alive);
        int c;
        while (!cancelled && (c = next.getAndIncrement()) < n) {
            long s = boundary(c), e = boundary(c + 1);
            ChunkIndex ci = indexChunk(s, e);
            ProbeStats ps = probe.scan(s, e);
            Runnable notification = complete(c, new ChunkResult(ci, ps));
            if (notification != null) {
                notification.run(); // outside the lock
            }
        }
    }

    /**
     * Start of chunk c = first line start at or after c * chunk. Computed on demand by whichever
     * worker needs it first (the result is deterministic, so races are harmless).
     */
    private long boundary(int c) {
        if (c <= 0) return 0;
        if (c >= n) return size;
        long v = bounds.get(c);
        if (v >= 0) return v;
        int unit = lb.unit();
        long q = lb.nextLf(seg, Math.max(0, c * chunk - unit), size);
        v = (q < 0) ? size : q + unit;
        bounds.set(c, v);
        // The same line start also serves every later chunk whose nominal start lies before it,
        // so one huge line is scanned once instead of once per chunk.
        for (int d = c + 1; d < n && (q < 0 || d * chunk - unit <= q); d++) {
            bounds.set(d, v);
        }
        return v;
    }

    private ChunkIndex indexChunk(long s, long e) {
        long[] cp = new long[64];
        int cpn = 0;
        long count = 0, p = s;
        int unit = lb.unit();
        while (p < e) {
            if (count % LineIndex.STRIDE == 0) {
                if (cpn == cp.length) cp = Arrays.copyOf(cp, cpn * 2);
                cp[cpn++] = p;
            }
            count++;
            long q = lb.nextLf(seg, p, e);
            if (q < 0) break;
            p = q + unit;
        }
        return new ChunkIndex(s, e, count, Arrays.copyOf(cp, cpn));
    }

    /** Stores a chunk result and, if the contiguous prefix grew, returns what to tell the listener. */
    private synchronized Runnable complete(int c, ChunkResult r) {
        results[c] = r;
        int before = ready;
        while (ready < n && results[ready] != null) {
            merged.merge(results[ready].stats());
            results[ready] = new ChunkResult(results[ready].index(), null);   // drop the stats
            ready++;
        }
        if (ready == before) return null;
        prune();

        boolean done = ready == n;
        long now = System.nanoTime();
        if (!done && now - lastNotifyNanos < 200_000_000L) return null;       // throttle UI updates
        lastNotifyNanos = now;

        CharsetGuess.Phase phase = done
            ? CharsetGuess.Phase.FINAL
            : bomDecided
                ? CharsetGuess.Phase.BOM
                : CharsetGuess.Phase.PROVISIONAL;
        CharsetGuess guess = judge.judge(candidates, aliveSnapshot(), merged, phase);
        ChunkIndex[] prefix = new ChunkIndex[ready];
        for (int i = 0; i < ready; i++) {
            prefix[i] = results[i].index();
        }
        LineIndex idx = new LineIndex(seg, lb, prefix, done);
        if (done) {
            finalIndex = idx;
            return () -> listener.onComplete(guess, idx);
        }
        double fraction = (double) idx.coveredBytes() / Math.max(1, size);
        return () -> listener.onProgress(guess, idx, fraction);
    }

    /** Stop feeding candidates that are clearly wrong (cost optimization only; the judge decides). */
    private void prune() {
        if (merged.fedBytes < 64 * 1024) return;
        int live = 0;
        for (int k = 0; k < candidates.size(); k++) {
            live += alive.get(k);
        }
        for (int k = 0; k < candidates.size() && live > 1; k++) {
            if (alive.get(k) != 0 && merged.misses[k] > merged.fedBytes * 0.05) {
                alive.set(k, 0);
                live--;
            }
        }
    }

    private boolean[] aliveSnapshot() {
        boolean[] a = new boolean[candidates.size()];
        for (int k = 0; k < a.length; k++) {
            a[k] = alive.get(k) != 0;
        }
        return a;
    }
}
