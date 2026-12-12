package com.mammb.code.piecetree;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.LongConsumer;

/**
 * Saves an edited document and rebases the editor onto the saved file.
 *
 * <ol>
 *   <li>The pieces are streamed to a temporary file <em>next to</em> the target (same file system,
 *       so the final rename can be atomic). While the bytes pass through, {@link IndexingWriter}
 *       builds the line index of the new file; nothing is read a second time.</li>
 *   <li>The temporary file is forced to disk, gets the permissions of the file it replaces, and is
 *       renamed over the target atomically: the target is either the old or the new content, never
 *       a mixture, even if the process dies half way.</li>
 *   <li>The saved file is mapped with the index that was just built. The result is a fresh
 *       {@link DocumentSource} and a {@link PieceTree} with a single piece; the add buffer and the
 *       piece list start from zero. <b>Undo history does not survive a save</b>: its pieces point
 *       into the old stores, which are released.</li>
 * </ol>
 *
 * <p>Windows cannot replace a file that is memory-mapped. There the old mapping is closed first
 * ({@link Options#closeBeforeReplace}); if the rename still fails, the editor state is gone but the
 * complete new content sits in the temporary file, which is reopened and handed back inside the
 * {@link SaveException} so the user never loses their edits.
 */
public final class Saver {

    private Saver() { }

    /** Moves {@code from} over {@code to}. Replaceable so tests can simulate a failing replace. */
    public interface Mover {
        void move(Path from, Path to) throws IOException;
    }

    public static final class Options {
        /** Chunk size of the new line index; the default matches {@link FileScanner}. */
        public long indexChunkBytes = FileScanner.DEFAULT_CHUNK;
        /** Called after every written slice with the number of bytes written so far. */
        public LongConsumer progress = n -> { };
        /** Polled between slices; returning true aborts the save (the target is not touched). */
        public BooleanSupplier cancelled = () -> false;
        public DocumentSource.ViewListener view = (d, loaded) -> { };
        public Function<DocumentSource, PieceTree> treeFactory = PieceTree::new;
        /** Close the old mapping before the rename (needed on Windows when saving over the same file). */
        public boolean closeBeforeReplace = isWindows();
        public Mover mover = Saver::atomicMove;
    }

    /** The editor state after a successful save: use these instead of the old document and tree. */
    public record Result(DocumentSource doc, PieceTree tree) { }

    /** The final rename failed after the old mapping had been released. */
    public static final class SaveException extends IOException {
        private final transient Result recovered;
        private final Path recoveryFile;

        SaveException(String message, Throwable cause, Path recoveryFile, Result recovered) {
            super(message, cause);
            this.recoveryFile = recoveryFile;
            this.recovered = recovered;
        }

        /** File that holds the complete, saved content. */
        public Path recoveryFile() { return recoveryFile; }

        /** The edited document reopened from {@link #recoveryFile()}; null if even that failed. */
        public Result recovered() { return recovered; }
    }

    /**
     * Saves {@code tree} to {@code target} (the file {@code oldDoc} was opened from, or another path).
     * On success the old document is closed and must not be used any more. On any failure other than
     * {@link SaveException} the old document and tree are untouched and no temporary file is left.
     *
     * @throws java.util.concurrent.CancellationException if {@link Options#cancelled} returned true
     */
    public static Result save(DocumentSource oldDoc, PieceTree tree, Path target, Options o) throws IOException {
        Path real = Files.exists(target)
            ? target.toRealPath()
            : target.toAbsolutePath().normalize();
        Path tmp = createTempBeside(real);
        boolean tmpConsumed = false;                    // true once the temp file is the target or the recovery file
        try {
            LineIndex.ChunkIndex[] chunks;
            try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.WRITE)) {
                IndexingWriter writer = new IndexingWriter(ch, oldDoc.lineBreaks(), o.indexChunkBytes, o.progress, o.cancelled);
                tree.streamTo(writer);
                chunks = writer.finish(tree.length());
                ch.force(true);
            }
            copyPermissions(real, tmp);

            boolean sameFile = oldDoc.path() != null
                && Files.exists(real)
                && Files.isSameFile(oldDoc.path(), real);
            boolean closed = false;
            if (o.closeBeforeReplace && sameFile) {
                oldDoc.close();
                closed = true;
            }

            try {
                o.mover.move(tmp, real);
            } catch (IOException e) {
                if (!closed) throw e;                   // nothing was released: the old state is intact
                tmpConsumed = true;                     // keep the temp file: it is the only copy of the edits
                Result rec = null;
                try {
                    rec = reopen(tmp, oldDoc, chunks, o);
                } catch (IOException | RuntimeException ignored) {
                    // still report the recovery file path below
                }
                throw new SaveException("could not replace " + real + "; the saved content is in " + tmp, e, tmp, rec);
            }
            tmpConsumed = true;

            Result result = reopen(real, oldDoc, chunks, o);
            if (!closed) {
                oldDoc.close();
            }
            return result;
        } finally {
            if (!tmpConsumed) Files.deleteIfExists(tmp);
        }
    }

    private static Result reopen(Path file, DocumentSource oldDoc, LineIndex.ChunkIndex[] chunks, Options o) throws IOException {
        DocumentSource doc = DocumentSource.adopt(file, oldDoc.guess(), oldDoc.lineBreaks(), chunks, o.view);
        return new Result(doc, o.treeFactory.apply(doc));
    }

    private static Path createTempBeside(Path real) throws IOException {
        Path dir = real.getParent();
        for (int attempt = 0; ; attempt++) {
            String name = "." + real.getFileName() + "." + Long.toHexString(ThreadLocalRandom.current().nextLong()) + ".saving";
            try {
                return Files.createFile(dir.resolve(name));     // default permissions, like a new file
            } catch (FileAlreadyExistsException e) {
                if (attempt >= 20) throw e;
            }
        }
    }

    private static void copyPermissions(Path from, Path to) {
        if (!Files.exists(from)) return;
        try {
            Files.setPosixFilePermissions(to, Files.getPosixFilePermissions(from));
        } catch (UnsupportedOperationException | IOException ignored) {
            // not a POSIX file system: keep the defaults
        }
    }

    private static void atomicMove(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
    }
}
