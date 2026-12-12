package com.mammb.code.piecetree;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** Helpers shared by the tests: encodings, random text, a byte[] reference model, and loading. */
final class TestSupport {

    private TestSupport() { }

    // ---- Encodings under test -------------------------------------------------------------------

    /** A charset under test; {@code bom} says whether files of this kind start with a byte order mark. */
    record Enc(String label, Charset charset, boolean bom) {

        static final Enc UTF8 = new Enc("UTF-8", StandardCharsets.UTF_8, false);
        static final Enc UTF8_BOM = new Enc("UTF-8+BOM", StandardCharsets.UTF_8, true);
        static final Enc SJIS = new Enc("Windows-31J", Charset.forName("windows-31j"), false);
        static final Enc EUC_JP = new Enc("EUC-JP", Charset.forName("EUC-JP"), false);
        static final Enc UTF16LE_BOM = new Enc("UTF-16LE+BOM", StandardCharsets.UTF_16LE, true);
        static final Enc UTF16BE_BOM = new Enc("UTF-16BE+BOM", StandardCharsets.UTF_16BE, true);
        static final Enc UTF16LE = new Enc("UTF-16LE", StandardCharsets.UTF_16LE, false);

        /** Bytes per code unit: 2 for UTF-16, otherwise 1. */
        int unit() { return charset.name().startsWith("UTF-16") ? 2 : 1; }

        byte[] bomBytes() {
            if (!bom) return new byte[0];
            if (charset == StandardCharsets.UTF_8) return new byte[] {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};
            if (charset == StandardCharsets.UTF_16LE) return new byte[] {(byte) 0xFF, (byte) 0xFE};
            return new byte[] {(byte) 0xFE, (byte) 0xFF};
        }

        /** Encodes text; the BOM is prepended only when {@code withBom} (files yes, inserted text no). */
        byte[] encode(String text, boolean withBom) {
            byte[] body = text.getBytes(charset);
            if (!withBom || !bom) return body;
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            o.writeBytes(bomBytes());
            o.writeBytes(body);
            return o.toByteArray();
        }

        @Override public String toString() { return label; }
    }

    /** The encodings used for edit and save tests (one single-byte-unit ASCII-compatible pair plus UTF-16). */
    static List<Enc> editEncodings() { return List.of(Enc.UTF8, Enc.SJIS, Enc.UTF16LE_BOM); }

    // ---- Random text ----------------------------------------------------------------------------

    /** Lines of mixed ASCII / Japanese text; about 1 in 8 lines has no line feed. */
    static String text(Random r, int lines) {
        String pool = "日本語テキスト検証あいうえおabcdefghij 0123";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines; i++) {
            int len = r.nextInt(30);
            for (int j = 0; j < len; j++) sb.append(pool.charAt(r.nextInt(pool.length())));
            if (r.nextInt(8) != 0) sb.append('\n');
        }
        return sb.toString();
    }

    /** Random lines: ASCII, Japanese, empty, some CRLF. {@code asciiHeavy} keeps UTF-16 sniffing reliable. */
    static String scanText(Random r, int lines, boolean japanese, boolean asciiHeavy) {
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

    // ---- Byte-array reference model -------------------------------------------------------------

    static byte[] splice(byte[] a, int off, int removeLen, byte[] ins) {
        byte[] r = new byte[a.length - removeLen + ins.length];
        System.arraycopy(a, 0, r, 0, off);
        System.arraycopy(ins, 0, r, off, ins.length);
        System.arraycopy(a, off + removeLen, r, off + ins.length, a.length - off - removeLen);
        return r;
    }

    static long align(long v, int unit) { return v - v % unit; }

    /** Offsets of all LF code units, ascending. */
    static long[] lfPositions(byte[] ref, int unit) {
        long[] tmp = new long[ref.length / unit + 1];
        int n = 0;
        for (int i = 0; i + unit <= ref.length; i += unit) {
            if (ref[i] == 0x0A && (unit == 1 || ref[i + 1] == 0)) tmp[n++] = i;
        }
        return Arrays.copyOf(tmp, n);
    }

    /** Number of elements of {@code sorted} that are strictly less than {@code value}. */
    static int countBelow(long[] sorted, long value) {
        int lo = 0, hi = sorted.length;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (sorted[mid] < value) lo = mid + 1; else hi = mid;
        }
        return lo;
    }

    /** Applies random inserts and deletes to the tree and to the reference; returns the new reference. */
    static byte[] randomEdits(PieceTree tree, byte[] ref, Random r, Enc enc, int n) {
        int unit = enc.unit();
        for (int i = 0; i < n; i++) {
            if (r.nextInt(100) < 60 || ref.length == 0) {
                byte[] ins = enc.encode(text(r, 1 + r.nextInt(r.nextInt(8) == 0 ? 200 : 5)), false);
                if (ins.length == 0) continue;                       // the tree ignores empty inserts
                long off = align(r.nextInt(ref.length + 1), unit);
                ref = splice(ref, (int) off, 0, ins);
                tree.insert(off, ins, false);
            } else {
                long off = align(r.nextInt(ref.length), unit);
                long len = align(Math.min(ref.length - off, 1 + r.nextInt(r.nextInt(8) == 0 ? 3000 : 60)), unit);
                if (len == 0) continue;
                ref = splice(ref, (int) off, (int) len, new byte[0]);
                tree.delete(off, len);
            }
        }
        return ref;
    }

    /**
     * Compares the tree with the reference: structure, length, line count, line starts,
     * offset to line, and contents. {@code full} checks every line; otherwise a random sample.
     */
    static void assertTreeMatches(String tag, PieceTree tree, byte[] ref, int unit, Random r, boolean full) {
        assertNull(tree.checkInvariants(), () -> tag + ": structural invariant");
        assertEquals(ref.length, tree.length(), () -> tag + ": length");
        long[] lf = lfPositions(ref, unit);
        int lines = lf.length + 1;
        assertEquals(lines, tree.lineCount(), () -> tag + ": lineCount");

        for (int n = 0; n < (full ? lines : 25); n++) {
            final int line = full ? n : r.nextInt(lines);
            long expected = line == 0 ? 0 : lf[line - 1] + unit;
            assertEquals(expected, tree.lineStart(line), () -> tag + ": lineStart(" + line + ")");
        }
        assertEquals(-1, tree.lineStart(lines), () -> tag + ": lineStart(lineCount) must be -1");

        for (int n = 0; n < 25; n++) {
            final long off = align(r.nextInt(ref.length + 1), unit);
            assertEquals(countBelow(lf, off), tree.lineOfOffset(off), () -> tag + ": lineOfOffset(" + off + ")");
            final int len = (int) align(r.nextInt(ref.length - (int) off + 1), unit);
            assertArrayEquals(Arrays.copyOfRange(ref, (int) off, (int) off + len), tree.read(off, len),
                () -> tag + ": read(" + off + ", " + len + ")");
        }
        if (full) assertArrayEquals(ref, tree.read(0, ref.length), () -> tag + ": full content");
    }

    // ---- Loading and files ----------------------------------------------------------------------

    static DocumentSource load(Path file) throws Exception { return load(file, 4096); }

    /** Opens the file and waits until the background scan has finished. Small chunks stress the scanner. */
    static DocumentSource load(Path file, long chunkSize) throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        DocumentSource doc = DocumentSource.open(file, (d, loaded) -> { if (loaded) done.countDown(); },
            DocumentSource.defaultCandidates(), new DefaultCharsetJudge(), chunkSize);
        if (!done.await(60, TimeUnit.SECONDS)) {
            doc.close();
            throw new IllegalStateException("document did not finish loading");
        }
        return doc;
    }

    static boolean noTempFiles(Path dir) throws IOException {
        try (Stream<Path> s = Files.list(dir)) {
            return s.noneMatch(p -> p.getFileName().toString().endsWith(".saving"));
        }
    }

    /** True once the document's memory mapping has been released. */
    static boolean isClosed(DocumentSource doc) {
        try {
            doc.segment().get(java.lang.foreign.ValueLayout.JAVA_BYTE, 0);
            return false;
        } catch (IllegalStateException e) {
            return true;
        }
    }
}
