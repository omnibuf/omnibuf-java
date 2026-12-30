package com.omnibuf.wire;

import com.omnibuf.OmniBufException;
import java.nio.charset.StandardCharsets;
import java.util.Comparator;

/**
 * Strict UTF-8 validation and conversion utilities for {@code WireString}.
 *
 * <p>Unlike {@code new String(bytes, StandardCharsets.UTF_8)} and {@code String.getBytes(UTF_8)},
 * which silently substitute {@code U+FFFD} or {@code '?'} on malformed sequences and unpaired
 * UTF-16 surrogates, this class rejects every malformed byte sequence and unpaired surrogate
 * with {@link OmniBufException}.
 */
public final class Utf8Validator {

    private static final int CHAR_DECODE_SCRATCH_LIMIT = 4096;
    private static final ThreadLocal<char[]> CHAR_DECODE_SCRATCH =
        ThreadLocal.withInitial(() -> new char[CHAR_DECODE_SCRATCH_LIMIT]);

    private Utf8Validator() {}

    /**
     * Returns {@code true} iff {@code buf[off..off+len]} is valid UTF-8 per RFC 3629
     * (rejecting overlong encodings, UTF-16 surrogates {@code U+D800..U+DFFF}, and codepoints
     * above {@code U+10FFFF}).
     */
    public static boolean isValidUtf8(byte[] buf, int off, int len) {
        if (buf == null || off < 0 || len < 0 || len > buf.length - off) {
            return false;
        }
        if (len == 0 || isPureAscii(buf, off, len)) {
            return true;
        }
        int end = off + len;
        int i = off;
        while (end - i >= 8 && (PrefixVarint.getLongLE(buf, i) & 0x8080_8080_8080_8080L) == 0L) {
            i += 8;
        }
        return isValidUtf8Slow(buf, i, end);
    }

    private static boolean isValidUtf8Slow(byte[] buf, int pos, int end) {
        int i = pos;
        while (i < end) {
            int b0 = buf[i++];
            if (b0 >= 0) {
                continue;
            }
            int u0 = b0 & 0xFF;
            if (u0 < 0xC2) {
                // 0x80..0xBF lone continuation or 0xC0..0xC1 overlong 2-byte sequence
                return false;
            }
            if (u0 <= 0xDF) {
                if (i >= end) {
                    return false;
                }
                int b1 = buf[i++] & 0xFF;
                if ((b1 & 0xC0) != 0x80) {
                    return false;
                }
            } else if (u0 <= 0xEF) {
                if (end - i < 2) {
                    return false;
                }
                int b1 = buf[i++] & 0xFF;
                int b2 = buf[i++] & 0xFF;
                if ((b1 & 0xC0) != 0x80 || (b2 & 0xC0) != 0x80) {
                    return false;
                }
                if (u0 == 0xE0 && b1 < 0xA0) {
                    // Overlong 3-byte sequence
                    return false;
                }
                if (u0 == 0xED && b1 >= 0xA0) {
                    // UTF-16 surrogate half U+D800..U+DFFF
                    return false;
                }
            } else if (u0 <= 0xF4) {
                if (end - i < 3) {
                    return false;
                }
                int b1 = buf[i++] & 0xFF;
                int b2 = buf[i++] & 0xFF;
                int b3 = buf[i++] & 0xFF;
                if ((b1 & 0xC0) != 0x80 || (b2 & 0xC0) != 0x80 || (b3 & 0xC0) != 0x80) {
                    return false;
                }
                if (u0 == 0xF0 && b1 < 0x90) {
                    // Overlong 4-byte sequence
                    return false;
                }
                if (u0 == 0xF4 && b1 > 0x8F) {
                    // Codepoint > U+10FFFF
                    return false;
                }
            } else {
                // 0xF5..0xFF invalid leading byte
                return false;
            }
        }
        return true;
    }

    /**
     * Validates and decodes {@code buf[off..off+len]} into a Java {@link String}.
     * Throws {@link OmniBufException} if the slice is not valid UTF-8.
     */
    public static String decodeStrict(byte[] buf, int off, int len) {
        if (buf == null || off < 0 || len < 0 || len > buf.length - off) {
            throw new OmniBufException("omnibuf: string slice out of bounds");
        }
        if (len == 0) {
            return "";
        }
        return decodeStrictUnchecked(buf, off, len);
    }

    /**
     * Decodes a validated packed {@code (start << 32) | end} string span returned by
     * {@link OmniBufDecoder#readStringSpan(byte[], int, int)}.
     */
    public static String decodeSpan(byte[] buf, long span) {
        int start = (int) (span >>> 32);
        return decodeStrictUnchecked(buf, start, ((int) span) - start);
    }

    /**
     * Validates and decodes {@code buf[off..off+len]} when caller has already verified
     * {@code buf != null && off >= 0 && len >= 0 && off + len <= buf.length}.
     */
    public static String decodeStrictUnchecked(byte[] buf, int off, int len) {
        if (len == 0) {
            return "";
        }
        // Fast path for pure ASCII strings (common for keys, router IDs, labels).
        if (isPureAscii(buf, off, len)) {
            return newAsciiString(buf, off, len);
        }
        return decodeUtf8NonAscii(buf, off, len);
    }

    @SuppressWarnings("deprecation")
    private static String newAsciiString(byte[] buf, int off, int len) {
        return new String(buf, 0, off, len);
    }

    private static String decodeUtf8NonAscii(byte[] buf, int off, int len) {
        char[] out = (len <= CHAR_DECODE_SCRATCH_LIMIT && !Thread.currentThread().isVirtual())
            ? CHAR_DECODE_SCRATCH.get()
            : new char[len];
        int end = off + len;
        int i = off;
        int outPos = 0;
        while (i < end && buf[i] >= 0) {
            out[outPos++] = (char) buf[i++];
        }
        while (i < end) {
            int b0 = buf[i++];
            if (b0 >= 0) {
                out[outPos++] = (char) b0;
                continue;
            }
            int u0 = b0 & 0xFF;
            if (u0 < 0xC2) {
                throw new OmniBufException("omnibuf: invalid UTF-8 in WireString");
            }
            if (u0 <= 0xDF) {
                if (i >= end) {
                    throw new OmniBufException("omnibuf: invalid UTF-8 in WireString");
                }
                int b1 = buf[i++] & 0xFF;
                if ((b1 & 0xC0) != 0x80) {
                    throw new OmniBufException("omnibuf: invalid UTF-8 in WireString");
                }
                out[outPos++] = (char) (((u0 & 0x1F) << 6) | (b1 & 0x3F));
            } else if (u0 <= 0xEF) {
                if (end - i < 2) {
                    throw new OmniBufException("omnibuf: invalid UTF-8 in WireString");
                }
                int b1 = buf[i++] & 0xFF;
                int b2 = buf[i++] & 0xFF;
                if ((b1 & 0xC0) != 0x80
                        || (b2 & 0xC0) != 0x80
                        || (u0 == 0xE0 && b1 < 0xA0)
                        || (u0 == 0xED && b1 >= 0xA0)) {
                    throw new OmniBufException("omnibuf: invalid UTF-8 in WireString");
                }
                out[outPos++] = (char) (((u0 & 0x0F) << 12) | ((b1 & 0x3F) << 6) | (b2 & 0x3F));
            } else if (u0 <= 0xF4) {
                if (end - i < 3) {
                    throw new OmniBufException("omnibuf: invalid UTF-8 in WireString");
                }
                int b1 = buf[i++] & 0xFF;
                int b2 = buf[i++] & 0xFF;
                int b3 = buf[i++] & 0xFF;
                if ((b1 & 0xC0) != 0x80
                        || (b2 & 0xC0) != 0x80
                        || (b3 & 0xC0) != 0x80
                        || (u0 == 0xF0 && b1 < 0x90)
                        || (u0 == 0xF4 && b1 > 0x8F)) {
                    throw new OmniBufException("omnibuf: invalid UTF-8 in WireString");
                }
                int u = (((u0 & 0x07) << 18) | ((b1 & 0x3F) << 12) | ((b2 & 0x3F) << 6) | (b3 & 0x3F)) - 0x10000;
                out[outPos++] = (char) (0xD800 | (u >>> 10));
                out[outPos++] = (char) (0xDC00 | (u & 0x3FF));
            } else {
                throw new OmniBufException("omnibuf: invalid UTF-8 in WireString");
            }
        }
        return new String(out, 0, outPos);
    }

    private static boolean isPureAscii(byte[] buf, int off, int len) {
        int end = off + len;
        if (len >= 8) {
            long acc = PrefixVarint.getLongLE(buf, end - 8);
            int last = end - 8;
            for (int i = off; i < last; i += 8) {
                acc |= PrefixVarint.getLongLE(buf, i);
            }
            return (acc & 0x8080_8080_8080_8080L) == 0L;
        }
        if (len >= 4) {
            return ((PrefixVarint.getIntLE(buf, off) | PrefixVarint.getIntLE(buf, end - 4)) & 0x8080_8080) == 0;
        }
        int m = buf[off];
        if (len > 1) {
            m |= buf[off + 1] | buf[end - 1];
        }
        return m >= 0;
    }

    /**
     * Throws {@link OmniBufException} if {@code s} contains any unpaired UTF-16 surrogate.
     */
    public static void checkNoUnpairedSurrogates(String s) {
        int n = s.length();
        for (int i = 0; i < n; i++) {
            char c = s.charAt(i);
            if (Character.isSurrogate(c)) {
                if (Character.isHighSurrogate(c) && i + 1 < n && Character.isLowSurrogate(s.charAt(i + 1))) {
                    i++;
                } else {
                    throw new OmniBufException("omnibuf: unpaired UTF-16 surrogate in WireString");
                }
            }
        }
    }

    /**
     * Copies {@code utf8[0..len)} into {@code dst[pos..pos+len)} while checking for {@code '?'}
     * ({@code 0x3F}) in the same pass via SWAR. Because {@link String#getBytes(java.nio.charset.Charset)}
     * with {@code UTF_8} replaces every unpaired UTF-16 surrogate with {@code '?'}, any UTF-8 output
     * free of {@code 0x3F} is strictly valid; only when {@code 0x3F} appears do we verify {@code s}
     * has no unpaired surrogates.
     */
    public static int copyUtf8Checked(byte[] utf8, int len, byte[] dst, int pos, String s) {
        if (len >= 8) {
            long hit = 0L;
            int last = len - 8;
            for (int i = 0; i < last; i += 8) {
                long w = PrefixVarint.getLongLE(utf8, i);
                PrefixVarint.setLongLE(dst, pos + i, w);
                long x = w ^ 0x3F3F_3F3F_3F3F_3F3FL;
                hit |= (x - 0x0101_0101_0101_0101L) & ~x;
            }
            long w = PrefixVarint.getLongLE(utf8, last);
            PrefixVarint.setLongLE(dst, pos + last, w);
            long x = w ^ 0x3F3F_3F3F_3F3F_3F3FL;
            hit |= (x - 0x0101_0101_0101_0101L) & ~x;
            if ((hit & 0x8080_8080_8080_8080L) != 0L) {
                checkNoUnpairedSurrogates(s);
            }
            return pos + len;
        }
        int found = 0;
        for (int i = 0; i < len; i++) {
            byte b = utf8[i];
            dst[pos + i] = b;
            if (b == '?') {
                found = 1;
            }
        }
        if (found != 0) {
            checkNoUnpairedSurrogates(s);
        }
        return pos + len;
    }

    /**
     * Writes a length-prefixed strict UTF-8 string directly into {@code dst[p..]} when the caller
     * provides a {@value CodecPool#DIRECT_SCRATCH_CAPACITY}-byte scratch buffer and enforces a
     * 16,383-byte payload bound. Returns the updated offset ({@code <= 16_383}), or {@code -1} if
     * the string could push the packet past 16,383 bytes or is large enough for streaming.
     */
    public static int writeStringBounded(byte[] dst, int p, String s) {
        if (s == null || s.isEmpty()) {
            if (p >= 16_383) {
                return -1;
            }
            dst[p] = 1;
            return p + 1;
        }
        int n = s.length();
        if (n > 256 || (p > 15_606 && p + n * 3 + 9 > 16_383)) {
            return -1;
        }
        return writeStringUtf8Direct(dst, p, s);
    }

    /**
     * Writes a 1-byte field tag followed by a length-prefixed strict UTF-8 string directly into
     * {@code dst[p..]} under the 16,383-byte bounded scratch contract.
     */
    public static int writeTaggedString1BBounded(byte[] dst, int p, int tagByte, String s) {
        if (s == null || s.isEmpty()) {
            if (p >= 16_382) {
                return -1;
            }
            PrefixVarint.setShortLE(dst, p, (short) (tagByte | 0x0100));
            return p + 2;
        }
        int n = s.length();
        if (n > 256 || (p > 15_605 && p + n * 3 + 10 > 16_383)) {
            return -1;
        }
        dst[p] = (byte) tagByte;
        return writeStringUtf8Direct(dst, p + 1, s);
    }

    /**
     * Writes a length-prefixed strict UTF-8 string directly into {@code dst[p..]} when the caller
     * has already reserved at least {@code 9 + 3 * s.length()} bytes of free space.
     */
    public static int writeStringDirect(byte[] dst, int p, String s) {
        if (s == null || s.isEmpty()) {
            dst[p] = 1;
            return p + 1;
        }
        return writeStringUtf8Direct(dst, p, s);
    }

    /**
     * Encodes {@code s} via {@link String#getBytes(java.nio.charset.Charset)} and copies it into
     * {@code dst[p..]} with length prefix and fused SWAR {@code '?'} check for unpaired surrogates.
     * Kept as a single self-contained hot method so callers do not blow C2's inlining node budget
     * and so encoding remains immune to JVM-wide {@code String.charAt} UTF-16 profile pollution.
     */
    public static int writeStringUtf8Direct(byte[] dst, int p, String s) {
        byte[] utf8 = s.getBytes(StandardCharsets.UTF_8);
        int len = utf8.length;
        if (len <= 127) {
            dst[p++] = (byte) ((len << 1) | 1);
        } else {
            p = PrefixVarint.writeUint32(dst, p, len);
        }
        if (len >= 8) {
            if (len <= 16) {
                long w0 = PrefixVarint.getLongLE(utf8, 0);
                long w1 = PrefixVarint.getLongLE(utf8, len - 8);
                PrefixVarint.setLongLE(dst, p, w0);
                PrefixVarint.setLongLE(dst, p + len - 8, w1);
                long x0 = w0 ^ 0x3F3F_3F3F_3F3F_3F3FL;
                long x1 = w1 ^ 0x3F3F_3F3F_3F3F_3F3FL;
                if (((((x0 - 0x0101_0101_0101_0101L) & ~x0) | ((x1 - 0x0101_0101_0101_0101L) & ~x1))
                        & 0x8080_8080_8080_8080L) != 0L) {
                    checkNoUnpairedSurrogates(s);
                }
                return p + len;
            }
            long hit = 0L;
            int i = 0;
            int last16 = len - 16;
            while (i <= last16) {
                long w0 = PrefixVarint.getLongLE(utf8, i);
                long w1 = PrefixVarint.getLongLE(utf8, i + 8);
                PrefixVarint.setLongLE(dst, p + i, w0);
                PrefixVarint.setLongLE(dst, p + i + 8, w1);
                long x0 = w0 ^ 0x3F3F_3F3F_3F3F_3F3FL;
                long x1 = w1 ^ 0x3F3F_3F3F_3F3F_3F3FL;
                hit |= ((x0 - 0x0101_0101_0101_0101L) & ~x0) | ((x1 - 0x0101_0101_0101_0101L) & ~x1);
                i += 16;
            }
            int last = len - 8;
            if (i < last) {
                long w = PrefixVarint.getLongLE(utf8, i);
                PrefixVarint.setLongLE(dst, p + i, w);
                long x = w ^ 0x3F3F_3F3F_3F3F_3F3FL;
                hit |= (x - 0x0101_0101_0101_0101L) & ~x;
            }
            if (i < len) {
                long w = PrefixVarint.getLongLE(utf8, last);
                PrefixVarint.setLongLE(dst, p + last, w);
                long x = w ^ 0x3F3F_3F3F_3F3F_3F3FL;
                hit |= (x - 0x0101_0101_0101_0101L) & ~x;
            }
            if ((hit & 0x8080_8080_8080_8080L) != 0L) {
                checkNoUnpairedSurrogates(s);
            }
            return p + len;
        }
        if (len >= 4) {
            int w0 = PrefixVarint.getIntLE(utf8, 0);
            int w1 = PrefixVarint.getIntLE(utf8, len - 4);
            PrefixVarint.setIntLE(dst, p, w0);
            PrefixVarint.setIntLE(dst, p + len - 4, w1);
            int x0 = w0 ^ 0x3F3F_3F3F;
            int x1 = w1 ^ 0x3F3F_3F3F;
            if (((((x0 - 0x0101_0101) & ~x0) | ((x1 - 0x0101_0101) & ~x1)) & 0x8080_8080) != 0) {
                checkNoUnpairedSurrogates(s);
            }
            return p + len;
        }
        int found = 0;
        for (int i = 0; i < len; i++) {
            byte b = utf8[i];
            dst[p + i] = b;
            if (b == '?') {
                found = 1;
            }
        }
        if (found != 0) {
            checkNoUnpairedSurrogates(s);
        }
        return p + len;
    }

    /**
     * Encodes a Java {@link String} into UTF-8 bytes, rejecting unpaired UTF-16 surrogates
     * with {@link OmniBufException}.
     */
    public static byte[] encodeStrict(String s) {
        if (s == null || s.isEmpty()) {
            return EMPTY_BYTES;
        }
        int n = s.length();
        // Fast check for ASCII or valid surrogates.
        boolean ascii = true;
        for (int i = 0; i < n; i++) {
            char c = s.charAt(i);
            if (c >= 0x80) {
                ascii = false;
                if (Character.isSurrogate(c)) {
                    if (Character.isHighSurrogate(c) && i + 1 < n && Character.isLowSurrogate(s.charAt(i + 1))) {
                        i++;
                    } else {
                        throw new OmniBufException("omnibuf: unpaired UTF-16 surrogate in WireString");
                    }
                }
            }
        }
        if (ascii) {
            byte[] out = new byte[n];
            for (int i = 0; i < n; i++) {
                out[i] = (byte) s.charAt(i);
            }
            return out;
        }
        return s.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Comparator ordering Java strings by exact UTF-8 byte / Unicode codepoint order
     * (unlike {@link String#compareTo}, which orders UTF-16 surrogates below {@code U+E000..U+FFFF}).
     */
    public static final Comparator<String> UTF8_ORDER = Utf8Validator::compareUtf8;

    public static int compareUtf8(String a, String b) {
        if (a == null || b == null) {
            throw new OmniBufException("omnibuf: null string in compareUtf8");
        }
        if (a == b) {
            return 0;
        }
        int na = a.length();
        int nb = b.length();
        int ia = 0;
        int ib = 0;
        while (ia < na && ib < nb) {
            char ca = a.charAt(ia);
            char cb = b.charAt(ib);
            if (ca == cb && (ca < 0xD800 || ca > 0xDFFF)) {
                ia++;
                ib++;
                continue;
            }
            if (ca < 0xD800 && cb < 0xD800) {
                return ca - cb;
            }
            int cpa = Character.codePointAt(a, ia);
            int cpb = Character.codePointAt(b, ib);
            if (cpa != cpb) {
                return Integer.compare(cpa, cpb);
            }
            ia += Character.charCount(cpa);
            ib += Character.charCount(cpb);
        }
        return Integer.compare(na - ia, nb - ib);
    }

    private static final byte[] EMPTY_BYTES = new byte[0];
}
