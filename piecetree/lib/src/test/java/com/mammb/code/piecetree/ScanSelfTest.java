package com.mammb.code.piecetree;

import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Plain main()-style self test (no framework needed).
 * The reference is computed independently from the decoded text, so it also proves that scanning
 * bytes for 0x0A is safe for the multi-byte charsets under test.
 */
public final class ScanSelfTest {

    private static int failures;

    record Case(String name, String text, Charset charset, boolean bom, Charset expected) { }

    public static void main(String[] args) throws Exception {
        Random rnd = new Random(42);
        String jp = buildText(rnd, 20_000, true, false);
        String ascii = buildText(rnd, 5_000, false, false);
        String jpNoTrailingLf = jp.substring(0, jp.length() - 1) + "終";
        String withHugeLine = "head\n" + "x".repeat(300_000) + "\n" + buildText(rnd, 500, true, false);
        String asciiHeavy = buildText(rnd, 20_000, true, true);

        Charset sjis = Charset.forName("windows-31j"), eucjp = Charset.forName("EUC-JP");
        List<Case> cases = List.of(
                new Case("empty", "", StandardCharsets.UTF_8, false, StandardCharsets.UTF_8),
                new Case("only-lf", "\n", StandardCharsets.UTF_8, false, StandardCharsets.UTF_8),
                new Case("ascii", ascii, StandardCharsets.UTF_8, false, StandardCharsets.UTF_8),
                new Case("utf8", jp, StandardCharsets.UTF_8, false, StandardCharsets.UTF_8),
                new Case("utf8-bom", jp, StandardCharsets.UTF_8, true, StandardCharsets.UTF_8),
                new Case("sjis", jp, sjis, false, sjis),
                new Case("eucjp", jp, eucjp, false, eucjp),
                new Case("utf16le-bom", jp, StandardCharsets.UTF_16LE, true, StandardCharsets.UTF_16LE),
                new Case("utf16be-bom", jp, StandardCharsets.UTF_16BE, true, StandardCharsets.UTF_16BE),
                new Case("utf16le-nobom", asciiHeavy, StandardCharsets.UTF_16LE, false, StandardCharsets.UTF_16LE),
                new Case("sjis-no-trailing-lf", jpNoTrailingLf, sjis, false, sjis),
                new Case("sjis-huge-line", withHugeLine, sjis, false, sjis));

        Path dir = Files.createTempDirectory("scan-selftest");
        for (Case c : cases) {
            for (long chunk : new long[] {64, 1000, 4096, 1 << 20}) {
                run(dir, c, chunk);
            }
        }
        System.out.println(failures == 0 ? "ALL OK" : "FAILURES: " + failures);
        System.exit(failures == 0 ? 0 : 1);
    }

    static void run(Path dir, Case c, long chunk) throws Exception {
        // ---- reference: encode line by line, so offsets do not depend on our scanner ----
        int unit = (c.charset == StandardCharsets.UTF_16LE || c.charset == StandardCharsets.UTF_16BE) ? 2 : 1;
        String[] lines = c.text.split("\n", -1);                       // keeps the trailing empty line
        long[] refStart = new long[lines.length];
        ByteArrayOutputStream file = new ByteArrayOutputStream();
        if (c.bom) {
            if (c.charset == StandardCharsets.UTF_8) file.write(new byte[] {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF});
            else if (c.charset == StandardCharsets.UTF_16LE) file.write(new byte[] {(byte) 0xFF, (byte) 0xFE});
            else file.write(new byte[] {(byte) 0xFE, (byte) 0xFF});
        }
        for (int i = 0; i < lines.length; i++) {
            refStart[i] = (i == 0) ? 0 : file.size();   // the BOM is part of line 0; readLines() hides it
            file.write((i < lines.length - 1 ? lines[i] + "\n" : lines[i]).getBytes(c.charset));
        }
        Path path = dir.resolve(c.name + ".txt");
        Files.write(path, file.toByteArray());

        // ---- run ----
        CountDownLatch done = new CountDownLatch(1);
        AtomicInteger progress = new AtomicInteger();
        AtomicInteger prefixErrors = new AtomicInteger();
        try (DocumentSource doc = DocumentSource.open(path, (d, loaded) -> {
            LineIndex idx = d.index();
            if (!loaded) {                                              // partial prefix must already be exact
                progress.incrementAndGet();
                long known = idx.knownLines();
                for (long l = 0; l < known; l += Math.max(1, known / 7)) {
                    if (idx.lineToOffset(l) != refStart[(int) l]) prefixErrors.incrementAndGet();
                }
            } else done.countDown();
        }, DocumentSource.defaultCandidates(), new DefaultCharsetJudge(), chunk)) {

            if (!done.await(60, TimeUnit.SECONDS)) { fail(c, chunk, "timeout"); return; }
            LineIndex idx = doc.index();
            String tag = c.name + " chunk=" + chunk;

            check(tag + " complete", idx.isComplete());
            check(tag + " lineCount " + idx.lineCount() + " vs " + lines.length, idx.lineCount() == lines.length);
            check(tag + " partial prefixes exact", prefixErrors.get() == 0);
            boolean ok = true;
            for (int i = 0; i < lines.length && ok; i++) {
                if (idx.lineToOffset(i) != refStart[i]) { ok = false; fail(c, chunk, "lineToOffset(" + i + ")=" + idx.lineToOffset(i) + " expected " + refStart[i]); }
                else if (idx.offsetToLine(refStart[i]) != i) { ok = false; fail(c, chunk, "offsetToLine(start of " + i + ")=" + idx.offsetToLine(refStart[i])); }
                else if (i + 1 < lines.length && refStart[i] + unit < refStart[i + 1]
                        && idx.offsetToLine(refStart[i] + unit) != i) { ok = false; fail(c, chunk, "offsetToLine(inside " + i + ")"); }
            }
            check(tag + " lineToOffset beyond end", idx.lineToOffset(lines.length) == -1);
            check(tag + " charset " + doc.charset() + " expected " + c.expected, doc.charset().equals(c.expected));
            check(tag + " no invalid sequences (" + doc.guess().invalid().count() + ")", doc.guess().invalid().count() == 0);
            if (chunk == 1 << 20 && lines.length > 3) {
                String view = doc.readLines(idx.lineToOffset(1), 2, 1 << 20);
                check(tag + " readLines", view.equals(lines[1] + "\n" + lines[2] + "\n"));
            }
        }
    }

    static void check(String what, boolean ok) { if (!ok) { failures++; System.out.println("FAIL " + what); } }
    static void fail(Case c, long chunk, String msg) { failures++; System.out.println("FAIL " + c.name + " chunk=" + chunk + ": " + msg); }

    /** Random lines: ASCII, Japanese, empty, some CRLF. */
    static String buildText(Random r, int lines, boolean japanese, boolean asciiHeavy) {
        String kana = "あいうえおかきくけこさしすせそたちつてとなにぬねの";
        String kanji = "日本語文字列処理検証漢字編集環境行数計算並列読込設定保存履歴";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines; i++) {
            int kind = r.nextInt(10);
            if (kind == 0) { sb.append('\n'); continue; }
            int len = 1 + r.nextInt(asciiHeavy ? 80 : 40);
            boolean jp = japanese && (asciiHeavy ? kind == 1 : kind >= 5);
            for (int j = 0; j < len; j++) {
                if (jp) sb.append(r.nextBoolean() ? kana.charAt(r.nextInt(kana.length())) : kanji.charAt(r.nextInt(kanji.length())));
                else sb.append((char) ('a' + r.nextInt(26)));
            }
            sb.append(kind == 2 ? "\r\n" : "\n");
        }
        return sb.toString();
    }
}
