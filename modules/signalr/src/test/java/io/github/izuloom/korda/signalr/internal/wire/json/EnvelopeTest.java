package io.github.izuloom.korda.signalr.internal.wire.json;

import static io.github.izuloom.korda.signalr.internal.wire.json.JsonTestSupport.F12_JSON_FRAMED;
import static io.github.izuloom.korda.signalr.internal.wire.json.JsonTestSupport.appendRs;
import static io.github.izuloom.korda.signalr.internal.wire.json.JsonTestSupport.asList;
import static io.github.izuloom.korda.signalr.internal.wire.json.JsonTestSupport.asMap;
import static io.github.izuloom.korda.signalr.internal.wire.json.JsonTestSupport.buildReferenceMessage;
import static io.github.izuloom.korda.signalr.internal.wire.json.JsonTestSupport.concat;
import static io.github.izuloom.korda.signalr.internal.wire.json.JsonTestSupport.fromHex;
import static io.github.izuloom.korda.signalr.internal.wire.json.JsonTestSupport.guarded;
import static io.github.izuloom.korda.signalr.internal.wire.json.JsonTestSupport.loadFamilyRows;
import static io.github.izuloom.korda.signalr.internal.wire.json.JsonTestSupport.loadWireFCases;
import static io.github.izuloom.korda.signalr.internal.wire.json.JsonTestSupport.sha256Hex;
import static io.github.izuloom.korda.signalr.internal.wire.json.JsonTestSupport.utf8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.signalr.HubCodecs;
import io.github.izuloom.korda.signalr.HubValue;
import io.github.izuloom.korda.signalr.internal.binding.TargetRegistration;
import io.github.izuloom.korda.signalr.internal.binding.UploadStreamFactory;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

/**
 * Verifies SR-WIRE W07, W08, W09, all 16 JSON F01..F16 reference vectors, all 666 JSON proper prefixes,
 * {@code type99Probes}, JSON {@code edgeProbes}, and all 146 frozen {@code json_protocol} rows from
 * {@code tests/signalr/vectors/upstream-roster.jsonl}.
 */
final class EnvelopeTest {

    private static final JsonBodyCodec CODEC = JsonBodyCodec.instance();

    /**
     * W07: Verifies exact byte-for-byte read and write of all 16 JSON F01..F16 reference vectors, all 666 JSON
     * proper prefixes returning {@code NeedMore}, appended F12 Ping multi-frame boundaries, and non-mutating buffer
     * access across heap, direct, read-only, and nonzero-position slices.
     *
     * @throws IOException if {@code tests/signalr/vectors/wire-f-cases.json} cannot be read
     */
    @Test
    void referenceVectors() throws IOException {
        assertEquals(HubProtocol.JSON, CODEC.protocol());
        assertSame(JsonBodyCodec.INSTANCE, JsonBodyCodec.instance());
        assertEquals(HubProtocol.JSON, new JsonBodyCodec().protocol());

        Map<String, Object> root = loadWireFCases();
        List<Object> cases = asList(root.get("cases"));

        int jsonCasesChecked = 0;
        int jsonPrefixesChecked = 0;

        for (Object item : cases) {
            Map<String, Object> c = asMap(item);
            if (!"json".equals(c.get("variant"))) {
                continue;
            }
            jsonCasesChecked++;
            String caseId = (String) c.get("caseId");
            String sourceKey = (String) c.get("sourceKey");
            byte[] unframed = fromHex((String) c.get("unframedHex"));
            byte[] framed = fromHex((String) c.get("framedHex"));
            String expectedUnframedSha = (String) c.get("unframedSha256");
            String expectedFramedSha = (String) c.get("framedSha256");
            WireMessage expected = buildReferenceMessage(caseId);

            // 1. Direct JsonBodyCodec.read across all 4 buffer layouts without mutating caller buffers.
            for (JsonTestSupport.BufferKind kind : JsonTestSupport.BufferKind.values()) {
                JsonTestSupport.GuardedBuffer gb = guarded(unframed, kind);
                BodyReadResult readResult = CODEC.read(gb.buffer());
                gb.assertUnchanged();
                BodyReadResult.Decoded decoded = assertInstanceOf(BodyReadResult.Decoded.class, readResult, sourceKey);
                assertEquals(expected, decoded.message(), sourceKey);
            }

            // 2. Direct JsonBodyCodec.write matches exact unframed bytes & SHA-256.
            BodyWriteResult writeResult = CODEC.write(expected, WireEncoder.MAX_OUTBOUND_FRAMED_BYTES - 1);
            BodyWriteResult.Encoded encodedBody = assertInstanceOf(BodyWriteResult.Encoded.class, writeResult, sourceKey);
            assertArrayEquals(unframed, encodedBody.unframedBytes(), sourceKey);
            assertEquals(expectedUnframedSha, sha256Hex(encodedBody.unframedBytes()), sourceKey);

            // 3. Framed WireEncoder.encode matches exact framed bytes & SHA-256.
            WireEncodeResult wireEnc = WireEncoder.encode(CODEC, expected);
            WireEncodeResult.Encoded wireEncoded = assertInstanceOf(WireEncodeResult.Encoded.class, wireEnc, sourceKey);
            assertArrayEquals(framed, wireEncoded.payload().toByteArray(), sourceKey);
            assertEquals(expectedFramedSha, sha256Hex(wireEncoded.payload().toByteArray()), sourceKey);

            // 4. Every proper prefix [0 .. framed.length - 1] returns NeedMore consuming all offered bytes.
            for (int prefixLen = 0; prefixLen < framed.length; prefixLen++) {
                WireDecoder dec = WireDecoder.active(CODEC, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
                ByteBuffer prefixBuf = ByteBuffer.wrap(framed, 0, prefixLen);
                assertEquals(WireDecodeResult.NeedMore.INSTANCE, dec.feed(prefixBuf, false),
                        sourceKey + " prefix " + prefixLen);
                assertEquals(0, prefixBuf.remaining(), sourceKey + " prefix " + prefixLen);
                if (prefixLen > 0) {
                    WireDecodeResult.Failure trunc = assertInstanceOf(
                            WireDecodeResult.Failure.class, dec.feed(ByteBuffer.allocate(0), true),
                            sourceKey + " EOF prefix " + prefixLen);
                    assertEquals(WireErrorCode.TRUNCATED, trunc.code(), sourceKey);
                } else {
                    assertEquals(WireDecodeResult.End.INSTANCE, dec.feed(ByteBuffer.allocate(0), true), sourceKey);
                }
                jsonPrefixesChecked++;
            }

            // 5. Full frame concatenated with F12 Ping: decode message, then Ping (except Close which terminates decoder).
            byte[] combined = concat(framed, F12_JSON_FRAMED);
            WireDecoder dec = WireDecoder.active(CODEC, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
            ByteBuffer buf = ByteBuffer.wrap(combined);
            WireDecodeResult.Message first = assertInstanceOf(WireDecodeResult.Message.class, dec.feed(buf, true), sourceKey);
            assertEquals(expected, first.message(), sourceKey);
            if (expected instanceof WireMessage.Close) {
                // SR-WIRE: WireDecoder stops immediately after Close and leaves trailing bytes unread.
                assertEquals(F12_JSON_FRAMED.length, buf.remaining(), sourceKey);
            } else {
                WireDecodeResult.Message second = assertInstanceOf(
                        WireDecodeResult.Message.class, dec.feed(buf, true), sourceKey);
                assertEquals(WireMessage.Ping.INSTANCE, second.message(), sourceKey);
                assertEquals(WireDecodeResult.End.INSTANCE, dec.feed(buf, true), sourceKey);
                assertEquals(0, buf.remaining(), sourceKey);
            }
        }

        assertEquals(16, jsonCasesChecked, "Expected exactly 16 JSON F01..F16 reference vectors");
        assertEquals(666, jsonPrefixesChecked, "Expected exactly 666 JSON proper prefixes");
    }

    /**
     * W08: Verifies compatibility rules: arbitrary JSON field order, escaped property names, empty vs absent
     * optional arrays/headers, bounded unknown properties, unknown future integer message types ({@code type99Probes}
     * and extrema) skipped cleanly before F12 Ping, type-1 empty-string {@code invocationId} normalization, and
     * {@code Close} option defaults.
     *
     * @throws IOException if frozen vector files cannot be read
     */
    @Test
    void compatibility() throws IOException {
        // Out-of-order fields: arguments before target, type last, headers last.
        byte[] reorderedInv = utf8(
                "{\"arguments\":[1,\"Foo\"],\"streamIds\":[],\"target\":\"Target\","
                        + "\"invocationId\":\"123\",\"headers\":{\"A\":\"1\",\"Empty\":\"\"},\"type\":1}");
        BodyReadResult.Decoded invDec = assertInstanceOf(
                BodyReadResult.Decoded.class, CODEC.read(ByteBuffer.wrap(reorderedInv)));
        WireMessage.Invocation inv = assertInstanceOf(WireMessage.Invocation.class, invDec.message());
        assertEquals(Optional.of("123"), inv.invocationId());
        assertEquals("Target", inv.target());
        assertEquals(List.of(WireValue.of(new HubValue.Int(BigInteger.ONE)), WireValue.of(new HubValue.Text("Foo"))),
                inv.arguments());
        assertEquals(List.of(), inv.streamIds());
        assertEquals(Map.of("A", "1", "Empty", ""), inv.headers());

        // Empty streamIds and empty headers are omitted when writing JSON.
        WireMessage.Invocation emptyOptInv = new WireMessage.Invocation(
                Map.of(), Optional.empty(), "Echo", List.of(), List.of());
        BodyWriteResult.Encoded emptyOptEnc = assertInstanceOf(
                BodyWriteResult.Encoded.class, CODEC.write(emptyOptInv, 1024));
        assertEquals("{\"type\":1,\"target\":\"Echo\",\"arguments\":[]}",
                new String(emptyOptEnc.unframedBytes(), StandardCharsets.UTF_8));

        // Escaped known property name ("\u0074ype" == "type").
        BodyReadResult.Decoded escapedType = assertInstanceOf(
                BodyReadResult.Decoded.class, CODEC.read(ByteBuffer.wrap(utf8("{\"\\u0074ype\":6}"))));
        assertEquals(WireMessage.Ping.INSTANCE, escapedType.message());

        // Bounded ignored extension properties on known types leave known fields intact.
        byte[] withExtra = utf8(
                "{\"type\":1,\"target\":\"Echo\",\"arguments\":[\"a\"],"
                        + "\"futureObj\":{\"nested\":[1,2.5,true,null,\"ok\"]},\"futureNum\":42}");
        BodyReadResult.Decoded extraDec = assertInstanceOf(
                BodyReadResult.Decoded.class, CODEC.read(ByteBuffer.wrap(withExtra)));
        assertEquals(buildReferenceMessage("F01").type(), extraDec.message().type());
        WireMessage.Invocation extraInv = assertInstanceOf(WireMessage.Invocation.class, extraDec.message());
        assertEquals(Optional.empty(), extraInv.invocationId());
        assertEquals("Echo", extraInv.target());

        // type99Probes from wire-f-cases.json: Skipped(99) followed by Ping + clean End.
        Map<String, Object> root = loadWireFCases();
        List<Object> type99Probes = asList(root.get("type99Probes"));
        int jsonType99Count = 0;
        for (Object item : type99Probes) {
            Map<String, Object> probe = asMap(item);
            if (!"json".equals(probe.get("protocol"))) {
                continue;
            }
            jsonType99Count++;
            byte[] combined = fromHex((String) probe.get("combinedHex"));
            WireDecoder dec = WireDecoder.active(CODEC, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
            ByteBuffer buf = ByteBuffer.wrap(combined);
            assertEquals(new WireDecodeResult.Skipped(99), dec.feed(buf, true));
            assertEquals(new WireDecodeResult.Message(WireMessage.Ping.INSTANCE), dec.feed(buf, true));
            assertEquals(WireDecodeResult.End.INSTANCE, dec.feed(buf, true));
        }
        assertEquals(1, jsonType99Count);

        // Additional future/unknown signed 32-bit message types with bounded payloads yield Skipped(type).
        for (int unknownType : new int[] { 0, -1, 10, 99, Integer.MAX_VALUE, Integer.MIN_VALUE }) {
            byte[] payload = utf8("{\"extra\":{\"a\":[1,2,3]},\"type\":" + unknownType + "}");
            BodyReadResult.Skipped skipped = assertInstanceOf(
                    BodyReadResult.Skipped.class, CODEC.read(ByteBuffer.wrap(payload)));
            assertEquals(unknownType, skipped.type());
        }

        // EDGE_JSON_INVOCATION_EMPTY_ID: type 1 with "" invocationId normalizes to Optional.empty().
        List<Object> edgeProbes = asList(root.get("edgeProbes"));
        int jsonEdgeChecked = 0;
        for (Object item : edgeProbes) {
            Map<String, Object> probe = asMap(item);
            if (!"json".equals(probe.get("protocol"))) {
                continue;
            }
            String probeId = (String) probe.get("probeId");
            byte[] framed = fromHex((String) probe.get("framedHex"));
            WireDecoder dec = WireDecoder.active(CODEC, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
            if ("EDGE_JSON_INVOCATION_EMPTY_ID".equals(probeId)) {
                WireDecodeResult.Message msg = assertInstanceOf(
                        WireDecodeResult.Message.class, dec.feed(ByteBuffer.wrap(framed), true), probeId);
                assertEquals(buildReferenceMessage("F02"), msg.message(), probeId);
            } else {
                WireDecodeResult.Failure fail = assertInstanceOf(
                        WireDecodeResult.Failure.class, dec.feed(ByteBuffer.wrap(framed), true), probeId);
                assertEquals(WireErrorCode.MALFORMED_FRAME, fail.code(), probeId);
            }
            jsonEdgeChecked++;
        }
        assertEquals(6, jsonEdgeChecked, "Expected exactly 6 JSON edgeProbes in wire-f-cases.json");

        // Close with allowReconnect=false omits allowReconnect on output; empty error "" is preserved.
        WireMessage.Close closeEmptyErr = new WireMessage.Close(Optional.of(""), false);
        BodyWriteResult.Encoded closeEnc = assertInstanceOf(
                BodyWriteResult.Encoded.class, CODEC.write(closeEmptyErr, 1024));
        assertEquals("{\"type\":7,\"error\":\"\"}", new String(closeEnc.unframedBytes(), StandardCharsets.UTF_8));
        BodyReadResult.Decoded closeDec = assertInstanceOf(
                BodyReadResult.Decoded.class, CODEC.read(ByteBuffer.wrap(closeEnc.unframedBytes())));
        assertEquals(closeEmptyErr, closeDec.message());

        // Explicit allowReconnect=false on input decodes cleanly.
        BodyReadResult.Decoded closeFalseDec = assertInstanceOf(
                BodyReadResult.Decoded.class,
                CODEC.read(ByteBuffer.wrap(utf8("{\"type\":7,\"allowReconnect\":false}"))));
        assertEquals(new WireMessage.Close(Optional.empty(), false), closeFalseDec.message());

        // Leading/trailing JSON whitespace around single root object is valid.
        BodyReadResult.Decoded padded = assertInstanceOf(
                BodyReadResult.Decoded.class,
                CODEC.read(ByteBuffer.wrap(utf8(" \t\r\n{\"type\":6}\r\n\t "))));
        assertEquals(WireMessage.Ping.INSTANCE, padded.message());
    }

    /**
     * W09: Verifies rejection of missing required fields, wrong token types, duplicate literal and escaped keys,
     * illegal headers, integer/long overflow, empty mandatory IDs, missing {@code item}, simultaneous {@code error}
     * and {@code result}, non-object roots, trailing roots, strict JSON syntax violations, invalid UTF-8/BOM,
     * unpaired escaped surrogates, and non-leaking diagnostics.
     */
    @Test
    void invalidFields() {
        assertThrows(NullPointerException.class, () -> CODEC.read(null));
        assertThrows(NullPointerException.class, () -> CODEC.write(null, 1024));
        assertThrows(IllegalArgumentException.class, () -> CODEC.write(WireMessage.Ping.INSTANCE, -1));

        List<String> malformedBodies = List.of(
                "",
                "   \t\r\n  ",
                "null",
                "42",
                "\"foo\"",
                "[42]",
                "true",
                "{}",
                "{\"Type\":6}",
                "{\"type\":null}",
                "{\"type\":\"1\"}",
                "{\"type\":1.0}",
                "{\"type\":1e0}",
                "{\"type\":true}",
                "{\"type\":2147483648}",
                "{\"type\":-2147483649}",
                // Duplicate keys (literal and escaped) in envelope, headers, arguments object, and ignored object
                "{\"type\":6,\"type\":6}",
                "{\"type\":6,\"\\u0074ype\":6}",
                "{\"type\":6,\"x\":1,\"\\u0078\":2}",
                "{\"type\":6,\"ignored\":{\"k\":1,\"\\u006b\":2}}",
                "{\"type\":1,\"target\":\"M\",\"arguments\":[{\"a\":1,\"\\u0061\":2}]}",
                "{\"type\":1,\"headers\":{\"h\":\"1\",\"\\u0068\":\"2\"},\"target\":\"M\",\"arguments\":[]}",
                // Multiple roots and trailing garbage
                "{\"type\":6}{}",
                "{\"type\":6} 123",
                "{\"type\":6},",
                "{\"type\":6",
                // Type 1 invalid/missing fields
                "{\"type\":1}",
                "{\"type\":1,\"target\":\"M\"}",
                "{\"type\":1,\"arguments\":[]}",
                "{\"type\":1,\"target\":\"\",\"arguments\":[]}",
                "{\"type\":1,\"target\":42,\"arguments\":[]}",
                "{\"type\":1,\"target\":null,\"arguments\":[]}",
                "{\"type\":1,\"target\":\"M\",\"arguments\":{}}",
                "{\"type\":1,\"target\":\"M\",\"arguments\":null}",
                "{\"type\":1,\"invocationId\":null,\"target\":\"M\",\"arguments\":[]}",
                "{\"type\":1,\"invocationId\":123,\"target\":\"M\",\"arguments\":[]}",
                "{\"type\":1,\"target\":\"M\",\"arguments\":[],\"streamIds\":{}}",
                "{\"type\":1,\"target\":\"M\",\"arguments\":[],\"streamIds\":[null]}",
                "{\"type\":1,\"target\":\"M\",\"arguments\":[],\"streamIds\":[\"\"]}",
                "{\"type\":1,\"target\":\"M\",\"arguments\":[],\"streamIds\":[1]}",
                // Headers invalid
                "{\"type\":1,\"headers\":[],\"target\":\"M\",\"arguments\":[]}",
                "{\"type\":1,\"headers\":null,\"target\":\"M\",\"arguments\":[]}",
                "{\"type\":1,\"headers\":{\"k\":null},\"target\":\"M\",\"arguments\":[]}",
                "{\"type\":1,\"headers\":{\"k\":1},\"target\":\"M\",\"arguments\":[]}",
                "{\"type\":1,\"headers\":{\"k\":true},\"target\":\"M\",\"arguments\":[]}",
                "{\"type\":1,\"headers\":{\"k\":[]},\"target\":\"M\",\"arguments\":[]}",
                "{\"type\":1,\"headers\":{\"k\":{}},\"target\":\"M\",\"arguments\":[]}",
                // Type 2 invalid/missing fields
                "{\"type\":2}",
                "{\"type\":2,\"invocationId\":\"i\"}",
                "{\"type\":2,\"item\":1}",
                "{\"type\":2,\"invocationId\":\"\",\"item\":1}",
                "{\"type\":2,\"invocationId\":null,\"item\":1}",
                "{\"type\":2,\"invocationId\":42,\"item\":1}",
                // Type 3 invalid/missing fields
                "{\"type\":3}",
                "{\"type\":3,\"invocationId\":\"\"}",
                "{\"type\":3,\"invocationId\":null}",
                "{\"type\":3,\"invocationId\":42}",
                "{\"type\":3,\"invocationId\":\"i\",\"error\":null}",
                "{\"type\":3,\"invocationId\":\"i\",\"error\":[]}",
                "{\"type\":3,\"invocationId\":\"i\",\"error\":123}",
                "{\"type\":3,\"invocationId\":\"i\",\"error\":\"E\",\"result\":1}",
                "{\"type\":3,\"invocationId\":\"i\",\"error\":\"E\",\"result\":null}",
                "{\"type\":3,\"invocationId\":\"i\",\"error\":\"\",\"result\":false}",
                // Type 4 invalid/missing fields
                "{\"type\":4}",
                "{\"type\":4,\"target\":\"M\",\"arguments\":[]}",
                "{\"type\":4,\"invocationId\":\"\",\"target\":\"M\",\"arguments\":[]}",
                "{\"type\":4,\"invocationId\":null,\"target\":\"M\",\"arguments\":[]}",
                "{\"type\":4,\"invocationId\":\"i\",\"target\":\"\",\"arguments\":[]}",
                "{\"type\":4,\"invocationId\":\"i\",\"target\":\"M\"}",
                "{\"type\":4,\"invocationId\":\"i\",\"target\":\"M\",\"arguments\":{}}",
                "{\"type\":4,\"invocationId\":\"i\",\"target\":\"M\",\"arguments\":[],\"streamIds\":[\"\"]}",
                // Type 5 invalid/missing fields
                "{\"type\":5}",
                "{\"type\":5,\"invocationId\":\"\"}",
                "{\"type\":5,\"invocationId\":null}",
                "{\"type\":5,\"invocationId\":42}",
                // Type 7 invalid fields
                "{\"type\":7,\"error\":null}",
                "{\"type\":7,\"error\":123}",
                "{\"type\":7,\"allowReconnect\":null}",
                "{\"type\":7,\"allowReconnect\":\"true\"}",
                "{\"type\":7,\"allowReconnect\":1}",
                // Type 8 & 9 invalid/missing sequenceId
                "{\"type\":8}",
                "{\"type\":9}",
                "{\"type\":8,\"sequenceId\":null}",
                "{\"type\":8,\"sequenceId\":true}",
                "{\"type\":8,\"sequenceId\":\"1\"}",
                "{\"type\":8,\"sequenceId\":1.0}",
                "{\"type\":8,\"sequenceId\":1e2}",
                "{\"type\":8,\"sequenceId\":9223372036854775808}",
                "{\"type\":9,\"sequenceId\":-9223372036854775809}",
                // Strict JSON syntax rejections (comments, trailing comma, single quotes, unquoted names, NaN/Inf, leading zero)
                "{\"type\":6}/*comment*/",
                "//comment\n{\"type\":6}",
                "{\"type\":6,}",
                "{'type':6}",
                "{type:6}",
                "{\"type\":1,\"target\":\"M\",\"arguments\":[NaN]}",
                "{\"type\":1,\"target\":\"M\",\"arguments\":[Infinity]}",
                "{\"type\":1,\"target\":\"M\",\"arguments\":[-Infinity]}",
                "{\"type\":1,\"target\":\"M\",\"arguments\":[01]}",
                "{\"type\":1,\"target\":\"M\",\"arguments\":[+1]}",
                "{\"type\":1,\"target\":\"M\",\"arguments\":[.5]}",
                "{\"type\":1,\"target\":\"M\",\"arguments\":[1.]}",
                // Unpaired UTF-16 surrogates from \uD800..\uDFFF escapes (known fields, args, and ignored fields)
                "{\"type\":1,\"target\":\"\\uD800\",\"arguments\":[]}",
                "{\"type\":1,\"target\":\"M\",\"arguments\":[\"\\uDFFF\"]}",
                "{\"type\":6,\"\\uD800\":\"v\"}",
                "{\"type\":6,\"ignored\":\"\\uD800\"}",
                "{\"type\":6,\"ignored\":{\"\\uD83D\":\"v\"}}",
                "{\"type\":1,\"headers\":{\"\\uD800\":\"v\"},\"target\":\"M\",\"arguments\":[]}",
                "{\"type\":1,\"headers\":{\"k\":\"\\uDFFF\"},\"target\":\"M\",\"arguments\":[]}",
                // Unescaped control character inside string
                "{\"type\":1,\"target\":\"M\",\"arguments\":[\"a\nb\"]}",
                "{\"type\":1,\"target\":\"M\",\"arguments\":[\"a\u0000b\"]}"
        );

        for (String bad : malformedBodies) {
            BodyReadResult result = CODEC.read(ByteBuffer.wrap(utf8(bad)));
            BodyReadResult.Failure failure = assertInstanceOf(
                    BodyReadResult.Failure.class, result, "Expected failure for: " + bad);
            assertEquals(WireErrorCode.MALFORMED_FRAME, failure.code(), "Wrong code for: " + bad);
        }

        // Invalid UTF-8 and prohibited BOMs return INVALID_UTF8.
        List<byte[]> invalidUtf8 = List.of(
                concat(fromHex("efbbbf"), utf8("{\"type\":6}")),
                concat(fromHex("feff"), utf8("{\"type\":6}")),
                concat(fromHex("fffe"), utf8("{\"type\":6}")),
                fromHex("7b2274797065223a362c2278223a22ff227d"),
                fromHex("7b2274797065223a362c2278223a22f09f98227d"),
                fromHex("7b2274797065223a362c2278223a22eda080227d"),
                fromHex("7b2274797065223a362c2278223a22c0af227d"));
        for (byte[] badBytes : invalidUtf8) {
            BodyReadResult.Failure failure = assertInstanceOf(
                    BodyReadResult.Failure.class, CODEC.read(ByteBuffer.wrap(badBytes)));
            assertEquals(WireErrorCode.INVALID_UTF8, failure.code());
        }

        // Diagnostics must never leak peer tokens or payload text.
        String secret = "Bearer_SUPER_SECRET_TOKEN_987654321";
        BodyReadResult.Failure leakedCheck = assertInstanceOf(
                BodyReadResult.Failure.class,
                CODEC.read(ByteBuffer.wrap(utf8("{\"type\":1,\"target\":\"" + secret + "\"}"))));
        assertFalse(leakedCheck.detail().contains(secret), "Failure detail must not echo peer payload");
        BodyReadResult.Failure syntaxLeakCheck = assertInstanceOf(
                BodyReadResult.Failure.class,
                CODEC.read(ByteBuffer.wrap(utf8("{\"type\":\"" + secret + "\"}"))));
        assertFalse(syntaxLeakCheck.detail().contains(secret), "Failure detail must not echo peer token");
    }

    /**
     * Replays all 146 frozen {@code json_protocol} rows from {@code tests/signalr/vectors/upstream-roster.jsonl},
     * verifying exact structural decoding, round-trip byte equality, framed sizes, out-of-order fields, UTC
     * timestamp preservation, Base64 binary payloads, ignored properties, invalid envelopes, and scoped argument
     * binding failures.
     *
     * @throws IOException if {@code upstream-roster.jsonl} cannot be read
     */
    @Test
    void replayAll146UpstreamJsonProtocolRows() throws IOException {
        List<Map<String, Object>> rows = loadFamilyRows("json_protocol");
        assertEquals(146, rows.size(), "Expected exactly 146 frozen json_protocol rows");

        UploadStreamFactory noUploads = new UploadStreamFactory() {
            /**
             * Rejects unexpected upload stream creation in scalar-only upstream binding rows.
             *
             * @param streamId upload stream identifier
             * @param codec item codec
             * @param <T> item type
             * @return never returns normally
             */
            @Override
            public <T> io.github.izuloom.korda.signalr.internal.binding.BoundedUploadPublisher<T> create(
                    String streamId, io.github.izuloom.korda.signalr.HubCodec<T> codec) {
                throw new AssertionError("Unexpected upload stream: " + streamId);
            }
        };

        TargetRegistration fooIntString = TargetRegistration.action(
                "foo",
                args -> {
                    int a = args.next(HubCodecs.int32());
                    String b = args.next(HubCodecs.text());
                    return a + ":" + b;
                },
                (call, arg) -> CompletableFuture.completedFuture(null));

        TargetRegistration fooSingleString = TargetRegistration.action(
                "foo",
                args -> args.next(HubCodecs.text()),
                (call, arg) -> CompletableFuture.completedFuture(null));

        TargetRegistration methodSingleInt = TargetRegistration.action(
                "Method",
                args -> args.next(HubCodecs.int32()),
                (call, arg) -> CompletableFuture.completedFuture(null));

        Map<String, WireMessage> messageSizeFixtures = buildMessageSizeFixtures();
        int executed = 0;

        for (Map<String, Object> row : rows) {
            String sourceKey = (String) row.get("sourceKey");
            String method = (String) row.get("method");
            String rowName = (String) row.get("rowName");
            String unframedHex = (String) row.get("unframedHex");
            String framedHex = (String) row.get("framedHex");

            switch (method) {
                case "InvalidMessages", "CustomInvalidMessages" -> {
                    byte[] framed = fromHex(framedHex);
                    byte[] unframed = fromHex(unframedHex);
                    BodyReadResult.Failure directFail = assertInstanceOf(
                            BodyReadResult.Failure.class, CODEC.read(ByteBuffer.wrap(unframed)), sourceKey);
                    assertEquals(WireErrorCode.MALFORMED_FRAME, directFail.code(), sourceKey);

                    WireDecoder dec = WireDecoder.active(CODEC, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
                    WireDecodeResult.Failure framedFail = assertInstanceOf(
                            WireDecodeResult.Failure.class, dec.feed(ByteBuffer.wrap(framed), true), sourceKey);
                    assertEquals(WireErrorCode.MALFORMED_FRAME, framedFail.code(), sourceKey);
                }
                case "VerifyMessageSize" -> {
                    WireMessage msg = messageSizeFixtures.get(rowName);
                    assertNotNull(msg, "Missing VerifyMessageSize fixture for " + rowName);
                    int expectedSize = ((Number) row.get("framedLength")).intValue();
                    WireEncodeResult.Encoded enc = assertInstanceOf(
                            WireEncodeResult.Encoded.class, WireEncoder.encode(CODEC, msg), sourceKey);
                    assertEquals(expectedSize, enc.payload().length(), sourceKey);
                }
                case "WriteMessage+ParseMessage", "CustomWriteMessage+CustomParseMessage",
                        "DefaultValuesAreWrittenByDefault", "PolymorphicWorksWithInvocation",
                        "PolymorphicWorksWithStreamItem", "PolymorphicWorksWithCompletion" -> {
                    byte[] unframed = fromHex(unframedHex);
                    byte[] framed = fromHex(framedHex);
                    WireDecoder dec = WireDecoder.active(CODEC, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
                    ByteBuffer buf = ByteBuffer.wrap(framed);
                    WireDecodeResult.Message msgRes = assertInstanceOf(
                            WireDecodeResult.Message.class, dec.feed(buf, true), sourceKey);
                    if (!(msgRes.message() instanceof WireMessage.Close)) {
                        assertEquals(WireDecodeResult.End.INSTANCE, dec.feed(buf, true), sourceKey);
                    }
                    WireEncodeResult.Encoded reEncoded = assertInstanceOf(
                            WireEncodeResult.Encoded.class, WireEncoder.encode(CODEC, msgRes.message()), sourceKey);
                    assertArrayEquals(framed, reEncoded.payload().toByteArray(), sourceKey);

                    BodyWriteResult.Encoded bodyEnc = assertInstanceOf(
                            BodyWriteResult.Encoded.class,
                            CODEC.write(msgRes.message(), WireEncoder.MAX_OUTBOUND_FRAMED_BYTES - 1),
                            sourceKey);
                    assertArrayEquals(unframed, bodyEnc.unframedBytes(), sourceKey);

                    // Verify Base64 binary payload round-trip when CustomObject ByteArrProp/byteArrProp is present.
                    if (new String(unframed, StandardCharsets.UTF_8).contains("\"AQID\"")) {
                        byte[] decodedBytes = HubCodecs.binary().decode(new HubValue.Text("AQID"));
                        assertArrayEquals(new byte[] { 1, 2, 3 }, decodedBytes, sourceKey);
                    }
                }
                case "ParseOutOfOrderJson" -> {
                    byte[] framed = fromHex(framedHex);
                    WireDecoder dec = WireDecoder.active(CODEC, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
                    ByteBuffer buf = ByteBuffer.wrap(framed);
                    WireDecodeResult.Message msgRes = assertInstanceOf(
                            WireDecodeResult.Message.class, dec.feed(buf, true), sourceKey);
                    assertEquals(WireDecodeResult.End.INSTANCE, dec.feed(buf, true), sourceKey);
                    verifyOutOfOrderRow(rowName, msgRes.message(), sourceKey);
                }
                case "RawResultRoundTripsProperly" -> {
                    byte[] framed = fromHex(framedHex);
                    WireDecoder dec = WireDecoder.active(CODEC, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
                    ByteBuffer buf = ByteBuffer.wrap(framed);
                    WireDecodeResult.Message msgRes = assertInstanceOf(
                            WireDecodeResult.Message.class, dec.feed(buf, true), sourceKey);
                    assertEquals(WireDecodeResult.End.INSTANCE, dec.feed(buf, true), sourceKey);
                    WireMessage.Completion comp = assertInstanceOf(
                            WireMessage.Completion.class, msgRes.message(), sourceKey);
                    assertEquals("1", comp.invocationId(), sourceKey);
                    if ("MissingResult".equals(rowName)) {
                        assertEquals(WireMessage.Completion.Outcome.VoidResult.INSTANCE, comp.outcome(), sourceKey);
                    } else {
                        assertInstanceOf(WireMessage.Completion.Outcome.Result.class, comp.outcome(), sourceKey);
                    }
                    // Re-encode and decode back -> identical semantic Completion.
                    WireEncodeResult.Encoded reEnc = assertInstanceOf(
                            WireEncodeResult.Encoded.class, WireEncoder.encode(CODEC, comp), sourceKey);
                    WireDecoder dec2 = WireDecoder.active(CODEC, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
                    WireDecodeResult.Message round = assertInstanceOf(
                            WireDecodeResult.Message.class,
                            dec2.feed(reEnc.payload().asReadOnlyBuffer(), true),
                            sourceKey);
                    assertEquals(comp, round.message(), sourceKey);
                }
                case "DateTimeArgumentPreservesUtcKind" -> {
                    byte[] framed = fromHex(framedHex);
                    WireDecoder dec = WireDecoder.active(CODEC, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
                    WireDecodeResult.Message msgRes = assertInstanceOf(
                            WireDecodeResult.Message.class, dec.feed(ByteBuffer.wrap(framed), true), sourceKey);
                    WireMessage.Invocation inv = assertInstanceOf(
                            WireMessage.Invocation.class, msgRes.message(), sourceKey);
                    assertEquals(Optional.of("42"), inv.invocationId(), sourceKey);
                    assertEquals("foo", inv.target(), sourceKey);
                    assertEquals(List.of(WireValue.of(new HubValue.Text("2007-03-01T13:00:00Z"))), inv.arguments(),
                            sourceKey);
                }
                case "DateTimeReturnValuePreservesUtcKind" -> {
                    byte[] framed = fromHex(framedHex);
                    WireDecoder dec = WireDecoder.active(CODEC, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
                    WireDecodeResult.Message msgRes = assertInstanceOf(
                            WireDecodeResult.Message.class, dec.feed(ByteBuffer.wrap(framed), true), sourceKey);
                    WireMessage.Completion comp = assertInstanceOf(
                            WireMessage.Completion.class, msgRes.message(), sourceKey);
                    assertEquals("42", comp.invocationId(), sourceKey);
                    assertEquals(
                            new WireMessage.Completion.Outcome.Result(
                                    WireValue.of(new HubValue.Text("2007-03-01T13:00:00Z"))),
                            comp.outcome(),
                            sourceKey);
                }
                case "EmptyStreamIdsDoesNotAllocateNewArray" -> {
                    byte[] framed = fromHex(framedHex);
                    WireDecoder dec = WireDecoder.active(CODEC, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
                    WireDecodeResult.Message msgRes = assertInstanceOf(
                            WireDecodeResult.Message.class, dec.feed(ByteBuffer.wrap(framed), true), sourceKey);
                    WireMessage.Invocation inv = assertInstanceOf(
                            WireMessage.Invocation.class, msgRes.message(), sourceKey);
                    assertTrue(inv.streamIds().isEmpty(), sourceKey);
                }
                case "ExtraItemsInMessageAreIgnored" -> {
                    byte[] framed = fromHex(framedHex);
                    WireDecoder dec = WireDecoder.active(CODEC, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
                    WireDecodeResult.Message msgRes = assertInstanceOf(
                            WireDecodeResult.Message.class, dec.feed(ByteBuffer.wrap(framed), true), sourceKey);
                    WireMessage.Invocation inv = assertInstanceOf(
                            WireMessage.Invocation.class, msgRes.message(), sourceKey);
                    assertEquals(Optional.of("42"), inv.invocationId(), sourceKey);
                    assertEquals("foo", inv.target(), sourceKey);
                    assertTrue(inv.arguments().isEmpty(), sourceKey);
                }
                case "ReadCaseInsensitivePropertiesByDefault" -> {
                    byte[] framed = fromHex(framedHex);
                    WireDecoder dec = WireDecoder.active(CODEC, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
                    WireDecodeResult.Message msgRes = assertInstanceOf(
                            WireDecodeResult.Message.class, dec.feed(ByteBuffer.wrap(framed), true), sourceKey);
                    WireMessage.StreamItem si = assertInstanceOf(
                            WireMessage.StreamItem.class, msgRes.message(), sourceKey);
                    HubValue.ObjectValue obj = assertInstanceOf(
                            HubValue.ObjectValue.class, si.item().toHubValue(), sourceKey);
                    // Java wire layer preserves exact wire casing; case-folding belongs to explicit DTO codecs.
                    assertEquals(new HubValue.Text("test"), obj.fields().get("StrIngProp"), sourceKey);
                    assertEquals(new HubValue.Decimal(new BigDecimal("3.14159")), obj.fields().get("DoublePrOp"),
                            sourceKey);
                    assertEquals(HubValue.Null.INSTANCE, obj.fields().get("NuLLProp"), sourceKey);
                    assertArrayEquals(new byte[] { 2, 4, 6 },
                            HubCodecs.binary().decode(obj.fields().get("ByteARRProp")), sourceKey);
                }
                case "ArgumentBindingErrors" -> {
                    byte[] framed = fromHex(framedHex);
                    WireDecoder dec = WireDecoder.active(CODEC, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
                    ByteBuffer buf = ByteBuffer.wrap(concat(framed, F12_JSON_FRAMED));
                    WireDecodeResult.Message msgRes = assertInstanceOf(
                            WireDecodeResult.Message.class, dec.feed(buf, true), sourceKey);
                    List<HubValue> args;
                    List<String> sids;
                    if (msgRes.message() instanceof WireMessage.Invocation inv) {
                        args = inv.arguments().stream().map(WireValue::toHubValue).toList();
                        sids = inv.streamIds();
                    } else {
                        WireMessage.StreamInvocation sinv = assertInstanceOf(
                                WireMessage.StreamInvocation.class, msgRes.message(), sourceKey);
                        args = sinv.arguments().stream().map(WireValue::toHubValue).toList();
                        sids = sinv.streamIds();
                    }
                    assertThrows(IllegalArgumentException.class, () -> fooIntString.bind(args, sids, noUploads),
                            sourceKey);
                    // Scoped binding failure leaves framing aligned so trailing Ping decodes cleanly.
                    assertEquals(new WireDecodeResult.Message(WireMessage.Ping.INSTANCE), dec.feed(buf, true),
                            sourceKey);
                    assertEquals(WireDecodeResult.End.INSTANCE, dec.feed(buf, true), sourceKey);
                }
                case "ReadToEndOfArgumentArrayOnError" -> {
                    byte[] framed = fromHex(framedHex);
                    WireDecoder dec = WireDecoder.active(CODEC, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
                    WireDecodeResult.Message msgRes = assertInstanceOf(
                            WireDecodeResult.Message.class, dec.feed(ByteBuffer.wrap(framed), true), sourceKey);
                    WireMessage.Invocation inv = assertInstanceOf(
                            WireMessage.Invocation.class, msgRes.message(), sourceKey);
                    assertEquals("foo", inv.target(), sourceKey);
                    List<HubValue> args = inv.arguments().stream().map(WireValue::toHubValue).toList();
                    assertThrows(IllegalArgumentException.class,
                            () -> fooSingleString.bind(args, inv.streamIds(), noUploads), sourceKey);
                }
                case "MagicCast" -> {
                    byte[] framed = fromHex(framedHex);
                    WireDecoder dec = WireDecoder.active(CODEC, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
                    WireDecodeResult.Message msgRes = assertInstanceOf(
                            WireDecodeResult.Message.class, dec.feed(ByteBuffer.wrap(framed), true), sourceKey);
                    WireMessage.Invocation inv = assertInstanceOf(
                            WireMessage.Invocation.class, msgRes.message(), sourceKey);
                    assertEquals(List.of(WireValue.of(new HubValue.Decimal(new BigDecimal("1.1")))), inv.arguments(),
                            sourceKey);
                    List<HubValue> args = inv.arguments().stream().map(WireValue::toHubValue).toList();
                    // Reject narrowing float-to-int cast at binding layer.
                    assertThrows(IllegalArgumentException.class,
                            () -> methodSingleInt.bind(args, inv.streamIds(), noUploads), sourceKey);
                }
                case "UnexpectedClientResultGivesEmptyCompletionMessage" -> {
                    byte[] framed = fromHex(framedHex);
                    WireDecoder dec = WireDecoder.active(CODEC, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
                    WireDecodeResult.Message msgRes = assertInstanceOf(
                            WireDecodeResult.Message.class, dec.feed(ByteBuffer.wrap(framed), true), sourceKey);
                    WireMessage.Completion comp = assertInstanceOf(
                            WireMessage.Completion.class, msgRes.message(), sourceKey);
                    assertEquals("1", comp.invocationId(), sourceKey);
                    assertEquals(
                            new WireMessage.Completion.Outcome.Result(WireValue.of(new HubValue.Int(BigInteger.ONE))),
                            comp.outcome(),
                            sourceKey);
                }
                case "WrongTypeForClientResultGivesErrorCompletionMessage" -> {
                    byte[] framed = fromHex(framedHex);
                    WireDecoder dec = WireDecoder.active(CODEC, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
                    WireDecodeResult.Message msgRes = assertInstanceOf(
                            WireDecodeResult.Message.class, dec.feed(ByteBuffer.wrap(framed), true), sourceKey);
                    WireMessage.Completion comp = assertInstanceOf(
                            WireMessage.Completion.class, msgRes.message(), sourceKey);
                    assertEquals("1", comp.invocationId(), sourceKey);
                    WireMessage.Completion.Outcome.Result res = assertInstanceOf(
                            WireMessage.Completion.Outcome.Result.class, comp.outcome(), sourceKey);
                    assertThrows(IllegalArgumentException.class, () -> HubCodecs.int32().decode(res.value().toHubValue()),
                            sourceKey);
                }
                default -> throw new AssertionError("Unhandled json_protocol method: " + method + " (" + sourceKey + ")");
            }
            executed++;
        }

        assertEquals(146, executed, "All 146 json_protocol rows must execute");
    }

    /**
     * Verifies the semantic message decoded from each of the 6 {@code ParseOutOfOrderJson} rows.
     *
     * @param rowName upstream data row name
     * @param message decoded wire message
     * @param sourceKey upstream source key for diagnostics
     */
    private static void verifyOutOfOrderRow(String rowName, WireMessage message, String sourceKey) {
        switch (rowName) {
            case "InvocationMessage_StringIsoDateArgumentFirst", "InvocationMessage_DateTimeOffsetArgumentFirst" -> {
                WireMessage.Invocation inv = assertInstanceOf(WireMessage.Invocation.class, message, sourceKey);
                assertEquals(Optional.empty(), inv.invocationId(), sourceKey);
                assertEquals("Method", inv.target(), sourceKey);
                assertEquals(List.of(WireValue.of(new HubValue.Text("2016-05-10T13:51:20+12:34"))), inv.arguments(),
                        sourceKey);
            }
            case "InvocationMessage_IntegerArrayArgumentFirst" -> {
                WireMessage.Invocation inv = assertInstanceOf(WireMessage.Invocation.class, message, sourceKey);
                assertEquals(Optional.empty(), inv.invocationId(), sourceKey);
                assertEquals("Method", inv.target(), sourceKey);
                assertEquals(
                        List.of(WireValue.of(new HubValue.Int(BigInteger.ONE)),
                                WireValue.of(new HubValue.Int(BigInteger.TWO))),
                        inv.arguments(),
                        sourceKey);
            }
            case "StreamInvocationMessage_IntegerArrayArgumentFirst" -> {
                WireMessage.StreamInvocation inv = assertInstanceOf(
                        WireMessage.StreamInvocation.class, message, sourceKey);
                assertEquals("3", inv.invocationId(), sourceKey);
                assertEquals("Method", inv.target(), sourceKey);
                assertEquals(
                        List.of(WireValue.of(new HubValue.Int(BigInteger.ONE)),
                                WireValue.of(new HubValue.Int(BigInteger.TWO))),
                        inv.arguments(),
                        sourceKey);
            }
            case "CompletionMessage_ResultFirst" -> {
                WireMessage.Completion comp = assertInstanceOf(WireMessage.Completion.class, message, sourceKey);
                assertEquals("15", comp.invocationId(), sourceKey);
                assertEquals(
                        new WireMessage.Completion.Outcome.Result(
                                WireValue.of(new HubValue.Int(BigInteger.TEN))),
                        comp.outcome(),
                        sourceKey);
            }
            case "StreamItemMessage_ItemFirst" -> {
                WireMessage.StreamItem si = assertInstanceOf(WireMessage.StreamItem.class, message, sourceKey);
                assertEquals("1a", si.invocationId(), sourceKey);
                assertEquals(WireValue.of(new HubValue.Text("foo")), si.item(), sourceKey);
            }
            default -> throw new AssertionError("Unknown ParseOutOfOrderJson row: " + rowName);
        }
    }

    /**
     * Builds the 14 upstream {@code JsonHubProtocolTestsBase.MessageSizeData} fixtures keyed by row name.
     *
     * @return map from row name to immutable wire message
     */
    private static Map<String, WireMessage> buildMessageSizeFixtures() {
        Map<String, WireMessage> map = new LinkedHashMap<>();
        WireValue one = WireValue.of(new HubValue.Int(BigInteger.ONE));
        map.put("InvocationMessage_WithoutInvocationId",
                new WireMessage.Invocation(Map.of(), Optional.empty(), "Target", List.of(one), List.of()));
        map.put("InvocationMessage_WithInvocationId",
                new WireMessage.Invocation(Map.of(), Optional.of("1"), "Target", List.of(one), List.of()));
        map.put("InvocationMessage_WithInvocationIdAndStreamId",
                new WireMessage.Invocation(Map.of(), Optional.of("1"), "Target", List.of(one), List.of("2")));
        map.put("CloseMessage_Empty", new WireMessage.Close(Optional.empty(), false));
        map.put("CloseMessage_WithError", new WireMessage.Close(Optional.of("error"), false));
        map.put("StreamItemMessage_WithNullItem",
                new WireMessage.StreamItem(Map.of(), "1", WireValue.of(HubValue.Null.INSTANCE)));
        map.put("StreamItemMessage_WithItem", new WireMessage.StreamItem(Map.of(), "1", one));
        map.put("CompletionMessage_Empty",
                new WireMessage.Completion(Map.of(), "1", WireMessage.Completion.Outcome.VoidResult.INSTANCE));
        map.put("CompletionMessage_WithResult",
                new WireMessage.Completion(Map.of(), "1", new WireMessage.Completion.Outcome.Result(one)));
        map.put("CompletionMessage_WithError",
                new WireMessage.Completion(Map.of(), "1", new WireMessage.Completion.Outcome.Error("error")));
        map.put("StreamInvocationMessage",
                new WireMessage.StreamInvocation(Map.of(), "1", "target", List.of(), List.of()));
        map.put("StreamInvocationMessage_WithStreamId",
                new WireMessage.StreamInvocation(Map.of(), "1", "target", List.of(), List.of("2")));
        map.put("CancelInvocationMessage", new WireMessage.CancelInvocation(Map.of(), "1"));
        map.put("PingMessage", WireMessage.Ping.INSTANCE);
        return map;
    }
}
