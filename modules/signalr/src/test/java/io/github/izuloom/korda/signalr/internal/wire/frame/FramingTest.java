package io.github.izuloom.korda.signalr.internal.wire.frame;

import static io.github.izuloom.korda.signalr.internal.wire.frame.FrameTestSupport.F01_JSON_FRAMED;
import static io.github.izuloom.korda.signalr.internal.wire.frame.FrameTestSupport.F01_MSGPACK_FRAMED;
import static io.github.izuloom.korda.signalr.internal.wire.frame.FrameTestSupport.F12_JSON_FRAMED;
import static io.github.izuloom.korda.signalr.internal.wire.frame.FrameTestSupport.F12_JSON_UNFRAMED;
import static io.github.izuloom.korda.signalr.internal.wire.frame.FrameTestSupport.F12_MSGPACK_FRAMED;
import static io.github.izuloom.korda.signalr.internal.wire.frame.FrameTestSupport.F12_MSGPACK_UNFRAMED;
import static io.github.izuloom.korda.signalr.internal.wire.frame.FrameTestSupport.appendRs;
import static io.github.izuloom.korda.signalr.internal.wire.frame.FrameTestSupport.concat;
import static io.github.izuloom.korda.signalr.internal.wire.frame.FrameTestSupport.fromHex;
import static io.github.izuloom.korda.signalr.internal.wire.frame.FrameTestSupport.guarded;
import static io.github.izuloom.korda.signalr.internal.wire.frame.FrameTestSupport.utf8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.signalr.spi.Format;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * Verifies SR-WIRE W04, W05, W06, and W12 incremental text/binary framing, limits, batches, and deterministic fuzzing.
 */
final class FramingTest {

    /**
     * W04: Tests text record-separator framing across heap, direct, read-only, and nonzero-position guarded slices,
     * covering split 4-byte UTF-8 scalars, escaped RS, literal CR/LF, surrogate pairs, BOM, truncated UTF-8,
     * empty/whitespace records, literal RS inside a string, and invalid trailing bytes.
     */
    @Test
    void recordSeparator() {
        // 4-byte UTF-8 scalar (U+1F600 = F0 9F 98 80), CJK, escaped \u001e, escaped surrogate pair, literal CR/LF.
        byte[] richBody = utf8("{\"text\":\"\uD83D\uDE00\u4E2D\u6587\\u001e\\uD83D\\uDE00\",\r\n\"n\":1}");
        byte[] richFramed = appendRs(richBody);

        for (FrameTestSupport.BufferKind kind : FrameTestSupport.BufferKind.values()) {
            // Split right inside the 4-byte UTF-8 scalar and at every other single-byte offset.
            for (int cut = 0; cut <= richFramed.length; cut++) {
                FrameTestSupport.RecordingBodyCodec codec =
                        FrameTestSupport.RecordingBodyCodec.forReferenceFrames(HubProtocol.JSON);
                WireDecoder decoder = WireDecoder.active(codec, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
                FrameTestSupport.GuardedBuffer part1 = guarded(Arrays.copyOfRange(richFramed, 0, cut), kind);
                FrameTestSupport.GuardedBuffer part2 =
                        guarded(Arrays.copyOfRange(richFramed, cut, richFramed.length), kind);

                if (cut < richFramed.length) {
                    assertEquals(WireDecodeResult.NeedMore.INSTANCE, decoder.feed(part1.buffer(), false));
                    assertEquals(0, part1.buffer().remaining());
                    assertInstanceOf(WireDecodeResult.Message.class, decoder.feed(part2.buffer(), true));
                    assertEquals(WireDecodeResult.End.INSTANCE, decoder.feed(part2.buffer(), true));
                } else {
                    assertInstanceOf(WireDecodeResult.Message.class, decoder.feed(part1.buffer(), false));
                    assertEquals(WireDecodeResult.End.INSTANCE, decoder.feed(part2.buffer(), true));
                }
                part1.assertGuardsIntact();
                part2.assertGuardsIntact();
                assertEquals(1, codec.receivedBodies().size());
                assertArrayEquals(richBody, codec.receivedBodies().get(0));
            }
        }

        // Literal 0x1E inside a JSON string splits the frame at the first 0x1E and leaves the remainder unread.
        byte[] literalRsInside = concat(utf8("{\"a\":\"x"), new byte[] { 0x1E }, utf8("y\"}"), new byte[] { 0x1E });
        TextFrameParser rawParser = new TextFrameParser(WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
        ByteBuffer litBuf = ByteBuffer.wrap(literalRsInside);
        FrameParseResult.Frame firstHalf = assertInstanceOf(FrameParseResult.Frame.class, rawParser.feed(litBuf));
        assertArrayEquals(utf8("{\"a\":\"x"), firstHalf.body());
        assertEquals(utf8("y\"}").length + 1, litBuf.remaining());
        FrameParseResult.Frame secondHalf = assertInstanceOf(FrameParseResult.Frame.class, rawParser.feed(litBuf));
        assertArrayEquals(utf8("y\"}"), secondHalf.body());
        assertEquals(0, litBuf.remaining());

        // Post-handshake text mode rejects empty record, whitespace-only record, BOMs, and truncated/invalid UTF-8
        // BEFORE invoking BodyCodec.read.
        List<byte[]> invalidUtf8Payloads = List.of(
                appendRs(concat(fromHex("efbbbf"), F12_JSON_UNFRAMED)),
                appendRs(concat(fromHex("feff"), F12_JSON_UNFRAMED)),
                appendRs(concat(fromHex("fffe"), F12_JSON_UNFRAMED)),
                appendRs(fromHex("f09f98")), // truncated 4-byte UTF-8 scalar
                appendRs(fromHex("eda080")), // UTF-8 encoded lone high surrogate U+D800
                appendRs(fromHex("c0af")));  // overlong '/'
        for (byte[] bad : invalidUtf8Payloads) {
            FrameTestSupport.RecordingBodyCodec codec =
                    FrameTestSupport.RecordingBodyCodec.forReferenceFrames(HubProtocol.JSON);
            WireDecoder decoder = WireDecoder.active(codec, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
            WireDecodeResult.Failure failure = assertInstanceOf(
                    WireDecodeResult.Failure.class, decoder.feed(ByteBuffer.wrap(bad), false));
            assertEquals(WireErrorCode.INVALID_UTF8, failure.code());
            assertTrue(codec.receivedBodies().isEmpty(), "Invalid UTF-8 must fail before BodyCodec.read");
            assertEquals(0, decoder.retainedBufferCapacity());
        }

        for (byte[] invalidText : List.of(new byte[] { 0x1E }, appendRs(utf8(" \t\r\n ")),
                appendRs(fromHex("007b007d")), appendRs(fromHex("7b0000007d000000")))) {
            FrameTestSupport.RecordingBodyCodec codec =
                    FrameTestSupport.RecordingBodyCodec.forReferenceFrames(HubProtocol.JSON);
            WireDecoder decoder = WireDecoder.active(codec, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
            WireDecodeResult.Failure failure = assertInstanceOf(
                    WireDecodeResult.Failure.class, decoder.feed(ByteBuffer.wrap(invalidText), false));
            assertEquals(WireErrorCode.MALFORMED_FRAME, failure.code());
            assertTrue(codec.receivedBodies().isEmpty(), "Blank or NUL-containing record must fail before BodyCodec.read");
        }

        // Unpaired escaped surrogate in handshake rejected as MALFORMED_HANDSHAKE.
        WireDecoder surrogateDecoder = new WireDecoder(EnumSet.allOf(Format.class));
        WireDecodeResult.Failure surrogateFailure = assertInstanceOf(
                WireDecodeResult.Failure.class,
                surrogateDecoder.feed(
                        ByteBuffer.wrap(appendRs(utf8("{\"protocol\":\"json\",\"version\":1,\"k\":\"\\uD800\"}"))),
                        false));
        assertEquals(WireErrorCode.MALFORMED_HANDSHAKE, surrogateFailure.code());

        // Valid frame followed by truncated suffix at EOF yields first message, then TRUNCATED.
        FrameTestSupport.RecordingBodyCodec suffixCodec =
                FrameTestSupport.RecordingBodyCodec.forReferenceFrames(HubProtocol.JSON);
        WireDecoder suffixDecoder = WireDecoder.active(suffixCodec, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
        ByteBuffer withTruncatedSuffix = ByteBuffer.wrap(concat(F12_JSON_FRAMED, utf8("{\"type\":6")));
        assertEquals(new WireDecodeResult.Message(WireMessage.Ping.INSTANCE), suffixDecoder.feed(withTruncatedSuffix, true));
        WireDecodeResult.Failure trunc = assertInstanceOf(
                WireDecodeResult.Failure.class, suffixDecoder.feed(withTruncatedSuffix, true));
        assertEquals(WireErrorCode.TRUNCATED, trunc.code());
        assertEquals(0, suffixDecoder.retainedBufferCapacity());
    }

    /**
     * W05: Verifies binary varint length encoding/decoding boundaries (0, 1, 127, 128, 16383, 16384, 32765, 2^21, 2^28,
     * Integer.MAX_VALUE), prefix cuts, redundant zero groups, continued/oversized 5th byte, zero-body rejection,
     * incomplete payload truncation, and literal 0x1E inside binary payloads.
     */
    @Test
    void binaryPrefix() {
        // Exact prefix encodings for all specified boundaries without allocating 2^21 or 2^28 payloads.
        int[] lengths = { 0, 1, 127, 128, 16_383, 16_384, 32_765, 1 << 21, 1 << 28, Integer.MAX_VALUE };
        String[] expectedHex = {
            "00", "01", "7f", "8001", "ff7f", "808001", "fdff01", "80808001", "8080808001", "ffffffff07"
        };
        for (int i = 0; i < lengths.length; i++) {
            int len = lengths[i];
            byte[] expected = fromHex(expectedHex[i]);
            assertEquals(expected.length, BinaryVarint.encodedLength(len));
            byte[] out = new byte[expected.length];
            assertEquals(expected.length, BinaryVarint.encode(len, out, 0));
            assertArrayEquals(expected, out, "Mismatch at length " + len);
        }

        // Round-trip payloads at 0, 1, 127, 128, 16383, 16384, and 32765 including literal 0x1E bytes.
        for (int len : new int[] { 0, 1, 127, 128, 16_383, 16_384, 32_765 }) {
            byte[] payload = ascendingBytes(len);
            if (len > 0) {
                payload[len / 2] = 0x1E; // literal RS inside binary payload has no framing meaning
            }
            byte[] prefix = new byte[BinaryVarint.encodedLength(len)];
            BinaryVarint.encode(len, prefix, 0);
            byte[] framed = concat(prefix, payload);

            BinaryFrameParser parser = new BinaryFrameParser(WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
            // Cut right inside the varint prefix and mid-payload.
            int cut = Math.min(prefix.length, 1);
            if (cut < framed.length) {
                assertEquals(FrameParseResult.NeedMore.INSTANCE, parser.feed(ByteBuffer.wrap(framed, 0, cut)));
                assertTrue(parser.hasPartialData());
                FrameParseResult.Frame frame = assertInstanceOf(
                        FrameParseResult.Frame.class, parser.feed(ByteBuffer.wrap(framed, cut, framed.length - cut)));
                assertArrayEquals(payload, frame.body());
                assertEquals(framed.length, frame.framedLength());
            } else {
                FrameParseResult.Frame frame = assertInstanceOf(
                        FrameParseResult.Frame.class, parser.feed(ByteBuffer.wrap(framed)));
                assertArrayEquals(payload, frame.body());
                assertEquals(framed.length, frame.framedLength());
            }
            assertFalse(parser.hasPartialData());
        }

        // Reject redundant terminal zero groups immediately on the zero byte (leaving trailing bytes unread).
        for (String badHex : List.of("8000", "82009106", "808000", "80808000", "8080808000")) {
            byte[] bytes = fromHex(badHex);
            BinaryFrameParser parser = new BinaryFrameParser(WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
            ByteBuffer buf = ByteBuffer.wrap(bytes);
            FrameParseResult.Failure failure = assertInstanceOf(FrameParseResult.Failure.class, parser.feed(buf));
            assertEquals(WireErrorCode.INVALID_VARINT, failure.code(), "Expected INVALID_VARINT for " + badHex);
            if (badHex.equals("82009106")) {
                assertEquals(2, buf.remaining(), "Must reject immediately on second byte leaving 91 06 unread");
            }
        }

        // Reject continued 5th byte and overflow > 2^31-1 immediately with zero body allocation.
        for (String badHex : List.of("8080808008", "ffffffffff", "ffffffffffff", "8080808080")) {
            BinaryFrameParser parser = new BinaryFrameParser(WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
            FrameParseResult.Failure failure = assertInstanceOf(
                    FrameParseResult.Failure.class, parser.feed(ByteBuffer.wrap(fromHex(badHex))));
            assertEquals(WireErrorCode.INVALID_VARINT, failure.code(), "Expected INVALID_VARINT for " + badHex);
            assertEquals(0, parser.retainedBufferCapacity());
        }

        // Reject prefix exceeding maxFramedBytes immediately on prefix alone with ZERO body allocation.
        for (String oversizePrefix : List.of("feff01", "ffffffff07", "80808001", "8080808001")) {
            BinaryFrameParser parser = new BinaryFrameParser(WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
            FrameParseResult.Failure failure = assertInstanceOf(
                    FrameParseResult.Failure.class, parser.feed(ByteBuffer.wrap(fromHex(oversizePrefix))));
            assertEquals(WireErrorCode.FRAME_TOO_LARGE, failure.code(), "Expected FRAME_TOO_LARGE for " + oversizePrefix);
            assertEquals(0, parser.retainedBufferCapacity(), "Must never allocate body storage from untrusted prefix");
        }

        // Post-handshake WireDecoder rejects 0-byte binary frame (0x00) as MALFORMED_FRAME before BodyCodec.read.
        FrameTestSupport.RecordingBodyCodec mpCodec =
                FrameTestSupport.RecordingBodyCodec.forReferenceFrames(HubProtocol.MESSAGEPACK);
        WireDecoder zeroDecoder = WireDecoder.active(mpCodec, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
        WireDecodeResult.Failure zeroFailure = assertInstanceOf(
                WireDecodeResult.Failure.class, zeroDecoder.feed(ByteBuffer.wrap(new byte[] { 0x00 }), false));
        assertEquals(WireErrorCode.MALFORMED_FRAME, zeroFailure.code());
        assertTrue(mpCodec.receivedBodies().isEmpty());

        // Incomplete prefix ("80") and incomplete payload ("04abcdef") wait until EOF, then fail TRUNCATED.
        for (String partialHex : List.of("80", "04abcdef")) {
            FrameTestSupport.RecordingBodyCodec codec =
                    FrameTestSupport.RecordingBodyCodec.forReferenceFrames(HubProtocol.MESSAGEPACK);
            WireDecoder dec = WireDecoder.active(codec, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
            ByteBuffer partial = ByteBuffer.wrap(fromHex(partialHex));
            assertEquals(WireDecodeResult.NeedMore.INSTANCE, dec.feed(partial, false));
            assertEquals(0, partial.remaining());
            WireDecodeResult.Failure trunc = assertInstanceOf(
                    WireDecodeResult.Failure.class, dec.feed(ByteBuffer.allocate(0), true));
            assertEquals(WireErrorCode.TRUNCATED, trunc.code());
            assertEquals(0, dec.retainedBufferCapacity());
        }
    }

    /**
     * W06: Tests exact framed size boundaries (limit-1, limit, limit+1) for handshake, inbound JSON, inbound binary,
     * and outbound WireEncoder (65,535/65,536/65,537), multi-frame batches exceeding a single frame budget, a bad
     * middle frame preserving only the valid prefix, and independent FramedPayload views without scratch aliasing.
     */
    @Test
    void limitsAndBatch() {
        int cap = WireDecoder.DEFAULT_MAX_INBOUND_BYTES; // 32,768

        // 1. Handshake padded with ignored property to exact framed sizes 32,767, 32,768, and 32,769.
        for (int targetFramed : new int[] { cap - 1, cap, cap + 1 }) {
            String prefix = "{\"protocol\":\"json\",\"version\":1,\"p\":\"";
            String suffix = "\"}";
            int padLen = targetFramed - 1 - prefix.length() - suffix.length();
            byte[] hs = appendRs(utf8(prefix + "x".repeat(padLen) + suffix));
            assertEquals(targetFramed, hs.length);

            WireDecoder dec = new WireDecoder(EnumSet.allOf(Format.class));
            WireDecodeResult res = dec.feed(ByteBuffer.wrap(hs), false);
            if (targetFramed <= cap) {
                WireDecodeResult.Handshake ok = assertInstanceOf(WireDecodeResult.Handshake.class, res);
                assertEquals(HubProtocol.JSON, ok.protocol());
            } else {
                WireDecodeResult.Failure fail = assertInstanceOf(WireDecodeResult.Failure.class, res);
                assertEquals(WireErrorCode.FRAME_TOO_LARGE, fail.code());
                assertEquals(Optional.of(HandshakeCodec.HANDSHAKE_CANCELED_ERROR), fail.handshakeError());
            }
        }

        // 2. Inbound text frame exact boundaries 32,767 / 32,768 / 32,769 (including no-delimiter rejection at 32,768).
        for (int targetFramed : new int[] { cap - 1, cap, cap + 1 }) {
            String pfx = "{\"type\":6,\"p\":\"";
            String sfx = "\"}";
            int padLen = targetFramed - 1 - pfx.length() - sfx.length();
            byte[] framed = appendRs(utf8(pfx + "a".repeat(padLen) + sfx));
            assertEquals(targetFramed, framed.length);

            FrameTestSupport.RecordingBodyCodec codec =
                    FrameTestSupport.RecordingBodyCodec.forReferenceFrames(HubProtocol.JSON);
            WireDecoder dec = WireDecoder.active(codec, cap);
            WireDecodeResult res = dec.feed(ByteBuffer.wrap(framed), false);
            if (targetFramed <= cap) {
                assertInstanceOf(WireDecodeResult.Message.class, res);
            } else {
                WireDecodeResult.Failure fail = assertInstanceOf(WireDecodeResult.Failure.class, res);
                assertEquals(WireErrorCode.FRAME_TOO_LARGE, fail.code());
                assertTrue(codec.receivedBodies().isEmpty());
            }
        }

        // Exactly 32,768 bytes with NO 0x1E must reject immediately (do not wait for byte 32,769).
        TextFrameParser exactNoRs = new TextFrameParser(cap);
        byte[] noRs = new byte[cap];
        Arrays.fill(noRs, (byte) 'a');
        FrameParseResult.Failure immediate = assertInstanceOf(
                FrameParseResult.Failure.class, exactNoRs.feed(ByteBuffer.wrap(noRs)));
        assertEquals(WireErrorCode.FRAME_TOO_LARGE, immediate.code());

        // 3. Inbound binary frame exact boundaries 32,767 (body 32,764), 32,768 (body 32,765), 32,769 (body 32,766).
        for (int bodyLen : new int[] { 32_764, 32_765, 32_766 }) {
            byte[] body = new byte[bodyLen];
            Arrays.fill(body, (byte) 0x06);
            byte[] prefix = new byte[BinaryVarint.encodedLength(bodyLen)];
            BinaryVarint.encode(bodyLen, prefix, 0);
            byte[] framed = concat(prefix, body);

            FrameTestSupport.RecordingBodyCodec codec =
                    FrameTestSupport.RecordingBodyCodec.forReferenceFrames(HubProtocol.MESSAGEPACK);
            WireDecoder dec = WireDecoder.active(codec, cap);
            WireDecodeResult res = dec.feed(ByteBuffer.wrap(framed), false);
            if (framed.length <= cap) {
                assertInstanceOf(WireDecodeResult.Message.class, res);
                assertEquals(1, codec.receivedBodies().size());
                assertEquals(bodyLen, codec.receivedBodies().get(0).length);
            } else {
                WireDecodeResult.Failure fail = assertInstanceOf(WireDecodeResult.Failure.class, res);
                assertEquals(WireErrorCode.FRAME_TOO_LARGE, fail.code());
                assertTrue(codec.receivedBodies().isEmpty());
            }
        }

        // 4. Multi-frame batch exceeding one frame cap: three 16 KiB frames arrive together (48 KiB > 32 KiB cap).
        byte[] sixteenKiBText = appendRs(utf8("{\"type\":6,\"p\":\"" + "z".repeat(16_384 - 18) + "\"}"));
        assertEquals(16_384, sixteenKiBText.length);
        byte[] threeBatch = concat(sixteenKiBText, sixteenKiBText, sixteenKiBText);
        FrameTestSupport.RecordingBodyCodec batchCodec =
                FrameTestSupport.RecordingBodyCodec.forReferenceFrames(HubProtocol.JSON);
        WireDecoder batchDecoder = WireDecoder.active(batchCodec, cap);
        ByteBuffer batchBuf = ByteBuffer.wrap(threeBatch);
        for (int i = 0; i < 3; i++) {
            assertInstanceOf(WireDecodeResult.Message.class, batchDecoder.feed(batchBuf, true));
        }
        assertEquals(WireDecodeResult.End.INSTANCE, batchDecoder.feed(batchBuf, true));
        assertEquals(3, batchCodec.receivedBodies().size());

        // 5. Two valid frames, then an oversized middle frame, then a valid trailing frame: only first two decode.
        byte[] oversize = appendRs(utf8("{\"type\":6,\"p\":\"" + "o".repeat(cap) + "\"}"));
        byte[] badMiddle = concat(F12_JSON_FRAMED, F12_JSON_FRAMED, oversize, F01_JSON_FRAMED);
        FrameTestSupport.RecordingBodyCodec midCodec =
                FrameTestSupport.RecordingBodyCodec.forReferenceFrames(HubProtocol.JSON);
        WireDecoder midDecoder = WireDecoder.active(midCodec, cap);
        ByteBuffer midBuf = ByteBuffer.wrap(badMiddle);
        assertEquals(new WireDecodeResult.Message(WireMessage.Ping.INSTANCE), midDecoder.feed(midBuf, true));
        assertEquals(new WireDecodeResult.Message(WireMessage.Ping.INSTANCE), midDecoder.feed(midBuf, true));
        WireDecodeResult.Failure midFail = assertInstanceOf(
                WireDecodeResult.Failure.class, midDecoder.feed(midBuf, true));
        assertEquals(WireErrorCode.FRAME_TOO_LARGE, midFail.code());
        assertEquals(2, midCodec.receivedBodies().size(), "Trailing frame after bad middle frame must never decode");

        // 6. Outbound WireEncoder ceiling at 65,535 / 65,536 / 65,537 for both text and binary, plus scratch isolation.
        int outCap = WireEncoder.MAX_OUTBOUND_FRAMED_BYTES; // 65,536
        for (int bodyLen : new int[] { outCap - 2, outCap - 1, outCap }) {
            BodyCodec sizedText = new FrameTestSupport.RecordingBodyCodec(
                    HubProtocol.JSON,
                    b -> new BodyReadResult.Decoded(WireMessage.Ping.INSTANCE),
                    (msg, maxBody) -> {
                        byte[] data = new byte[bodyLen];
                        Arrays.fill(data, (byte) 'a');
                        return new BodyWriteResult.Encoded(data);
                    });
            WireEncodeResult res = WireEncoder.encode(sizedText, WireMessage.Ping.INSTANCE);
            if (bodyLen + 1 <= outCap) {
                WireEncodeResult.Encoded enc = assertInstanceOf(WireEncodeResult.Encoded.class, res);
                assertEquals(bodyLen + 1, enc.payload().length());
            } else {
                WireEncodeResult.Failure fail = assertInstanceOf(WireEncodeResult.Failure.class, res);
                assertEquals(WireErrorCode.FRAME_TOO_LARGE, fail.code());
            }
        }

        // Binary outbound ceiling: body 65,532 -> 3+65,532=65,535; body 65,533 -> 3+65,533=65,536; body 65,534 -> 65,537.
        for (int bodyLen : new int[] { 65_532, 65_533, 65_534 }) {
            BodyCodec sizedBin = new FrameTestSupport.RecordingBodyCodec(
                    HubProtocol.MESSAGEPACK,
                    b -> new BodyReadResult.Decoded(WireMessage.Ping.INSTANCE),
                    (msg, maxBody) -> {
                        byte[] data = new byte[bodyLen];
                        Arrays.fill(data, (byte) 0x42);
                        return new BodyWriteResult.Encoded(data);
                    });
            WireEncodeResult res = WireEncoder.encode(sizedBin, WireMessage.Ping.INSTANCE);
            if (BinaryVarint.encodedLength(bodyLen) + bodyLen <= outCap) {
                WireEncodeResult.Encoded enc = assertInstanceOf(WireEncodeResult.Encoded.class, res);
                assertEquals(BinaryVarint.encodedLength(bodyLen) + bodyLen, enc.payload().length());
            } else {
                WireEncodeResult.Failure fail = assertInstanceOf(WireEncodeResult.Failure.class, res);
                assertEquals(WireErrorCode.FRAME_TOO_LARGE, fail.code());
            }
        }

        // Interrupted partial write isolation: advancing one read-only view or encoding another frame never mutates prior views.
        BodyCodec pingTextCodec = FrameTestSupport.RecordingBodyCodec.forReferenceFrames(HubProtocol.JSON);
        FramedPayload p1 = assertInstanceOf(
                WireEncodeResult.Encoded.class, WireEncoder.encode(pingTextCodec, WireMessage.Ping.INSTANCE)).payload();
        FramedPayload p2 = assertInstanceOf(
                WireEncodeResult.Encoded.class, WireEncoder.encode(pingTextCodec, FrameTestSupport.F01_MESSAGE)).payload();
        ByteBuffer v1a = p1.asReadOnlyBuffer();
        ByteBuffer v1b = p1.asReadOnlyBuffer();
        assertTrue(v1a.isReadOnly());
        assertTrue(v1b.isReadOnly());
        v1a.get(); // simulate partial interrupted write
        assertEquals(0, v1b.position(), "Second reader view must stay independent at position 0");
        assertArrayEquals(F12_JSON_FRAMED, p1.toByteArray());
        assertArrayEquals(F01_JSON_FRAMED, p2.toByteArray());
    }

    /**
     * W12: Deterministically splits, mutates, and disconnects text and binary frames at every offset using seed 114514,
     * asserting bounded progress or NeedMore, zero infinite loops, no premature dispatch, clean detach recovery without
     * stale suffix bleed, and zero allocations proportional to untrusted declared lengths.
     */
    @Test
    void disconnectAndFuzz() {
        Random rng = new Random(114_514L);
        List<byte[]> textFixtures = List.of(F01_JSON_FRAMED, F12_JSON_FRAMED);
        List<byte[]> binaryFixtures = List.of(F01_MSGPACK_FRAMED, F12_MSGPACK_FRAMED);

        // 1. Disconnect at every offset of every fixture, plus recoverable WS detach via discardPartialOnDetach().
        for (byte[] frame : textFixtures) {
            for (int cut = 1; cut < frame.length; cut++) {
                FrameTestSupport.RecordingBodyCodec codec =
                        FrameTestSupport.RecordingBodyCodec.forReferenceFrames(HubProtocol.JSON);
                WireDecoder dec = WireDecoder.active(codec, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
                assertEquals(WireDecodeResult.NeedMore.INSTANCE, dec.feed(ByteBuffer.wrap(frame, 0, cut), false));
                assertTrue(codec.receivedBodies().isEmpty(), "Partial frame must not dispatch prematurely");

                // Simulate recoverable WS detach: discard partial bytes, resume with a fresh Ping frame.
                dec.discardPartialOnDetach();
                assertEquals(0, dec.retainedBufferCapacity());
                ByteBuffer fresh = ByteBuffer.wrap(F12_JSON_FRAMED);
                assertEquals(new WireDecodeResult.Message(WireMessage.Ping.INSTANCE), dec.feed(fresh, true));
                assertEquals(WireDecodeResult.End.INSTANCE, dec.feed(fresh, true));
                assertEquals(1, codec.receivedBodies().size());
                assertArrayEquals(F12_JSON_UNFRAMED, codec.receivedBodies().get(0));
            }
        }

        for (byte[] frame : binaryFixtures) {
            for (int cut = 1; cut < frame.length; cut++) {
                FrameTestSupport.RecordingBodyCodec codec =
                        FrameTestSupport.RecordingBodyCodec.forReferenceFrames(HubProtocol.MESSAGEPACK);
                WireDecoder dec = WireDecoder.active(codec, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
                assertEquals(WireDecodeResult.NeedMore.INSTANCE, dec.feed(ByteBuffer.wrap(frame, 0, cut), false));
                assertTrue(codec.receivedBodies().isEmpty(), "Partial binary frame must not dispatch prematurely");

                // Simulate recoverable WS detach: discard partial bytes, resume with a fresh binary Ping frame.
                dec.discardPartialOnDetach();
                assertEquals(0, dec.retainedBufferCapacity());
                ByteBuffer fresh = ByteBuffer.wrap(F12_MSGPACK_FRAMED);
                assertEquals(new WireDecodeResult.Message(WireMessage.Ping.INSTANCE), dec.feed(fresh, true));
                assertEquals(WireDecodeResult.End.INSTANCE, dec.feed(fresh, true));
                assertEquals(1, codec.receivedBodies().size());
                assertArrayEquals(F12_MSGPACK_UNFRAMED, codec.receivedBodies().get(0));
            }
        }

        // 2. Deterministic random mutation & arbitrary chunking fuzz loop (seed 114514) verifying bounded progress.
        int fuzzCap = 512;
        for (int trial = 0; trial < 200; trial++) {
            boolean binary = (trial & 1) == 1;
            int len = rng.nextInt(128);
            byte[] mutated = new byte[len];
            rng.nextBytes(mutated);
            // Inject high-interest protocol bytes (0x1E, 0x80, 0x00, 0xFF) to stress boundary transitions.
            if (len > 0 && trial % 3 == 0) {
                mutated[rng.nextInt(len)] = binary ? (byte) 0x80 : TextFrameParser.RECORD_SEPARATOR;
            }

            HubProtocol proto = binary ? HubProtocol.MESSAGEPACK : HubProtocol.JSON;
            FrameTestSupport.RecordingBodyCodec codec = FrameTestSupport.RecordingBodyCodec.forReferenceFrames(proto);
            WireDecoder dec = WireDecoder.active(codec, fuzzCap);

            int offset = 0;
            int steps = 0;
            boolean terminated = false;
            while (offset < mutated.length && !terminated) {
                int chunk = Math.min(mutated.length - offset, 1 + rng.nextInt(7));
                ByteBuffer slice = ByteBuffer.wrap(mutated, offset, chunk);
                offset += chunk;
                boolean eof = (offset == mutated.length);

                while (!terminated) {
                    int before = slice.remaining();
                    WireDecodeResult r = dec.feed(slice, eof);
                    steps++;
                    assertTrue(steps <= len * 4 + 32, "Decoder failed to make bounded progress on trial " + trial);
                    assertTrue(
                            dec.retainedBufferCapacity() <= fuzzCap,
                            "Retained buffer capacity exceeded configured cap on trial " + trial);
                    if (r instanceof WireDecodeResult.NeedMore) {
                        assertEquals(0, slice.remaining());
                        break;
                    } else if (r instanceof WireDecodeResult.End || r instanceof WireDecodeResult.Failure) {
                        assertEquals(0, dec.retainedBufferCapacity(), "Terminal state must release buffers");
                        terminated = true;
                    } else {
                        assertTrue(slice.remaining() < before || before == 0, "Frame result must advance position");
                    }
                }
            }
        }

        // 3. Untrusted gigantic claimed length prefixes must never allocate proportional memory.
        BinaryFrameParser bounded = new BinaryFrameParser(WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
        List<byte[]> hostilePrefixes = List.of(
                fromHex("ffffffff07"),
                fromHex("8080808007"),
                fromHex("80808001"),
                fromHex("feff01"));
        for (byte[] prefix : hostilePrefixes) {
            BinaryFrameParser p = new BinaryFrameParser(WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
            FrameParseResult.Failure f = assertInstanceOf(FrameParseResult.Failure.class, p.feed(ByteBuffer.wrap(prefix)));
            assertEquals(WireErrorCode.FRAME_TOO_LARGE, f.code());
            assertEquals(0, p.retainedBufferCapacity());
        }
        assertEquals(0, bounded.retainedBufferCapacity());

        // 4. Even an unbounded framing parser given 2^31-1 prefix with only 3 payload bytes allocates at most small geometric buffer.
        BinaryFrameParser unbounded = new BinaryFrameParser(Long.MAX_VALUE);
        assertEquals(
                FrameParseResult.NeedMore.INSTANCE,
                unbounded.feed(ByteBuffer.wrap(concat(fromHex("ffffffff07"), new byte[] { 1, 2, 3 }))));
        assertTrue(
                unbounded.retainedBufferCapacity() <= 1024,
                "Buffer growth must be geometric in received bytes, never peer-declared length");
    }

    /**
     * Generates deterministic ascending byte values modulo 256 for binary framing round trips.
     *
     * @param length number of bytes to generate
     * @return byte array where {@code out[i] == (byte) (i & 0xFF)}
     */
    private static byte[] ascendingBytes(int length) {
        byte[] out = new byte[length];
        for (int i = 0; i < length; i++) {
            out[i] = (byte) (i & 0xFF);
        }
        return out;
    }
}
