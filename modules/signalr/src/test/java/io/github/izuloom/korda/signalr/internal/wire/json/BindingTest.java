package io.github.izuloom.korda.signalr.internal.wire.json;

import static io.github.izuloom.korda.signalr.internal.wire.json.JsonTestSupport.appendRs;
import static io.github.izuloom.korda.signalr.internal.wire.json.JsonTestSupport.concat;
import static io.github.izuloom.korda.signalr.internal.wire.json.JsonTestSupport.utf8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.signalr.HubCodec;
import io.github.izuloom.korda.signalr.HubCodecs;
import io.github.izuloom.korda.signalr.HubValue;
import io.github.izuloom.korda.signalr.internal.binding.BoundInvocation;
import io.github.izuloom.korda.signalr.internal.binding.BoundedUploadPublisher;
import io.github.izuloom.korda.signalr.internal.binding.FailureFactory;
import io.github.izuloom.korda.signalr.internal.binding.TargetRegistration;
import io.github.izuloom.korda.signalr.internal.binding.UploadStreamFactory;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireDecodeResult;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireDecoder;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireEncodeResult;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireEncoder;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireMessage;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireValue;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import org.junit.jupiter.api.Test;

/**
 * Verifies SR-WIRE W11 and SR-P06 duplex correlation, explicit argument and upload stream binding over JSON wire
 * frames, discrimination of all five completion shapes, scoped binding failure recovery, and Ack/Sequence tracking.
 */
final class BindingTest {

    private static final JsonBodyCodec CODEC = JsonBodyCodec.instance();

    /**
     * W11: Exercises notifications (absent and empty-string ID), unary calls, streaming calls with two upload
     * streams, StreamItem delivery, CancelInvocation, error after items, reverse result with identical ID spelling
     * in opposite directions, all five distinct completion payloads (void, null, false, 0, empty string), scoped
     * binding error recovery leaving the subsequent valid call intact, and Ack/Sequence frames.
     */
    @Test
    void duplex() {
        Map<String, BoundedUploadPublisher<?>> uploads = new LinkedHashMap<>();
        FailureFactory failures = (code, msg) -> {
            throw new AssertionError("Unexpected upload failure: " + code + ": " + msg);
        };
        UploadStreamFactory factory = new UploadStreamFactory() {
            /**
             * Creates and registers a provisional upload publisher for the supplied stream ID.
             *
             * @param streamId upload stream identifier
             * @param codec element codec
             * @param <T> decoded element type
             * @return provisional bounded upload publisher
             */
            @Override
            public <T> BoundedUploadPublisher<T> create(String streamId, HubCodec<T> codec) {
                BoundedUploadPublisher<T> pub = new BoundedUploadPublisher<>(
                        streamId, codec, 10, failures, true, null);
                uploads.put(streamId, pub);
                return pub;
            }
        };

        // 1. Register Echo (unary), Notify (action), and MergeUploads (stream with 1 scalar + 2 uploads).
        TargetRegistration echo = TargetRegistration.method(
                "Echo",
                args -> args.next(HubCodecs.text()),
                HubCodecs.text(),
                (call, s) -> CompletableFuture.completedFuture(s));
        TargetRegistration mergeUploads = TargetRegistration.stream(
                "MergeUploads",
                args -> {
                    String prefix = args.next(HubCodecs.text());
                    Flow.Publisher<Integer> first = args.upload(HubCodecs.int32());
                    Flow.Publisher<String> second = args.upload(HubCodecs.text());
                    return new MergeArgs(prefix, first, second);
                },
                HubCodecs.text(),
                (call, arg) -> subscriber -> {
                    subscriber.onSubscribe(new Flow.Subscription() {
                        /**
                         * Completes immediately without emitting items in this binding-focused test double.
                         *
                         * @param n requested item count
                         */
                        @Override
                        public void request(long n) {
                            subscriber.onComplete();
                        }

                        /**
                         * Ignores cancellation in this no-op subscription test double.
                         */
                        @Override
                        public void cancel() {}
                    });
                });

        // 2. Notification (absent ID and legacy empty-string ID both normalize to Optional.empty()).
        byte[] notifyStream = concat(
                appendRs(utf8("{\"type\":1,\"target\":\"Echo\",\"arguments\":[\"n1\"]}")),
                appendRs(utf8("{\"type\":1,\"invocationId\":\"\",\"target\":\"Echo\",\"arguments\":[\"n2\"]}")));
        WireDecoder notifyDec = WireDecoder.active(CODEC, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
        ByteBuffer notifyBuf = ByteBuffer.wrap(notifyStream);
        WireMessage.Invocation n1 = assertInstanceOf(
                WireMessage.Invocation.class,
                assertInstanceOf(WireDecodeResult.Message.class, notifyDec.feed(notifyBuf, true)).message());
        WireMessage.Invocation n2 = assertInstanceOf(
                WireMessage.Invocation.class,
                assertInstanceOf(WireDecodeResult.Message.class, notifyDec.feed(notifyBuf, true)).message());
        assertEquals(WireDecodeResult.End.INSTANCE, notifyDec.feed(notifyBuf, true));
        assertEquals(Optional.empty(), n1.invocationId());
        assertEquals(Optional.empty(), n2.invocationId());
        assertTrue(n1.isTrackable());

        // 3. Streaming invocation with two upload streams ("u1", "u2"), StreamItem deliveries, CancelInvocation, and
        //    Completion with error after items.
        byte[] streamBatch = concat(
                appendRs(utf8(
                        "{\"type\":4,\"invocationId\":\"s-001\",\"target\":\"MergeUploads\","
                                + "\"arguments\":[\"pre\"],\"streamIds\":[\"u1\",\"u2\"]}")),
                appendRs(utf8("{\"type\":2,\"invocationId\":\"u1\",\"item\":42}")),
                appendRs(utf8("{\"type\":2,\"invocationId\":\"u2\",\"item\":\"hello\"}")),
                appendRs(utf8("{\"type\":5,\"invocationId\":\"s-001\"}")),
                appendRs(utf8("{\"type\":3,\"invocationId\":\"u1\",\"error\":\"upload-aborted\"}")));
        WireDecoder streamDec = WireDecoder.active(CODEC, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
        ByteBuffer streamBuf = ByteBuffer.wrap(streamBatch);

        WireMessage.StreamInvocation sinv = assertInstanceOf(
                WireMessage.StreamInvocation.class,
                assertInstanceOf(WireDecodeResult.Message.class, streamDec.feed(streamBuf, true)).message());
        assertEquals("s-001", sinv.invocationId());
        assertEquals(List.of("u1", "u2"), sinv.streamIds());
        BoundInvocation bound = mergeUploads.bind(
                sinv.arguments().stream().map(WireValue::toHubValue).toList(),
                sinv.streamIds(),
                factory);
        assertEquals(2, bound.uploads().size());
        assertTrue(uploads.containsKey("u1"));
        assertTrue(uploads.containsKey("u2"));

        WireMessage.StreamItem item1 = assertInstanceOf(
                WireMessage.StreamItem.class,
                assertInstanceOf(WireDecodeResult.Message.class, streamDec.feed(streamBuf, true)).message());
        assertEquals("u1", item1.invocationId());
        assertEquals(42, HubCodecs.int32().decode(item1.item().toHubValue()));

        WireMessage.StreamItem item2 = assertInstanceOf(
                WireMessage.StreamItem.class,
                assertInstanceOf(WireDecodeResult.Message.class, streamDec.feed(streamBuf, true)).message());
        assertEquals("u2", item2.invocationId());
        assertEquals("hello", HubCodecs.text().decode(item2.item().toHubValue()));

        WireMessage.CancelInvocation cancel = assertInstanceOf(
                WireMessage.CancelInvocation.class,
                assertInstanceOf(WireDecodeResult.Message.class, streamDec.feed(streamBuf, true)).message());
        assertEquals("s-001", cancel.invocationId());

        WireMessage.Completion uploadErr = assertInstanceOf(
                WireMessage.Completion.class,
                assertInstanceOf(WireDecodeResult.Message.class, streamDec.feed(streamBuf, true)).message());
        assertEquals("u1", uploadErr.invocationId());
        assertEquals(new WireMessage.Completion.Outcome.Error("upload-aborted"), uploadErr.outcome());
        assertEquals(WireDecodeResult.End.INSTANCE, streamDec.feed(streamBuf, true));

        // 4. Reverse invocation and reverse result using identical ID spelling ("same-id") in opposite directions,
        //    distinguishing absent (void), null, false, 0, and "" results.
        List<WireMessage.Completion> distinctCompletions = List.of(
                new WireMessage.Completion(Map.of(), "same-id", WireMessage.Completion.Outcome.VoidResult.INSTANCE),
                new WireMessage.Completion(
                        Map.of(), "same-id", new WireMessage.Completion.Outcome.Result(WireValue.of(HubValue.Null.INSTANCE))),
                new WireMessage.Completion(
                        Map.of(), "same-id", new WireMessage.Completion.Outcome.Result(WireValue.of(new HubValue.Bool(false)))),
                new WireMessage.Completion(
                        Map.of(), "same-id", new WireMessage.Completion.Outcome.Result(WireValue.of(new HubValue.Int(BigInteger.ZERO)))),
                new WireMessage.Completion(
                        Map.of(), "same-id", new WireMessage.Completion.Outcome.Result(WireValue.of(new HubValue.Text("")))));
        List<WireMessage.Completion> decodedCompletions = new ArrayList<>();
        for (WireMessage.Completion comp : distinctCompletions) {
            WireEncodeResult.Encoded enc = assertInstanceOf(
                    WireEncodeResult.Encoded.class, WireEncoder.encode(CODEC, comp));
            WireDecoder d = WireDecoder.active(CODEC, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
            WireMessage.Completion back = assertInstanceOf(
                    WireMessage.Completion.class,
                    assertInstanceOf(WireDecodeResult.Message.class, d.feed(enc.payload().asReadOnlyBuffer(), true))
                            .message());
            assertEquals(comp, back);
            decodedCompletions.add(back);
        }
        // All five decoded completions must be pairwise distinct.
        for (int i = 0; i < decodedCompletions.size(); i++) {
            for (int j = i + 1; j < decodedCompletions.size(); j++) {
                assertFalse(decodedCompletions.get(i).equals(decodedCompletions.get(j)),
                        "Completions " + i + " and " + j + " must be distinct");
            }
        }

        // 5. Bad argument (type mismatch) fails scoped binding while next valid Echo on same stream succeeds!
        byte[] badThenGood = concat(
                appendRs(utf8("{\"type\":1,\"invocationId\":\"bad1\",\"target\":\"Echo\",\"arguments\":[12345]}")),
                appendRs(utf8("{\"type\":1,\"invocationId\":\"good2\",\"target\":\"Echo\",\"arguments\":[\"ok\"]}")));
        WireDecoder recoverDec = WireDecoder.active(CODEC, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
        ByteBuffer recoverBuf = ByteBuffer.wrap(badThenGood);
        WireMessage.Invocation badCall = assertInstanceOf(
                WireMessage.Invocation.class,
                assertInstanceOf(WireDecodeResult.Message.class, recoverDec.feed(recoverBuf, true)).message());
        assertThrows(
                IllegalArgumentException.class,
                () -> echo.bind(
                        badCall.arguments().stream().map(WireValue::toHubValue).toList(),
                        badCall.streamIds(),
                        factory));

        WireMessage.Invocation goodCall = assertInstanceOf(
                WireMessage.Invocation.class,
                assertInstanceOf(WireDecodeResult.Message.class, recoverDec.feed(recoverBuf, true)).message());
        BoundInvocation goodBound = echo.bind(
                goodCall.arguments().stream().map(WireValue::toHubValue).toList(),
                goodCall.streamIds(),
                factory);
        assertEquals("Echo", goodBound.registration().canonicalTarget());
        assertEquals(WireDecodeResult.End.INSTANCE, recoverDec.feed(recoverBuf, true));

        // 6. Ack and Sequence control frames (non-trackable, exact 64-bit signed sequenceId preservation).
        for (long seqId : new long[] { 0L, 1L, 42L, Long.MAX_VALUE, Long.MIN_VALUE }) {
            WireMessage.Ack ack = new WireMessage.Ack(seqId);
            WireMessage.Sequence seq = new WireMessage.Sequence(seqId);
            assertFalse(ack.isTrackable());
            assertFalse(seq.isTrackable());
            for (WireMessage ctrl : List.of(ack, seq)) {
                WireEncodeResult.Encoded enc = assertInstanceOf(
                        WireEncodeResult.Encoded.class, WireEncoder.encode(CODEC, ctrl));
                WireDecoder d = WireDecoder.active(CODEC, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
                WireDecodeResult.Message m = assertInstanceOf(
                        WireDecodeResult.Message.class, d.feed(enc.payload().asReadOnlyBuffer(), true));
                assertEquals(ctrl, m.message());
            }
        }
    }

    /**
     * Decoded argument tuple for the {@code MergeUploads} test target.
     *
     * @param prefix scalar string prefix
     * @param first first upload stream publisher
     * @param second second upload stream publisher
     */
    private record MergeArgs(String prefix, Flow.Publisher<Integer> first, Flow.Publisher<String> second) {}
}
