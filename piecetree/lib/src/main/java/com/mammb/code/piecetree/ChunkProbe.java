package com.mammb.code.piecetree;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CoderResult;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.Charset;
import java.util.List;
import java.util.concurrent.atomic.AtomicIntegerArray;

import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_LONG_UNALIGNED;

/**
 * Feeds the bytes of one chunk to every live candidate decoder and counts decoding misses.
 * One instance per worker thread (CharsetDecoder is not thread-safe).
 *
 * <p>The chunk must start and end online boundaries. For ASCII-compatible charsets a line start
 * is always a character boundary, so every decoder starts in sync. Pure-ASCII stretches are
 * skipped with SWAR: only lines that contain a non-ASCII byte are decoded, starting at that byte.
 */
final class ChunkProbe {

    private static final ValueLayout.OfLong LE_LONG = JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final long HIGH_BITS = 0x8080808080808080L;

    private final MemorySegment seg;
    private final LineBreaks lb;
    private final CharsetDecoder[] decoders;
    private final AtomicIntegerArray alive;
    private final byte[] buf = new byte[64 * 1024];
    private final char[] chars = new char[64 * 1024];

    ChunkProbe(MemorySegment seg, LineBreaks lb, List<Charset> candidates, AtomicIntegerArray alive) {
        this.seg = seg;
        this.lb = lb;
        this.alive = alive;
        this.decoders = candidates.stream()
                .map(cs -> cs.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT))
                .toArray(CharsetDecoder[]::new);
    }

    ProbeStats scan(long start, long end) {
        ProbeStats st = new ProbeStats(decoders.length);
        if (lb.unit() != 1) {                       // UTF-16: single candidate, decode everything
            feed(st, start, end);
            return st;
        }
        long p = start;
        while (p < end) {
            long hi = nextNonAscii(p, end);
            if (hi < 0) break;
            long lf = lb.nextLf(seg, hi, end);      // end of this line = a character boundary
            long stop = (lf < 0) ? end : lf;
            feed(st, hi, stop);
            p = stop;
        }
        return st;
    }

    private long nextNonAscii(long from, long to) {
        long i = from;
        for (; i + 8 <= to; i += 8) {
            long m = seg.get(LE_LONG, i) & HIGH_BITS;
            if (m != 0) return i + (Long.numberOfTrailingZeros(m) >>> 3);
        }
        for (; i < to; i++) {
            if (seg.get(JAVA_BYTE, i) < 0) return i;
        }
        return -1;
    }

    private void feed(ProbeStats st, long from, long to) {
        st.fedBytes += to - from;
        for (int k = 0; k < decoders.length; k++) {
            if (alive.get(k) != 0) {
                decodeRegion(st, k, from, to);
            }
        }
    }

    /** Decodes [from, to) in 64 KiB blocks, carrying an incomplete trailing sequence into the next block. */
    private void decodeRegion(ProbeStats st, int k, long from, long to) {
        CharsetDecoder d = decoders[k];
        d.reset();
        ByteBuffer in = ByteBuffer.wrap(buf);
        CharBuffer out = CharBuffer.wrap(chars);
        int carry = 0;
        long p = from;
        while (p < to) {
            int n = (int) Math.min(buf.length - carry, to - p);
            MemorySegment.copy(seg, JAVA_BYTE, p, buf, carry, n);
            long base = p - carry; // file offset of buf[0]
            p += n;
            in.limit(carry + n).position(0);
            drain(d, in, out, p >= to, st, k, base);
            carry = in.remaining();
            System.arraycopy(buf, in.position(), buf, 0, carry);
        }
    }

    private void drain(CharsetDecoder d, ByteBuffer in, CharBuffer out,
            boolean endOfInput, ProbeStats st, int k, long base) {
        while (true) {
            out.clear();
            CoderResult r = d.decode(in, out, endOfInput);
            out.flip();
            st.account(k, out);
            if (r.isUnderflow()) return;            // all consumed (or incomplete tail left in 'in')
            if (r.isError()) {                      // malformed or unmappable: count it and skip it
                st.miss(k, base + in.position());
                in.position(in.position() + r.length());
            }                                       // overflow: just loop with a fresh output buffer
        }
    }
}
