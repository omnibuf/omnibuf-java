package com.omnibuf.wire;

import com.omnibuf.OmniBufException;
import com.omnibuf.UnmarshalOptions;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetEncoder;
import java.nio.charset.CoderResult;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

/**
 * Re-entrant thread-local pool for {@link OmniBufEncoder} and {@link OmniBufDecoder} instances.
 *
 * <p>Uses a lightweight per-thread {@link Slot} with {@code pooledInUse} flags on the pooled
 * instances so top-level checkout requires a single {@link ThreadLocal#get()} with zero
 * {@link ThreadLocal#set(Object)} table mutations, and release requires zero thread-local lookups.
 * Re-entrant calls on the same thread transparently allocate a temporary non-pooled instance.
 */
public final class CodecPool {

    public static final int INITIAL_ENCODER_CAPACITY = 1024;
    public static final int MAX_POOLED_ENCODER_CAPACITY = 65_536;
    public static final int DIRECT_SCRATCH_CAPACITY = 17_408;

    public static final class Scratch {
        private static final int MAX_BOUNDED_STRING_CHARS = 256;

        public final byte[] buf = new byte[DIRECT_SCRATCH_CAPACITY];
        private final char[] cbuf = new char[MAX_BOUNDED_STRING_CHARS];
        private final CharBuffer cb = CharBuffer.wrap(cbuf);
        private final ByteBuffer bb = ByteBuffer.wrap(buf);
        private final CharsetEncoder utf8Encoder = StandardCharsets.UTF_8.newEncoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT);
        boolean pooledInUse;

        Scratch() {}

        public void release() {
            pooledInUse = false;
        }

        /**
         * Writes a 1-byte field tag followed by a length-prefixed strict UTF-8 string directly
         * into {@link #buf} at {@code p} without intermediate {@code byte[]} allocations.
         */
        public int writeTaggedString1BBounded(int p, int tagByte, String s) {
            if (p >= 16_382) {
                return -1;
            }
            buf[p] = (byte) tagByte;
            return writeStringBounded(p + 1, s);
        }

        /**
         * Writes a length-prefixed strict UTF-8 string directly into {@link #buf} at {@code p}
         * without allocating an intermediate {@code byte[]}, enforcing the 16,383-byte scratch
         * bound and rejecting unpaired UTF-16 surrogates with {@link OmniBufException}.
         *
         * <p>Kept as a single self-contained method (above C2's {@code FreqInlineSize} threshold)
         * so multi-field generated codecs do not inline {@link CharsetEncoder} repeatedly and blow
         * C2's {@code DesiredMethodLimit}.
         */
        public int writeStringBounded(int p, String s) {
            if (s == null || s.isEmpty()) {
                if (p >= 16_383) {
                    return -1;
                }
                buf[p] = 1;
                return p + 1;
            }
            int n = s.length();
            if (n > MAX_BOUNDED_STRING_CHARS || (p > 15_606 && p + n * 3 + 9 > 16_383)) {
                return -1;
            }
            s.getChars(0, n, cbuf, 0);
            cb.limit(n).position(0);
            if (n <= 127) {
                int start = p + 1;
                bb.position(start);
                CoderResult cr = utf8Encoder.encode(cb, bb, false);
                if (!cr.isUnderflow() || cb.hasRemaining()) {
                    int badPos = cb.position();
                    char badChar = badPos < n ? cbuf[badPos] : 0;
                    utf8Encoder.reset();
                    throw new OmniBufException(
                        "omnibuf: unpaired UTF-16 surrogate 0x"
                            + Integer.toHexString(badChar)
                            + " at index "
                            + badPos
                            + " in WireString"
                    );
                }
                int end = bb.position();
                int len = end - start;
                if (len <= 127) {
                    buf[p] = (byte) ((len << 1) | 1);
                    return end;
                }
                System.arraycopy(buf, start, buf, p + 2, len);
                PrefixVarint.writeOverlong2Byte(buf, p, len);
                return p + 2 + len;
            }
            int start = p + 2;
            bb.position(start);
            CoderResult cr = utf8Encoder.encode(cb, bb, false);
            if (!cr.isUnderflow() || cb.hasRemaining()) {
                int badPos = cb.position();
                char badChar = badPos < n ? cbuf[badPos] : 0;
                utf8Encoder.reset();
                throw new OmniBufException(
                    "omnibuf: unpaired UTF-16 surrogate 0x"
                        + Integer.toHexString(badChar)
                        + " at index "
                        + badPos
                        + " in WireString"
                );
            }
            int end = bb.position();
            int len = end - start;
            if (len > (int) PrefixVarint.MAX_2BYTE) {
                return -1;
            }
            PrefixVarint.writeOverlong2Byte(buf, p, len);
            return end;
        }
    }

    private static final class Slot {
        final OmniBufEncoder encoder = new OmniBufEncoder(INITIAL_ENCODER_CAPACITY, true);
        final OmniBufDecoder decoder = new OmniBufDecoder(true);
        byte[] scratch = new byte[DIRECT_SCRATCH_CAPACITY];
    }

    private static final ThreadLocal<Scratch> DIRECT_SCRATCH =
        ThreadLocal.withInitial(Scratch::new);
    private static final ThreadLocal<Slot> SLOT = ThreadLocal.withInitial(Slot::new);

    private CodecPool() {}

    /**
     * Acquires a thread-local {@link Scratch} holder for fast single-pass encoding of small
     * payloads (up to 16,383 bytes) with zero {@link ThreadLocal#get()} on release. Re-entrant
     * calls transparently allocate a temporary non-pooled holder.
     */
    public static Scratch acquireScratch() {
        if (Thread.currentThread().isVirtual()) {
            return new Scratch();
        }
        Scratch s = DIRECT_SCRATCH.get();
        if (!s.pooledInUse) {
            s.pooledInUse = true;
            return s;
        }
        return new Scratch();
    }

    /**
     * Checks out a thread-local {@value #DIRECT_SCRATCH_CAPACITY}-byte scratch buffer for fast
     * single-pass encoding of small payloads (up to 16,383 bytes). Re-entrant calls transparently
     * allocate a fresh scratch array. Always pair with {@link #returnScratch(byte[])}.
     */
    public static byte[] checkoutScratch() {
        if (Thread.currentThread().isVirtual()) {
            return new byte[DIRECT_SCRATCH_CAPACITY];
        }
        Slot slot = SLOT.get();
        byte[] s = slot.scratch;
        if (s != null) {
            slot.scratch = null;
            return s;
        }
        return new byte[DIRECT_SCRATCH_CAPACITY];
    }

    public static void returnScratch(byte[] scratch) {
        if (scratch != null
                && scratch.length == DIRECT_SCRATCH_CAPACITY
                && !Thread.currentThread().isVirtual()) {
            SLOT.get().scratch = scratch;
        }
    }

    public static OmniBufEncoder acquireEncoder() {
        if (Thread.currentThread().isVirtual()) {
            return new OmniBufEncoder(INITIAL_ENCODER_CAPACITY);
        }
        OmniBufEncoder enc = SLOT.get().encoder;
        if (!enc.pooledInUse) {
            enc.pooledInUse = true;
            enc.reset();
            return enc;
        }
        return new OmniBufEncoder(INITIAL_ENCODER_CAPACITY);
    }

    public static void releaseEncoder(OmniBufEncoder enc) {
        if (enc != null && enc.isPooledSlot) {
            enc.restoreIfDirect();
            enc.resetAndTrim(MAX_POOLED_ENCODER_CAPACITY, INITIAL_ENCODER_CAPACITY);
            enc.pooledInUse = false;
        }
    }

    public static OmniBufDecoder acquireDecoder(byte[] buf, int offset, int length) {
        return acquireDecoder(buf, offset, length, UnmarshalOptions.DEFAULT);
    }

    public static OmniBufDecoder acquireDecoder(
            byte[] buf, int offset, int length, UnmarshalOptions options) {
        OmniBufDecoder dec;
        boolean pooled = false;
        if (Thread.currentThread().isVirtual()) {
            dec = new OmniBufDecoder();
        } else {
            OmniBufDecoder slotDec = SLOT.get().decoder;
            if (!slotDec.pooledInUse) {
                slotDec.pooledInUse = true;
                pooled = true;
                dec = slotDec;
            } else {
                dec = new OmniBufDecoder();
            }
        }
        try {
            dec.reset(buf, offset, length, options);
            return dec;
        } catch (RuntimeException e) {
            dec.clearBuffer();
            if (pooled) {
                dec.pooledInUse = false;
            }
            throw e;
        }
    }

    public static void releaseDecoder(OmniBufDecoder dec) {
        if (dec != null && dec.isPooledSlot) {
            dec.clearBuffer();
            dec.pooledInUse = false;
        }
    }
}
