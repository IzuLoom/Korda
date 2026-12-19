package io.github.izuloom.korda.signalr.internal.wire.frame;

import static io.github.izuloom.korda.signalr.internal.wire.frame.FrameTestSupport.appendRs;
import static io.github.izuloom.korda.signalr.internal.wire.frame.FrameTestSupport.fromHex;
import static io.github.izuloom.korda.signalr.internal.wire.frame.FrameTestSupport.utf8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.signalr.HubValue;
import io.github.izuloom.korda.signalr.spi.Format;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * Verifies all nine {@link WireMessage} variants, {@link WireValue} bound/unbindable behavior, {@link HubProtocol}
 * resolution, {@link WireDecoder} state machine guards, and {@link WireEncoder} error handling and isolation.
 */
final class WireModelAndEncoderTest {

    /** Text output must be a nonblank UTF-8 record without a BOM or embedded record separator. */
    @Test
    void rejectInvalidTextBeforeFraming() {
        for (byte[] bytes : List.of(utf8(" \r\n\t"), fromHex("efbbbf7b7d"), fromHex("c0af"),
                fromHex("eda080"), fromHex("f09f98"), fromHex("007b007d"))) {
            var codec = new FrameTestSupport.RecordingBodyCodec(HubProtocol.JSON,
                    body -> { throw new AssertionError("Unexpected read"); },
                    (message, maximum) -> new BodyWriteResult.Encoded(bytes));
            var failure = assertInstanceOf(WireEncodeResult.Failure.class,
                    WireEncoder.encode(codec, WireMessage.Ping.INSTANCE));
            assertEquals(WireErrorCode.SERIALIZATION_FAILED, failure.code());
        }
    }

    /** Header identity is exact decoded string equality, independently of the source map's key policy. */
    @Test
    void rejectDuplicateHeaderNames() {
        var headers = new IdentityHashMap<String, String>();
        headers.put(new String("key"), "a");
        headers.put(new String("key"), "b");
        assertEquals(2, headers.size());
        assertThrows(IllegalArgumentException.class, () -> new WireMessage.CancelInvocation(headers, "id"));
        var distinct = Map.of("key", "", "Key", "other");
        assertEquals(distinct, new WireMessage.CancelInvocation(distinct, "id").headers());
    }

    /** Preserve valid supplementary characters but reject isolated surrogate code units in envelope strings. */
    @Test
    void validateEnvelopeStrings() {
        for (String invalid : List.of("\uD800", "a\uDC00", "\uD800x")) {
            assertThrows(IllegalArgumentException.class,
                    () -> new WireMessage.CancelInvocation(Map.of(invalid, "ok"), "id"));
            assertThrows(IllegalArgumentException.class,
                    () -> new WireMessage.CancelInvocation(Map.of("key", invalid), "id"));
            assertThrows(IllegalArgumentException.class, () -> new WireMessage.CancelInvocation(Map.of(), invalid));
            assertThrows(IllegalArgumentException.class, () -> WireMessage.normalizeInvocationId(invalid));
            assertThrows(IllegalArgumentException.class,
                    () -> new WireMessage.Invocation(Map.of(), Optional.of(invalid), "Echo", List.of(), List.of()));
            assertThrows(IllegalArgumentException.class,
                    () -> new WireMessage.StreamInvocation(Map.of(), "id", invalid, List.of(), List.of()));
            assertThrows(IllegalArgumentException.class,
                    () -> new WireMessage.StreamInvocation(Map.of(), "id", "Echo", List.of(), List.of(invalid)));
            assertThrows(IllegalArgumentException.class, () -> new WireMessage.Completion.Outcome.Error(invalid));
            assertThrows(IllegalArgumentException.class, () -> new WireMessage.Close(Optional.of(invalid), false));
        }
        var invocation = new WireMessage.Invocation(Map.of("名", "😀"), Optional.of(" 00 "), "😺",
                List.of(), List.of("🦊"));
        assertEquals("😺", invocation.target());
        assertEquals(" 00 ", invocation.invocationId().orElseThrow());
        assertEquals("🦊", invocation.streamIds().getFirst());
        assertEquals("😀", invocation.headers().get("名"));
    }

    /** Count the UTF-8 and JSON escape expansion plus the separator against the fixed handshake reply ceiling. */
    @Test
    void handshakeErrorFramedLimit() {
        String prefix = "水😀\u001e";
        int fixedBytes = utf8("{\"error\":\"水😀\\u001E\"}\u001e").length;
        for (int delta : new int[] {-1, 0, 1}) {
            int length = WireEncoder.MAX_OUTBOUND_FRAMED_BYTES + delta;
            String error = prefix + "x".repeat(length - fixedBytes);
            WireEncodeResult result = WireEncoder.handshake(Optional.of(error));
            if (delta > 0) {
                assertEquals(WireErrorCode.FRAME_TOO_LARGE,
                        assertInstanceOf(WireEncodeResult.Failure.class, result).code());
            } else {
                byte[] framed = assertInstanceOf(WireEncodeResult.Encoded.class, result).payload().toByteArray();
                assertEquals(length, framed.length);
                assertEquals(TextFrameParser.RECORD_SEPARATOR, framed[length - 1]);
                assertEquals(new HandshakeCodec.ResponseParseResult.Parsed(new HandshakeCodec.Response(Optional.of(error))),
                        HandshakeCodec.parseResponse(java.util.Arrays.copyOf(framed, length - 1)));
            }
        }
        var expanded = WireEncoder.handshake(Optional.of("\u001e".repeat(12_000)));
        assertEquals(WireErrorCode.FRAME_TOO_LARGE, assertInstanceOf(WireEncodeResult.Failure.class, expanded).code());
    }

    /** A Close ends either decoder immediately, even with a complete Ping in the very same buffer. */
    @Test
    void closeStopsDecodingAndReleasesStorage() {
        for (HubProtocol protocol : HubProtocol.values()) {
            boolean text = protocol == HubProtocol.JSON;
            byte[] close = text ? appendRs(utf8("{\"type\":7}")) : fromHex("049307c0c2");
            byte[] ping = text ? FrameTestSupport.F12_JSON_FRAMED : FrameTestSupport.F12_MSGPACK_FRAMED;
            var message = new WireMessage.Close(Optional.empty(), false);
            var codec = new FrameTestSupport.RecordingBodyCodec(protocol, body -> new BodyReadResult.Decoded(message),
                    (m, limit) -> { throw new AssertionError("Unexpected write"); });
            WireDecoder decoder = WireDecoder.active(codec, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
            int cut = close.length - 1;
            assertEquals(WireDecodeResult.NeedMore.INSTANCE, decoder.feed(ByteBuffer.wrap(close, 0, cut), false));
            assertTrue(decoder.retainedBufferCapacity() > 0);
            ByteBuffer input = ByteBuffer.wrap(FrameTestSupport.concat(close, ping)).position(cut);
            assertEquals(new WireDecodeResult.Message(message), decoder.feed(input, true));
            assertThrows(IllegalStateException.class, () -> decoder.feed(input, true));
            assertThrows(IllegalStateException.class, decoder::discardPartialOnDetach);
            assertEquals(ping.length, input.remaining());
            assertEquals(1, codec.receivedBodies().size());
            assertEquals(0, decoder.retainedBufferCapacity());
        }
    }

    /** Reentry while a codec owns a complete frame must not advance or detach the next frame. */
    @Test
    void rejectOverlappingDecoderOperations() {
        WireDecoder decoder = new WireDecoder(EnumSet.allOf(Format.class));
        ByteBuffer handshake = ByteBuffer.wrap(appendRs(utf8("{\"protocol\":\"json\",\"version\":1}")));
        assertInstanceOf(WireDecodeResult.Handshake.class, decoder.feed(handshake, false));
        ByteBuffer partial = ByteBuffer.wrap(utf8("{"));
        decoder.switchTo(new FrameTestSupport.RecordingBodyCodec(HubProtocol.JSON, body -> {
            assertThrows(IllegalStateException.class, () -> decoder.feed(partial, false));
            assertThrows(IllegalStateException.class, decoder::discardPartialOnDetach);
            var other = new FutureTask<>(() -> assertThrows(IllegalStateException.class,
                    () -> decoder.feed(partial, false)));
            Thread.startVirtualThread(other);
            try {
                other.get(5, TimeUnit.SECONDS);
            } catch (Exception failure) {
                other.cancel(true);
                throw new AssertionError("Concurrent feed must be refused immediately", failure);
            }
            return new BodyReadResult.Decoded(WireMessage.Ping.INSTANCE);
        }, (m, limit) -> { throw new AssertionError("Unexpected write"); }));
        ByteBuffer ping = ByteBuffer.wrap(FrameTestSupport.F12_JSON_FRAMED);
        assertEquals(new WireDecodeResult.Message(WireMessage.Ping.INSTANCE), decoder.feed(ping, true));
        assertEquals(0, partial.position());
        assertEquals(WireDecodeResult.End.INSTANCE, decoder.feed(ping, true));
    }

    /**
     * Verifies ASCII case-insensitive {@link HubProtocol#resolve(String)} and metadata accessors.
     */
    @Test
    void hubProtocolResolution() {
        assertEquals("json", HubProtocol.JSON.wireName());
        assertEquals(Format.TEXT, HubProtocol.JSON.transferFormat());
        assertEquals("messagepack", HubProtocol.MESSAGEPACK.wireName());
        assertEquals(Format.BINARY, HubProtocol.MESSAGEPACK.transferFormat());

        assertEquals(Optional.of(HubProtocol.JSON), HubProtocol.resolve("json"));
        assertEquals(Optional.of(HubProtocol.JSON), HubProtocol.resolve("JSON"));
        assertEquals(Optional.of(HubProtocol.JSON), HubProtocol.resolve("JsOn"));
        assertEquals(Optional.of(HubProtocol.MESSAGEPACK), HubProtocol.resolve("messagepack"));
        assertEquals(Optional.of(HubProtocol.MESSAGEPACK), HubProtocol.resolve("MessagePack"));
        assertEquals(Optional.empty(), HubProtocol.resolve(null));
        assertEquals(Optional.empty(), HubProtocol.resolve(""));
        assertEquals(Optional.empty(), HubProtocol.resolve("json "));
        assertEquals(Optional.empty(), HubProtocol.resolve("msgpack"));
        // Non-ASCII Turkish dotted capital I must never match ASCII 'i'.
        assertEquals(Optional.empty(), HubProtocol.resolve("messagepack\u0130"));
    }

    /**
     * Verifies {@link WireValue.Bound}, {@link WireValue.Unbindable}, and redacted diagnostic {@code toString()}.
     */
    @Test
    void wireValueBoundAndUnbindable() {
        HubValue secretText = new HubValue.Text("super-secret-payload");
        WireValue bound = WireValue.of(secretText);
        assertTrue(bound.isBindable());
        assertEquals(secretText, bound.toHubValue());
        assertFalse(bound.toString().contains("super-secret-payload"));

        WireValue unbindable = WireValue.unbindable("unsupported-msgpack-ext");
        assertFalse(unbindable.isBindable());
        assertThrows(IllegalStateException.class, unbindable::toHubValue);
        assertFalse(unbindable.toString().contains("super-secret-payload"));
        assertThrows(IllegalArgumentException.class, () -> WireValue.unbindable(""));
    }

    /**
     * Verifies all nine {@link WireMessage} variants, trackability flags, immutable ordered copies, legacy empty ID
     * normalization on type 1, distinct {@link WireMessage.Completion.Outcome} states, and redacted {@code toString()}.
     */
    @Test
    void allNineWireMessageVariantsAndImmutability() {
        LinkedHashMap<String, String> mutableHeaders = new LinkedHashMap<>();
        mutableHeaders.put("Z-Header", "secret-val-1");
        mutableHeaders.put("A-Header", "secret-val-2");
        List<WireValue> mutableArgs = new ArrayList<>();
        mutableArgs.add(WireValue.of(new HubValue.Text("secret-arg")));
        List<String> mutableStreams = new ArrayList<>();
        mutableStreams.add("stream-001");

        // Type 1: Invocation with ID, preserving exact spelling and header insertion order.
        WireMessage.Invocation inv = new WireMessage.Invocation(
                mutableHeaders, Optional.of(" 007 "), "SecretMethod", mutableArgs, mutableStreams);
        mutableHeaders.put("Injected", "bad");
        mutableArgs.clear();
        mutableStreams.clear();
        assertEquals(1, inv.type());
        assertTrue(inv.isTrackable());
        assertEquals(Optional.of(" 007 "), inv.invocationId());
        assertEquals(List.of("Z-Header", "A-Header"), List.copyOf(inv.headers().keySet()));
        assertEquals(1, inv.arguments().size());
        assertEquals(List.of("stream-001"), inv.streamIds());
        assertFalse(inv.toString().contains("secret"));
        assertFalse(inv.toString().contains("007"));
        assertFalse(inv.toString().contains("SecretMethod"));

        // Type 1 legacy empty string invocationId normalizes to Optional.empty().
        WireMessage.Invocation notif = new WireMessage.Invocation(
                Map.of(), Optional.of(""), "Notify", List.of(), List.of());
        assertEquals(Optional.empty(), notif.invocationId());
        assertEquals(Optional.empty(), WireMessage.normalizeInvocationId(null));
        assertEquals(Optional.empty(), WireMessage.normalizeInvocationId(""));
        assertEquals(Optional.of("01"), WireMessage.normalizeInvocationId("01"));
        assertThrows(IllegalArgumentException.class, () -> new WireMessage.Invocation(
                Map.of(), Optional.empty(), "", List.of(), List.of()));

        // Type 2: StreamItem.
        WireMessage.StreamItem item = new WireMessage.StreamItem(
                Map.of("h", "v"), "stream-001", WireValue.of(HubValue.Null.INSTANCE));
        assertEquals(2, item.type());
        assertTrue(item.isTrackable());
        assertFalse(item.toString().contains("stream-001"));
        assertThrows(IllegalArgumentException.class, () -> new WireMessage.StreamItem(
                Map.of(), "", WireValue.of(HubValue.Null.INSTANCE)));

        // Type 3: Completion with Error vs VoidResult vs Result(null) vs Result(value).
        WireMessage.Completion.Outcome errOutcome = new WireMessage.Completion.Outcome.Error("secret-boom");
        WireMessage.Completion.Outcome voidOutcome = WireMessage.Completion.Outcome.VoidResult.INSTANCE;
        WireMessage.Completion.Outcome nullResult =
                new WireMessage.Completion.Outcome.Result(WireValue.of(HubValue.Null.INSTANCE));
        WireMessage.Completion.Outcome valResult =
                new WireMessage.Completion.Outcome.Result(WireValue.of(new HubValue.Bool(false)));
        assertNotEquals(voidOutcome, nullResult, "Explicit null result must be distinct from VoidResult");
        assertNotEquals(errOutcome, voidOutcome);
        assertNotEquals(nullResult, valResult);
        assertFalse(errOutcome.toString().contains("secret-boom"));

        WireMessage.Completion comp = new WireMessage.Completion(Map.of(), "inv-3", nullResult);
        assertEquals(3, comp.type());
        assertTrue(comp.isTrackable());
        assertFalse(comp.toString().contains("inv-3"));

        // Type 4: StreamInvocation.
        WireMessage.StreamInvocation sinv = new WireMessage.StreamInvocation(
                Map.of(), "inv-4", "StreamMethod", List.of(), List.of("up-1"));
        assertEquals(4, sinv.type());
        assertTrue(sinv.isTrackable());
        assertThrows(IllegalArgumentException.class, () -> new WireMessage.StreamInvocation(
                Map.of(), "", "StreamMethod", List.of(), List.of()));

        // Type 5: CancelInvocation.
        WireMessage.CancelInvocation cancel = new WireMessage.CancelInvocation(Map.of(), "inv-5");
        assertEquals(5, cancel.type());
        assertTrue(cancel.isTrackable());
        assertThrows(IllegalArgumentException.class, () -> new WireMessage.CancelInvocation(Map.of(), ""));

        // Type 6: Ping.
        assertEquals(6, WireMessage.Ping.INSTANCE.type());
        assertFalse(WireMessage.Ping.INSTANCE.isTrackable());

        // Type 7: Close.
        WireMessage.Close close = new WireMessage.Close(Optional.of("secret-reason"), true);
        assertEquals(7, close.type());
        assertFalse(close.isTrackable());
        assertFalse(close.toString().contains("secret-reason"));

        // Type 8: Ack.
        WireMessage.Ack ack = new WireMessage.Ack(42L);
        assertEquals(8, ack.type());
        assertFalse(ack.isTrackable());

        // Type 9: Sequence.
        WireMessage.Sequence seq = new WireMessage.Sequence(99L);
        assertEquals(9, seq.type());
        assertFalse(seq.isTrackable());
    }

    /**
     * Verifies {@link WireDecoder} state machine transitions: {@code switchTo} before handshake, mismatched protocol
     * codec, double {@code switchTo}, {@code feed} before {@code switchTo}, and {@code feed}/{@code switchTo} after
     * terminal {@link WireDecodeResult.End} or {@link WireDecodeResult.Failure}.
     */
    @Test
    void decoderStateMachineGuardsAndSkippedFrames() {
        BodyCodec jsonCodec = FrameTestSupport.RecordingBodyCodec.forReferenceFrames(HubProtocol.JSON);
        BodyCodec mpCodec = FrameTestSupport.RecordingBodyCodec.forReferenceFrames(HubProtocol.MESSAGEPACK);

        WireDecoder decoder = new WireDecoder(EnumSet.allOf(Format.class));
        // Cannot switchTo or discardPartialOnDetach before handshake completes.
        assertThrows(IllegalStateException.class, () -> decoder.switchTo(jsonCodec));
        assertThrows(IllegalStateException.class, decoder::discardPartialOnDetach);

        ByteBuffer hs = ByteBuffer.wrap(appendRs(utf8("{\"protocol\":\"json\",\"version\":1}")));
        assertEquals(new WireDecodeResult.Handshake(HubProtocol.JSON, 1), decoder.feed(hs, false));

        // Cannot feed again before switchTo, and cannot switchTo wrong protocol.
        assertThrows(IllegalStateException.class, () -> decoder.feed(ByteBuffer.allocate(0), false));
        assertThrows(IllegalStateException.class, () -> decoder.switchTo(mpCodec));

        // Valid single-use switchTo succeeds; second switchTo throws.
        decoder.switchTo(jsonCodec);
        assertThrows(IllegalStateException.class, () -> decoder.switchTo(jsonCodec));

        // Skipped(99) followed by Ping then clean End; post-End feed/switchTo/discard throw.
        ByteBuffer frames = ByteBuffer.wrap(
                FrameTestSupport.concat(appendRs(utf8("{\"type\":99}")), FrameTestSupport.F12_JSON_FRAMED));
        assertEquals(new WireDecodeResult.Skipped(99), decoder.feed(frames, true));
        assertEquals(new WireDecodeResult.Message(WireMessage.Ping.INSTANCE), decoder.feed(frames, true));
        assertEquals(WireDecodeResult.End.INSTANCE, decoder.feed(frames, true));
        assertEquals(0, decoder.retainedBufferCapacity());

        assertThrows(IllegalStateException.class, () -> decoder.feed(ByteBuffer.allocate(0), true));
        assertThrows(IllegalStateException.class, () -> decoder.switchTo(jsonCodec));
        assertThrows(IllegalStateException.class, decoder::discardPartialOnDetach);
    }

    /**
     * Verifies {@link WireEncoder} handshake responses, explicit {@code maxFramedBytes} overload, empty body and
     * literal {@code 0x1E} rejection, and {@link BodyWriteResult} defensive cloning.
     */
    @Test
    void wireEncoderHandshakeAndSafetyChecks() {
        // Success handshake response is exact bytes 7B 7D 1E.
        WireEncodeResult.Encoded okHs = assertInstanceOf(
                WireEncodeResult.Encoded.class, WireEncoder.handshake(Optional.empty()));
        assertArrayEquals(fromHex("7b7d1e"), okHs.payload().toByteArray());

        // Error handshake response escapes quotes, backslashes, and control characters including 0x1E.
        WireEncodeResult.Encoded errHs = assertInstanceOf(
                WireEncodeResult.Encoded.class,
                WireEncoder.handshake(Optional.of("Bad \"proto\" \u001e line")));
        byte[] errBytes = errHs.payload().toByteArray();
        assertEquals(TextFrameParser.RECORD_SEPARATOR, errBytes[errBytes.length - 1]);
        for (int i = 0; i < errBytes.length - 1; i++) {
            assertNotEquals(TextFrameParser.RECORD_SEPARATOR, errBytes[i], "Escaped JSON must not contain raw 0x1E");
        }
        HandshakeCodec.ResponseParseResult.Parsed parsedResp = assertInstanceOf(
                HandshakeCodec.ResponseParseResult.Parsed.class,
                HandshakeCodec.parseResponse(java.util.Arrays.copyOf(errBytes, errBytes.length - 1)));
        assertEquals(Optional.of("Bad \"proto\" \u001e line"), parsedResp.response().error());

        // Oversized handshake error fails FRAME_TOO_LARGE with zero bytes published.
        WireEncodeResult.Failure tooBigHs = assertInstanceOf(
                WireEncodeResult.Failure.class,
                WireEncoder.handshake(Optional.of("x".repeat(WireEncoder.MAX_OUTBOUND_FRAMED_BYTES))));
        assertEquals(WireErrorCode.FRAME_TOO_LARGE, tooBigHs.code());

        // Unpaired surrogate in handshake error fails SERIALIZATION_FAILED.
        WireEncodeResult.Failure badSurrogateHs = assertInstanceOf(
                WireEncodeResult.Failure.class,
                WireEncoder.handshake(Optional.of("bad-\uD800-surrogate")));
        assertEquals(WireErrorCode.SERIALIZATION_FAILED, badSurrogateHs.code());

        // Reject empty unframed body from BodyCodec.
        BodyCodec emptyCodec = new FrameTestSupport.RecordingBodyCodec(
                HubProtocol.JSON,
                b -> new BodyReadResult.Decoded(WireMessage.Ping.INSTANCE),
                (m, cap) -> new BodyWriteResult.Encoded(new byte[0]));
        WireEncodeResult.Failure emptyFail = assertInstanceOf(
                WireEncodeResult.Failure.class, WireEncoder.encode(emptyCodec, WireMessage.Ping.INSTANCE));
        assertEquals(WireErrorCode.SERIALIZATION_FAILED, emptyFail.code());

        // Reject literal 0x1E inside JSON unframed body.
        BodyCodec rsLeakCodec = new FrameTestSupport.RecordingBodyCodec(
                HubProtocol.JSON,
                b -> new BodyReadResult.Decoded(WireMessage.Ping.INSTANCE),
                (m, cap) -> new BodyWriteResult.Encoded(new byte[] { '{', 0x1E, '}' }));
        WireEncodeResult.Failure rsFail = assertInstanceOf(
                WireEncodeResult.Failure.class, WireEncoder.encode(rsLeakCodec, WireMessage.Ping.INSTANCE));
        assertEquals(WireErrorCode.SERIALIZATION_FAILED, rsFail.code());

        // Explicit package-private maxFramedBytes overload enforces smaller ceiling cleanly.
        BodyCodec jsonCodec = FrameTestSupport.RecordingBodyCodec.forReferenceFrames(HubProtocol.JSON);
        WireEncodeResult.Encoded fits11 = assertInstanceOf(
                WireEncodeResult.Encoded.class, WireEncoder.encode(jsonCodec, WireMessage.Ping.INSTANCE, 11));
        assertEquals(11, fits11.payload().length());
        WireEncodeResult.Failure fails10 = assertInstanceOf(
                WireEncodeResult.Failure.class, WireEncoder.encode(jsonCodec, WireMessage.Ping.INSTANCE, 10));
        assertEquals(WireErrorCode.FRAME_TOO_LARGE, fails10.code());

        // BodyWriteResult.Encoded clones input and output arrays defensively.
        byte[] src = new byte[] { 1, 2, 3 };
        BodyWriteResult.Encoded bwr = new BodyWriteResult.Encoded(src);
        src[0] = 99;
        byte[] out = bwr.unframedBytes();
        assertArrayEquals(new byte[] { 1, 2, 3 }, out);
        out[0] = 88;
        assertArrayEquals(new byte[] { 1, 2, 3 }, bwr.unframedBytes());
    }
}
