package com.omnibuf.wire;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.omnibuf.OmniBufException;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class PrefixVarintAndUtf8Test {

    @Test
    void prefixVarintRoundTripsAcrossAllWidthTiers() {
        long[] values = {
            0L,
            1L,
            127L,
            128L,
            255L,
            16_383L,
            16_384L,
            65_535L,
            536_870_911L,
            536_870_912L,
            0x7FFF_FFFF_FFFF_FFFFL,
            0x8000_0000_0000_0000L,
            0xFFFF_FFFF_FFFF_FFFFL
        };
        int[] expectedSizes = {1, 1, 1, 2, 2, 2, 4, 4, 4, 9, 9, 9, 9};

        byte[] buf = new byte[16];
        for (int i = 0; i < values.length; i++) {
            long v = values[i];
            int expectedLen = expectedSizes[i];
            assertEquals(expectedLen, PrefixVarint.encodedLength(v));
            int end = PrefixVarint.write(buf, 0, v);
            assertEquals(expectedLen, end);
            PrefixVarint.Decoded dec = PrefixVarint.decode(buf, 0, end);
            assertEquals(expectedLen, dec.bytesRead());
            assertEquals(v, dec.value());
        }
    }

    @Test
    void acceptsReserved2ByteBackpatchedVarintAndRejectsReservedMarkers() {
        byte[] twoByteSlot = new byte[2];
        PrefixVarint.writeOverlong2Byte(twoByteSlot, 0, 42);
        PrefixVarint.Decoded dec = PrefixVarint.decode(twoByteSlot, 0, 2);
        assertEquals(2, dec.bytesRead());
        assertEquals(42L, dec.value());

        // Reserved marker bytes where (b0 & 0x07) == 0 && b0 != 0
        for (int marker : new int[] {0x08, 0x10, 0x20, 0x40, 0x80, 0xF8}) {
            byte[] packet = new byte[] {(byte) marker, 0, 0, 0, 0, 0, 0, 0, 0};
            assertThrows(OmniBufException.class, () -> PrefixVarint.decode(packet, 0, packet.length));
        }
    }

    @Test
    void rejectsTruncatedVarints() {
        assertThrows(OmniBufException.class, () -> PrefixVarint.decode(new byte[0], 0, 0));
        assertThrows(OmniBufException.class, () -> PrefixVarint.decode(new byte[] {0x02}, 0, 1));
        assertThrows(OmniBufException.class, () -> PrefixVarint.decode(new byte[] {0x04, 0x00, 0x01}, 0, 3));
        assertThrows(
            OmniBufException.class,
            () -> PrefixVarint.decode(new byte[] {0x00, 1, 2, 3, 4, 5, 6, 7}, 0, 8)
        );
    }

    @Test
    void zigZag32And64RoundTripExtremes() {
        int[] i32s = {0, -1, 1, -2, 2, -62, Integer.MAX_VALUE, Integer.MIN_VALUE};
        for (int v : i32s) {
            long enc = PrefixVarint.encodeZigZag32(v);
            assertEquals(v, PrefixVarint.decodeZigZag32(enc));
        }

        long[] i64s = {0L, -1L, 1L, -2L, 2L, Long.MAX_VALUE, Long.MIN_VALUE};
        for (long v : i64s) {
            long enc = PrefixVarint.encodeZigZag64(v);
            assertEquals(v, PrefixVarint.decodeZigZag64(enc));
        }
    }

    @Test
    void strictUtf8AcceptsValidMultilingualStrings() {
        String[] valid = {
            "",
            "edge-rtr-fra01.core.backbone.net",
            "a\u0000b",
            "Caf\u00E9 \uFFFD",
            "\u6771\u4EAC\u30BF\u30EF\u30FC",
            "\u0645\u0631\u062D\u0628\u0627",
            "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67\u200D\uD83D\uDC66"
        };
        for (String s : valid) {
            byte[] encoded = Utf8Validator.encodeStrict(s);
            assertArrayEquals(s.getBytes(StandardCharsets.UTF_8), encoded);
            assertTrue(Utf8Validator.isValidUtf8(encoded, 0, encoded.length));
            assertEquals(s, Utf8Validator.decodeStrict(encoded, 0, encoded.length));
        }
    }

    @Test
    void strictUtf8RejectsInvalidBytesAndUnpairedSurrogates() {
        byte[][] invalid = {
            {(byte) 0xFF},
            {(byte) 0x80},
            {(byte) 0xC0, (byte) 0x80}, // Overlong NUL
            {(byte) 0xE0, (byte) 0x80, (byte) 0x80}, // Overlong 3-byte
            {(byte) 0xED, (byte) 0xA0, (byte) 0x80}, // UTF-16 high surrogate U+D800
            {(byte) 0xED, (byte) 0xBF, (byte) 0xBF}, // UTF-16 low surrogate U+DFFF
            {(byte) 0xF4, (byte) 0x90, (byte) 0x80, (byte) 0x80}, // > U+10FFFF
            {(byte) 0xE2, (byte) 0x82} // Truncated 3-byte
        };
        for (byte[] seq : invalid) {
            assertFalse(Utf8Validator.isValidUtf8(seq, 0, seq.length));
            assertThrows(OmniBufException.class, () -> Utf8Validator.decodeStrict(seq, 0, seq.length));
        }

        // Unpaired UTF-16 surrogates on Java String encode
        assertThrows(OmniBufException.class, () -> Utf8Validator.encodeStrict("bad\uD800high"));
        assertThrows(OmniBufException.class, () -> Utf8Validator.encodeStrict("bad\uDC00low"));
    }

    @Test
    void utf8OrderSortsSupplementaryCodepointsAfterBmp() {
        String bmpHigh = "\uFFFF"; // 3-byte UTF-8: EF BF BF (U+FFFF)
        String supplementary = "\uD800\uDC00"; // 4-byte UTF-8: F0 90 80 80 (U+10000)

        // Standard UTF-16 String.compareTo orders '\uD800' < '\uFFFF', opposite to UTF-8 byte order
        assertTrue(supplementary.compareTo(bmpHigh) < 0);
        // Utf8Validator.UTF8_ORDER matches true UTF-8 lexicographic byte order
        assertTrue(Utf8Validator.UTF8_ORDER.compare(bmpHigh, supplementary) < 0);
    }

    @Test
    void writeStringDirectAndBoundedMatchStrictUtf8AcrossLengthsAndUnicode() {
        String[] cases = {
            "",
            "a",
            "ab",
            "abc",
            "abcd",
            "abcde",
            "edge-rtr-fra01.core.backbone.net",
            "a".repeat(127),
            "b".repeat(128),
            "c".repeat(256),
            "Caf\u00E9",
            "\u00E9abc",
            "a\u00E9bc",
            "ab\u00E9c",
            "abc\u00E9",
            "abcd\u00E9",
            "abcde\u00E9f",
            "\u00E9".repeat(70), // n=70 <= 127, utf8Len=140 > 127 (1->2 byte length header shift)
            "\u6771".repeat(127), // n=127 <= 127, utf8Len=381 (max 1->2 byte shift)
            "\uD83D\uDE80", // single 4-byte supplementary codepoint
            "abc\uD83D\uDE80xyz", // surrogate pair crossing 4-char boundary
            "a".repeat(120) + "\uD83D\uDE80\uD83D\uDE80\uD83D\uDE80\uD83D\uDE80", // n=128 with emoji
            "x".repeat(200) + "\u6771\u4EAC", // n=202 > 127 with 3-byte UTF-8
            "y".repeat(6000) + "\u6771".repeat(2000) // > 5461 chars (header growth)
        };

        byte[] dst = new byte[40_000];
        for (String s : cases) {
            byte[] expectedUtf8 = s.getBytes(StandardCharsets.UTF_8);
            int expectedHdrLen = PrefixVarint.encodedLength32(expectedUtf8.length);

            int endDirect = Utf8Validator.writeStringDirect(dst, 0, s);
            assertEquals(expectedHdrLen + expectedUtf8.length, endDirect);
            PrefixVarint.Decoded decLen = PrefixVarint.decode(dst, 0, endDirect);
            assertEquals(expectedUtf8.length, decLen.value());
            assertEquals(s, Utf8Validator.decodeStrict(dst, decLen.bytesRead(), (int) decLen.value()));

            if (s.length() <= 256) {
                int endBounded = Utf8Validator.writeStringBounded(dst, 0, s);
                assertEquals(endDirect, endBounded);
                PrefixVarint.Decoded decBounded = PrefixVarint.decode(dst, 0, endBounded);
                assertEquals(expectedUtf8.length, decBounded.value());
                assertEquals(
                    s,
                    Utf8Validator.decodeStrict(dst, decBounded.bytesRead(), (int) decBounded.value())
                );

                int tag = 0x55;
                int endTagged = Utf8Validator.writeTaggedString1BBounded(dst, 0, tag, s);
                assertEquals(1 + endDirect, endTagged);
                assertEquals((byte) tag, dst[0]);
                PrefixVarint.Decoded decTagged = PrefixVarint.decode(dst, 1, endTagged);
                assertEquals(expectedUtf8.length, decTagged.value());
                assertEquals(
                    s,
                    Utf8Validator.decodeStrict(dst, 1 + decTagged.bytesRead(), (int) decTagged.value())
                );
            } else {
                assertEquals(-1, Utf8Validator.writeStringBounded(dst, 0, s));
                assertEquals(-1, Utf8Validator.writeTaggedString1BBounded(dst, 0, 0x55, s));
            }
        }

        // Null and boundary checks
        assertEquals(1, Utf8Validator.writeStringBounded(dst, 0, null));
        assertEquals((byte) 1, dst[0]);
        assertEquals(2, Utf8Validator.writeTaggedString1BBounded(dst, 0, 0x35, null));
        assertEquals((byte) 0x35, dst[0]);
        assertEquals((byte) 1, dst[1]);
        assertEquals(-1, Utf8Validator.writeStringBounded(dst, 16_383, null));
        assertEquals(-1, Utf8Validator.writeTaggedString1BBounded(dst, 16_382, 0x35, null));
        assertEquals(-1, Utf8Validator.writeStringBounded(dst, 16_380, "abcd"));
        assertEquals(-1, Utf8Validator.writeTaggedString1BBounded(dst, 16_379, 0x35, "abcd"));
    }

    @Test
    void writeStringDirectAndBoundedRejectUnpairedSurrogates() {
        String[] bad = {
            "\uD800",
            "\uDC00",
            "abc\uD800",
            "abcd\uD800",
            "a\uD800b",
            "abcd\uDC00ef",
            "\uD800\uD800",
            "\uDC00\uD800",
            "x".repeat(130) + "\uD800",
            "x".repeat(130) + "\uDC00y"
        };
        byte[] dst = new byte[CodecPool.DIRECT_SCRATCH_CAPACITY];
        for (String s : bad) {
            assertThrows(OmniBufException.class, () -> Utf8Validator.writeStringBounded(dst, 0, s));
            assertThrows(
                OmniBufException.class,
                () -> Utf8Validator.writeTaggedString1BBounded(dst, 0, 0x55, s)
            );
            assertThrows(OmniBufException.class, () -> Utf8Validator.writeStringDirect(dst, 0, s));
        }

        CodecPool.Scratch scratch = CodecPool.acquireScratch();
        try {
            for (String s : bad) {
                assertThrows(OmniBufException.class, () -> scratch.writeStringBounded(0, s));
                assertThrows(
                    OmniBufException.class,
                    () -> scratch.writeTaggedString1BBounded(0, 0x55, s)
                );
            }
            // Verify encoder state cleanly recovers after surrogate exceptions.
            int end = scratch.writeTaggedString1BBounded(0, 0x55, "Caf\u00E9-\uD83D\uDE80");
            assertEquals((byte) 0x55, scratch.buf[0]);
            PrefixVarint.Decoded dec = PrefixVarint.decode(scratch.buf, 1, end);
            assertEquals(
                "Caf\u00E9-\uD83D\uDE80",
                Utf8Validator.decodeStrict(scratch.buf, 1 + dec.bytesRead(), (int) dec.value())
            );
            // Verify 1->2 byte length header expansion when n <= 127 expands past 127 UTF-8 bytes.
            String cjk127 = "\u6771".repeat(127);
            int endCjk = scratch.writeStringBounded(0, cjk127);
            assertEquals(2 + 127 * 3, endCjk);
            PrefixVarint.Decoded decCjk = PrefixVarint.decode(scratch.buf, 0, endCjk);
            assertEquals(127 * 3, decCjk.value());
            assertEquals(
                cjk127,
                Utf8Validator.decodeStrict(scratch.buf, decCjk.bytesRead(), (int) decCjk.value())
            );
            // Verify n in 128..256 and > 256 cutoff.
            String s200 = "a".repeat(198) + "\u00E9\u00E9";
            int end200 = scratch.writeStringBounded(0, s200);
            PrefixVarint.Decoded dec200 = PrefixVarint.decode(scratch.buf, 0, end200);
            assertEquals(202, dec200.value());
            assertEquals(
                s200,
                Utf8Validator.decodeStrict(scratch.buf, dec200.bytesRead(), (int) dec200.value())
            );
            assertEquals(-1, scratch.writeStringBounded(0, "x".repeat(257)));
            assertEquals(-1, scratch.writeTaggedString1BBounded(16_382, 0x55, null));
        } finally {
            scratch.release();
        }
    }
}
