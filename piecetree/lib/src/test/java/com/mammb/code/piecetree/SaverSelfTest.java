package com.mammb.code.piecetree;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Random;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

import static com.mammb.code.piecetree.PieceTreeSelfTest.align;
import static com.mammb.code.piecetree.PieceTreeSelfTest.check;
import static com.mammb.code.piecetree.PieceTreeSelfTest.encode;
import static com.mammb.code.piecetree.PieceTreeSelfTest.load;
import static com.mammb.code.piecetree.PieceTreeSelfTest.splice;
import static com.mammb.code.piecetree.PieceTreeSelfTest.text;
import static com.mammb.code.piecetree.PieceTreeSelfTest.verify;

/** Saves edited documents and checks bytes, the index built on the way, and the failure paths. */
public final class SaverSelfTest {

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("saver-selftest");
        Charset sjis = Charset.forName("windows-31j");
        int n = 0;
        for (boolean closeBefore : new boolean[] {false, true}) {
            roundTrip(dir.resolve("r" + n++), StandardCharsets.UTF_8, false, closeBefore, 1);
            roundTrip(dir.resolve("r" + n++), sjis, false, closeBefore, 2);
            roundTrip(dir.resolve("r" + n++), StandardCharsets.UTF_16LE, true, closeBefore, 3);
        }
        bigRoundTrip(dir.resolve("big"));
        saveAs(dir.resolve("saveas"));
        cancel(dir.resolve("cancel"));
        failures(dir.resolve("failures"));
        edgeCases(dir.resolve("edges"));
        permissionsAndSymlink(dir.resolve("posix"));
        System.out.println(PieceTreeSelfTest.failures == 0 ? "ALL OK" : "FAILURES: " + PieceTreeSelfTest.failures);
        System.exit(PieceTreeSelfTest.failures == 0 ? 0 : 1);
    }

    // ---------------------------------------------------------------------------------------------

    static Saver.Options options(boolean closeBefore) {
        Saver.Options o = new Saver.Options();
        o.indexChunkBytes = 256;                                        // many chunks, line starts near chunk ends
        o.closeBeforeReplace = closeBefore;
        o.treeFactory = d -> new PieceTree(d, 200, 4, 4);               // tiny add chunks / stride / fanout
        return o;
    }

    static byte[] randomEdits(PieceTree tree, byte[] ref, Random r, Charset cs, int unit, int n) throws Exception {
        for (int i = 0; i < n; i++) {
            if (r.nextInt(100) < 60 || ref.length == 0) {
                byte[] ins = encode(text(r, 1 + r.nextInt(r.nextInt(8) == 0 ? 200 : 5)), cs, false);
                if (ins.length == 0) continue;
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

    static boolean noTempFiles(Path dir) throws IOException {
        try (Stream<Path> s = Files.list(dir)) { return s.noneMatch(p -> p.getFileName().toString().endsWith(".saving")); }
    }

    static boolean closed(DocumentSource doc) {
        try { doc.segment().get(java.lang.foreign.ValueLayout.JAVA_BYTE, 0); return false; }
        catch (IllegalStateException e) { return true; }
    }

    // ---------------------------------------------------------------------------------------------

    static void roundTrip(Path dir, Charset cs, boolean bom, boolean closeBefore, long seed) throws Exception {
        Files.createDirectories(dir);
        Random r = new Random(seed);
        int unit = cs == StandardCharsets.UTF_16LE ? 2 : 1;
        String tag = "roundTrip " + cs.name() + " closeBefore=" + closeBefore;
        Path file = dir.resolve("doc.txt");
        byte[] ref = encode(text(r, 1200), cs, bom);
        Files.write(file, ref);

        DocumentSource doc = load(file);
        PieceTree tree = new PieceTree(doc, 200, 4, 4);
        ref = randomEdits(tree, ref, r, cs, unit, 250);

        AtomicLong lastProgress = new AtomicLong();
        Saver.Options o = options(closeBefore);
        o.progress = lastProgress::set;
        Saver.Result res = Saver.save(doc, tree, file, o);

        check(tag + ": file bytes", java.util.Arrays.equals(Files.readAllBytes(file), ref));
        check(tag + ": progress reached the end", lastProgress.get() == ref.length);
        check(tag + ": no temp files left", noTempFiles(dir));
        check(tag + ": old mapping released", closed(doc));
        check(tag + ": new doc loaded and complete", res.doc().isLoaded() && res.doc().index().isComplete());
        check(tag + ": history starts empty", !res.tree().canUndo());
        check(tag + ": single piece after save", res.tree().pieceCount() <= 1);
        check(tag + ": charset kept " + res.doc().charset(), res.doc().charset().equals(cs));
        // Full comparison of the index that was built while writing (line starts, offset to line, bytes).
        verify(tag + ": index built while saving", res.tree(), ref, unit, r, true);
        check(tag + ": tree length", res.tree().length() == ref.length);

        // The rebased editor keeps working, and a second save works from the adopted stores too.
        PieceTree t2 = res.tree();
        ref = randomEdits(t2, ref, r, cs, unit, 150);
        verify(tag + ": editing after save", t2, ref, unit, r, true);
        Saver.Result res2 = Saver.save(res.doc(), t2, file, options(closeBefore));
        check(tag + ": second save bytes", java.util.Arrays.equals(Files.readAllBytes(file), ref));
        verify(tag + ": second save index", res2.tree(), ref, unit, r, true);
        res2.doc().close();
    }

    /** Several MiB: the original piece alone spans many 1 MiB write slices, so line starts land on slice ends. */
    static void bigRoundTrip(Path dir) throws Exception {
        Files.createDirectories(dir);
        Random r = new Random(11);
        Path file = dir.resolve("big.txt");
        byte[] ref = encode(text(r, 150_000), StandardCharsets.UTF_8, false);
        Files.write(file, ref);
        DocumentSource doc = load(file);
        PieceTree tree = new PieceTree(doc, 4096, 16, 16);
        ref = randomEdits(tree, ref, r, StandardCharsets.UTF_8, 1, 40);
        check("big: more than one slice (" + ref.length + " bytes)", ref.length > 2 * (1 << 20));
        Saver.Options o = options(false);
        o.indexChunkBytes = 100_000;
        Saver.Result res = Saver.save(doc, tree, file, o);
        check("big: file bytes", java.util.Arrays.equals(Files.readAllBytes(file), ref));
        verify("big: index built while saving", res.tree(), ref, 1, r, true);
        res.doc().close();
    }

    static void saveAs(Path dir) throws Exception {
        Files.createDirectories(dir);
        Random r = new Random(5);
        Path a = dir.resolve("a.txt"), b = dir.resolve("b.txt");
        byte[] orig = encode(text(r, 300), StandardCharsets.UTF_8, false);
        Files.write(a, orig);
        DocumentSource doc = load(a);
        PieceTree tree = new PieceTree(doc, 200, 4, 4);
        byte[] ref = randomEdits(tree, orig, r, StandardCharsets.UTF_8, 1, 80);
        Saver.Result res = Saver.save(doc, tree, b, options(false));
        check("saveAs: new file", java.util.Arrays.equals(Files.readAllBytes(b), ref));
        check("saveAs: source untouched", java.util.Arrays.equals(Files.readAllBytes(a), orig));
        check("saveAs: document now points to the new file", res.doc().path().equals(b.toRealPath()));
        verify("saveAs: index", res.tree(), ref, 1, r, true);
        res.doc().close();
    }

    static void cancel(Path dir) throws Exception {
        Files.createDirectories(dir);
        Random r = new Random(6);
        Path file = dir.resolve("big.txt");
        byte[] orig = encode(text(r, 120_000), StandardCharsets.UTF_8, false);      // a few MiB: several slices
        Files.write(file, orig);
        DocumentSource doc = load(file);
        PieceTree tree = new PieceTree(doc, 200, 4, 4);
        byte[] ref = randomEdits(tree, orig, r, StandardCharsets.UTF_8, 1, 50);

        AtomicInteger slices = new AtomicInteger();
        Saver.Options o = options(false);
        o.progress = n -> slices.incrementAndGet();
        o.cancelled = () -> slices.get() >= 1;                                      // cancel after the first slice
        boolean cancelled = false;
        try { Saver.save(doc, tree, file, o); } catch (CancellationException e) { cancelled = true; }
        check("cancel: exception raised", cancelled);
        check("cancel: original untouched", java.util.Arrays.equals(Files.readAllBytes(file), orig));
        check("cancel: no temp files left", noTempFiles(dir));
        check("cancel: old document and tree still usable", !closed(doc) && tree.length() == ref.length);
        verify("cancel: tree intact", tree, ref, 1, r, true);
        doc.close();
    }

    static void failures(Path dir) throws Exception {
        Files.createDirectories(dir);
        Random r = new Random(7);
        Path file = dir.resolve("doc.txt");
        byte[] orig = encode(text(r, 400), StandardCharsets.UTF_8, false);
        Files.write(file, orig);

        // (1) POSIX-style failure: nothing was released, so nothing is lost and no temp file stays.
        DocumentSource doc = load(file);
        PieceTree tree = new PieceTree(doc, 200, 4, 4);
        byte[] ref = randomEdits(tree, orig, r, StandardCharsets.UTF_8, 1, 60);
        Saver.Options o = options(false);
        o.mover = (from, to) -> { throw new IOException("simulated failure"); };
        boolean plain = false;
        try { Saver.save(doc, tree, file, o); }
        catch (Saver.SaveException e) { plain = false; }
        catch (IOException e) { plain = true; }
        check("failure(open mapping): plain IOException", plain);
        check("failure(open mapping): no temp files", noTempFiles(dir));
        check("failure(open mapping): target untouched", java.util.Arrays.equals(Files.readAllBytes(file), orig));
        check("failure(open mapping): editor state intact", !closed(doc));
        verify("failure(open mapping): tree intact", tree, ref, 1, r, true);
        doc.close();

        // (2) Windows-style failure: the old mapping was closed first; the edits must survive in the temp file.
        doc = load(file);
        tree = new PieceTree(doc, 200, 4, 4);
        ref = randomEdits(tree, orig, r, StandardCharsets.UTF_8, 1, 60);
        o = options(true);
        o.mover = (from, to) -> { throw new IOException("simulated lock"); };
        Saver.SaveException se = null;
        try { Saver.save(doc, tree, file, o); } catch (Saver.SaveException e) { se = e; }
        check("failure(closed mapping): SaveException", se != null);
        if (se != null) {
            check("failure(closed mapping): recovery file has all edits",
                java.util.Arrays.equals(Files.readAllBytes(se.recoveryFile()), ref));
            check("failure(closed mapping): target untouched", java.util.Arrays.equals(Files.readAllBytes(file), orig));
            check("failure(closed mapping): recovered editor offered", se.recovered() != null);
            if (se.recovered() != null) verify("failure(closed mapping): recovered tree", se.recovered().tree(), ref, 1, r, true);
            if (se.recovered() != null) se.recovered().doc().close();
        }
    }

    static void edgeCases(Path dir) throws Exception {
        Files.createDirectories(dir);
        Random r = new Random(8);

        // Everything deleted: empty file, one empty line, and typing works afterwards.
        Path f1 = dir.resolve("all-deleted.txt");
        byte[] orig = encode(text(r, 100), StandardCharsets.UTF_8, false);
        Files.write(f1, orig);
        DocumentSource d1 = load(f1);
        PieceTree t1 = new PieceTree(d1, 200, 4, 4);
        t1.delete(0, t1.length());
        Saver.Result r1 = Saver.save(d1, t1, f1, options(false));
        check("edge: empty file written", Files.size(f1) == 0);
        check("edge: empty doc has one line", r1.tree().length() == 0 && r1.tree().lineCount() == 1);
        r1.tree().insert(0, "hello\nworld".getBytes(StandardCharsets.UTF_8), false);
        verify("edge: typing into the emptied doc", r1.tree(), "hello\nworld".getBytes(StandardCharsets.UTF_8), 1, r, true);
        r1.doc().close();

        // Final LF or not: the line count of the saved file must match what the editor showed.
        for (String content : new String[] {"a\nb\n", "a\nb", "\n", "x", "\n\n\n"}) {
            Path f = dir.resolve("lf-" + content.length() + "-" + content.hashCode() + ".txt");
            Files.writeString(f, content);
            DocumentSource d = load(f);
            PieceTree t = new PieceTree(d, 200, 4, 4);
            long before = t.lineCount();
            Saver.Result res = Saver.save(d, t, f, options(false));
            check("edge: line count stable for " + content.replace("\n", "\\n") + " (" + before + " vs " + res.tree().lineCount() + ")",
                res.tree().lineCount() == before && Files.readString(f).equals(content));
            res.doc().close();
        }
    }

    static void permissionsAndSymlink(Path dir) throws Exception {
        Files.createDirectories(dir);
        Path real = dir.resolve("real.txt");
        Files.writeString(real, "one\ntwo\n");
        try {
            Files.setPosixFilePermissions(real, PosixFilePermissions.fromString("rw-r-----"));
        } catch (UnsupportedOperationException e) {
            System.out.println("(skipping POSIX permission test)");
            return;
        }
        Path link = dir.resolve("link.txt");
        Files.createSymbolicLink(link, real.getFileName());

        DocumentSource doc = load(link);
        PieceTree tree = new PieceTree(doc, 200, 4, 4);
        tree.insert(0, "zero\n".getBytes(StandardCharsets.UTF_8), false);
        Saver.Result res = Saver.save(doc, tree, link, options(false));       // save through the link
        check("posix: link is still a link", Files.isSymbolicLink(link));
        check("posix: real file got the content", Files.readString(real).equals("zero\none\ntwo\n"));
        check("posix: permissions kept", PosixFilePermissions.toString(Files.getPosixFilePermissions(real)).equals("rw-r-----"));
        check("posix: no temp files", noTempFiles(dir));
        res.doc().close();
    }
}
