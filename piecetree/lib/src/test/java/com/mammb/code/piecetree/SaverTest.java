package com.mammb.code.piecetree;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import static com.mammb.code.piecetree.TestSupport.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.*;

/** Saves edited documents and checks the bytes, the index built on the way, and every failure path. */
@Timeout(value = 3, unit = TimeUnit.MINUTES)
class SaverTest {

    /** Tiny index chunks put line starts next to chunk ends; tiny add chunks / stride / fanout stress the new tree. */
    private static Saver.Options options(boolean closeBeforeReplace) {
        Saver.Options o = new Saver.Options();
        o.indexChunkBytes = 256;
        o.closeBeforeReplace = closeBeforeReplace;
        o.treeFactory = d -> new PieceTree(d, 200, 4, 4);
        return o;
    }

    // ---- Round trips ----------------------------------------------------------------------------

    static Stream<Arguments> roundTripCases() {
        List<Arguments> out = new ArrayList<>();
        long seed = 1;
        for (boolean closeBefore : new boolean[] {false, true}) {
            for (Enc enc : TestSupport.editEncodings()) out.add(Arguments.of(enc, closeBefore, seed++));
        }
        return out.stream();
    }

    @ParameterizedTest(name = "{0}, close mapping before replace: {1}")
    @MethodSource("roundTripCases")
    void savedFileAndRebuiltIndexMatchTheEditedDocument(Enc enc, boolean closeBefore, long seed, @TempDir Path dir) throws Exception {
        Random r = new Random(seed);
        int unit = enc.unit();
        String tag = enc + ", closeBefore=" + closeBefore;
        Path file = dir.resolve("doc.txt");
        byte[] ref = enc.encode(text(r, 1200), true);
        Files.write(file, ref);

        DocumentSource doc = load(file);
        PieceTree tree = new PieceTree(doc, 200, 4, 4);
        ref = randomEdits(tree, ref, r, enc, 250);

        AtomicLong lastProgress = new AtomicLong();
        Saver.Options o = options(closeBefore);
        o.progress = lastProgress::set;
        Saver.Result res = Saver.save(doc, tree, file, o);

        assertArrayEquals(ref, Files.readAllBytes(file), tag + ": file bytes");
        assertEquals(ref.length, lastProgress.get(), tag + ": progress reached the end");
        assertTrue(noTempFiles(dir), tag + ": no temp files left");
        assertTrue(isClosed(doc), tag + ": old mapping released");
        assertTrue(res.doc().isLoaded() && res.doc().index().isComplete(), tag + ": new document loaded and complete");
        assertFalse(res.tree().canUndo(), tag + ": history starts empty");
        assertTrue(res.tree().pieceCount() <= 1, tag + ": a single piece after saving");
        assertEquals(enc.charset(), res.doc().charset(), tag + ": charset kept");
        assertEquals(ref.length, res.tree().length(), tag + ": tree length");
        // Every line start, offset to line and the contents, against the index built while writing.
        assertTreeMatches(tag + ": index built while saving", res.tree(), ref, unit, r, true);

        // The rebased editor keeps working, and a second save works from the adopted stores too.
        PieceTree t2 = res.tree();
        ref = randomEdits(t2, ref, r, enc, 150);
        assertTreeMatches(tag + ": editing after save", t2, ref, unit, r, true);
        Saver.Result res2 = Saver.save(res.doc(), t2, file, options(closeBefore));
        assertArrayEquals(ref, Files.readAllBytes(file), tag + ": second save bytes");
        assertTreeMatches(tag + ": second save index", res2.tree(), ref, unit, r, true);
        res2.doc().close();
    }

    /** Several MiB: the original piece alone spans many 1 MiB write slices, so line starts land on slice ends. */
    @Test
    void largeDocumentSpansSeveralWriteSlices(@TempDir Path dir) throws Exception {
        Random r = new Random(11);
        Path file = dir.resolve("big.txt");
        byte[] ref = Enc.UTF8.encode(text(r, 150_000), true);
        Files.write(file, ref);

        DocumentSource doc = load(file);
        PieceTree tree = new PieceTree(doc, 4096, 16, 16);
        ref = randomEdits(tree, ref, r, Enc.UTF8, 40);
        assertTrue(ref.length > 2 * (1 << 20), "the document must be larger than two slices: " + ref.length);

        Saver.Options o = options(false);
        o.indexChunkBytes = 100_000;
        Saver.Result res = Saver.save(doc, tree, file, o);
        assertArrayEquals(ref, Files.readAllBytes(file));
        assertTreeMatches("big: index built while saving", res.tree(), ref, 1, r, true);
        res.doc().close();
    }

    @Test
    void saveAsWritesTheNewFileAndLeavesTheSourceAlone(@TempDir Path dir) throws Exception {
        Random r = new Random(5);
        Path a = dir.resolve("a.txt"), b = dir.resolve("b.txt");
        byte[] orig = Enc.UTF8.encode(text(r, 300), true);
        Files.write(a, orig);

        DocumentSource doc = load(a);
        PieceTree tree = new PieceTree(doc, 200, 4, 4);
        byte[] ref = randomEdits(tree, orig, r, Enc.UTF8, 80);
        Saver.Result res = Saver.save(doc, tree, b, options(false));

        assertArrayEquals(ref, Files.readAllBytes(b), "new file");
        assertArrayEquals(orig, Files.readAllBytes(a), "source untouched");
        assertEquals(b.toAbsolutePath(), res.doc().path().toAbsolutePath(), "the document now points at the new file");
        assertTreeMatches("save as: index", res.tree(), ref, 1, r, true);
        res.doc().close();
    }

    // ---- Cancel and failures --------------------------------------------------------------------

    @Test
    void cancelledSaveLeavesEverythingAsItWas(@TempDir Path dir) throws Exception {
        Random r = new Random(6);
        Path file = dir.resolve("big.txt");
        byte[] orig = Enc.UTF8.encode(text(r, 120_000), true);            // a few MiB: several slices
        Files.write(file, orig);

        DocumentSource doc = load(file);
        PieceTree tree = new PieceTree(doc, 200, 4, 4);
        byte[] ref = randomEdits(tree, orig, r, Enc.UTF8, 50);

        AtomicInteger slices = new AtomicInteger();
        Saver.Options o = options(false);
        o.progress = n -> slices.incrementAndGet();
        o.cancelled = () -> slices.get() >= 1;                            // cancel after the first slice
        assertThrows(CancellationException.class, () -> Saver.save(doc, tree, file, o));

        assertArrayEquals(orig, Files.readAllBytes(file), "the target must not be touched");
        assertTrue(noTempFiles(dir), "no temp files left");
        assertFalse(isClosed(doc), "the old document must still be open");
        assertTreeMatches("cancel: tree intact", tree, ref, 1, r, true);
        doc.close();
    }

    /** POSIX-style failure: the mapping is still open, so nothing is lost and no temp file stays behind. */
    @Test
    void failedReplaceWhileMappedKeepsTheEditorState(@TempDir Path dir) throws Exception {
        Random r = new Random(7);
        Path file = dir.resolve("doc.txt");
        byte[] orig = Enc.UTF8.encode(text(r, 400), true);
        Files.write(file, orig);

        DocumentSource doc = load(file);
        PieceTree tree = new PieceTree(doc, 200, 4, 4);
        byte[] ref = randomEdits(tree, orig, r, Enc.UTF8, 60);
        Saver.Options o = options(false);
        o.mover = (from, to) -> { throw new IOException("simulated failure"); };

        IOException e = assertThrows(IOException.class, () -> Saver.save(doc, tree, file, o));
        assertFalse(e instanceof Saver.SaveException, "nothing was released, so this is a plain failure");
        assertTrue(noTempFiles(dir), "no temp files left");
        assertArrayEquals(orig, Files.readAllBytes(file), "target untouched");
        assertFalse(isClosed(doc), "editor state intact");
        assertTreeMatches("failed replace: tree intact", tree, ref, 1, r, true);
        doc.close();
    }

    /** Windows-style failure: the old mapping was closed first, so the edits must survive in the temp file. */
    @Test
    void failedReplaceAfterClosingTheMappingReturnsARecoveredEditor(@TempDir Path dir) throws Exception {
        Random r = new Random(8);
        Path file = dir.resolve("doc.txt");
        byte[] orig = Enc.UTF8.encode(text(r, 400), true);
        Files.write(file, orig);

        DocumentSource doc = load(file);
        PieceTree tree = new PieceTree(doc, 200, 4, 4);
        byte[] ref = randomEdits(tree, orig, r, Enc.UTF8, 60);
        Saver.Options o = options(true);
        o.mover = (from, to) -> { throw new IOException("simulated lock"); };

        Saver.SaveException e = assertThrows(Saver.SaveException.class, () -> Saver.save(doc, tree, file, o));
        assertArrayEquals(ref, Files.readAllBytes(e.recoveryFile()), "the recovery file has every edit");
        assertArrayEquals(orig, Files.readAllBytes(file), "target untouched");
        Saver.Result recovered = e.recovered();
        assertNotNull(recovered, "an editor reopened from the recovery file is offered");
        assertTreeMatches("recovered tree", recovered.tree(), ref, 1, r, true);
        recovered.doc().close();
    }

    // ---- Edge cases -----------------------------------------------------------------------------

    @Test
    void deletingEverythingSavesAnEmptyFileThatCanBeTypedInto(@TempDir Path dir) throws Exception {
        Random r = new Random(9);
        Path file = dir.resolve("doc.txt");
        Files.write(file, Enc.UTF8.encode(text(r, 100), true));

        DocumentSource doc = load(file);
        PieceTree tree = new PieceTree(doc, 200, 4, 4);
        tree.delete(0, tree.length());
        Saver.Result res = Saver.save(doc, tree, file, options(false));

        assertEquals(0, Files.size(file), "empty file written");
        assertEquals(0, res.tree().length());
        assertEquals(1, res.tree().lineCount(), "an empty document still has one (empty) line");
        byte[] typed = "hello\nworld".getBytes(StandardCharsets.UTF_8);
        res.tree().insert(0, typed, false);
        assertTreeMatches("typing into the emptied document", res.tree(), typed, 1, r, true);
        res.doc().close();
    }

    @ParameterizedTest(name = "line count survives a save: {0}")
    @ValueSource(strings = {"a\nb\n", "a\nb", "\n", "x", "\n\n\n"})
    void lineCountIsStableAcrossASave(String content, @TempDir Path dir) throws Exception {
        Path file = dir.resolve("doc.txt");
        Files.writeString(file, content);

        DocumentSource doc = load(file);
        PieceTree tree = new PieceTree(doc, 200, 4, 4);
        long before = tree.lineCount();
        Saver.Result res = Saver.save(doc, tree, file, options(false));

        assertEquals(before, res.tree().lineCount(), "line count");
        assertEquals(content, Files.readString(file), "content");
        res.doc().close();
    }

    @Test
    void permissionsAndSymbolicLinksArePreserved(@TempDir Path dir) throws Exception {
        assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"), "needs a POSIX file system");
        Path real = dir.resolve("real.txt");
        Files.writeString(real, "one\ntwo\n");
        Files.setPosixFilePermissions(real, PosixFilePermissions.fromString("rw-r-----"));
        Path link = dir.resolve("link.txt");
        try {
            Files.createSymbolicLink(link, real.getFileName());
        } catch (UnsupportedOperationException | IOException e) {
            assumeTrue(false, "cannot create symbolic links here: " + e);
        }

        DocumentSource doc = load(link);
        PieceTree tree = new PieceTree(doc, 200, 4, 4);
        tree.insert(0, "zero\n".getBytes(StandardCharsets.UTF_8), false);
        Saver.Result res = Saver.save(doc, tree, link, options(false));          // save through the link

        assertTrue(Files.isSymbolicLink(link), "the link is still a link");
        assertEquals("zero\none\ntwo\n", Files.readString(real), "the real file got the content");
        assertEquals("rw-r-----", PosixFilePermissions.toString(Files.getPosixFilePermissions(real)), "permissions kept");
        assertTrue(noTempFiles(dir), "no temp files left");
        res.doc().close();
    }
}
