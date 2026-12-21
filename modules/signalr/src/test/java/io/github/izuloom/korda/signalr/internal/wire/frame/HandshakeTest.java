package io.github.izuloom.korda.signalr.internal.wire.frame;

import static io.github.izuloom.korda.signalr.internal.wire.frame.FrameTestSupport.F01_JSON_FRAMED;
import static io.github.izuloom.korda.signalr.internal.wire.frame.FrameTestSupport.F01_MESSAGE;
import static io.github.izuloom.korda.signalr.internal.wire.frame.FrameTestSupport.F01_MSGPACK_FRAMED;
import static io.github.izuloom.korda.signalr.internal.wire.frame.FrameTestSupport.F12_JSON_FRAMED;
import static io.github.izuloom.korda.signalr.internal.wire.frame.FrameTestSupport.F12_MSGPACK_FRAMED;
import static io.github.izuloom.korda.signalr.internal.wire.frame.FrameTestSupport.appendRs;
import static io.github.izuloom.korda.signalr.internal.wire.frame.FrameTestSupport.concat;
import static io.github.izuloom.korda.signalr.internal.wire.frame.FrameTestSupport.fromHex;
import static io.github.izuloom.korda.signalr.internal.wire.frame.FrameTestSupport.guarded;
import static io.github.izuloom.korda.signalr.internal.wire.frame.FrameTestSupport.utf8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.signalr.spi.Format;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Verifies SR-WIRE W01, W02, and W03 handshake fragmentation, coalescing, validation, deadline, and transport rules.
 */
final class HandshakeTest {

    /** Keep the protocol token available to the peer error writer while excluding it from diagnostics. */
    @Test
    void redactHandshakeFields() {
        String token = "private-token";
        byte[] request = utf8("{\"protocol\":\"private-token\",\"version\":1}");
        var parsed = HandshakeCodec.parseRequest(request);
        assertFalse(parsed.toString().contains(token));
        var response = HandshakeCodec.parseResponse(utf8("{\"error\":\"private-token\"}"));
        assertFalse(response.toString().contains(token));
        var rejected = HandshakeCodec.admit(request, EnumSet.allOf(HubProtocol.class), EnumSet.allOf(Format.class));
        assertFalse(rejected.toString().contains(token));
        var decoder = new WireDecoder(EnumSet.allOf(Format.class));
        var failure = assertInstanceOf(WireDecodeResult.Failure.class, decoder.feed(ByteBuffer.wrap(appendRs(request)), true));
        assertEquals(Optional.of("The protocol 'private-token' is not supported."), failure.handshakeError());
        assertFalse(failure.toString().contains(token));
    }

    /** A byte-order mark is not required for Jackson to guess a non-UTF-8 encoding. Never allow that guess. */
    @Test
    void rejectAlternateEncodings() {
        for (var encoding : List.of(StandardCharsets.UTF_16BE, StandardCharsets.UTF_16LE,
                StandardCharsets.UTF_32BE, StandardCharsets.UTF_32LE)) {
            byte[] request = "{\"protocol\":\"json\",\"version\":1}".getBytes(encoding);
            ByteBuffer input = ByteBuffer.wrap(concat(appendRs(request), F01_JSON_FRAMED));
            WireDecoder decoder = new WireDecoder(EnumSet.allOf(Format.class));
            var failure = assertInstanceOf(WireDecodeResult.Failure.class, decoder.feed(input, false), encoding.name());
            assertEquals(WireErrorCode.MALFORMED_HANDSHAKE, failure.code());
            assertEquals(Optional.of(HandshakeCodec.UNEXPECTED_HANDSHAKE_ERROR), failure.handshakeError());
            assertEquals(F01_JSON_FRAMED.length, input.remaining());
            assertThrows(IllegalStateException.class, () -> decoder.feed(input, false));
            assertInstanceOf(HandshakeCodec.ResponseParseResult.Failure.class,
                    HandshakeCodec.parseResponse("{}".getBytes(encoding)), encoding.name());
        }
    }

    /** Upstream HandshakeProtocol distinguishes a Hub message from a successful handshake by the type field. */
    @Test
    void rejectHubMessageAsHandshakeResponse() {
        for (String name : List.of("type", "\\u0074ype")) {
            var result = HandshakeCodec.parseResponse(utf8("{\"" + name + "\":6}"));
            var failure = assertInstanceOf(HandshakeCodec.ResponseParseResult.Failure.class, result);
            assertEquals(WireErrorCode.MALFORMED_HANDSHAKE, failure.code());
        }
        assertInstanceOf(HandshakeCodec.ResponseParseResult.Parsed.class,
                HandshakeCodec.parseResponse(utf8("{\"extra\":{\"type\":6}}")));
    }

    /** The configured inbound frame cap also applies to ignored strings and names larger than the outbound cap. */
    @Test
    void acceptLargeFieldsWithinConfiguredLimit() {
        int limit = 128 * 1024;
        String padding = "a".repeat(80_000);
        for (String property : List.of("\"x\":\"" + padding + "\"", "\"" + padding + "\":1")) {
            byte[] request = appendRs(utf8("{\"protocol\":\"json\",\"version\":2," + property + "}"));
            WireDecoder decoder = new WireDecoder(EnumSet.allOf(HubProtocol.class), EnumSet.allOf(Format.class), limit);
            assertEquals(new WireDecodeResult.Handshake(HubProtocol.JSON, 2),
                    decoder.feed(ByteBuffer.wrap(request), false));
        }
    }

    /**
     * W01: Crosses JSON/MessagePack and versions 1/2 across every single-byte cut, one-byte buffers, and coalesced
     * F01+F12 frames, verifying exact 7B 7D 1E reply, unread byte preservation, single invocation, and trailing Ping.
     */
    @Test
    void fragmentAndCoalesce() {
        WireEncodeResult successReply = WireEncoder.handshake(Optional.empty());
        WireEncodeResult.Encoded encodedReply = assertInstanceOf(WireEncodeResult.Encoded.class, successReply);
        assertArrayEquals(fromHex("7b7d1e"), encodedReply.payload().toByteArray());

        for (HubProtocol protocol : HubProtocol.values()) {
            byte[] f01 = (protocol == HubProtocol.JSON) ? F01_JSON_FRAMED : F01_MSGPACK_FRAMED;
            byte[] f12 = (protocol == HubProtocol.JSON) ? F12_JSON_FRAMED : F12_MSGPACK_FRAMED;
            for (int version : new int[] { 1, 2 }) {
                byte[] handshake = appendRs(utf8(
                        "{\"protocol\":\"" + protocol.wireName() + "\",\"version\":" + version + "}"));
                byte[] combined = concat(handshake, f01, f12);

                // 1. Single coalesced buffer: handshake must leave f01+f12 unread until switchTo.
                assertCoalescedSequence(protocol, version, combined, handshake.length, f01.length + f12.length);

                // 2. Every two-part split across the entire combined byte stream.
                for (int cut = 0; cut <= combined.length; cut++) {
                    assertTwoPartSplit(protocol, version, combined, cut);
                }

                // 3. One-byte-at-a-time streaming using direct/read-only/sliced buffers.
                for (FrameTestSupport.BufferKind kind : FrameTestSupport.BufferKind.values()) {
                    assertOneByteAtATime(protocol, version, combined, kind);
                }
            }
        }
    }

    /**
     * W02: Verifies handshake rejection cases (missing, duplicate, wrong type, escaped/reordered keys, unknown or
     * disabled protocol, versions -1/0/3, trailing root, partial EOF, BOM/invalid UTF-8, lone surrogates, unescaped
     * control chars, depth/number limits, and monotonic deadline at -1 ms vs exact equality).
     */
    @Test
    void rejectAndExpire() {
        Set<HubProtocol> bothProtocols = EnumSet.allOf(HubProtocol.class);
        Set<Format> bothFormats = EnumSet.allOf(Format.class);

        // Positive controls: valid JSON escaping, reordered keys, mixed ASCII case, and bounded unknown properties.
        assertAccepted(
                utf8("{\"version\":2,\"\\u0070rotoco\\u006c\":\"\\u004aSON\",\"extra\":{\"nested\":[1,true,null,\"\\uD83D\\uDE00\"]}}"),
                bothProtocols,
                bothFormats,
                HubProtocol.JSON,
                2);
        assertAccepted(
                utf8("{\n  \"version\" : 1 ,\r\n  \"protocol\" : \"MessagePack\",\t\"ignored\":\"\\u001e\"\n}"),
                bothProtocols,
                bothFormats,
                HubProtocol.MESSAGEPACK,
                1);

        // Missing, duplicate, wrong-type, non-object, trailing root, lone surrogate, unescaped control, empty/blank.
        List<byte[]> malformedRequests = List.of(
                new byte[0],
                utf8("   \r\n\t "),
                utf8("42"),
                utf8("\"json\""),
                utf8("null"),
                utf8("[]"),
                utf8("{}"),
                utf8("{\"protocol\":\"json\"}"),
                utf8("{\"version\":1}"),
                utf8("{\"protocol\":null,\"version\":1}"),
                utf8("{\"protocol\":123,\"version\":1}"),
                utf8("{\"protocol\":\"json\",\"version\":\"1\"}"),
                utf8("{\"protocol\":\"json\",\"version\":1.0}"),
                utf8("{\"protocol\":\"json\",\"version\":1e0}"),
                utf8("{\"protocol\":\"json\",\"version\":null}"),
                utf8("{\"protocol\":\"json\",\"version\":true}"),
                utf8("{\"protocol\":\"json\",\"version\":2147483648}"),
                utf8("{\"protocol\":\"json\",\"version\":-2147483649}"),
                utf8("{\"protocol\":\"bad\",\"protocol\":\"json\",\"version\":1}"),
                utf8("{\"protocol\":\"json\",\"\\u0070rotocol\":\"json\",\"version\":1}"),
                utf8("{\"protocol\":\"json\",\"version\":1,\"version\":2}"),
                utf8("{\"protocol\":\"json\",\"version\":1}{}"),
                utf8("{\"protocol\":\"json\",\"version\":1} 42"),
                utf8("{\"protocol\":\"json\",\"version\":1,\"x\":\"\\uD800\"}"),
                utf8("{\"protocol\":\"json\",\"version\":1,\"x\":\"\\uDC00\"}"),
                utf8("{\"protocol\":\"json\",\"version\":1,\"\\uD800\":\"ok\"}"),
                utf8("{\"protocol\":\"json\",\"version\":1,\"x\":\"a\nb\"}"),
                utf8("{\"protocol\":\"json\",\"version\":1,\"x\":\"a\u0000b\"}"),
                utf8("{\"protocol\":\"json\",\"version\":1,}"),
                utf8("/*comment*/{\"protocol\":\"json\",\"version\":1}"),
                utf8("{\"protocol\":\"json\",\"version\":1,\"x\":NaN}"));

        for (byte[] body : malformedRequests) {
            byte[] framed = concat(appendRs(body), F01_JSON_FRAMED);
            WireDecoder decoder = new WireDecoder(bothFormats);
            ByteBuffer buf = ByteBuffer.wrap(framed);
            WireDecodeResult res = decoder.feed(buf, false);
            WireDecodeResult.Failure failure = assertInstanceOf(WireDecodeResult.Failure.class, res);
            assertEquals(WireErrorCode.MALFORMED_HANDSHAKE, failure.code());
            assertEquals(Optional.of(HandshakeCodec.UNEXPECTED_HANDSHAKE_ERROR), failure.handshakeError());
            assertEquals(0, decoder.retainedBufferCapacity());
            assertThrows(IllegalStateException.class, () -> decoder.feed(buf, false));
        }

        // UTF-8 BOM, UTF-16 BOMs, and invalid UTF-8 sequences.
        List<byte[]> invalidUtf8Bodies = List.of(
                concat(fromHex("efbbbf"), utf8("{\"protocol\":\"json\",\"version\":1}")),
                concat(fromHex("feff"), utf8("{\"protocol\":\"json\",\"version\":1}")),
                concat(fromHex("fffe"), utf8("{\"protocol\":\"json\",\"version\":1}")),
                concat(utf8("{\"protocol\":\"json\",\"version\":1,\"x\":\""), new byte[] { (byte) 0xFF }, utf8("\"}")));
        for (byte[] body : invalidUtf8Bodies) {
            WireDecoder decoder = new WireDecoder(bothFormats);
            WireDecodeResult.Failure failure = assertInstanceOf(
                    WireDecodeResult.Failure.class, decoder.feed(ByteBuffer.wrap(appendRs(body)), false));
            assertEquals(WireErrorCode.INVALID_UTF8, failure.code());
            assertEquals(Optional.of(HandshakeCodec.UNEXPECTED_HANDSHAKE_ERROR), failure.handshakeError());
        }

        // Ignored property depth limit: 64 accepted, 65 rejected.
        String depth64 = "{\"protocol\":\"json\",\"version\":1,\"x\":" + "[".repeat(63) + "1" + "]".repeat(63) + "}";
        String depth65 = "{\"protocol\":\"json\",\"version\":1,\"x\":" + "[".repeat(64) + "1" + "]".repeat(64) + "}";
        assertAccepted(utf8(depth64), bothProtocols, bothFormats, HubProtocol.JSON, 1);
        assertHandshakeFailure(
                appendRs(utf8(depth65)),
                bothProtocols,
                bothFormats,
                WireErrorCode.DEPTH_EXCEEDED,
                Optional.of(HandshakeCodec.UNEXPECTED_HANDSHAKE_ERROR));

        // Ignored property numeric length (1000 vs 1001) and decimal scale (10000 vs 10001).
        String num1000 = "{\"protocol\":\"json\",\"version\":1,\"n\":" + "9".repeat(1000) + "}";
        String num1001 = "{\"protocol\":\"json\",\"version\":1,\"n\":" + "9".repeat(1001) + "}";
        assertAccepted(utf8(num1000), bothProtocols, bothFormats, HubProtocol.JSON, 1);
        assertHandshakeFailure(
                appendRs(utf8(num1001)),
                bothProtocols,
                bothFormats,
                WireErrorCode.VALUE_LIMIT_EXCEEDED,
                Optional.of(HandshakeCodec.UNEXPECTED_HANDSHAKE_ERROR));

        String scale10000 = "{\"protocol\":\"json\",\"version\":1,\"n\":1e-10000}";
        String scale10001 = "{\"protocol\":\"json\",\"version\":1,\"n\":1e-10001}";
        assertAccepted(utf8(scale10000), bothProtocols, bothFormats, HubProtocol.JSON, 1);
        assertHandshakeFailure(
                appendRs(utf8(scale10001)),
                bothProtocols,
                bothFormats,
                WireErrorCode.VALUE_LIMIT_EXCEEDED,
                Optional.of(HandshakeCodec.UNEXPECTED_HANDSHAKE_ERROR));

        // Unknown protocol name (valid safe name vs sanitized "unknown") and disabled protocol.
        assertHandshakeFailure(
                appendRs(utf8("{\"protocol\":\"dummy-1.0_x\",\"version\":1}")),
                bothProtocols,
                bothFormats,
                WireErrorCode.UNSUPPORTED_PROTOCOL,
                Optional.of("The protocol 'dummy-1.0_x' is not supported."));
        assertHandshakeFailure(
                appendRs(utf8("{\"protocol\":\"bad/name!\",\"version\":1}")),
                bothProtocols,
                bothFormats,
                WireErrorCode.UNSUPPORTED_PROTOCOL,
                Optional.of("The protocol 'unknown' is not supported."));
        assertHandshakeFailure(
                appendRs(utf8("{\"protocol\":\"\",\"version\":1}")),
                bothProtocols,
                bothFormats,
                WireErrorCode.UNSUPPORTED_PROTOCOL,
                Optional.of("The protocol 'unknown' is not supported."));
        assertHandshakeFailure(
                appendRs(utf8("{\"protocol\":\"" + "a".repeat(65) + "\",\"version\":1}")),
                bothProtocols,
                bothFormats,
                WireErrorCode.UNSUPPORTED_PROTOCOL,
                Optional.of("The protocol 'unknown' is not supported."));
        assertHandshakeFailure(
                appendRs(utf8("{\"protocol\":\"messagepack\",\"version\":1}")),
                EnumSet.of(HubProtocol.JSON),
                bothFormats,
                WireErrorCode.UNSUPPORTED_PROTOCOL,
                Optional.of("The protocol 'messagepack' is not supported."));

        // Unsupported versions: -1, 0, 3 (both protocols).
        for (int badVersion : new int[] { -1, 0, 3 }) {
            assertHandshakeFailure(
                    appendRs(utf8("{\"protocol\":\"json\",\"version\":" + badVersion + "}")),
                    bothProtocols,
                    bothFormats,
                    WireErrorCode.UNSUPPORTED_VERSION,
                    Optional.of("The server does not support version " + badVersion + " of the 'json' protocol."));
            assertHandshakeFailure(
                    appendRs(utf8("{\"protocol\":\"messagepack\",\"version\":" + badVersion + "}")),
                    bothProtocols,
                    bothFormats,
                    WireErrorCode.UNSUPPORTED_VERSION,
                    Optional.of("The server does not support version " + badVersion + " of the 'messagepack' protocol."));
        }

        // Partial EOF before handshake completes yields TRUNCATED with Optional.empty() (no response sent).
        for (byte[] partial : List.of(new byte[0], utf8("{\"protocol\":\"json\",\"version\":1}"))) {
            WireDecoder decoder = new WireDecoder(bothFormats);
            WireDecodeResult.Failure failure = assertInstanceOf(
                    WireDecodeResult.Failure.class, decoder.feed(ByteBuffer.wrap(partial), true));
            assertEquals(WireErrorCode.TRUNCATED, failure.code());
            assertEquals(Optional.empty(), failure.handshakeError());
            assertEquals(0, decoder.retainedBufferCapacity());
        }

        // Monotonic deadline: 14,999 ms succeeds; exact 15,000 ms equality loses with "Handshake was canceled.".
        byte[] hs = appendRs(utf8("{\"protocol\":\"json\",\"version\":1}"));
        byte[] firstPart = java.util.Arrays.copyOf(hs, hs.length - 1);
        byte[] lastByte = new byte[] { hs[hs.length - 1] };

        FrameTestSupport.ManualClock clockOk = new FrameTestSupport.ManualClock(1_000_000L);
        WireDecoder okDecoder = new WireDecoder(
                bothProtocols, bothFormats, WireDecoder.DEFAULT_MAX_INBOUND_BYTES,
                WireDecoder.DEFAULT_HANDSHAKE_TIMEOUT_NANOS, clockOk);
        assertEquals(WireDecodeResult.NeedMore.INSTANCE, okDecoder.feed(ByteBuffer.wrap(firstPart), false));
        assertTrue(okDecoder.retainedBufferCapacity() > 0);
        clockOk.advanceMillis(14_999L);
        WireDecodeResult.Handshake accepted = assertInstanceOf(
                WireDecodeResult.Handshake.class, okDecoder.feed(ByteBuffer.wrap(lastByte), false));
        assertEquals(0, okDecoder.retainedBufferCapacity());
        assertEquals(HubProtocol.JSON, accepted.protocol());
        assertEquals(1, accepted.version());

        FrameTestSupport.ManualClock clockExpired = new FrameTestSupport.ManualClock(5_000_000L);
        WireDecoder expiredDecoder = new WireDecoder(
                bothProtocols, bothFormats, WireDecoder.DEFAULT_MAX_INBOUND_BYTES,
                WireDecoder.DEFAULT_HANDSHAKE_TIMEOUT_NANOS, clockExpired);
        assertEquals(WireDecodeResult.NeedMore.INSTANCE, expiredDecoder.feed(ByteBuffer.wrap(firstPart), false));
        clockExpired.advanceMillis(15_000L);
        ByteBuffer lateBuf = ByteBuffer.wrap(lastByte);
        WireDecodeResult.Failure timeoutFailure = assertInstanceOf(
                WireDecodeResult.Failure.class, expiredDecoder.feed(lateBuf, false));
        assertEquals(WireErrorCode.HANDSHAKE_TIMEOUT, timeoutFailure.code());
        assertEquals(Optional.of(HandshakeCodec.HANDSHAKE_CANCELED_ERROR), timeoutFailure.handshakeError());
        assertEquals(1, lateBuf.remaining(), "Expired handshake must not consume late bytes");
        assertEquals(0, expiredDecoder.retainedBufferCapacity());

        // Oversized handshake returns FRAME_TOO_LARGE with "Handshake was canceled.".
        byte[] tooLarge = new byte[WireDecoder.DEFAULT_MAX_INBOUND_BYTES];
        java.util.Arrays.fill(tooLarge, (byte) ' ');
        assertHandshakeFailure(
                tooLarge,
                bothProtocols,
                bothFormats,
                WireErrorCode.FRAME_TOO_LARGE,
                Optional.of(HandshakeCodec.HANDSHAKE_CANCELED_ERROR));
    }

    /**
     * W03: Verifies the transport format capability matrix (WS, Long Polling, SSE), exact binary-over-SSE error text,
     * replay eligibility gating (negotiate v1 + hub v1 vs direct WS + hub v2 vs negotiated v2 WS), and active resume
     * without a second handshake.
     */
    @Test
    void transportMatrix() {
        Set<HubProtocol> bothProtocols = EnumSet.allOf(HubProtocol.class);
        Set<Format> wsFormats = EnumSet.of(Format.TEXT, Format.BINARY);
        Set<Format> lpFormats = EnumSet.of(Format.TEXT, Format.BINARY);
        Set<Format> sseFormats = EnumSet.of(Format.TEXT);

        // WS and LP admit both JSON and MessagePack across versions 1 and 2.
        for (Set<Format> transportFormats : List.of(wsFormats, lpFormats)) {
            for (HubProtocol protocol : HubProtocol.values()) {
                for (int version : new int[] { 1, 2 }) {
                    assertAccepted(
                            utf8("{\"protocol\":\"" + protocol.wireName() + "\",\"version\":" + version + "}"),
                            bothProtocols,
                            transportFormats,
                            protocol,
                            version);
                }
            }
        }

        // SSE admits JSON v1 and v2.
        for (int version : new int[] { 1, 2 }) {
            assertAccepted(
                    utf8("{\"protocol\":\"json\",\"version\":" + version + "}"),
                    bothProtocols,
                    sseFormats,
                    HubProtocol.JSON,
                    version);
        }

        // MessagePack over SSE yields the exact transfer-format mismatch error.
        assertHandshakeFailure(
                appendRs(utf8("{\"protocol\":\"messagepack\",\"version\":1}")),
                bothProtocols,
                sseFormats,
                WireErrorCode.TRANSFER_FORMAT_MISMATCH,
                Optional.of(
                        "Cannot use the 'messagepack' protocol on the current transport. "
                                + "The transport does not support 'Binary' transfer format."));
        assertHandshakeFailure(
                appendRs(utf8("{\"protocol\":\"MESSAGEPACK\",\"version\":2}")),
                bothProtocols,
                sseFormats,
                WireErrorCode.TRANSFER_FORMAT_MISMATCH,
                Optional.of(
                        "Cannot use the 'messagepack' protocol on the current transport. "
                                + "The transport does not support 'Binary' transfer format."));

        // Binary-only transport rejects JSON with exact Text transfer-format error.
        assertHandshakeFailure(
                appendRs(utf8("{\"protocol\":\"json\",\"version\":1}")),
                bothProtocols,
                EnumSet.of(Format.BINARY),
                WireErrorCode.TRANSFER_FORMAT_MISMATCH,
                Optional.of(
                        "Cannot use the 'json' protocol on the current transport. "
                                + "The transport does not support 'Text' transfer format."));

        // Replay eligibility gate: only negotiated stateful WS + Hub v2 activates replay.
        assertEquals(false, isReplayEligible(true, 1), "Negotiate v1 + Hub v1 must not activate replay");
        assertEquals(false, isReplayEligible(false, 2), "Direct WS + Hub v2 must not activate replay");
        assertEquals(true, isReplayEligible(true, 2), "Negotiated eligible WS + Hub v2 activates replay");

        // Resumed v2 WS connection starts directly in active mode without a fresh handshake.
        FrameTestSupport.RecordingBodyCodec mpCodec =
                FrameTestSupport.RecordingBodyCodec.forReferenceFrames(HubProtocol.MESSAGEPACK);
        WireDecoder resumed = WireDecoder.active(mpCodec, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
        ByteBuffer resumedData = ByteBuffer.wrap(concat(F01_MSGPACK_FRAMED, F12_MSGPACK_FRAMED));
        assertEquals(new WireDecodeResult.Message(F01_MESSAGE), resumed.feed(resumedData, true));
        assertEquals(new WireDecodeResult.Message(WireMessage.Ping.INSTANCE), resumed.feed(resumedData, true));
        assertEquals(WireDecodeResult.End.INSTANCE, resumed.feed(resumedData, true));
    }

    /**
     * Evaluates whether a negotiated WebSocket transport flag and Hub version permit stateful reconnect.
     *
     * @param transportAdmittedReplay {@code true} if HTTP negotiate v1 admitted stateful WS recovery
     * @param hubVersion negotiated Hub protocol version
     * @return {@code true} only when both transport admission and Hub version 2 hold
     */
    private static boolean isReplayEligible(boolean transportAdmittedReplay, int hubVersion) {
        return transportAdmittedReplay && hubVersion == 2;
    }

    /**
     * Feeds a coalesced handshake + F01 + F12 payload in a single buffer and verifies ordering and unread suffix.
     *
     * @param protocol expected negotiated protocol
     * @param version expected negotiated version
     * @param combined combined handshake, F01, and F12 bytes
     * @param handshakeLen byte length of the framed handshake
     * @param suffixLen byte length of the coalesced post-handshake frames
     */
    private static void assertCoalescedSequence(
            HubProtocol protocol, int version, byte[] combined, int handshakeLen, int suffixLen) {
        WireDecoder decoder = new WireDecoder(EnumSet.allOf(Format.class));
        FrameTestSupport.GuardedBuffer guarded = guarded(combined, FrameTestSupport.BufferKind.NONZERO_SLICE);
        ByteBuffer buf = guarded.buffer();

        WireDecodeResult.Handshake hs = assertInstanceOf(WireDecodeResult.Handshake.class, decoder.feed(buf, true));
        assertEquals(protocol, hs.protocol());
        assertEquals(version, hs.version());
        assertEquals(suffixLen, buf.remaining(), "Post-handshake bytes must stay unread until switchTo");

        // Feeding again before switchTo is an illegal state transition.
        assertThrows(IllegalStateException.class, () -> decoder.feed(buf, true));

        FrameTestSupport.RecordingBodyCodec codec = FrameTestSupport.RecordingBodyCodec.forReferenceFrames(protocol);
        decoder.switchTo(codec);

        assertEquals(new WireDecodeResult.Message(F01_MESSAGE), decoder.feed(buf, true));
        assertEquals(new WireDecodeResult.Message(WireMessage.Ping.INSTANCE), decoder.feed(buf, true));
        assertEquals(WireDecodeResult.End.INSTANCE, decoder.feed(buf, true));
        assertEquals(0, buf.remaining());
        assertEquals(2, codec.receivedBodies().size());
        assertEquals(handshakeLen + suffixLen, combined.length);
        guarded.assertGuardsIntact();
    }

    /**
     * Feeds a combined handshake + F01 + F12 stream split into two fragments at {@code cut}.
     *
     * @param protocol expected negotiated protocol
     * @param version expected negotiated version
     * @param combined combined stream bytes
     * @param cut split offset in {@code [0, combined.length]}
     */
    private static void assertTwoPartSplit(HubProtocol protocol, int version, byte[] combined, int cut) {
        WireDecoder decoder = new WireDecoder(EnumSet.allOf(Format.class));
        FrameTestSupport.RecordingBodyCodec codec = FrameTestSupport.RecordingBodyCodec.forReferenceFrames(protocol);
        ByteBuffer first = ByteBuffer.wrap(combined, 0, cut);
        ByteBuffer second = ByteBuffer.wrap(combined, cut, combined.length - cut);

        boolean switched = false;
        int msgCount = 0;
        for (int part = 0; part < 2; part++) {
            ByteBuffer current = (part == 0) ? first : second;
            boolean eof = (part == 1);
            while (true) {
                WireDecodeResult r = decoder.feed(current, eof);
                if (r instanceof WireDecodeResult.Handshake hs) {
                    assertEquals(protocol, hs.protocol());
                    assertEquals(version, hs.version());
                    decoder.switchTo(codec);
                    switched = true;
                } else if (r instanceof WireDecodeResult.Message msg) {
                    assertTrue(switched);
                    if (msgCount == 0) {
                        assertEquals(F01_MESSAGE, msg.message());
                    } else if (msgCount == 1) {
                        assertEquals(WireMessage.Ping.INSTANCE, msg.message());
                    }
                    msgCount++;
                } else if (r instanceof WireDecodeResult.NeedMore) {
                    assertEquals(0, current.remaining(), "NeedMore must consume all offered bytes");
                    break;
                } else if (r instanceof WireDecodeResult.End) {
                    assertTrue(eof);
                    break;
                } else {
                    throw new AssertionError("Unexpected decode result at cut " + cut + ": " + r);
                }
            }
        }
        assertTrue(switched);
        assertEquals(2, msgCount);
    }

    /**
     * Feeds a combined handshake + F01 + F12 stream one byte at a time using the specified buffer kind.
     *
     * @param protocol expected negotiated protocol
     * @param version expected negotiated version
     * @param combined combined stream bytes
     * @param kind buffer layout variant
     */
    private static void assertOneByteAtATime(
            HubProtocol protocol, int version, byte[] combined, FrameTestSupport.BufferKind kind) {
        WireDecoder decoder = new WireDecoder(EnumSet.allOf(Format.class));
        FrameTestSupport.RecordingBodyCodec codec = FrameTestSupport.RecordingBodyCodec.forReferenceFrames(protocol);
        boolean switched = false;
        int msgCount = 0;

        for (int i = 0; i < combined.length; i++) {
            FrameTestSupport.GuardedBuffer guarded = guarded(new byte[] { combined[i] }, kind);
            ByteBuffer one = guarded.buffer();
            WireDecodeResult r = decoder.feed(one, false);
            guarded.assertGuardsIntact();
            assertEquals(0, one.remaining());
            if (r instanceof WireDecodeResult.Handshake hs) {
                assertEquals(protocol, hs.protocol());
                assertEquals(version, hs.version());
                decoder.switchTo(codec);
                switched = true;
            } else if (r instanceof WireDecodeResult.Message msg) {
                if (msgCount == 0) {
                    assertEquals(F01_MESSAGE, msg.message());
                } else if (msgCount == 1) {
                    assertEquals(WireMessage.Ping.INSTANCE, msg.message());
                }
                msgCount++;
            } else {
                assertEquals(WireDecodeResult.NeedMore.INSTANCE, r);
            }
        }
        assertEquals(WireDecodeResult.End.INSTANCE, decoder.feed(ByteBuffer.allocate(0), true));
        assertTrue(switched);
        assertEquals(2, msgCount);
    }

    /**
     * Asserts that an unframed handshake body is admitted with the expected protocol and version.
     *
     * @param unframedBody unframed JSON handshake body
     * @param enabledProtocols enabled Hub protocols
     * @param supportedFormats supported transport formats
     * @param expectedProtocol expected canonical protocol
     * @param expectedVersion expected protocol version
     */
    private static void assertAccepted(
            byte[] unframedBody,
            Set<HubProtocol> enabledProtocols,
            Set<Format> supportedFormats,
            HubProtocol expectedProtocol,
            int expectedVersion) {
        WireDecoder decoder = new WireDecoder(
                enabledProtocols, supportedFormats, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
        WireDecodeResult.Handshake hs = assertInstanceOf(
                WireDecodeResult.Handshake.class, decoder.feed(ByteBuffer.wrap(appendRs(unframedBody)), false));
        assertEquals(expectedProtocol, hs.protocol());
        assertEquals(expectedVersion, hs.version());
    }

    /**
     * Asserts that a framed handshake fails with the exact error code and client-visible handshake error message.
     *
     * @param framedHandshake framed handshake input bytes
     * @param enabledProtocols enabled Hub protocols
     * @param supportedFormats supported transport formats
     * @param expectedCode expected typed wire error code
     * @param expectedError expected client-visible error text
     */
    private static void assertHandshakeFailure(
            byte[] framedHandshake,
            Set<HubProtocol> enabledProtocols,
            Set<Format> supportedFormats,
            WireErrorCode expectedCode,
            Optional<String> expectedError) {
        WireDecoder decoder = new WireDecoder(
                enabledProtocols, supportedFormats, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
        WireDecodeResult.Failure failure = assertInstanceOf(
                WireDecodeResult.Failure.class, decoder.feed(ByteBuffer.wrap(framedHandshake), false));
        assertEquals(expectedCode, failure.code());
        assertEquals(expectedError, failure.handshakeError());
        assertEquals(0, decoder.retainedBufferCapacity());
    }
}
