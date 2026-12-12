package com.mammb.code.piecetree;

import com.mammb.code.piecetree.LineIndex.ChunkIndex;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.function.LongConsumer;

/**
 * Streams the document to a file and builds the line index of the <em>new</em> file in the same
 * pass: every byte is looked at once for its LFs while it is on its way to the disk, so saving
 * leaves a complete index behind and the saved file never needs to be scanned again.
 *
 * <p>The index has the same shape as the one {@link FileScanner} builds: chunks start at line
 * starts and cover whole lines; a chunk is closed at the first line start at or after
 * {@code chunkBytes} bytes. A line start is registered only once a byte exists at that offset,
 * so a final LF does not create a line inside a chunk (that is the "trailing empty line" of
 * {@link LineIndex}).
 */
final class IndexingWriter implements PieceTree.SegmentSink {

    private static final int SLICE = 1 << 20;           // bytes scanned and written per step (multiple of any unit)

    private final FileChannel out;
    private final LineBreaks lb;
    private final int unit;
    private final long chunkBytes;
    private final LongConsumer progress;
    private final BooleanSupplier cancelled;

    private long written;
    private long pendingLineStart = 0;                  // a line start waiting for its first byte (-1 = none)

    private final List<ChunkIndex> chunks = new ArrayList<>();
    private long chunkStart;
    private long chunkLines;
    private long[] cp = new long[64];
    private int cpn;

    IndexingWriter(FileChannel out, LineBreaks lb, long chunkBytes, LongConsumer progress, BooleanSupplier cancelled) {
        this.out = out;
        this.lb = lb;
        this.unit = lb.unit();
        this.chunkBytes = chunkBytes;
        this.progress = progress;
        this.cancelled = cancelled;
    }

    @Override
    public void accept(MemorySegment bytes) throws IOException {
        long size = bytes.byteSize();
        for (long off = 0; off < size; ) {
            if (cancelled.getAsBoolean()) {
                throw new CancellationException("save cancelled");
            }
            long n = Math.min(SLICE, size - off);
            MemorySegment slice = bytes.asSlice(off, n);
            index(slice, n);
            ByteBuffer bb = slice.asByteBuffer();
            while (bb.hasRemaining()) {
                out.write(bb);
            }
            written += n;
            off += n;
            progress.accept(written);
        }
    }

    /** Registers the line starts inside one slice, which is about to be written at offset {@code written}. */
    private void index(MemorySegment slice, long n) {
        if (pendingLineStart >= 0) {
            register(pendingLineStart);
            pendingLineStart = -1;
        }
        long p = 0;
        while (true) {
            long q = lb.nextLf(slice, p, n);
            if (q < 0) break;
            long next = q + unit;
            if (next < n) {
                register(written + next);
            } else {
                pendingLineStart = written + next;     // the next byte (if any) starts a line
            }
            p = next;
        }
    }

    private void register(long lineStart) {
        if (lineStart > chunkStart && lineStart - chunkStart >= chunkBytes) {
            closeChunk(lineStart);
        }
        if (chunkLines % LineIndex.STRIDE == 0) {
            if (cpn == cp.length) {
                cp = Arrays.copyOf(cp, cpn * 2);
            }
            cp[cpn++] = lineStart;
        }
        chunkLines++;
    }

    private void closeChunk(long end) {
        chunks.add(new ChunkIndex(chunkStart, end, chunkLines, Arrays.copyOf(cp, cpn)));
        chunkStart = end;
        chunkLines = 0;
        cpn = 0;
    }

    /** Completes the index; {@code expected} is the document length that was supposed to be written. */
    ChunkIndex[] finish(long expected) throws IOException {
        if (written != expected)
            throw new IOException("wrote " + written + " bytes, expected " + expected);
        if (written > chunkStart) {
            closeChunk(written);
        }
        return chunks.toArray(new ChunkIndex[0]);
    }
}
