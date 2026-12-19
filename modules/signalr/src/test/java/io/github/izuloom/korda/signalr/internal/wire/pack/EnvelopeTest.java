package io.github.izuloom.korda.signalr.internal.wire.pack;

import static io.github.izuloom.korda.signalr.internal.wire.pack.PackTestSupport.F12_FRAMED;
import static io.github.izuloom.korda.signalr.internal.wire.pack.PackTestSupport.asList;
import static io.github.izuloom.korda.signalr.internal.wire.pack.PackTestSupport.asMap;
import static io.github.izuloom.korda.signalr.internal.wire.pack.PackTestSupport.buildDeeplyNestedCompletionUnframed;
import static io.github.izuloom.korda.signalr.internal.wire.pack.PackTestSupport.concat;
import static io.github.izuloom.korda.signalr.internal.wire.pack.PackTestSupport.expectedReferenceMessage;
import static io.github.izuloom.korda.signalr.internal.wire.pack.PackTestSupport.frameBinary;
import static io.github.izuloom.korda.signalr.internal.wire.pack.PackTestSupport.fromHex;
import static io.github.izuloom.korda.signalr.internal.wire.pack.PackTestSupport.guarded;
import static io.github.izuloom.korda.signalr.internal.wire.pack.PackTestSupport.loadRosterFamily;
import static io.github.izuloom.korda.signalr.internal.wire.pack.PackTestSupport.loadWireFCases;
import static io.github.izuloom.korda.signalr.internal.wire.pack.PackTestSupport.sha256Hex;
import static io.github.izuloom.korda.signalr.internal.wire.pack.PackTestSupport.toHex;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.signalr.HubCodecs;
import io.github.izuloom.korda.signalr.HubValue;
import io.github.izuloom.korda.signalr.internal.binding.ArgumentCursor;
import io.github.izuloom.korda.signalr.internal.binding.BoundedUploadPublisher;
import io.github.izuloom.korda.signalr.internal.wire.frame.BodyReadResult;
import io.github.izuloom.korda.signalr.internal.wire.frame.BodyWriteResult;
import io.github.izuloom.korda.signalr.internal.wire.frame.HubProtocol;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireDecodeResult;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireDecoder;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireEncodeResult;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireEncoder;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireErrorCode;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireMessage;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireValue;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Verifies SR-WIRE W07, W08, W09, SR-P05, and all 126 upstream {@code messagepack_protocol} roster rows against
 * {@link MessagePackBodyCodec}.
 */
final class EnvelopeTest {

    private final MessagePackBodyCodec codec = MessagePackBodyCodec.instance();

    /**
     * W07: verifies all 16 binary F01..F16 golden vectors in both read and write directions, all 141 binary proper
     * prefixes, and concatenated trailing F12 Ping clean EOF boundaries across every buffer layout.
     *
     * @throws IOException if {@code wire-f-cases.json} cannot be read
     */
    @Test
    void referenceVectors() throws IOException {
        assertSame(MessagePackBodyCodec.INSTANCE, MessagePackBodyCodec.instance());
        assertEquals(HubProtocol.MESSAGEPACK, new MessagePackBodyCodec().protocol());
        assertEquals(HubProtocol.MESSAGEPACK, codec.protocol());

        Map<String, Object> root = loadWireFCases();
        List<Object> cases = asList(root.get("cases"));

        int binaryCasesChecked = 0;
        int binaryPrefixesChecked = 0;

        for (Object item : cases) {
            Map<String, Object> entry = asMap(item);
            if (!"messagepack".equals(entry.get("variant"))) {
                continue;
            }
            binaryCasesChecked++;
            String caseId = (String) entry.get("caseId");
            String sourceKey = (String) entry.get("sourceKey");
            byte[] unframed = fromHex((String) entry.get("unframedHex"));
            byte[] framed = fromHex((String) entry.get("framedHex"));
            assertEquals(entry.get("unframedSha256"), sha256Hex(unframed), sourceKey);
            assertEquals(entry.get("framedSha256"), sha256Hex(framed), sourceKey);

            WireMessage expected = expectedReferenceMessage(caseId);

            // Decode directly via BodyCodec.read across HEAP, DIRECT, READ_ONLY, and NONZERO_SLICE buffers.
            for (PackTestSupport.BufferKind kind : PackTestSupport.BufferKind.values()) {
                PackTestSupport.GuardedBuffer gb = guarded(unframed, kind);
                BodyReadResult read = codec.read(gb.buffer());
                gb.assertIntact(true);
                BodyReadResult.Decoded decoded = assertInstanceOf(
                        BodyReadResult.Decoded.class, read, sourceKey + " (" + kind + ")");
                assertEquals(expected, decoded.message(), sourceKey + " (" + kind + ")");
            }

            // Encode directly via BodyCodec.write and via WireEncoder.encode matching exact golden bytes.
            BodyWriteResult.Encoded written = assertInstanceOf(
                    BodyWriteResult.Encoded.class,
                    codec.write(expected, WireEncoder.MAX_OUTBOUND_FRAMED_BYTES),
                    sourceKey);
            assertArrayEquals(unframed, written.unframedBytes(), sourceKey);

            WireEncodeResult.Encoded framedEncoded = assertInstanceOf(
                    WireEncodeResult.Encoded.class, WireEncoder.encode(codec, expected), sourceKey);
            assertArrayEquals(framed, framedEncoded.payload().toByteArray(), sourceKey);

            // Every strict prefix [0 .. framed.length - 1] must return NeedMore and consume all offered bytes.
            int expectedPrefixCount = ((Number) entry.get("properPrefixCount")).intValue();
            assertEquals(framed.length, expectedPrefixCount, sourceKey);
            for (int prefixLen = 0; prefixLen < framed.length; prefixLen++) {
                WireDecoder dec = WireDecoder.active(codec, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
                ByteBuffer prefixBuf = ByteBuffer.wrap(framed, 0, prefixLen);
                assertEquals(WireDecodeResult.NeedMore.INSTANCE, dec.feed(prefixBuf, false),
                        sourceKey + " prefix=" + prefixLen);
                assertEquals(0, prefixBuf.remaining(), sourceKey + " prefix=" + prefixLen);
                binaryPrefixesChecked++;
            }

            // Full frame followed by F12 Ping yields exact message, then Ping (except Close which ends decoding).
            byte[] withPing = concat(framed, F12_FRAMED);
            WireDecoder dec = WireDecoder.active(codec, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
            ByteBuffer combined = ByteBuffer.wrap(withPing);
            WireDecodeResult.Message first = assertInstanceOf(
                    WireDecodeResult.Message.class, dec.feed(combined, true), sourceKey);
            assertEquals(expected, first.message(), sourceKey);
            if (expected instanceof WireMessage.Close) {
                assertEquals(F12_FRAMED.length, combined.remaining(), sourceKey + " trailing Ping unread after Close");
            } else {
                WireDecodeResult.Message second = assertInstanceOf(
                        WireDecodeResult.Message.class, dec.feed(combined, true), sourceKey);
                assertEquals(WireMessage.Ping.INSTANCE, second.message(), sourceKey);
                assertEquals(WireDecodeResult.End.INSTANCE, dec.feed(combined, true), sourceKey);
                assertEquals(0, combined.remaining(), sourceKey);
            }
        }

        assertEquals(16, binaryCasesChecked, "Must verify all 16 binary F01..F16 vectors");
        assertEquals(141, binaryPrefixesChecked, "Must verify all 141 binary proper prefixes");
    }

    /**
     * W08: verifies legacy binary arities (5-slot calls, 2-slot Close), bounded trailing fields, unknown future type 99
     * skip-and-continue, nil/empty/preserved invocation IDs, and signed 64-bit Ack/Sequence boundaries.
     *
     * @throws IOException if {@code wire-f-cases.json} cannot be read
     */
    @Test
    void compatibility() throws IOException {
        Map<String, Object> root = loadWireFCases();

        // type99Probes: 02 91 63 followed by 02 91 06 -> Skipped(99), Ping, End.
        List<Object> type99Probes = asList(root.get("type99Probes"));
        int mpType99Checked = 0;
        for (Object item : type99Probes) {
            Map<String, Object> probe = asMap(item);
            if (!"messagepack".equals(probe.get("protocol"))) {
                continue;
            }
            mpType99Checked++;
            byte[] combined = fromHex((String) probe.get("combinedHex"));
            WireDecoder dec = WireDecoder.active(codec, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
            ByteBuffer buf = ByteBuffer.wrap(combined);
            assertEquals(new WireDecodeResult.Skipped(99), dec.feed(buf, true));
            assertEquals(new WireDecodeResult.Message(WireMessage.Ping.INSTANCE), dec.feed(buf, true));
            assertEquals(WireDecodeResult.End.INSTANCE, dec.feed(buf, true));
        }
        assertEquals(1, mpType99Checked);

        // Unknown message type 99 with bounded nested map/array/extension still skips cleanly; type 0 and -1 skip too.
        BodyReadResult skippedComplex = codec.read(ByteBuffer.wrap(
                fromHex("946381a16b91d40102a26f6bc3")));
        assertEquals(new BodyReadResult.Skipped(99), skippedComplex);
        assertEquals(new BodyReadResult.Skipped(0), codec.read(ByteBuffer.wrap(fromHex("9100"))));
        assertEquals(new BodyReadResult.Skipped(-1), codec.read(ByteBuffer.wrap(fromHex("91ff"))));

        // EDGE_MP_PING_TWO_EXTENSION_FIELDS (04 93 06 c3 01) -> Ping ignoring 2 bounded trailing fields.
        // EDGE_MP_LEGACY_FIVE_SLOT_INVOCATION (0c 95 01 80 c0 a4 4563686f 91 a1 61) -> empty streamIds.
        // EDGE_MP_LEGACY_TWO_SLOT_CLOSE (03 92 07 c0) -> Close(empty, false).
        List<Object> edgeProbes = asList(root.get("edgeProbes"));
        int compatEdgeChecked = 0;
        for (Object item : edgeProbes) {
            Map<String, Object> probe = asMap(item);
            String id = (String) probe.get("probeId");
            if (!"messagepack".equals(probe.get("protocol")) || !"execute".equals(probe.get("disposition"))) {
                continue;
            }
            byte[] framed = fromHex((String) probe.get("framedHex"));
            WireDecoder dec = WireDecoder.active(codec, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
            WireDecodeResult.Message decoded = assertInstanceOf(
                    WireDecodeResult.Message.class, dec.feed(ByteBuffer.wrap(framed), true), id);
            switch (id) {
                case "EDGE_MP_PING_TWO_EXTENSION_FIELDS" ->
                        assertEquals(WireMessage.Ping.INSTANCE, decoded.message(), id);
                case "EDGE_MP_LEGACY_FIVE_SLOT_INVOCATION" ->
                        assertEquals(expectedReferenceMessage("F02"), decoded.message(), id);
                case "EDGE_MP_LEGACY_TWO_SLOT_CLOSE" ->
                        assertEquals(new WireMessage.Close(Optional.empty(), false), decoded.message(), id);
                default -> throw new AssertionError("Unexpected executable MessagePack edgeProbe: " + id);
            }
            compatEdgeChecked++;
        }
        assertEquals(3, compatEdgeChecked);

        // Legacy 5-slot StreamInvocation defaults streamIds to empty list.
        BodyReadResult.Decoded legacyStreamInv = assertInstanceOf(
                BodyReadResult.Decoded.class,
                codec.read(ByteBuffer.wrap(fromHex("950480a169a44563686f91a161"))));
        assertEquals(expectedReferenceMessage("F10"), legacyStreamInv.message());

        // Legacy 2-slot Close with error string defaults allowReconnect=false; empty error string preserved as present.
        BodyReadResult.Decoded legacyCloseErr = assertInstanceOf(
                BodyReadResult.Decoded.class, codec.read(ByteBuffer.wrap(fromHex("9207a145"))));
        assertEquals(new WireMessage.Close(Optional.of("E"), false), legacyCloseErr.message());

        BodyReadResult.Decoded closeEmptyErr = assertInstanceOf(
                BodyReadResult.Decoded.class, codec.read(ByteBuffer.wrap(fromHex("9307a0c2"))));
        assertEquals(new WireMessage.Close(Optional.of(""), false), closeEmptyErr.message());

        // Type 1 Invocation empty-string invocationId normalizes to Optional.empty(); leading zeros/spaces preserved.
        BodyReadResult.Decoded emptyIdInv = assertInstanceOf(
                BodyReadResult.Decoded.class,
                codec.read(ByteBuffer.wrap(fromHex("960180a0a44563686f91a16190"))));
        assertEquals(expectedReferenceMessage("F02"), emptyIdInv.message());

        BodyReadResult.Decoded spacedIdInv = assertInstanceOf(
                BodyReadResult.Decoded.class,
                codec.read(ByteBuffer.wrap(fromHex("960180a52030303720a44563686f9090"))));
        WireMessage.Invocation spaced = assertInstanceOf(WireMessage.Invocation.class, spacedIdInv.message());
        assertEquals(Optional.of(" 007 "), spaced.invocationId());

        // Bounded extra trailing fields on StreamItem, CancelInvocation, StreamInvocation, Close, Ack, Sequence.
        assertInstanceOf(BodyReadResult.Decoded.class,
                codec.read(ByteBuffer.wrap(fromHex("950280a169a161c3"))));
        assertInstanceOf(BodyReadResult.Decoded.class,
                codec.read(ByteBuffer.wrap(fromHex("940580a16901"))));
        assertInstanceOf(BodyReadResult.Decoded.class,
                codec.read(ByteBuffer.wrap(fromHex("970480a169a44563686f9090c3"))));
        assertInstanceOf(BodyReadResult.Decoded.class,
                codec.read(ByteBuffer.wrap(fromHex("9407c0c201"))));
        assertInstanceOf(BodyReadResult.Decoded.class,
                codec.read(ByteBuffer.wrap(fromHex("930801c3"))));
        assertInstanceOf(BodyReadResult.Decoded.class,
                codec.read(ByteBuffer.wrap(fromHex("930901c2"))));

        // Ack and Sequence signed 64-bit extrema round-trip cleanly.
        for (long seq : new long[] { Long.MIN_VALUE, -1L, 0L, 1L, 42L, 146L, Long.MAX_VALUE }) {
            WireMessage.Ack ack = new WireMessage.Ack(seq);
            BodyWriteResult.Encoded encAck = assertInstanceOf(BodyWriteResult.Encoded.class, codec.write(ack, 1024));
            assertEquals(new BodyReadResult.Decoded(ack), codec.read(ByteBuffer.wrap(encAck.unframedBytes())));

            WireMessage.Sequence sequence = new WireMessage.Sequence(seq);
            BodyWriteResult.Encoded encSeq = assertInstanceOf(BodyWriteResult.Encoded.class, codec.write(sequence, 1024));
            assertEquals(new BodyReadResult.Decoded(sequence), codec.read(ByteBuffer.wrap(encSeq.unframedBytes())));
        }
    }

    /**
     * W09: verifies strict rejection of malformed envelopes, missing/wrong-type slots, exact Completion arities,
     * trailing root bytes, reserved {@code 0xC1}, non-string/duplicate map keys, invalid UTF-8, empty headers,
     * unsigned 64-bit sequence overflow, and redacted diagnostics.
     *
     * @throws IOException if {@code wire-f-cases.json} cannot be read
     */
    @Test
    void invalidFields() throws IOException {
        // Null / invalid contract arguments throw synchronously.
        assertThrows(NullPointerException.class, () -> codec.read(null));
        assertThrows(NullPointerException.class, () -> codec.write(null, 64));
        assertThrows(IllegalArgumentException.class, () -> codec.write(WireMessage.Ping.INSTANCE, 0));
        assertThrows(IllegalArgumentException.class, () -> codec.write(WireMessage.Ping.INSTANCE, -5));

        // Binary negative/local-policy edgeProbes from wire-f-cases.json.
        Map<String, Object> root = loadWireFCases();
        int rejectedEdgeChecked = 0;
        for (Object item : asList(root.get("edgeProbes"))) {
            Map<String, Object> probe = asMap(item);
            String id = (String) probe.get("probeId");
            if (!"messagepack".equals(probe.get("protocol")) || "execute".equals(probe.get("disposition"))) {
                continue;
            }
            byte[] framed = fromHex((String) probe.get("framedHex"));
            WireDecoder dec = WireDecoder.active(codec, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
            WireDecodeResult.Failure fail = assertInstanceOf(
                    WireDecodeResult.Failure.class, dec.feed(ByteBuffer.wrap(framed), false), id);
            if ("EDGE_MP_REDUNDANT_LENGTH_GROUP".equals(id) || "EDGE_MP_VARINT_OVERFLOW".equals(id)) {
                assertEquals(WireErrorCode.INVALID_VARINT, fail.code(), id);
            } else {
                assertEquals(WireErrorCode.MALFORMED_FRAME, fail.code(), id);
            }
            rejectedEdgeChecked++;
        }
        assertEquals(5, rejectedEdgeChecked);

        // Empty body and non-array roots.
        assertReadFailure(fromHex(""), WireErrorCode.MALFORMED_FRAME, "empty body");
        assertReadFailure(fromHex("06"), WireErrorCode.MALFORMED_FRAME, "int root");
        assertReadFailure(fromHex("80"), WireErrorCode.MALFORMED_FRAME, "map root");
        assertReadFailure(fromHex("c0"), WireErrorCode.MALFORMED_FRAME, "nil root");
        assertReadFailure(fromHex("a161"), WireErrorCode.MALFORMED_FRAME, "str root");
        assertReadFailure(fromHex("90"), WireErrorCode.MALFORMED_FRAME, "empty array root");

        // Exact Completion arity enforcement (no missing or extra slots for kinds 1, 2, 3; no nil error for kind 1).
        assertReadFailure(fromHex("940380a16901"), WireErrorCode.MALFORMED_FRAME, "completion error missing");
        assertReadFailure(fromHex("960380a16901a145c0"), WireErrorCode.MALFORMED_FRAME, "completion error extra slot");
        assertReadFailure(fromHex("950380a16901c0"), WireErrorCode.MALFORMED_FRAME, "completion error nil");
        assertReadFailure(fromHex("950380a16902c0"), WireErrorCode.MALFORMED_FRAME, "completion void extra nil");
        assertReadFailure(fromHex("950380a1690201"), WireErrorCode.MALFORMED_FRAME, "completion void extra int");
        assertReadFailure(fromHex("940380a16903"), WireErrorCode.MALFORMED_FRAME, "completion result missing");
        assertReadFailure(fromHex("960380a16903a161c0"), WireErrorCode.MALFORMED_FRAME, "completion result extra slot");
        assertReadFailure(fromHex("940380a16900"), WireErrorCode.MALFORMED_FRAME, "completion resultKind 0");
        assertReadFailure(fromHex("940380a169ff"), WireErrorCode.MALFORMED_FRAME, "completion resultKind -1");
        assertReadFailure(fromHex("940380a16904"), WireErrorCode.MALFORMED_FRAME, "completion resultKind 4");

        // Trailing root bytes after valid messages (including unknown type 99).
        assertReadFailure(fromHex("910600"), WireErrorCode.MALFORMED_FRAME, "trailing byte after Ping");
        assertReadFailure(fromHex("916300"), WireErrorCode.MALFORMED_FRAME, "trailing byte after type 99");
        assertReadFailure(fromHex("92080100"), WireErrorCode.MALFORMED_FRAME, "trailing byte after Ack");

        // Reserved format byte 0xC1 (NEVER_USED) everywhere.
        assertReadFailure(fromHex("c1"), WireErrorCode.MALFORMED_FRAME, "0xC1 at root");
        assertReadFailure(fromHex("91c1"), WireErrorCode.MALFORMED_FRAME, "0xC1 as messageType");
        assertReadFailure(fromHex("940280a169c1"), WireErrorCode.MALFORMED_FRAME, "0xC1 in StreamItem payload");
        assertReadFailure(fromHex("9206c1"), WireErrorCode.MALFORMED_FRAME, "0xC1 in ignored Ping field");
        assertReadFailure(fromHex("9263c1"), WireErrorCode.MALFORMED_FRAME, "0xC1 in skipped type 99");

        // Duplicate map keys and non-string map keys in headers, payload ObjectValue, and ignored maps.
        assertReadFailure(fromHex("930582a161a131a161a132a169"), WireErrorCode.MALFORMED_FRAME, "dup header key");
        assertReadFailure(fromHex("940280a16982a16101a16102"), WireErrorCode.MALFORMED_FRAME, "dup payload map key");
        assertReadFailure(fromHex("920682a16101a16102"), WireErrorCode.MALFORMED_FRAME, "dup ignored map key");
        assertReadFailure(fromHex("940280a1698101a176"), WireErrorCode.MALFORMED_FRAME, "int key in payload map");
        assertReadFailure(fromHex("940280a16981c40161a176"), WireErrorCode.MALFORMED_FRAME, "bin key in payload map");
        assertReadFailure(fromHex("940280a16981c0a176"), WireErrorCode.MALFORMED_FRAME, "nil key in payload map");
        assertReadFailure(fromHex("9206810102"), WireErrorCode.MALFORMED_FRAME, "int key in ignored map");

        // Invalid UTF-8 (0xFF, overlong NUL 0xC0 0x80, CESU-8 lone surrogate ED A0 80) in strings & ignored strings.
        assertReadFailure(fromHex("940280a169a1ff"), WireErrorCode.INVALID_UTF8, "invalid UTF-8 0xFF in item");
        assertReadFailure(fromHex("940280a169a2c080"), WireErrorCode.INVALID_UTF8, "overlong UTF-8 in item");
        assertReadFailure(fromHex("940280a169a3eda080"), WireErrorCode.INVALID_UTF8, "lone surrogate UTF-8 in item");
        assertReadFailure(fromHex("9206a1ff"), WireErrorCode.INVALID_UTF8, "invalid UTF-8 in ignored Ping field");
        assertReadFailure(fromHex("9263a1ff"), WireErrorCode.INVALID_UTF8, "invalid UTF-8 in type 99 field");
        assertReadFailure(fromHex("940280a16981a1ff01"), WireErrorCode.INVALID_UTF8, "invalid UTF-8 in map key");

        // Header rules: empty key/value rejected on read (MALFORMED_FRAME) and write (SERIALIZATION_FAILED, zero bytes).
        assertReadFailure(fromHex("930581a0a176a169"), WireErrorCode.MALFORMED_FRAME, "empty header key");
        assertReadFailure(fromHex("930581a16ba0a169"), WireErrorCode.MALFORMED_FRAME, "empty header value");
        assertReadFailure(fromHex("930581a16bc0a169"), WireErrorCode.MALFORMED_FRAME, "nil header value");

        BodyWriteResult emptyKeyWrite = codec.write(
                new WireMessage.CancelInvocation(Map.of("", "v"), "i"), 1024);
        assertEquals(WireErrorCode.SERIALIZATION_FAILED,
                assertInstanceOf(BodyWriteResult.Failure.class, emptyKeyWrite).code());

        BodyWriteResult emptyValWrite = codec.write(
                new WireMessage.CancelInvocation(Map.of("k", ""), "i"), 1024);
        assertEquals(WireErrorCode.SERIALIZATION_FAILED,
                assertInstanceOf(BodyWriteResult.Failure.class, emptyValWrite).code());

        // Type 4 StreamInvocation without ID (nil/empty); Type 1 missing/empty target; Close missing error/bad bool.
        assertReadFailure(fromHex("960480c0a44563686f9090"), WireErrorCode.MALFORMED_FRAME, "StreamInvocation nil id");
        assertReadFailure(fromHex("960480a0a44563686f9090"), WireErrorCode.MALFORMED_FRAME, "StreamInvocation empty id");
        assertReadFailure(fromHex("960180a169c09090"), WireErrorCode.MALFORMED_FRAME, "Invocation nil target");
        assertReadFailure(fromHex("960180a169a09090"), WireErrorCode.MALFORMED_FRAME, "Invocation empty target");
        assertReadFailure(fromHex("960180a169a44563686f9091c0"), WireErrorCode.MALFORMED_FRAME, "streamId nil");
        assertReadFailure(fromHex("960180a169a44563686f90c0"), WireErrorCode.MALFORMED_FRAME, "streamIds nil");
        assertReadFailure(fromHex("9107"), WireErrorCode.MALFORMED_FRAME, "Close missing error slot");
        assertReadFailure(fromHex("920701"), WireErrorCode.MALFORMED_FRAME, "Close int error");
        assertReadFailure(fromHex("9307c001"), WireErrorCode.MALFORMED_FRAME, "Close int allowReconnect");

        // Ack/Sequence unsigned 2^63 (9223372036854775808 = cf 8000000000000000), float, str, bool -> MALFORMED_FRAME.
        assertReadFailure(fromHex("9208cf8000000000000000"), WireErrorCode.MALFORMED_FRAME, "Ack uint64 overflow");
        assertReadFailure(fromHex("9209cf8000000000000000"), WireErrorCode.MALFORMED_FRAME, "Sequence uint64 overflow");
        assertReadFailure(fromHex("9208cb3ff0000000000000"), WireErrorCode.MALFORMED_FRAME, "Ack float64");
        assertReadFailure(fromHex("9208a131"), WireErrorCode.MALFORMED_FRAME, "Ack string");
        assertReadFailure(fromHex("9209c3"), WireErrorCode.MALFORMED_FRAME, "Sequence bool");

        // MessageType overflow outside int32 (> Integer.MAX_VALUE).
        assertReadFailure(fromHex("91ce80000000"), WireErrorCode.MALFORMED_FRAME, "messageType uint32 > int32");

        // Diagnostics must NEVER echo peer secret payloads or tokens.
        String secret = "SECRET_TOKEN_XYZ_987654";
        byte[] secretBytes = secret.getBytes(StandardCharsets.UTF_8);
        byte[] badWithSecret = concat(fromHex("920180"), new byte[] { (byte) (0xA0 | secretBytes.length) }, secretBytes);
        BodyReadResult.Failure redacted = assertInstanceOf(
                BodyReadResult.Failure.class, codec.read(ByteBuffer.wrap(badWithSecret)));
        assertFalse(redacted.detail().contains(secret), "Diagnostic detail must never leak peer tokens");
    }

    /**
     * Replays all 126 {@code messagepack_protocol} rows from {@code tests/signalr/vectors/upstream-roster.jsonl},
     * verifying exact counts, round-trips, invalid envelope rejections, scoped binding failures, message sizes,
     * extra data, partial data, and deep nesting handling.
     *
     * @throws IOException if {@code upstream-roster.jsonl} cannot be read
     */
    @Test
    void replayAll126UpstreamMessagePackRows() throws IOException {
        List<Map<String, Object>> rows = loadRosterFamily("messagepack_protocol");
        assertEquals(126, rows.size(), "Expected exactly 126 frozen messagepack_protocol rows");

        int executed = 0;
        for (Map<String, Object> row : rows) {
            String sourceKey = (String) row.get("sourceKey");
            String method = (String) row.get("method");
            String rowName = (String) row.get("rowName");
            String disposition = (String) row.get("disposition");

            switch (method) {
                case "BaseParseMessages+BaseWriteMessages" -> verifyBaseRoundTripRow(sourceKey, rowName, row);
                case "ParseMessages+WriteMessages" -> verifyComplexRoundTripRow(sourceKey, rowName, row);
                case "ParserThrowsForInvalidMessages" -> {
                    byte[] framed = fromHex((String) row.get("framedHex"));
                    WireDecoder dec = WireDecoder.active(codec, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
                    WireDecodeResult.Failure fail = assertInstanceOf(
                            WireDecodeResult.Failure.class, dec.feed(ByteBuffer.wrap(framed), true), sourceKey);
                    assertEquals(WireErrorCode.MALFORMED_FRAME, fail.code(), sourceKey);
                }
                case "GettingArgumentsThrowsIfBindingFailed" -> verifyArgumentBindingRow(sourceKey, disposition, row);
                case "VerifyMessageSize" -> verifyMessageSizeRow(sourceKey, rowName, row);
                case "ParseMessageWithExtraData" -> {
                    byte[] framed = fromHex((String) row.get("framedHex"));
                    WireDecoder dec = WireDecoder.active(codec, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
                    WireDecodeResult.Message msg = assertInstanceOf(
                            WireDecodeResult.Message.class, dec.feed(ByteBuffer.wrap(framed), true), sourceKey);
                    WireMessage.Invocation inv = assertInstanceOf(WireMessage.Invocation.class, msg.message(), sourceKey);
                    assertEquals(Optional.of("xyz"), inv.invocationId(), sourceKey);
                    assertEquals("method", inv.target(), sourceKey);
                    assertTrue(inv.arguments().isEmpty(), sourceKey);
                    assertTrue(inv.streamIds().isEmpty(), sourceKey);
                    assertEquals(WireDecodeResult.End.INSTANCE, dec.feed(ByteBuffer.wrap(new byte[0]), true), sourceKey);
                }
                case "ParserDoesNotConsumePartialData" -> {
                    byte[] framed = fromHex((String) row.get("framedHex"));
                    WireDecoder dec = WireDecoder.active(codec, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
                    ByteBuffer buf = ByteBuffer.wrap(framed);
                    assertEquals(WireDecodeResult.NeedMore.INSTANCE, dec.feed(buf, false), sourceKey);
                    assertEquals(0, buf.remaining(), sourceKey);
                }
                case "SkipResult_WithDeeplyNestedStructure" -> {
                    byte[] unframed100k = buildDeeplyNestedCompletionUnframed(100_000);
                    BodyReadResult.Failure bodyFail = assertInstanceOf(
                            BodyReadResult.Failure.class, codec.read(ByteBuffer.wrap(unframed100k)), sourceKey);
                    assertEquals(WireErrorCode.DEPTH_EXCEEDED, bodyFail.code(), sourceKey);

                    byte[] framed100k = frameBinary(unframed100k);
                    assertEquals(((Number) row.get("framedLength")).intValue(), framed100k.length, sourceKey);
                    WireDecoder defaultDec = WireDecoder.active(codec, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
                    WireDecodeResult.Failure sizeFail = assertInstanceOf(
                            WireDecodeResult.Failure.class, defaultDec.feed(ByteBuffer.wrap(framed100k), false), sourceKey);
                    assertEquals(WireErrorCode.FRAME_TOO_LARGE, sizeFail.code(), sourceKey);
                }
                case "RawResultRoundTripsProperly" -> verifyClientResultRow(sourceKey, rowName, row);
                case "SerializerCanSerializeTypesWithNoDefaultCtor" -> {
                    byte[] unframed = fromHex((String) row.get("unframedHex"));
                    WireMessage.Completion expected = new WireMessage.Completion(
                            Map.of(),
                            "0",
                            new WireMessage.Completion.Outcome.Result(
                                    WireValue.of(new HubValue.Sequence(List.of(new HubValue.Int(BigInteger.valueOf(42)))))));
                    assertEquals(new BodyReadResult.Decoded(expected), codec.read(ByteBuffer.wrap(unframed)), sourceKey);
                    BodyWriteResult.Encoded encoded = assertInstanceOf(
                            BodyWriteResult.Encoded.class, codec.write(expected, 1024), sourceKey);
                    assertArrayEquals(unframed, encoded.unframedBytes(), sourceKey);
                }
                case "UnexpectedClientResultGivesEmptyCompletionMessage" -> {
                    byte[] framed = fromHex((String) row.get("framedHex"));
                    WireDecoder dec = WireDecoder.active(codec, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
                    WireDecodeResult.Message msg = assertInstanceOf(
                            WireDecodeResult.Message.class, dec.feed(ByteBuffer.wrap(framed), true), sourceKey);
                    WireMessage.Completion comp = assertInstanceOf(WireMessage.Completion.class, msg.message(), sourceKey);
                    assertEquals("xyz", comp.invocationId(), sourceKey);
                    assertEquals(
                            new WireMessage.Completion.Outcome.Result(WireValue.of(HubValue.Null.INSTANCE)),
                            comp.outcome(),
                            sourceKey);
                }
                case "WrongTypeForClientResultGivesErrorCompletionMessage" -> {
                    byte[] framed = fromHex((String) row.get("framedHex"));
                    WireDecoder dec = WireDecoder.active(codec, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
                    WireDecodeResult.Message msg = assertInstanceOf(
                            WireDecodeResult.Message.class, dec.feed(ByteBuffer.wrap(framed), true), sourceKey);
                    WireMessage.Completion comp = assertInstanceOf(WireMessage.Completion.class, msg.message(), sourceKey);
                    WireMessage.Completion.Outcome.Result res = assertInstanceOf(
                            WireMessage.Completion.Outcome.Result.class, comp.outcome(), sourceKey);
                    assertThrows(IllegalArgumentException.class, () -> HubCodecs.int32().decode(res.value().toHubValue()));
                }
                case "WriteAndParseDateTimeConvertsToUTC", "WriteAndParseDateTimeOffset" ->
                        verifyTimestampRow(sourceKey, row);
                default -> throw new AssertionError("Unhandled messagepack_protocol method: " + method + " (" + sourceKey + ")");
            }
            executed++;
        }
        assertEquals(126, executed, "Every single one of the 126 messagepack_protocol rows must execute");
    }

    /**
     * Checks the four Microsoft timestamp layouts. An unsupported extension fails only the current result,
     * including when it is nested beside an offset. Explicit ISO text remains an ordinary application value.
     *
     * @param sourceKey upstream case identifier used for diagnostics
     * @param row frozen DateTime or DateTimeOffset variant and options
     */
    private void verifyTimestampRow(String sourceKey, Map<String, Object> row) {
        String variant = (String) row.get("variant");
        Map<String, Object> options = asMap(row.get("options"));
        // MessagePackHubProtocol 11.0.1, 2018-04-09 midnight, with the Local fixture captured in Asia/Shanghai.
        record Timestamp(String framedHex, String suffix) {}
        Timestamp fixture = switch (variant) {
            case "Utc" -> new Timestamp("0e950380a378797a03d6ff5acaad00", "Z");
            case "Unspecified" -> new Timestamp("0e950380a378797a03d6ff5acaad00", "");
            case "Local" -> new Timestamp("0e950380a378797a03d6ff5aca3c80", "+08:00");
            case "offset+10h" -> new Timestamp("12950380a378797a0392d6ff5acaad00cd0258", "+10:00");
            default -> throw new AssertionError(sourceKey);
        };
        if ("offset+10h".equals(variant)) {
            assertEquals(10L, options.get("offsetHours"), sourceKey);
        } else {
            assertEquals(variant, options.get("dateTimeKind"), sourceKey);
        }
        byte[] completion = fromHex(fixture.framedHex());
        ByteBuffer input = ByteBuffer.wrap(concat(completion, F12_FRAMED));
        WireDecoder decoder = WireDecoder.active(codec, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
        WireDecodeResult.Message message = assertInstanceOf(WireDecodeResult.Message.class, decoder.feed(input, true), sourceKey);
        WireMessage.Completion result = assertInstanceOf(WireMessage.Completion.class, message.message(), sourceKey);
        assertEquals("xyz", result.invocationId(), sourceKey);
        assertFalse(assertInstanceOf(WireMessage.Completion.Outcome.Result.class, result.outcome(), sourceKey)
                .value().isBindable(), sourceKey);
        assertEquals(completion.length, input.position(), sourceKey);
        assertEquals(new WireDecodeResult.Message(WireMessage.Ping.INSTANCE), decoder.feed(input, true), sourceKey);
        assertEquals(WireDecodeResult.End.INSTANCE, decoder.feed(input, true), sourceKey);

        WireMessage.Completion text = new WireMessage.Completion(Map.of(), "xyz",
                new WireMessage.Completion.Outcome.Result(
                        WireValue.of(new HubValue.Text("2018-04-09T00:00:00" + fixture.suffix()))));
        BodyWriteResult.Encoded encoded = assertInstanceOf(BodyWriteResult.Encoded.class, codec.write(text, 1024), sourceKey);
        assertEquals(new BodyReadResult.Decoded(text), codec.read(ByteBuffer.wrap(encoded.unframedBytes())), sourceKey);
    }

    /**
     * Verifies one of the 33 {@code BaseTestData} round-trip vectors, accounting for float32-to-float64 canonical write
     * widening specified in SR-WIRE.
     *
     * @param sourceKey upstream vector identifier
     * @param rowName data row name
     * @param row parsed JSONL row
     */
    private void verifyBaseRoundTripRow(String sourceKey, String rowName, Map<String, Object> row) {
        byte[] framed = fromHex((String) row.get("framedHex"));
        byte[] unframed = fromHex((String) row.get("unframedHex"));

        WireDecoder dec = WireDecoder.active(codec, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
        ByteBuffer buf = ByteBuffer.wrap(framed);
        WireDecodeResult.Message msgRes = assertInstanceOf(WireDecodeResult.Message.class, dec.feed(buf, true), sourceKey);
        WireMessage decoded = msgRes.message();
        assertEquals(0, buf.remaining(), sourceKey);
        if (!(decoded instanceof WireMessage.Close)) {
            assertEquals(WireDecodeResult.End.INSTANCE, dec.feed(buf, true), sourceKey);
        }
        WireEncodeResult.Encoded reEncoded = assertInstanceOf(
                WireEncodeResult.Encoded.class, WireEncoder.encode(codec, decoded), sourceKey);

        if (rowName.contains("Float")) {
            // Upstream uses float32 (42.0f -> ca 42280000); SR-WIRE specifies writing float64 (cb 4045000000000000).
            WireDecoder dec2 = WireDecoder.active(codec, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
            WireDecodeResult.Message msg2 = assertInstanceOf(
                    WireDecodeResult.Message.class,
                    dec2.feed(reEncoded.payload().asReadOnlyBuffer(), true),
                    sourceKey);
            assertEquals(decoded, msg2.message(), sourceKey);
            if (decoded instanceof WireMessage.StreamItem si) {
                HubValue.Decimal decVal = assertInstanceOf(HubValue.Decimal.class, si.item().toHubValue());
                assertEquals(0, BigDecimal.valueOf(42.0).compareTo(decVal.value()), sourceKey);
            } else if (decoded instanceof WireMessage.Completion comp) {
                WireMessage.Completion.Outcome.Result res = assertInstanceOf(
                        WireMessage.Completion.Outcome.Result.class, comp.outcome());
                HubValue.Decimal decVal = assertInstanceOf(HubValue.Decimal.class, res.value().toHubValue());
                assertEquals(0, BigDecimal.valueOf(42.0).compareTo(decVal.value()), sourceKey);
            }
        } else {
            assertArrayEquals(framed, reEncoded.payload().toByteArray(), sourceKey);
            BodyWriteResult.Encoded bodyEnc = assertInstanceOf(
                    BodyWriteResult.Encoded.class, codec.write(decoded, 65_536), sourceKey);
            assertArrayEquals(unframed, bodyEnc.unframedBytes(), sourceKey);
        }
    }

    /**
     * Verifies one of the 20 {@code TestData} complex/enum/null vectors.
     *
     * @param sourceKey upstream vector identifier
     * @param rowName data row name
     * @param row parsed JSONL row
     */
    private void verifyComplexRoundTripRow(String sourceKey, String rowName, Map<String, Object> row) {
        byte[] framed = fromHex((String) row.get("framedHex"));
        WireDecoder dec = WireDecoder.active(codec, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
        ByteBuffer buf = ByteBuffer.wrap(framed);
        WireDecodeResult.Message msgRes = assertInstanceOf(WireDecodeResult.Message.class, dec.feed(buf, true), sourceKey);
        WireMessage decoded = msgRes.message();
        assertEquals(0, buf.remaining(), sourceKey);
        if (!(decoded instanceof WireMessage.Close)) {
            assertEquals(WireDecodeResult.End.INSTANCE, dec.feed(buf, true), sourceKey);
        }
        if (rowName.contains("CustomObject")) {
            // CustomObject embeds MessagePack Timestamp fixext4(-1, ...), which decodes cleanly as Unbindable
            // while preserving full envelope framing alignment.
            assertTrue(containsUnbindable(decoded), sourceKey + " expected Unbindable due to Timestamp ext");
            BodyWriteResult writeFail = codec.write(decoded, 65_536);
            assertEquals(WireErrorCode.SERIALIZATION_FAILED,
                    assertInstanceOf(BodyWriteResult.Failure.class, writeFail, sourceKey).code(),
                    sourceKey);
        } else {
            WireEncodeResult.Encoded reEncoded = assertInstanceOf(
                    WireEncodeResult.Encoded.class, WireEncoder.encode(codec, decoded), sourceKey);
            assertArrayEquals(framed, reEncoded.payload().toByteArray(), sourceKey);
        }
    }

    /**
     * Verifies one of the 10 {@code ArgumentBindingErrors} rows, separating missing/non-array envelopes from valid
     * envelopes that fail scoped argument binding.
     *
     * @param sourceKey upstream vector identifier
     * @param disposition roster disposition ({@code "local-policy"} or {@code "negative"})
     * @param row parsed JSONL row
     */
    private void verifyArgumentBindingRow(String sourceKey, String disposition, Map<String, Object> row) {
        byte[] framed = fromHex((String) row.get("framedHex"));
        WireDecoder dec = WireDecoder.active(codec, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
        WireDecodeResult step = dec.feed(ByteBuffer.wrap(framed), true);

        if ("local-policy".equals(disposition)) {
            WireDecodeResult.Failure fail = assertInstanceOf(WireDecodeResult.Failure.class, step, sourceKey);
            assertEquals(WireErrorCode.MALFORMED_FRAME, fail.code(), sourceKey);
            return;
        }

        WireDecodeResult.Message decoded = assertInstanceOf(WireDecodeResult.Message.class, step, sourceKey);
        List<WireValue> args;
        List<String> streams;
        if (decoded.message() instanceof WireMessage.Invocation inv) {
            args = inv.arguments();
            streams = inv.streamIds();
        } else if (decoded.message() instanceof WireMessage.StreamInvocation sinv) {
            args = sinv.arguments();
            streams = sinv.streamIds();
        } else {
            throw new AssertionError("Expected Invocation or StreamInvocation for " + sourceKey);
        }

        List<HubValue> hubArgs = new ArrayList<>(args.size());
        for (WireValue wv : args) {
            hubArgs.add(wv.toHubValue());
        }
        ArgumentCursor cursor = new ArgumentCursor(
                hubArgs, streams, PackTestSupport.recordingUploadFactory(null));
        assertThrows(IllegalArgumentException.class, () -> cursor.bind(a -> a.next(HubCodecs.text())), sourceKey);
    }

    /**
     * Verifies one of the 14 {@code MessageSizeData} rows by encoding the matching {@link WireMessage} and asserting
     * exact framed byte length.
     *
     * @param sourceKey upstream vector identifier
     * @param rowName message size test case name
     * @param row parsed JSONL row
     */
    private void verifyMessageSizeRow(String sourceKey, String rowName, Map<String, Object> row) {
        int expectedSize = ((Number) row.get("framedLength")).intValue();
        WireValue one = WireValue.of(new HubValue.Int(BigInteger.ONE));
        WireMessage msg = switch (rowName) {
            case "InvocationMessage_WithoutInvocationId" ->
                    new WireMessage.Invocation(Map.of(), Optional.empty(), "Target", List.of(one), List.of());
            case "InvocationMessage_WithInvocationId" ->
                    new WireMessage.Invocation(Map.of(), Optional.of("1"), "Target", List.of(one), List.of());
            case "InvocationMessage_WithInvocationIdAndStreamId" ->
                    new WireMessage.Invocation(Map.of(), Optional.of("1"), "Target", List.of(one), List.of("2"));
            case "CloseMessage_Empty" -> new WireMessage.Close(Optional.empty(), false);
            case "CloseMessage_WithError" -> new WireMessage.Close(Optional.of("error"), false);
            case "StreamItemMessage_WithNullItem" ->
                    new WireMessage.StreamItem(Map.of(), "1", WireValue.of(HubValue.Null.INSTANCE));
            case "StreamItemMessage_WithItem" -> new WireMessage.StreamItem(Map.of(), "1", one);
            case "CompletionMessage_Empty" ->
                    new WireMessage.Completion(Map.of(), "1", WireMessage.Completion.Outcome.VoidResult.INSTANCE);
            case "CompletionMessage_WithResult" ->
                    new WireMessage.Completion(Map.of(), "1", new WireMessage.Completion.Outcome.Result(one));
            case "CompletionMessage_WithError" ->
                    new WireMessage.Completion(Map.of(), "1", new WireMessage.Completion.Outcome.Error("error"));
            case "StreamInvocationMessage" ->
                    new WireMessage.StreamInvocation(Map.of(), "1", "target", List.of(), List.of());
            case "StreamInvocationMessage_WithStreamId" ->
                    new WireMessage.StreamInvocation(Map.of(), "1", "target", List.of(), List.of("2"));
            case "CancelInvocationMessage" -> new WireMessage.CancelInvocation(Map.of(), "1");
            case "PingMessage" -> WireMessage.Ping.INSTANCE;
            default -> throw new AssertionError("Unknown MessageSizeData row: " + rowName);
        };
        WireEncodeResult.Encoded encoded = assertInstanceOf(
                WireEncodeResult.Encoded.class, WireEncoder.encode(codec, msg), sourceKey);
        assertEquals(expectedSize, encoded.payload().length(), sourceKey);
    }

    /**
     * Verifies one of the 3 {@code ClientResultData} rows.
     *
     * @param sourceKey upstream vector identifier
     * @param rowName row name
     * @param row parsed JSONL row
     */
    private void verifyClientResultRow(String sourceKey, String rowName, Map<String, Object> row) {
        byte[] framed = fromHex((String) row.get("framedHex"));
        WireDecoder dec = WireDecoder.active(codec, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
        WireDecodeResult.Message msgRes = assertInstanceOf(
                WireDecodeResult.Message.class, dec.feed(ByteBuffer.wrap(framed), true), sourceKey);
        WireMessage.Completion comp = assertInstanceOf(WireMessage.Completion.class, msgRes.message(), sourceKey);
        WireMessage.Completion.Outcome.Result res = assertInstanceOf(
                WireMessage.Completion.Outcome.Result.class, comp.outcome(), sourceKey);
        if ("ComplexResult".equals(rowName)) {
            assertFalse(res.value().isBindable(), sourceKey);
        } else {
            WireEncodeResult.Encoded reEncoded = assertInstanceOf(
                    WireEncodeResult.Encoded.class, WireEncoder.encode(codec, comp), sourceKey);
            assertArrayEquals(framed, reEncoded.payload().toByteArray(), sourceKey);
        }
    }

    /**
     * Returns whether any payload slot inside {@code message} is a {@link WireValue.Unbindable}.
     *
     * @param message decoded wire message
     * @return {@code true} if any payload is unbindable
     */
    private static boolean containsUnbindable(WireMessage message) {
        return switch (message) {
            case WireMessage.Invocation inv -> inv.arguments().stream().anyMatch(v -> !v.isBindable());
            case WireMessage.StreamInvocation sinv -> sinv.arguments().stream().anyMatch(v -> !v.isBindable());
            case WireMessage.StreamItem si -> !si.item().isBindable();
            case WireMessage.Completion comp -> comp.outcome() instanceof WireMessage.Completion.Outcome.Result r
                    && !r.value().isBindable();
            default -> false;
        };
    }

    /**
     * Asserts that decoding {@code unframed} fails with {@code expectedCode}.
     *
     * @param unframed unframed MessagePack body bytes
     * @param expectedCode expected error classification
     * @param label assertion context label
     */
    private void assertReadFailure(byte[] unframed, WireErrorCode expectedCode, String label) {
        BodyReadResult result = codec.read(ByteBuffer.wrap(unframed));
        BodyReadResult.Failure failure = assertInstanceOf(BodyReadResult.Failure.class, result, label);
        assertEquals(expectedCode, failure.code(), label + " (got detail: " + failure.detail() + ")");
    }
}
