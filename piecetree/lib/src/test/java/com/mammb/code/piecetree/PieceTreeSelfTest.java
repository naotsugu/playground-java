package com.mammb.code.piecetree;

import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Applies random insert / delete / undo / redo to a PieceTree and to a plain byte[] model
 * (with snapshot-based undo) and compares length, line starts, offset-to-line and contents.
 */
public final class PieceTreeSelfTest {

    private static int failures;

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("piece-selftest");
        Charset sjis = Charset.forName("windows-31j");
        for (int fanout : new int[] {4, 8, 32}) {                       // tiny fanouts force deep trees and many splits
            for (long seed = 1; seed <= 4; seed++) {
                randomized(dir, StandardCharsets.UTF_8, false, seed, fanout);
                randomized(dir, StandardCharsets.UTF_16LE, true, seed, fanout);
                randomized(dir, sjis, false, seed, fanout);
            }
        }
        bigStructure(dir);
        coalescing(dir);
        textApi(dir, sjis);
        System.out.println(failures == 0 ? "ALL OK" : "FAILURES: " + failures);
        System.exit(failures == 0 ? 0 : 1);
    }

    // ---------------------------------------------------------------------------------------------

    static DocumentSource load(Path file) throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        DocumentSource doc = DocumentSource.open(file, (d, loaded) -> { if (loaded) done.countDown(); },
            DocumentSource.defaultCandidates(), new DefaultCharsetJudge(), 4096);
        if (!done.await(60, TimeUnit.SECONDS)) throw new IllegalStateException("load timeout");
        return doc;
    }

    static byte[] encode(String s, Charset cs, boolean bom) throws Exception {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        if (bom) o.write(new byte[] {(byte) 0xFF, (byte) 0xFE});
        o.write(s.getBytes(cs));
        return o.toByteArray();
    }

    static void randomized(Path dir, Charset cs, boolean utf16Bom, long seed, int fanout) throws Exception {
        Random r = new Random(seed);
        int unit = cs == StandardCharsets.UTF_16LE ? 2 : 1;
        Path file = dir.resolve("rand-" + cs.name() + "-" + seed + ".txt");
        byte[] ref = encode(text(r, 1500), cs, utf16Bom);
        Files.write(file, ref);

        try (DocumentSource doc = load(file)) {
            // Tiny add-buffer chunks and stride so that chunk spilling and checkpoints are exercised.
            PieceTree tree = new PieceTree(doc, 200, 4, fanout);
            ArrayDeque<byte[]> undo = new ArrayDeque<>(), redo = new ArrayDeque<>();
            String tag = cs.name() + " seed=" + seed + " N=" + fanout;
            verify(tag + " initial", tree, ref, unit, r, true);

            long caret = -1;                               // end of the last inserted text, for typing steps
            for (int step = 0; step < 700; step++) {
                int op = r.nextInt(100);
                if (op < 25 && caret >= 0 && caret <= ref.length) {
                    // Typing: continue right after the previous insert, often with line breaks, so the
                    // piece that ends at the caret is extended in place (including its LF count).
                    String typed = r.nextInt(3) == 0 ? "\n" : r.nextInt(3) == 0 ? "ab\ncd" : "x";
                    byte[] ins = encode(typed, cs, false);
                    boolean coalesce = r.nextBoolean();
                    if (!coalesce) undo.push(ref);          // coalesced typing joins the previous undo step
                    redo.clear();
                    ref = splice(ref, (int) caret, 0, ins);
                    tree.insert(caret, ins, coalesce);
                    caret += ins.length;
                } else if (op < 50) {
                    byte[] ins = encode(text(r, 1 + r.nextInt(r.nextInt(10) == 0 ? 300 : 6)), cs, false);
                    if (ins.length == 0) continue;                 // the tree ignores empty inserts (no undo step)
                    long off = align(r.nextInt(ref.length + 1), unit);
                    undo.push(ref); redo.clear();
                    ref = splice(ref, (int) off, 0, ins);
                    tree.insert(off, ins, false);
                    caret = off + ins.length;
                } else if (op < 72 && ref.length > 0) {
                    long off = align(r.nextInt(ref.length), unit);
                    long len = align(Math.min(ref.length - off, 1 + r.nextInt(r.nextInt(8) == 0 ? 3000 : 40)), unit);
                    if (len == 0) continue;
                    caret = -1;
                    undo.push(ref); redo.clear();
                    ref = splice(ref, (int) off, (int) len, new byte[0]);
                    tree.delete(off, len);
                } else if (op < 88) {
                    caret = -1;
                    boolean had = !undo.isEmpty();
                    check(tag + " undo availability", tree.undo() == had);
                    if (had) { redo.push(ref); ref = undo.pop(); }
                } else {
                    caret = -1;
                    boolean had = !redo.isEmpty();
                    check(tag + " redo availability", tree.redo() == had);
                    if (had) { undo.push(ref); ref = redo.pop(); }
                }
                verify(tag + " step " + step, tree, ref, unit, r, step % 50 == 0);
                if (failures > 0) return;
            }
            // Unwind everything: must return to the original file bytes.
            while (tree.undo()) { redo.push(ref); ref = undo.pop(); }
            check(tag + " fully undone equals original", Arrays.equals(tree.read(0, (int) tree.length()), Files.readAllBytes(file)));
        }
    }

    static void verify(String tag, PieceTree tree, byte[] ref, int unit, Random r, boolean full) {
        List<Integer> lf = new ArrayList<>();
        for (int i = 0; i + unit <= ref.length; i += unit)
            if (ref[i] == 0x0A && (unit == 1 || ref[i + 1] == 0)) lf.add(i);
        String inv = tree.checkInvariants();
        if (inv != null) { fail(tag + " invariant: " + inv); return; }
        if (tree.length() != ref.length) { fail(tag + " length " + tree.length() + " vs " + ref.length); return; }
        if (tree.lineCount() != lf.size() + 1) { fail(tag + " lineCount " + tree.lineCount() + " vs " + (lf.size() + 1)); return; }

        int lines = lf.size() + 1;
        for (int n = 0; n < (full ? lines : 25); n++) {
            int l = full ? n : r.nextInt(lines);
            long expect = l == 0 ? 0 : lf.get(l - 1) + unit;
            if (tree.lineStart(l) != expect) { fail(tag + " lineStart(" + l + ")=" + tree.lineStart(l) + " expected " + expect); return; }
        }
        if (tree.lineStart(lines) != -1) { fail(tag + " lineStart(lineCount) must be -1"); return; }

        for (int n = 0; n < 25; n++) {
            long off = align(r.nextInt(ref.length + 1), unit);
            int expect = 0;
            while (expect < lf.size() && lf.get(expect) < off) expect++;           // LFs strictly before
            if (tree.lineOfOffset(off) != expect) { fail(tag + " lineOfOffset(" + off + ")=" + tree.lineOfOffset(off) + " expected " + expect); return; }
            int len = (int) align(r.nextInt(ref.length - (int) off + 1), unit);
            if (!Arrays.equals(tree.read(off, len), Arrays.copyOfRange(ref, (int) off, (int) off + len))) { fail(tag + " read(" + off + "," + len + ")"); return; }
        }
        if (full && !Arrays.equals(tree.read(0, ref.length), ref)) fail(tag + " full content");
    }

    // ---------------------------------------------------------------------------------------------


    /** Many pieces: deep tree, then heavy deletion so that sparse-node compaction kicks in. */
    static void bigStructure(Path dir) throws Exception {
        Random r = new Random(7);
        Path file = dir.resolve("big-structure.txt");
        byte[] ref = encode(text(r, 800), StandardCharsets.UTF_8, false);
        Files.write(file, ref);
        try (DocumentSource doc = load(file)) {
            PieceTree tree = new PieceTree(doc, 4096, 16, 8);
            for (int i = 0; i < 20000; i++) {
                byte[] ins = encode(text(r, 1 + r.nextInt(2)), StandardCharsets.UTF_8, false);
                int off = r.nextInt(ref.length + 1);
                ref = splice(ref, off, 0, ins);
                tree.insert(off, ins, false);
                if (i % 2500 == 0) verify("big insert " + i, tree, ref, 1, r, false);
            }
            int peak = tree.pieceCount();
            check("big: many pieces " + peak, peak > 10000);
            verify("big after inserts", tree, ref, 1, r, true);
            for (int i = 0; i < 19000 && ref.length > 50; i++) {
                int off = r.nextInt(ref.length - 20);
                int len = 1 + r.nextInt(Math.min(2000, ref.length - off));
                ref = splice(ref, off, len, new byte[0]);
                tree.delete(off, len);
                if (i % 3000 == 0) verify("big delete " + i, tree, ref, 1, r, false);
            }
            verify("big after deletes", tree, ref, 1, r, true);
            int left = tree.pieceCount();
            check("big: pieces after deletes " + left + " (peak " + peak + ")", left < peak);
            while (tree.undo()) { }
            check("big: undo everything", tree.length() == Files.size(file));
        }
    }

    static void coalescing(Path dir) throws Exception {
        Path file = dir.resolve("coalesce.txt");
        Files.writeString(file, "hello\nworld\n");
        try (DocumentSource doc = load(file)) {
            PieceTree t = new PieceTree(doc);
            for (int i = 0; i < 1000; i++) t.insertText(5 + i, "x", true);       // typing at one caret
            check("coalesce length", t.length() == 12 + 1000);
            check("coalesce piece count " + t.pieceCount(), t.pieceCount() <= 3);
            check("coalesce one undo step", t.undo() && !t.canUndo());
            check("coalesce undone", new String(t.read(0, (int) t.length()), StandardCharsets.UTF_8).equals("hello\nworld\n"));
            check("coalesce redo", t.redo() && t.length() == 1012);
            t.insertText(0, "A", false);                                           // new edit clears redo
            check("redo cleared by new edit", !t.canRedo());
        }
    }

    static void textApi(Path dir, Charset cs) throws Exception {
        Path file = dir.resolve("text-api.txt");
        Files.write(file, "表示\r\nabc\n終\n".getBytes(cs));
        try (DocumentSource doc = load(file)) {
            check("textApi charset " + doc.charset(), doc.charset().equals(cs));
            PieceTree t = new PieceTree(doc);
            t.insertText(0, "新規行\n", false);
            check("textApi readLines", t.readLines(0, 2, 1 << 16).equals("新規行\n表示\r\n"));
            check("textApi lines", t.lineCount() == 5);
            boolean refused = false;
            try { t.insertText(0, "\uD83D\uDE00", false); } catch (CharacterCodingException e) { refused = true; }
            check("textApi unencodable text is refused", refused);
        }
    }

    // ---------------------------------------------------------------------------------------------

    static byte[] splice(byte[] a, int off, int removeLen, byte[] ins) {
        byte[] r = new byte[a.length - removeLen + ins.length];
        System.arraycopy(a, 0, r, 0, off);
        System.arraycopy(ins, 0, r, off, ins.length);
        System.arraycopy(a, off + removeLen, r, off + ins.length, a.length - off - removeLen);
        return r;
    }

    static long align(long v, int unit) { return v - v % unit; }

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

    static void check(String what, boolean ok) { if (!ok) fail(what); }
    static void fail(String msg) { failures++; System.out.println("FAIL " + msg); }
}
