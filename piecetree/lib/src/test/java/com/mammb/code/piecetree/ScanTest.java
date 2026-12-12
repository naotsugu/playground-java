package com.mammb.code.piecetree;

import com.mammb.code.piecetree.TestSupport.Enc;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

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
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Scans generated files in several encodings with chunk sizes from 64 bytes up, and compares the
 * line index and the detected charset with a reference computed independently from the text:
 * the expected line starts come from encoding the file line by line, not from scanning bytes, so
 * the test also proves that looking for 0x0A is safe for the multi-byte charsets involved.
 */
@Timeout(value = 2, unit = TimeUnit.MINUTES)
class ScanTest {

    /** One generated file: its text, how it is encoded, and the charset the detector should report. */
    record Fixture(String name, String text, Enc enc, Charset expected) {
        @Override public String toString() { return name; }
    }

    private static final long[] CHUNK_SIZES = {64, 1000, 4096, 1 << 20};      // all multiples of 8 and even

    static Stream<Arguments> cases() {
        Random rnd = new Random(42);
        String japanese = TestSupport.scanText(rnd, 20_000, true, false);
        String ascii = TestSupport.scanText(rnd, 5_000, false, false);
        String asciiHeavy = TestSupport.scanText(rnd, 20_000, true, true);
        String noTrailingLf = japanese.substring(0, japanese.length() - 1) + "終";
        String hugeLine = "head\n" + "x".repeat(300_000) + "\n" + TestSupport.scanText(rnd, 500, true, false);

        List<Fixture> fixtures = List.of(
            new Fixture("empty", "", Enc.UTF8, StandardCharsets.UTF_8),
            new Fixture("only-lf", "\n", Enc.UTF8, StandardCharsets.UTF_8),
            new Fixture("ascii", ascii, Enc.UTF8, StandardCharsets.UTF_8),
            new Fixture("utf8", japanese, Enc.UTF8, StandardCharsets.UTF_8),
            new Fixture("utf8-bom", japanese, Enc.UTF8_BOM, StandardCharsets.UTF_8),
            new Fixture("sjis", japanese, Enc.SJIS, Enc.SJIS.charset()),
            new Fixture("eucjp", japanese, Enc.EUC_JP, Enc.EUC_JP.charset()),
            new Fixture("utf16le-bom", japanese, Enc.UTF16LE_BOM, StandardCharsets.UTF_16LE),
            new Fixture("utf16be-bom", japanese, Enc.UTF16BE_BOM, StandardCharsets.UTF_16BE),
            new Fixture("utf16le-no-bom", asciiHeavy, Enc.UTF16LE, StandardCharsets.UTF_16LE),
            new Fixture("sjis-no-trailing-lf", noTrailingLf, Enc.SJIS, Enc.SJIS.charset()),
            new Fixture("sjis-huge-line", hugeLine, Enc.SJIS, Enc.SJIS.charset()));

        List<Arguments> out = new ArrayList<>();
        for (Fixture f : fixtures) {
            for (long chunk : CHUNK_SIZES) out.add(Arguments.of(f.name(), chunk, f));
        }
        return out.stream();
    }

    @ParameterizedTest(name = "{0}, chunk {1} bytes")
    @MethodSource("cases")
    void indexAndCharsetMatchIndependentReference(String name, long chunk, Fixture f, @TempDir Path dir) throws Exception {
        int unit = f.enc().unit();

        // Reference: encode line by line, so offsets do not depend on the code under test.
        String[] lines = f.text().split("\n", -1);                    // keeps the trailing empty line
        long[] refStart = new long[lines.length];
        ByteArrayOutputStream file = new ByteArrayOutputStream();
        file.writeBytes(f.enc().bomBytes());
        for (int i = 0; i < lines.length; i++) {
            refStart[i] = i == 0 ? 0 : file.size();                    // the BOM belongs to line 0
            file.writeBytes((i < lines.length - 1 ? lines[i] + "\n" : lines[i]).getBytes(f.enc().charset()));
        }
        Path path = dir.resolve("doc.txt");
        Files.write(path, file.toByteArray());

        CountDownLatch done = new CountDownLatch(1);
        AtomicInteger prefixErrors = new AtomicInteger();
        try (DocumentSource doc = DocumentSource.open(path, (d, loaded) -> {
            LineIndex idx = d.index();
            if (loaded) {
                done.countDown();
                return;
            }
            // A partial index must already be exact for every line it covers.
            long known = idx.knownLines();
            for (long l = 0; l < known; l += Math.max(1, known / 7)) {
                if (idx.lineToOffset(l) != refStart[(int) l]) prefixErrors.incrementAndGet();
            }
        }, DocumentSource.defaultCandidates(), new DefaultCharsetJudge(), chunk)) {

            assertTrue(done.await(60, TimeUnit.SECONDS), "scan did not finish");
            LineIndex idx = doc.index();

            assertTrue(idx.isComplete(), "index must be complete");
            assertEquals(lines.length, idx.lineCount(), "line count");
            assertEquals(0, prefixErrors.get(), "partial (prefix) indexes must be exact");
            for (int i = 0; i < lines.length; i++) {
                final int line = i;
                assertEquals(refStart[i], idx.lineToOffset(i), () -> "lineToOffset(" + line + ")");
                assertEquals(i, idx.offsetToLine(refStart[i]), () -> "offsetToLine(start of line " + line + ")");
                if (i + 1 < lines.length && refStart[i] + unit < refStart[i + 1]) {
                    assertEquals(i, idx.offsetToLine(refStart[i] + unit), () -> "offsetToLine(inside line " + line + ")");
                }
            }
            assertEquals(-1, idx.lineToOffset(lines.length), "lineToOffset beyond the last line");

            assertEquals(f.expected(), doc.charset(), "detected charset");
            assertEquals(0, doc.guess().invalid().count(), "no undecodable sequences expected");

            if (chunk == 1 << 20 && lines.length > 3) {
                String view = doc.readLines(idx.lineToOffset(1), 2, 1 << 20);
                assertEquals(lines[1] + "\n" + lines[2] + "\n", view, "readLines");
            }
        }
    }
}
