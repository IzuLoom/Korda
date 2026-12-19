package io.github.izuloom.korda.signalr.internal.wire.frame;

import static io.github.izuloom.korda.signalr.internal.wire.frame.FrameTestSupport.asList;
import static io.github.izuloom.korda.signalr.internal.wire.frame.FrameTestSupport.asMap;
import static io.github.izuloom.korda.signalr.internal.wire.frame.FrameTestSupport.concat;
import static io.github.izuloom.korda.signalr.internal.wire.frame.FrameTestSupport.fromHex;
import static io.github.izuloom.korda.signalr.internal.wire.frame.FrameTestSupport.parseVectorJson;
import static io.github.izuloom.korda.signalr.internal.wire.frame.FrameTestSupport.toHex;
import static io.github.izuloom.korda.signalr.internal.wire.frame.FrameTestSupport.vectorsDir;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.signalr.spi.Format;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * Replays every frozen SR-FRAME vector from {@code tests/signalr/vectors/}: all 36 formatters rows, all 31 handshake
 * rows, all 11 handshakeProbes, framing edgeProbes, both type99Probes, all 32 F01..F16 framing boundaries, and all
 * 666 JSON + 141 binary proper prefixes.
 */
final class FrozenVectorsFrameTest {

    /**
     * Replays all 36 {@code formatters} rows from {@code tests/signalr/vectors/upstream-roster.jsonl}.
     *
     * @throws IOException if the frozen roster file cannot be read
     */
    @Test
    void replayAll36FormatterRows() throws IOException {
        List<Map<String, Object>> rows = loadFamilyRows("formatters");
        assertEquals(36, rows.size(), "Expected exactly 36 frozen formatters rows");

        for (Map<String, Object> row : rows) {
            String sourceKey = (String) row.get("sourceKey");
            String method = (String) row.get("method");
            String rowName = (String) row.get("rowName");
            String protocol = (String) row.get("protocol");
            String javaExp = (String) row.get("javaExpectation");

            if ("text-framing".equals(protocol)) {
                verifyTextFormatterRow(sourceKey, method, row, javaExp);
            } else if ("binary-framing".equals(protocol)) {
                verifyBinaryFormatterRow(sourceKey, method, rowName, row, javaExp);
            } else {
                throw new AssertionError("Unexpected formatter protocol: " + protocol + " for " + sourceKey);
            }
        }
    }

    /**
     * Replays all 31 {@code handshake} rows from {@code tests/signalr/vectors/upstream-roster.jsonl}.
     *
     * @throws IOException if the frozen roster file cannot be read
     */
    @Test
    void replayAll31HandshakeRows() throws IOException {
        List<Map<String, Object>> rows = loadFamilyRows("handshake");
        assertEquals(31, rows.size(), "Expected exactly 31 frozen handshake rows");

        for (Map<String, Object> row : rows) {
            String sourceKey = (String) row.get("sourceKey");
            String direction = (String) row.get("direction");
            String disposition = (String) row.get("disposition");
            String javaExp = (String) row.get("javaExpectation");
            byte[] framed = fromHex((String) row.get("framedHex"));

            if ("NeedMore".equals(javaExp)) {
                WireDecoder dec = new WireDecoder(EnumSet.allOf(Format.class));
                ByteBuffer buf = ByteBuffer.wrap(framed);
                assertEquals(WireDecodeResult.NeedMore.INSTANCE, dec.feed(buf, false), sourceKey);
                assertEquals(0, buf.remaining(), sourceKey);
                continue;
            }

            // Frame extraction via TextFrameParser must succeed for all complete handshake rows (byte-by-byte too).
            TextFrameParser parser = new TextFrameParser(WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
            FrameParseResult.Frame parsedFrame = null;
            for (byte b : framed) {
                FrameParseResult step = parser.feed(ByteBuffer.wrap(new byte[] { b }));
                if (step instanceof FrameParseResult.Frame f) {
                    parsedFrame = f;
                } else {
                    assertEquals(FrameParseResult.NeedMore.INSTANCE, step, sourceKey);
                }
            }
            assertInstanceOf(FrameParseResult.Frame.class, parsedFrame, sourceKey);
            byte[] unframed = parsedFrame.body();
            assertArrayEquals(fromHex((String) row.get("unframedHex")), unframed, sourceKey);

            if ("client-to-server".equals(direction)) {
                HandshakeCodec.RequestParseResult parsed = HandshakeCodec.parseRequest(unframed);
                if ("negative".equals(disposition) || "local-policy".equals(disposition)) {
                    HandshakeCodec.RequestParseResult.Failure fail = assertInstanceOf(
                            HandshakeCodec.RequestParseResult.Failure.class, parsed, sourceKey);
                    assertEquals(WireErrorCode.MALFORMED_HANDSHAKE, fail.code(), sourceKey);
                } else {
                    HandshakeCodec.RequestParseResult.Parsed ok = assertInstanceOf(
                            HandshakeCodec.RequestParseResult.Parsed.class, parsed, sourceKey);
                    if ("protocol=json,version=1".equals(javaExp)) {
                        assertEquals("json", ok.request().protocol(), sourceKey);
                        assertEquals(1, ok.request().version(), sourceKey);
                        // Full server admission must accept json v1.
                        WireDecoder dec = new WireDecoder(EnumSet.allOf(Format.class));
                        WireDecodeResult.Handshake hs = assertInstanceOf(
                                WireDecodeResult.Handshake.class, dec.feed(ByteBuffer.wrap(framed), false), sourceKey);
                        assertEquals(HubProtocol.JSON, hs.protocol());
                        assertEquals(1, hs.version());
                    } else {
                        String msExp = (String) row.get("microsoftExpectation");
                        assertEquals(msExp, ok.request().protocol(), sourceKey);
                    }
                }
            } else if ("server-to-client".equals(direction)) {
                HandshakeCodec.ResponseParseResult parsed = HandshakeCodec.parseResponse(unframed);
                if ("negative".equals(disposition)) {
                    assertInstanceOf(HandshakeCodec.ResponseParseResult.Failure.class, parsed, sourceKey);
                } else {
                    HandshakeCodec.ResponseParseResult.Parsed ok = assertInstanceOf(
                            HandshakeCodec.ResponseParseResult.Parsed.class, parsed, sourceKey);
                    String msExp = (String) row.get("microsoftExpectation");
                    if ("ok".equals(msExp)) {
                        assertEquals(Optional.empty(), ok.response().error(), sourceKey);
                    } else if ("error=dummy".equals(msExp) || "dummy".equals(msExp)) {
                        assertEquals(Optional.of("dummy"), ok.response().error(), sourceKey);
                    } else if ("".equals(msExp)) {
                        assertEquals(Optional.of(""), ok.response().error(), sourceKey);
                    }
                }
            } else {
                throw new AssertionError("Unexpected handshake direction: " + direction);
            }
        }
    }

    /**
     * Replays all 32 F01..F16 framing boundaries, all 666 JSON + 141 binary proper prefixes, all 11 handshakeProbes,
     * framing edgeProbes, and both type99Probes from {@code tests/signalr/vectors/wire-f-cases.json}.
     *
     * @throws IOException if {@code wire-f-cases.json} cannot be read
     */
    @Test
    void replayWireFCasesAndProbes() throws IOException {
        Path file = vectorsDir().resolve("wire-f-cases.json");
        Map<String, Object> root = asMap(parseVectorJson(Files.readString(file, StandardCharsets.UTF_8)));

        List<Object> cases = asList(root.get("cases"));
        assertEquals(32, cases.size());

        int jsonPrefixesChecked = 0;
        int binaryPrefixesChecked = 0;

        for (Object item : cases) {
            Map<String, Object> c = asMap(item);
            String sourceKey = (String) c.get("sourceKey");
            String variant = (String) c.get("variant");
            byte[] framed = fromHex((String) c.get("framedHex"));
            byte[] unframed = fromHex((String) c.get("unframedHex"));
            int expectedPrefixes = ((Number) c.get("properPrefixCount")).intValue();
            assertEquals(framed.length, expectedPrefixes, sourceKey);

            HubProtocol protocol = "json".equals(variant) ? HubProtocol.JSON : HubProtocol.MESSAGEPACK;

            // Every proper prefix [0 .. framed.length - 1] must return NeedMore and consume all offered bytes.
            for (int prefixLen = 0; prefixLen < framed.length; prefixLen++) {
                FrameTestSupport.RecordingBodyCodec codec =
                        FrameTestSupport.RecordingBodyCodec.forReferenceFrames(protocol);
                WireDecoder dec = WireDecoder.active(codec, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
                ByteBuffer prefixBuf = ByteBuffer.wrap(framed, 0, prefixLen);
                assertEquals(WireDecodeResult.NeedMore.INSTANCE, dec.feed(prefixBuf, false),
                        sourceKey + " prefix " + prefixLen);
                assertEquals(0, prefixBuf.remaining(), sourceKey + " prefix " + prefixLen);
                assertTrue(codec.receivedBodies().isEmpty());
                if (protocol == HubProtocol.JSON) {
                    jsonPrefixesChecked++;
                } else {
                    binaryPrefixesChecked++;
                }
            }

            // Full frame extraction + framing round-trip via WireEncoder must match exact framedHex.
            FrameTestSupport.RecordingBodyCodec bodyCodec = new FrameTestSupport.RecordingBodyCodec(
                    protocol,
                    body -> new BodyReadResult.Decoded(WireMessage.Ping.INSTANCE),
                    (msg, maxBody) -> new BodyWriteResult.Encoded(unframed));
            WireDecoder dec = WireDecoder.active(bodyCodec, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
            ByteBuffer full = ByteBuffer.wrap(framed);
            assertInstanceOf(WireDecodeResult.Message.class, dec.feed(full, true), sourceKey);
            assertEquals(WireDecodeResult.End.INSTANCE, dec.feed(full, true), sourceKey);
            assertEquals(1, bodyCodec.receivedBodies().size(), sourceKey);
            assertArrayEquals(unframed, bodyCodec.receivedBodies().get(0), sourceKey);

            WireEncodeResult.Encoded reEncoded = assertInstanceOf(
                    WireEncodeResult.Encoded.class, WireEncoder.encode(bodyCodec, WireMessage.Ping.INSTANCE), sourceKey);
            assertArrayEquals(framed, reEncoded.payload().toByteArray(), sourceKey);
        }

        assertEquals(666, jsonPrefixesChecked, "Must verify all 666 JSON proper prefixes");
        assertEquals(141, binaryPrefixesChecked, "Must verify all 141 binary proper prefixes");

        // Replay type99Probes: unknown type 99 yields Skipped(99), then trailing F12 yields Ping + End.
        List<Object> type99Probes = asList(root.get("type99Probes"));
        assertEquals(2, type99Probes.size());
        for (Object item : type99Probes) {
            Map<String, Object> probe = asMap(item);
            String probeId = (String) probe.get("probeId");
            HubProtocol proto = "json".equals(probe.get("protocol")) ? HubProtocol.JSON : HubProtocol.MESSAGEPACK;
            byte[] combined = fromHex((String) probe.get("combinedHex"));
            FrameTestSupport.RecordingBodyCodec codec = FrameTestSupport.RecordingBodyCodec.forReferenceFrames(proto);
            WireDecoder dec = WireDecoder.active(codec, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
            ByteBuffer buf = ByteBuffer.wrap(combined);
            assertEquals(new WireDecodeResult.Skipped(99), dec.feed(buf, true), probeId);
            assertEquals(new WireDecodeResult.Message(WireMessage.Ping.INSTANCE), dec.feed(buf, true), probeId);
            assertEquals(WireDecodeResult.End.INSTANCE, dec.feed(buf, true), probeId);
        }

        // Replay all 11 handshakeProbes.
        List<Object> handshakeProbes = asList(root.get("handshakeProbes"));
        assertEquals(11, handshakeProbes.size());
        for (Object item : handshakeProbes) {
            Map<String, Object> probe = asMap(item);
            String probeId = (String) probe.get("probeId");
            String kind = (String) probe.get("kind");
            byte[] framed = fromHex((String) probe.get("framedHex"));

            if ("response".equals(kind)) {
                WireEncodeResult.Encoded ok = assertInstanceOf(
                        WireEncodeResult.Encoded.class, WireEncoder.handshake(Optional.empty()), probeId);
                assertArrayEquals(framed, ok.payload().toByteArray(), probeId);
            } else if ("execute".equals(probe.get("disposition"))) {
                HubProtocol expectedProto = HubProtocol.resolve((String) probe.get("protocol")).orElseThrow();
                int expectedVer = ((Number) probe.get("version")).intValue();
                byte[] coalesced = fromHex((String) probe.get("coalescedWithF01Hex"));

                WireDecoder dec = new WireDecoder(EnumSet.allOf(Format.class));
                ByteBuffer buf = ByteBuffer.wrap(coalesced);
                WireDecodeResult.Handshake hs = assertInstanceOf(
                        WireDecodeResult.Handshake.class, dec.feed(buf, true), probeId);
                assertEquals(expectedProto, hs.protocol(), probeId);
                assertEquals(expectedVer, hs.version(), probeId);

                FrameTestSupport.RecordingBodyCodec codec =
                        FrameTestSupport.RecordingBodyCodec.forReferenceFrames(expectedProto);
                dec.switchTo(codec);
                assertEquals(new WireDecodeResult.Message(FrameTestSupport.F01_MESSAGE), dec.feed(buf, true), probeId);
                assertEquals(WireDecodeResult.End.INSTANCE, dec.feed(buf, true), probeId);
            } else {
                WireDecoder dec = new WireDecoder(EnumSet.allOf(Format.class));
                WireDecodeResult.Failure fail = assertInstanceOf(
                        WireDecodeResult.Failure.class, dec.feed(ByteBuffer.wrap(framed), false), probeId);
                if ("version-probe".equals(kind)) {
                    assertEquals(WireErrorCode.UNSUPPORTED_VERSION, fail.code(), probeId);
                } else {
                    assertEquals(WireErrorCode.MALFORMED_HANDSHAKE, fail.code(), probeId);
                }
                assertTrue(fail.handshakeError().isPresent(), probeId);
            }
        }

        // Replay framing-level edgeProbes (redundant varint length group & varint overflow).
        List<Object> edgeProbes = asList(root.get("edgeProbes"));
        int framingEdgeChecked = 0;
        for (Object item : edgeProbes) {
            Map<String, Object> probe = asMap(item);
            String probeId = (String) probe.get("probeId");
            if ("EDGE_MP_REDUNDANT_LENGTH_GROUP".equals(probeId) || "EDGE_MP_VARINT_OVERFLOW".equals(probeId)) {
                byte[] framed = fromHex((String) probe.get("framedHex"));
                WireDecoder dec = WireDecoder.active(
                        FrameTestSupport.RecordingBodyCodec.forReferenceFrames(HubProtocol.MESSAGEPACK),
                        WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
                WireDecodeResult.Failure fail = assertInstanceOf(
                        WireDecodeResult.Failure.class, dec.feed(ByteBuffer.wrap(framed), false), probeId);
                assertEquals(WireErrorCode.INVALID_VARINT, fail.code(), probeId);
                framingEdgeChecked++;
            }
        }
        assertEquals(2, framingEdgeChecked);
    }

    /**
     * Verifies a single text-framing row from {@code upstream-roster.jsonl}.
     *
     * @param sourceKey upstream row identifier
     * @param method upstream test method name
     * @param row parsed JSONL row
     * @param javaExp expected Java framing behavior
     */
    private static void verifyTextFormatterRow(
            String sourceKey, String method, Map<String, Object> row, String javaExp) {
        byte[] framed = fromHex((String) row.get("framedHex"));
        TextFrameParser parser = new TextFrameParser(WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
        ByteBuffer buf = ByteBuffer.wrap(framed);

        switch (method) {
            case "WriteMessage" -> {
                byte[] unframed = fromHex((String) row.get("unframedHex"));
                BodyCodec stub = new FrameTestSupport.RecordingBodyCodec(
                        HubProtocol.JSON,
                        b -> new BodyReadResult.Decoded(WireMessage.Ping.INSTANCE),
                        (m, cap) -> new BodyWriteResult.Encoded(unframed));
                WireEncodeResult.Encoded enc = assertInstanceOf(
                        WireEncodeResult.Encoded.class, WireEncoder.encode(stub, WireMessage.Ping.INSTANCE), sourceKey);
                assertArrayEquals(framed, enc.payload().toByteArray(), sourceKey);
            }
            case "ReadMessage" -> {
                FrameParseResult.Frame f = assertInstanceOf(FrameParseResult.Frame.class, parser.feed(buf), sourceKey);
                assertArrayEquals(fromHex((String) row.get("unframedHex")), f.body(), sourceKey);
                assertEquals(0, buf.remaining(), sourceKey);
            }
            case "TryReadingIncompleteMessage" -> {
                assertEquals(FrameParseResult.NeedMore.INSTANCE, parser.feed(buf), sourceKey);
                assertEquals(0, buf.remaining(), sourceKey);
                assertTrue(parser.hasPartialData(), sourceKey);
            }
            case "TryReadingMultipleMessages" -> {
                FrameParseResult.Frame f1 = assertInstanceOf(FrameParseResult.Frame.class, parser.feed(buf), sourceKey);
                FrameParseResult.Frame f2 = assertInstanceOf(FrameParseResult.Frame.class, parser.feed(buf), sourceKey);
                assertEquals("ABC", new String(f1.body(), StandardCharsets.UTF_8), sourceKey);
                assertEquals("XYZ", new String(f2.body(), StandardCharsets.UTF_8), sourceKey);
                assertEquals(0, buf.remaining(), sourceKey);
            }
            case "IncompleteTrailingMessage" -> {
                FrameParseResult.Frame f1 = assertInstanceOf(FrameParseResult.Frame.class, parser.feed(buf), sourceKey);
                FrameParseResult.Frame f2 = assertInstanceOf(FrameParseResult.Frame.class, parser.feed(buf), sourceKey);
                assertEquals("ABC", new String(f1.body(), StandardCharsets.UTF_8), sourceKey);
                assertEquals("XYZ", new String(f2.body(), StandardCharsets.UTF_8), sourceKey);
                assertEquals(3, buf.remaining(), sourceKey);
                assertEquals(FrameParseResult.NeedMore.INSTANCE, parser.feed(buf), sourceKey);
                assertTrue(parser.hasPartialData(), sourceKey);
            }
            default -> throw new AssertionError("Unhandled text formatter row: " + sourceKey + " (" + javaExp + ")");
        }
    }

    /**
     * Verifies a single binary-framing row from {@code upstream-roster.jsonl}.
     *
     * @param sourceKey upstream row identifier
     * @param method upstream test method name
     * @param rowName upstream data row label
     * @param row parsed JSONL row
     * @param javaExp expected Java framing behavior
     */
    private static void verifyBinaryFormatterRow(
            String sourceKey, String method, String rowName, Map<String, Object> row, String javaExp) {
        if ("RoundTrippingTest".equals(method)) {
            int expectedConsumed = ((Number) row.get("expectedConsumedLength")).intValue();
            byte[] payload;
            if ("seeded-114514".equals(rowName)) {
                Random r = new Random(114_514L);
                int bodyLen = expectedConsumed - 2; // 605 body bytes + 2-byte prefix = 607
                payload = new byte[bodyLen];
                r.nextBytes(payload);
            } else {
                int size = Integer.parseInt(rowName.substring("size-".length()));
                payload = new byte[size];
                for (int i = 0; i < size; i++) {
                    payload[i] = (byte) (i & 0xFF);
                }
            }
            int prefixLen = BinaryVarint.encodedLength(payload.length);
            byte[] framed = new byte[prefixLen + payload.length];
            BinaryVarint.encode(payload.length, framed, 0);
            System.arraycopy(payload, 0, framed, prefixLen, payload.length);
            assertEquals(expectedConsumed, framed.length, sourceKey);

            if (row.get("framedHex") != null) {
                assertEquals(row.get("framedHex"), toHex(framed), sourceKey);
            }
            if (javaExp.startsWith("prefix=")) {
                String expectedPrefixHex = javaExp.substring("prefix=".length(), javaExp.indexOf(','));
                assertEquals(expectedPrefixHex, toHex(Arrays.copyOf(framed, prefixLen)), sourceKey);
            }

            // Framing-only parser with sufficient cap round-trips cleanly.
            BinaryFrameParser framingParser = new BinaryFrameParser(Math.max(WireDecoder.DEFAULT_MAX_INBOUND_BYTES, framed.length));
            FrameParseResult.Frame parsed = assertInstanceOf(
                    FrameParseResult.Frame.class, framingParser.feed(ByteBuffer.wrap(framed)), sourceKey);
            assertArrayEquals(payload, parsed.body(), sourceKey);
            assertEquals(framed.length, parsed.framedLength(), sourceKey);

            // Rows exceeding 32 KiB (size-49374) must fail FRAME_TOO_LARGE on default bounded parser.
            if (framed.length > WireDecoder.DEFAULT_MAX_INBOUND_BYTES) {
                BinaryFrameParser bounded = new BinaryFrameParser(WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
                FrameParseResult.Failure fail = assertInstanceOf(
                        FrameParseResult.Failure.class, bounded.feed(ByteBuffer.wrap(framed)), sourceKey);
                assertEquals(WireErrorCode.FRAME_TOO_LARGE, fail.code(), sourceKey);
            }
            return;
        }

        byte[] framed = fromHex((String) row.get("framedHex"));
        switch (method) {
            case "WriteBinaryMessage", "WriteTextMessage" -> {
                byte[] unframed = fromHex((String) row.get("unframedHex"));
                byte[] encoded = new byte[BinaryVarint.encodedLength(unframed.length) + unframed.length];
                int pLen = BinaryVarint.encode(unframed.length, encoded, 0);
                System.arraycopy(unframed, 0, encoded, pLen, unframed.length);
                assertArrayEquals(framed, encoded, sourceKey);
            }
            case "WriteMultipleMessages", "ReadMultipleMessages" -> {
                BinaryFrameParser parser = new BinaryFrameParser(WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
                ByteBuffer buf = ByteBuffer.wrap(framed);
                FrameParseResult.Frame f1 = assertInstanceOf(FrameParseResult.Frame.class, parser.feed(buf), sourceKey);
                FrameParseResult.Frame f2 = assertInstanceOf(FrameParseResult.Frame.class, parser.feed(buf), sourceKey);
                assertEquals(0, f1.body().length, sourceKey);
                assertArrayEquals(fromHex((String) row.get("unframedHex")), f2.body(), sourceKey);
                assertEquals(0, buf.remaining(), sourceKey);
            }
            case "ReadBinaryMessage", "ReadMessage" -> {
                BinaryFrameParser parser = new BinaryFrameParser(WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
                ByteBuffer buf = ByteBuffer.wrap(framed);
                FrameParseResult.Frame f = assertInstanceOf(FrameParseResult.Frame.class, parser.feed(buf), sourceKey);
                assertArrayEquals(fromHex((String) row.get("unframedHex")), f.body(), sourceKey);
                assertEquals(0, buf.remaining(), sourceKey);
            }
            case "BinaryMessageParserReturnsFalseForPartialPayloads", "ReadIncompleteMessages" -> {
                if (javaExp.contains("SIZE_LIMIT_EXCEEDED")) {
                    BinaryFrameParser bounded = new BinaryFrameParser(WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
                    FrameParseResult.Failure fail = assertInstanceOf(
                            FrameParseResult.Failure.class, bounded.feed(ByteBuffer.wrap(framed)), sourceKey);
                    assertEquals(WireErrorCode.FRAME_TOO_LARGE, fail.code(), sourceKey);

                    BinaryFrameParser unbounded = new BinaryFrameParser(Long.MAX_VALUE);
                    assertEquals(
                            FrameParseResult.NeedMore.INSTANCE,
                            unbounded.feed(ByteBuffer.wrap(framed)),
                            sourceKey);
                    assertEquals(0, unbounded.retainedBufferCapacity(), sourceKey);
                } else {
                    BinaryFrameParser parser = new BinaryFrameParser(WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
                    ByteBuffer buf = ByteBuffer.wrap(framed);
                    assertEquals(FrameParseResult.NeedMore.INSTANCE, parser.feed(buf), sourceKey);
                    assertEquals(0, buf.remaining(), sourceKey);
                }
            }
            case "BinaryMessageParserThrowsForMessagesOver2GB" -> {
                BinaryFrameParser parser = new BinaryFrameParser(WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
                FrameParseResult.Failure fail = assertInstanceOf(
                        FrameParseResult.Failure.class, parser.feed(ByteBuffer.wrap(framed)), sourceKey);
                assertEquals(WireErrorCode.INVALID_VARINT, fail.code(), sourceKey);
            }
            default -> throw new AssertionError("Unhandled binary formatter row: " + sourceKey);
        }
    }

    /**
     * Loads all rows belonging to the requested family from {@code tests/signalr/vectors/upstream-roster.jsonl}.
     *
     * @param family roster family name such as {@code "formatters"} or {@code "handshake"}
     * @return ordered list of parsed row maps
     * @throws IOException if the roster file cannot be read
     */
    private static List<Map<String, Object>> loadFamilyRows(String family) throws IOException {
        Path roster = vectorsDir().resolve("upstream-roster.jsonl");
        List<Map<String, Object>> result = new ArrayList<>();
        for (String line : Files.readAllLines(roster, StandardCharsets.UTF_8)) {
            if (line.isBlank()) {
                continue;
            }
            Map<String, Object> row = asMap(parseVectorJson(line));
            if (family.equals(row.get("family"))) {
                result.add(row);
            }
        }
        return result;
    }
}
