package com.mammb.code.piecetree;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.channels.FileChannel;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicIntegerArray;

import static java.lang.foreign.ValueLayout.JAVA_BYTE;

/**
 * The original (immutable) file as seen by the editor: memory-mapped bytes, a progressively
 * built line index, and the current charset guess.
 *
 * <p>All positions are <b>byte offsets</b>. The charset is only used to turn a small viewport
 * range into a String, so changing the guess never invalidates the index, the Piece tree or the
 * scroll position: the UI just re-reads the viewport.
 */
public final class DocumentSource implements AutoCloseable, FileScanner.Listener {

    /** Called on a scanner thread; marshal to the UI thread. {@code loaded} is true for the last call. */
    public interface ViewListener {
        void onUpdate(DocumentSource doc, boolean loaded);
    }

    private final Arena arena;
    private final MemorySegment seg;
    private final LineBreaks lb;
    private final int bomLength;
    private final Path path;
    private final ViewListener view;

    private volatile CharsetGuess guess;
    private volatile LineIndex index;
    private volatile boolean loaded;
    private FileScanner scanner;
    private CompletableFuture<LineIndex> scanFuture;

    private DocumentSource(Arena arena, MemorySegment seg, LineBreaks lb, int bomLength, Path path,
            CharsetGuess initial, ViewListener view) {
        this.arena = arena;
        this.seg = seg;
        this.lb = lb;
        this.bomLength = bomLength;
        this.path = path;
        this.guess = initial;
        this.index = new LineIndex(seg, lb, new LineIndex.ChunkIndex[0], false);
        this.view = view;
    }

    public static List<Charset> defaultCandidates() {
        List<Charset> l = new ArrayList<>();
        l.add(StandardCharsets.UTF_8); // index 0: default for pure ASCII
        for (String name : new String[] {"windows-31j", "EUC-JP", "GB18030", "Big5", "EUC-KR", "windows-1252"}) {
            if (Charset.isSupported(name)) {
                l.add(Charset.forName(name));
            }
        }
        return l;
    }

    public static DocumentSource open(Path path, ViewListener view) throws IOException {
        return open(path, view, defaultCandidates(), new DefaultCharsetJudge(), FileScanner.DEFAULT_CHUNK);
    }

    public static DocumentSource open(
            Path path, ViewListener view, List<Charset> defaults,
            CharsetJudge judge, long chunkSize) throws IOException {

        Arena arena = Arena.ofShared();
        MemorySegment seg = map(path, arena);

        // Line-break scheme (and charset, if certain) from the head of the file.
        BomSniffer.Result head = BomSniffer.sniffBom(seg);
        if (head == null) {
            head = BomSniffer.sniffUtf16WithoutBom(seg);
        }
        LineBreaks lb = (head != null) ? head.lineBreaks() : LineBreaks.BYTE;
        List<Charset> candidates = (head != null) ? List.of(head.charset()) : defaults;
        boolean bomDecided = (head != null) && head.byteOrderMark();
        int bomLength = (head != null) ? head.bomLength() : 0;

        // Quick synchronous probe of the first ~1 MiB so the first screen already uses a sane charset.
        long probeEnd = seg.byteSize();
        if (probeEnd > (1 << 20)) {
            long q = lb.nextLf(seg, (1 << 20) - lb.unit(), probeEnd);
            probeEnd = (q < 0) ? probeEnd : q + lb.unit();
        }
        AtomicIntegerArray alive = new AtomicIntegerArray(candidates.size());
        boolean[] aliveFlags = new boolean[candidates.size()];
        for (int k = 0; k < alive.length(); k++) {
            alive.set(k, 1);
            aliveFlags[k] = true;
        }
        ProbeStats headStats = new ChunkProbe(seg, lb, candidates, alive).scan(0, probeEnd);
        CharsetGuess initial = judge.judge(candidates, aliveFlags, headStats,
            bomDecided ? CharsetGuess.Phase.BOM : CharsetGuess.Phase.PROVISIONAL);

        // Background pass: index + charset statistics for the whole file.
        DocumentSource doc = new DocumentSource(arena, seg, lb, bomLength, path, initial, view);
        doc.scanner = new FileScanner(seg, lb, candidates, judge, bomDecided, doc, chunkSize);
        doc.scanFuture = doc.scanner.start();
        return doc;
    }

    private static MemorySegment map(Path path, Arena arena) throws IOException {
        try (FileChannel ch = FileChannel.open(path, StandardOpenOption.READ)) {
            return ch.map(FileChannel.MapMode.READ_ONLY, 0, ch.size(), arena);
        }
    }

    /**
     * Opens a file whose line index is already known (it was built while the file was being written
     * by {@link Saver}), so no scan is needed and the document is loaded immediately.
     */
    static DocumentSource adopt(Path path, CharsetGuess guess, LineBreaks lb,
            LineIndex.ChunkIndex[] chunks, ViewListener view) throws IOException {

        Arena arena = Arena.ofShared();
        MemorySegment seg;
        try {
            seg = map(path, arena);
        } catch (IOException | RuntimeException e) {
            arena.close();
            throw e;
        }
        // The BOM may have been edited away (or added), so look at the bytes that are really there.
        BomSniffer.Result bom = BomSniffer.sniffBom(seg);
        int bomLength = (bom != null) && bom.charset().equals(guess.charset()) ? bom.bomLength() : 0;
        CharsetGuess g = new CharsetGuess(guess.charset(), guess.confidence(), CharsetGuess.Phase.FINAL, guess.invalid());
        DocumentSource doc = new DocumentSource(arena, seg, lb, bomLength, path, g, view);
        doc.index = new LineIndex(seg, lb, chunks, true);
        doc.loaded = true;
        doc.scanFuture = CompletableFuture.completedFuture(doc.index);
        return doc;
    }

    // ---- FileScanner.Listener (scanner threads) -------------------------------------------------

    @Override
    public synchronized void onProgress(CharsetGuess g, LineIndex partial, double fraction) {
        if (loaded || partial.coveredBytes() < index.coveredBytes()) return;   // stale, out-of-order delivery
        guess = g;
        index = partial;
        view.onUpdate(this, false);
    }

    @Override
    public synchronized void onComplete(CharsetGuess g, LineIndex idx) {
        guess = g;
        index = idx;
        loaded = true;
        view.onUpdate(this, true);
    }

    // ---- State ----------------------------------------------------------------------------------

    public CharsetGuess guess() { return guess; }
    public Charset charset() { return guess.charset(); }
    public LineIndex index() { return index; }
    public boolean isLoaded() { return loaded; }
    public long size() { return seg.byteSize(); }
    public Path path() { return path; }
    public MemorySegment segment() { return seg; }
    public LineBreaks lineBreaks() { return lb; }
    public CompletableFuture<LineIndex> loadFuture() { return scanFuture; }

    // ---- Viewport access ------------------------------------------------------------------------

    /**
     * Decodes up to {@code maxLines} lines starting at the given line start. At most {@code maxBytes}
     * bytes are read, so a multi-hundred-MB single line cannot blow up the viewport; the cut may
     * split a character, which then shows as U+FFFD at the very end of the view.
     */
    public String readLines(long lineStartOffset, int maxLines, int maxBytes) {
        long size = seg.byteSize();
        long start = lineStartOffset == 0 ? bomLength : lineStartOffset;     // hide the BOM
        long end = start;
        for (int lines = 0; end < size && lines < maxLines && end - start < maxBytes; lines++) {
            long q = lb.nextLf(seg, end, size);
            end = (q < 0) ? size : q + lb.unit();
        }
        end = Math.min(end, start + maxBytes);
        end -= (end - start) % lb.unit();
        byte[] bytes = seg.asSlice(start, end - start).toArray(JAVA_BYTE);
        return new String(bytes, guess.charset());                            // malformed -> U+FFFD
    }

    /**
     * For scrolling into a region the index does not cover yet: nearest line start at or before
     * {@code offset}, searching back at most {@code maxBack} bytes (-1 if none, e.g. a giant line).
     */
    public long alignToLineStart(long offset, long maxBack) {
        int u = lb.unit();
        long p = Math.min(offset, seg.byteSize());
        p -= p % u;
        long limit = Math.max(0, p - maxBack);
        limit -= limit % u;
        for (; p > limit; p -= u) {
            if (lb.nextLf(seg, p - u, p) >= 0) {
                return p;
            }
        }
        return (limit == 0) ? 0 : -1;
    }

    @Override
    public void close() {
        if (scanner != null) scanner.cancel();
        if (scanFuture != null) {
            try {
                scanFuture.join();
            } catch (RuntimeException ignored) {
                // canceled or failed
            }
        }
        arena.close();
    }
}
