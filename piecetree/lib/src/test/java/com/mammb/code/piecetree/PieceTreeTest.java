package com.mammb.code.piecetree;

import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import static com.mammb.code.piecetree.TestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Applies random edits to a PieceTree and to a plain byte[] model (with snapshot-based undo) and
 * compares them after every step. The add buffer is given tiny chunks and checkpoint strides, and
 * the B+Tree tiny fanouts, so that chunk spilling, node splits and deep trees are all exercised.
 */
@Timeout(value = 3, unit = TimeUnit.MINUTES)
class PieceTreeTest {

    // ---- Randomized model check -----------------------------------------------------------------

    static Stream<Arguments> randomizedCases() {
        List<Arguments> out = new ArrayList<>();
        for (int fanout : new int[] {4, 8, 32}) {
            for (long seed = 1; seed <= 4; seed++) {
                for (Enc enc : TestSupport.editEncodings()) {
                    out.add(Arguments.of(enc, fanout, seed));
                }
            }
        }
        return out.stream();
    }

    @ParameterizedTest(name = "{0}, fanout {1}, seed {2}")
    @MethodSource("randomizedCases")
    void randomEditsMatchReferenceModel(Enc enc, int fanout, long seed, @TempDir Path dir) throws Exception {
        Random r = new Random(seed);
        int unit = enc.unit();
        Path file = dir.resolve("doc.txt");
        byte[] ref = enc.encode(text(r, 1500), true);
        Files.write(file, ref);
        String tag = enc + " N=" + fanout + " seed=" + seed;

        try (DocumentSource doc = load(file)) {
            PieceTree tree = new PieceTree(doc, 200, 4, fanout);
            ArrayDeque<byte[]> undo = new ArrayDeque<>(), redo = new ArrayDeque<>();
            assertTreeMatches(tag + " initial", tree, ref, unit, r, true);

            long caret = -1;                                  // end of the last inserted text, for typing steps
            for (int step = 0; step < 700; step++) {
                int op = r.nextInt(100);
                if (op < 25 && caret >= 0 && caret <= ref.length) {
                    // Typing: continue right after the previous insert, often with line breaks, so the
                    // entry that ends at the caret is extended in place (including its LF count).
                    String typed = r.nextInt(3) == 0 ? "\n" : r.nextInt(3) == 0 ? "ab\ncd" : "x";
                    byte[] ins = enc.encode(typed, false);
                    boolean coalesce = r.nextBoolean();
                    if (!coalesce) undo.push(ref);            // coalesced typing joins the previous undo step
                    redo.clear();
                    ref = splice(ref, (int) caret, 0, ins);
                    tree.insert(caret, ins, coalesce);
                    caret += ins.length;
                } else if (op < 50) {
                    byte[] ins = enc.encode(text(r, 1 + r.nextInt(r.nextInt(10) == 0 ? 300 : 6)), false);
                    if (ins.length == 0) continue;            // the tree ignores empty inserts (no undo step)
                    long off = align(r.nextInt(ref.length + 1), unit);
                    undo.push(ref);
                    redo.clear();
                    ref = splice(ref, (int) off, 0, ins);
                    tree.insert(off, ins, false);
                    caret = off + ins.length;
                } else if (op < 72 && ref.length > 0) {
                    long off = align(r.nextInt(ref.length), unit);
                    long len = align(Math.min(ref.length - off, 1 + r.nextInt(r.nextInt(8) == 0 ? 3000 : 40)), unit);
                    if (len == 0) continue;
                    caret = -1;
                    undo.push(ref);
                    redo.clear();
                    ref = splice(ref, (int) off, (int) len, new byte[0]);
                    tree.delete(off, len);
                } else if (op < 88) {
                    caret = -1;
                    boolean had = !undo.isEmpty();
                    assertEquals(had, tree.undo(), tag + ": undo availability");
                    if (had) { redo.push(ref); ref = undo.pop(); }
                } else {
                    caret = -1;
                    boolean had = !redo.isEmpty();
                    assertEquals(had, tree.redo(), tag + ": redo availability");
                    if (had) { undo.push(ref); ref = redo.pop(); }
                }
                assertTreeMatches(tag + " step " + step, tree, ref, unit, r, step % 50 == 0);
            }

            // Unwinding every edit must give back exactly the original file.
            while (tree.undo()) { /* keep undoing */ }
            assertArrayEquals(Files.readAllBytes(file), tree.read(0, (int) tree.length()), tag + ": fully undone");
        }
    }

    // ---- Structure under load -------------------------------------------------------------------

    /** Many pieces make a deep tree; heavy deletion afterwards makes sparse nodes and triggers repacking. */
    @Test
    void manyPiecesThenHeavyDeletion(@TempDir Path dir) throws Exception {
        Random r = new Random(7);
        Path file = dir.resolve("doc.txt");
        byte[] ref = Enc.UTF8.encode(text(r, 800), true);
        Files.write(file, ref);

        try (DocumentSource doc = load(file)) {
            PieceTree tree = new PieceTree(doc, 4096, 16, 8);
            for (int i = 0; i < 20_000; i++) {
                byte[] ins = Enc.UTF8.encode(text(r, 1 + r.nextInt(2)), false);
                int off = r.nextInt(ref.length + 1);
                ref = splice(ref, off, 0, ins);
                tree.insert(off, ins, false);
                if (i % 2500 == 0) assertTreeMatches("insert " + i, tree, ref, 1, r, false);
            }
            int peak = tree.pieceCount();
            assertTrue(peak > 10_000, "expected many pieces, got " + peak);
            assertTreeMatches("after inserts", tree, ref, 1, r, true);

            for (int i = 0; i < 19_000 && ref.length > 50; i++) {
                int off = r.nextInt(ref.length - 20);
                int len = 1 + r.nextInt(Math.min(2000, ref.length - off));
                ref = splice(ref, off, len, new byte[0]);
                tree.delete(off, len);
                if (i % 3000 == 0) assertTreeMatches("delete " + i, tree, ref, 1, r, false);
            }
            assertTreeMatches("after deletes", tree, ref, 1, r, true);
            assertTrue(tree.pieceCount() < peak, "pieces after deletes " + tree.pieceCount() + " vs peak " + peak);

            while (tree.undo()) { /* keep undoing */ }
            assertEquals(Files.size(file), tree.length(), "undo everything");
        }
    }

    // ---- Typing and undo ------------------------------------------------------------------------

    @Test
    void continuousTypingIsOneUndoStepAndOnlyAFewPieces(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("doc.txt");
        Files.writeString(file, "hello\nworld\n");
        try (DocumentSource doc = load(file)) {
            PieceTree t = new PieceTree(doc);
            for (int i = 0; i < 1000; i++) t.insertText(5 + i, "x", true);       // typing at one caret

            assertEquals(12 + 1000, t.length());
            assertTrue(t.pieceCount() <= 3, "typing must extend one piece in place, got " + t.pieceCount());
            assertTrue(t.undo(), "one undo step");
            assertFalse(t.canUndo(), "all typing is a single undo step");
            assertEquals("hello\nworld\n", new String(t.read(0, (int) t.length()), StandardCharsets.UTF_8));
            assertTrue(t.redo());
            assertEquals(1012, t.length());

            t.insertText(0, "A", false);                                           // a new edit clears redo
            assertFalse(t.canRedo());
        }
    }

    /** Typed line breaks must keep the in-place extension's line bookkeeping right on every level. */
    @Test
    void typedLineBreaksKeepLineBookkeeping(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("doc.txt");
        byte[] ref = "hello\nworld\n".getBytes(StandardCharsets.UTF_8);
        Files.write(file, ref);
        Random r = new Random(3);
        try (DocumentSource doc = load(file)) {
            PieceTree t = new PieceTree(doc, 1 << 20, 4, 4);
            String typed = "ab\ncd\n\nef gh\n".repeat(60);
            long caret = 5;
            for (int i = 0; i < typed.length(); i++) {
                byte[] b = {(byte) typed.charAt(i)};
                ref = splice(ref, (int) caret, 0, b);
                t.insert(caret, b, true);
                caret++;
                if (i % 40 == 0) assertTreeMatches("typed " + i, t, ref, 1, r, false);
            }
            assertTreeMatches("typed all", t, ref, 1, r, true);
            assertTrue(t.pieceCount() <= 3, "got " + t.pieceCount());
        }
    }

    // ---- Boundaries -----------------------------------------------------------------------------

    @Test
    void emptyDocument(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("empty.txt");
        Files.write(file, new byte[0]);
        try (DocumentSource doc = load(file)) {
            PieceTree t = new PieceTree(doc);
            assertEquals(0, t.length());
            assertEquals(1, t.lineCount());
            assertEquals(0, t.lineStart(0));
            assertEquals(-1, t.lineStart(1));
            assertEquals(0, t.lineOfOffset(0));
            assertEquals(0, t.read(0, 0).length);
            assertEquals("", t.readLines(0, 10, 1000));
            assertFalse(t.undo());

            t.insert(0, "a\nb".getBytes(StandardCharsets.UTF_8), false);
            assertEquals(2, t.lineCount());
            assertEquals(2, t.lineStart(1));
        }
    }

    @Test
    void documentWithoutTrailingLineFeed(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("doc.txt");
        Files.writeString(file, "one\ntwo");
        try (DocumentSource doc = load(file)) {
            PieceTree t = new PieceTree(doc);
            assertEquals(2, t.lineCount());
            assertEquals(4, t.lineStart(1));
            assertEquals(1, t.lineOfOffset(t.length()));
            t.insert(t.length(), "\n".getBytes(StandardCharsets.UTF_8), false);
            assertEquals(3, t.lineCount());
            assertEquals(8, t.lineStart(2));
        }
    }

    @Test
    void misalignedOffsetsAreRejectedForUtf16(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("doc.txt");
        Files.write(file, Enc.UTF16LE_BOM.encode("abc\ndef\n", true));
        try (DocumentSource doc = load(file)) {
            PieceTree t = new PieceTree(doc);
            assertThrows(IllegalArgumentException.class, () -> t.insert(3, new byte[] {'x', 0}, false));
            assertThrows(IllegalArgumentException.class, () -> t.insert(4, new byte[] {'x'}, false));
            assertThrows(IllegalArgumentException.class, () -> t.delete(3, 2));
        }
    }

    // ---- Text API -------------------------------------------------------------------------------

    @Test
    void insertedTextIsEncodedWithTheDocumentCharset(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("doc.txt");
        Files.write(file, "表示\r\nabc\n終\n".getBytes(Enc.SJIS.charset()));
        try (DocumentSource doc = load(file)) {
            assertEquals(Enc.SJIS.charset(), doc.charset(), "the fixture must be detected as Windows-31J");
            PieceTree t = new PieceTree(doc);
            t.insertText(0, "新規行\n", false);
            assertEquals("新規行\n表示\r\n", t.readLines(0, 2, 1 << 16));
            assertEquals(5, t.lineCount());
        }
    }

    @Test
    void textTheCharsetCannotRepresentIsRejected(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("doc.txt");
        Files.write(file, "表示\nabc\n".getBytes(Enc.SJIS.charset()));
        try (DocumentSource doc = load(file)) {
            PieceTree t = new PieceTree(doc);
            long before = t.length();
            assertThrows(CharacterCodingException.class, () -> t.insertText(0, "\uD83D\uDE00", false));   // emoji
            assertEquals(before, t.length(), "a rejected insert must not change the document");
            assertFalse(t.canUndo());
        }
    }

    @Test
    void byteOrderMarkIsHiddenWhenReadingLines(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("doc.txt");
        Files.write(file, Enc.UTF8_BOM.encode("first\nsecond\n", true));
        try (DocumentSource doc = load(file)) {
            PieceTree t = new PieceTree(doc);
            assertEquals("first\nsecond\n", t.readLines(0, 2, 1000));
            assertEquals(0, t.lineStart(0), "line 0 starts at offset 0; the BOM is part of its bytes");
            assertEquals(9, t.lineStart(1), "3 BOM bytes + \"first\\n\"");
        }
    }
}
