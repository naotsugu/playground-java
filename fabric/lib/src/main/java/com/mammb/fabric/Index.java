package com.mammb.fabric;

import java.io.RandomAccessFile;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

public class Index {

    private Entry[] entries;

    private Index(Entry[] entries) {
        this.entries = entries;
    }

    /* value */ record Entry(Buffer buffer, long bufferPos, int byteLen, int chCount) { }

    public void read(Path path) {

        int numThreads = Runtime.getRuntime().availableProcessors();

        try (var raf = new RandomAccessFile(path.toFile(), "r");
             var channel = raf.getChannel();
             var arena = Arena.ofShared()) {

            long fileSize = channel.size();
            MemorySegment mappedFile = channel.map(
                FileChannel.MapMode.READ_ONLY, 0, fileSize, arena
            );

            long chunkSize = fileSize / numThreads;
            List<Thread> threads = new ArrayList<>();

            long startOffset = 0;
            for (int i = 0; i < numThreads; i++) {
                long endOffset = (i == numThreads - 1) ? fileSize : startOffset + chunkSize;

                if (endOffset < fileSize) {
                    while (mappedFile.get(ValueLayout.JAVA_BYTE, endOffset) != '\n') {
                        endOffset++;
                    }
                    endOffset++;
                }

                final long chunkStart = startOffset;
                final long chunkEnd = endOffset;

                Thread thread = Thread.ofPlatform().start(() ->
                    processChunk(mappedFile, chunkStart, chunkEnd)
                );
                threads.add(thread);

                startOffset = endOffset;
            }

            for (Thread thread : threads) {
                thread.join();
            }
        } catch (Exception e) {
            throw new RuntimeException(e);
        }

    }

    private void processChunk(MemorySegment segment, long start, long end) {
        long cursor = start;
        while (cursor < end) {
            byte b = segment.get(ValueLayout.JAVA_BYTE, cursor++);

        }
    }

}
