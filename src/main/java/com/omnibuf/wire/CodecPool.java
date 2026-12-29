package com.omnibuf.wire;

import com.omnibuf.UnmarshalOptions;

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
        public final byte[] buf;
        final boolean isPooledSlot;
        boolean pooledInUse;

        Scratch(boolean isPooledSlot) {
            this.buf = new byte[DIRECT_SCRATCH_CAPACITY];
            this.isPooledSlot = isPooledSlot;
        }

        public void release() {
            if (isPooledSlot) {
                pooledInUse = false;
            }
        }
    }

    private static final class Slot {
        final OmniBufEncoder encoder = new OmniBufEncoder(INITIAL_ENCODER_CAPACITY, true);
        final OmniBufDecoder decoder = new OmniBufDecoder(true);
        final Scratch directScratch = new Scratch(true);
        byte[] scratch = new byte[DIRECT_SCRATCH_CAPACITY];
    }

    private static final ThreadLocal<Slot> SLOT = ThreadLocal.withInitial(Slot::new);

    private CodecPool() {}

    /**
     * Acquires a thread-local {@link Scratch} holder for fast single-pass encoding of small
     * payloads (up to 16,383 bytes) with zero {@link ThreadLocal#get()} on release. Re-entrant
     * calls transparently allocate a temporary non-pooled holder.
     */
    public static Scratch acquireScratch() {
        if (Thread.currentThread().isVirtual()) {
            return new Scratch(false);
        }
        Scratch s = SLOT.get().directScratch;
        if (!s.pooledInUse) {
            s.pooledInUse = true;
            return s;
        }
        return new Scratch(false);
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
