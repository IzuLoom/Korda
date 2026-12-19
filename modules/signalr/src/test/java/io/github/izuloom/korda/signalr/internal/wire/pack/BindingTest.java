package io.github.izuloom.korda.signalr.internal.wire.pack;

import static io.github.izuloom.korda.signalr.internal.wire.pack.PackTestSupport.concat;
import static io.github.izuloom.korda.signalr.internal.wire.pack.PackTestSupport.frameBinary;
import static io.github.izuloom.korda.signalr.internal.wire.pack.PackTestSupport.fromHex;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.signalr.HubCodecs;
import io.github.izuloom.korda.signalr.HubValue;
import io.github.izuloom.korda.signalr.internal.binding.BoundInvocation;
import io.github.izuloom.korda.signalr.internal.binding.BoundedUploadPublisher;
import io.github.izuloom.korda.signalr.internal.binding.TargetRegistration;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireDecodeResult;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireDecoder;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireEncodeResult;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireEncoder;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireErrorCode;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireMessage;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireValue;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import org.junit.jupiter.api.Test;

/**
 * Verifies SR-WIRE W11 and SR-P06 duplex correlation, argument/upload binding isolation, distinct completion variants,
 * recovery after scoped binding errors, termination after structural failures, and Ack/Sequence control frames.
 */
final class BindingTest {

    private final MessagePackBodyCodec codec = MessagePackBodyCodec.instance();

    /**
     * Record holding one ordinary text argument and two upload publishers for duplex stream binding tests.
     *
     * @param label ordinary text argument
     * @param left first upload stream
     * @param right second upload stream
     */
    private record UploadPairArgs(String label, Flow.Publisher<Integer> left, Flow.Publisher<String> right) {}

    /**
     * W11: exercises notification, unary, streaming with two upload streams, cancellation, error after items,
     * reverse results with identical ID spelling, distinct void/null/false/0/empty results, recoverable scoped binding
     * failure followed by valid Echo, terminal failure halting subsequent Echo, and Ack/Sequence control frames.
     */
    @Test
    void duplex() {
        TargetRegistration echoReg = TargetRegistration.method(
                "Echo",
                args -> args.next(HubCodecs.text()),
                HubCodecs.text(),
                (call, text) -> CompletableFuture.completedFuture(text));

        TargetRegistration uploadPairReg = TargetRegistration.stream(
                "Merge",
                args -> new UploadPairArgs(
                        args.next(HubCodecs.text()),
                        args.upload(HubCodecs.int32()),
                        args.upload(HubCodecs.text())),
                HubCodecs.text(),
                (call, args) -> subscriber -> {});

        // 1. Notification (no ID), unary call (with ID), streaming invocation with 2 upload streams, cancel, items, error.
        WireMessage.Invocation notification = new WireMessage.Invocation(
                Map.of(), Optional.empty(), "Echo", List.of(WireValue.of(new HubValue.Text("notify"))), List.of());
        WireMessage.Invocation unary = new WireMessage.Invocation(
                Map.of("x-trace", "t1"), Optional.of("id-1"), "Echo", List.of(WireValue.of(new HubValue.Text("hi"))), List.of());
        WireMessage.StreamInvocation streamWith2Uploads = new WireMessage.StreamInvocation(
                Map.of(), "id-1", "Merge", List.of(WireValue.of(new HubValue.Text("lbl"))), List.of("up-a", "up-b"));
        WireMessage.StreamItem item1 = new WireMessage.StreamItem(
                Map.of(), "up-a", WireValue.of(new HubValue.Int(BigInteger.valueOf(7))));
        WireMessage.Completion uploadError = new WireMessage.Completion(
                Map.of(), "up-b", new WireMessage.Completion.Outcome.Error("upload aborted"));
        WireMessage.CancelInvocation cancel = new WireMessage.CancelInvocation(Map.of(), "id-1");

        // Same ID spelling "id-1" used for a reverse client result in the opposite direction.
        WireMessage.Completion reverseResult = new WireMessage.Completion(
                Map.of(), "id-1", new WireMessage.Completion.Outcome.Result(WireValue.of(new HubValue.Text("client-ok"))));

        // Control messages Ack and Sequence (non-trackable, no application dispatch).
        WireMessage.Ack ack = new WireMessage.Ack(5L);
        WireMessage.Sequence seq = new WireMessage.Sequence(6L);

        byte[] wireStream = concat(
                encode(notification),
                encode(unary),
                encode(streamWith2Uploads),
                encode(item1),
                encode(uploadError),
                encode(cancel),
                encode(reverseResult),
                encode(ack),
                encode(seq));

        WireDecoder decoder = WireDecoder.active(codec, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
        ByteBuffer buf = ByteBuffer.wrap(wireStream);

        WireMessage.Invocation dNotif = assertInstanceOf(
                WireMessage.Invocation.class, readNextMessage(decoder, buf));
        assertEquals(Optional.empty(), dNotif.invocationId());
        assertTrue(dNotif.isTrackable());
        assertInstanceOf(BoundInvocation.BoundMethod.class, bind(echoReg, dNotif.arguments(), dNotif.streamIds()));

        WireMessage.Invocation dUnary = assertInstanceOf(
                WireMessage.Invocation.class, readNextMessage(decoder, buf));
        assertEquals(Optional.of("id-1"), dUnary.invocationId());
        assertEquals(Map.of("x-trace", "t1"), dUnary.headers());
        assertInstanceOf(BoundInvocation.BoundMethod.class, bind(echoReg, dUnary.arguments(), dUnary.streamIds()));

        WireMessage.StreamInvocation dStream = assertInstanceOf(
                WireMessage.StreamInvocation.class, readNextMessage(decoder, buf));
        assertEquals(List.of("up-a", "up-b"), dStream.streamIds());
        List<String> createdUploadIds = new ArrayList<>();
        BoundInvocation.BoundStream<?> boundStream = assertInstanceOf(
                BoundInvocation.BoundStream.class,
                uploadPairReg.bind(
                        toHubValues(dStream.arguments()),
                        dStream.streamIds(),
                        PackTestSupport.recordingUploadFactory(createdUploadIds)));
        assertEquals(List.of("up-a", "up-b"), createdUploadIds);
        assertEquals(2, boundStream.uploads().size());

        WireMessage.StreamItem dItem = assertInstanceOf(WireMessage.StreamItem.class, readNextMessage(decoder, buf));
        assertEquals("up-a", dItem.invocationId());
        assertEquals(7, HubCodecs.int32().decode(dItem.item().toHubValue()));

        WireMessage.Completion dUploadErr = assertInstanceOf(
                WireMessage.Completion.class, readNextMessage(decoder, buf));
        assertEquals("up-b", dUploadErr.invocationId());
        assertEquals(new WireMessage.Completion.Outcome.Error("upload aborted"), dUploadErr.outcome());

        WireMessage.CancelInvocation dCancel = assertInstanceOf(
                WireMessage.CancelInvocation.class, readNextMessage(decoder, buf));
        assertEquals("id-1", dCancel.invocationId());

        WireMessage.Completion dRev = assertInstanceOf(WireMessage.Completion.class, readNextMessage(decoder, buf));
        assertEquals("id-1", dRev.invocationId());
        WireMessage.Completion.Outcome.Result revRes = assertInstanceOf(
                WireMessage.Completion.Outcome.Result.class, dRev.outcome());
        assertEquals("client-ok", HubCodecs.text().decode(revRes.value().toHubValue()));

        WireMessage.Ack dAck = assertInstanceOf(WireMessage.Ack.class, readNextMessage(decoder, buf));
        assertEquals(5L, dAck.sequenceId());
        assertFalse(dAck.isTrackable());

        WireMessage.Sequence dSeq = assertInstanceOf(WireMessage.Sequence.class, readNextMessage(decoder, buf));
        assertEquals(6L, dSeq.sequenceId());
        assertFalse(dSeq.isTrackable());

        assertEquals(WireDecodeResult.End.INSTANCE, decoder.feed(buf, true));

        // 2. Distinguish void, explicit null, false, zero, and empty string completion outcomes.
        List<WireMessage.Completion> distinctCompletions = List.of(
                new WireMessage.Completion(Map.of(), "c1", WireMessage.Completion.Outcome.VoidResult.INSTANCE),
                new WireMessage.Completion(Map.of(), "c2", new WireMessage.Completion.Outcome.Result(WireValue.of(HubValue.Null.INSTANCE))),
                new WireMessage.Completion(Map.of(), "c3", new WireMessage.Completion.Outcome.Result(WireValue.of(new HubValue.Bool(false)))),
                new WireMessage.Completion(Map.of(), "c4", new WireMessage.Completion.Outcome.Result(WireValue.of(new HubValue.Int(BigInteger.ZERO)))),
                new WireMessage.Completion(Map.of(), "c5", new WireMessage.Completion.Outcome.Result(WireValue.of(new HubValue.Text("")))));
        WireDecoder compDec = WireDecoder.active(codec, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
        for (WireMessage.Completion expected : distinctCompletions) {
            ByteBuffer encoded = ByteBuffer.wrap(encode(expected));
            WireDecodeResult.Message msg = assertInstanceOf(
                    WireDecodeResult.Message.class, compDec.feed(encoded, false));
            assertEquals(expected, msg.message());
        }
        assertEquals(WireDecodeResult.End.INSTANCE, compDec.feed(ByteBuffer.wrap(new byte[0]), true));

        // 3. Recoverable scoped binding errors (wrong type, NaN float, extension) leave the next valid Echo runnable!
        byte[] wrongTypeFrame = encode(new WireMessage.Invocation(
                Map.of(), Optional.of("bad-type"), "Echo", List.of(WireValue.of(new HubValue.Int(BigInteger.TEN))), List.of()));
        byte[] extArgFrame = frameBinary(fromHex("960180a3657874a44563686f91d401aa90"));
        byte[] nanArgFrame = frameBinary(fromHex("960180a36e616ea44563686f91ca7fc0000090"));
        byte[] validEchoFrame = encode(new WireMessage.Invocation(
                Map.of(), Optional.of("ok-after"), "Echo", List.of(WireValue.of(new HubValue.Text("recovered"))), List.of()));

        WireDecoder recoveryDec = WireDecoder.active(codec, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
        ByteBuffer recoveryBuf = ByteBuffer.wrap(concat(wrongTypeFrame, extArgFrame, nanArgFrame, validEchoFrame));

        WireMessage.Invocation badTypeInv = assertInstanceOf(
                WireMessage.Invocation.class, readNextMessage(recoveryDec, recoveryBuf));
        assertThrows(IllegalArgumentException.class,
                () -> bind(echoReg, badTypeInv.arguments(), badTypeInv.streamIds()));

        WireMessage.Invocation extInv = assertInstanceOf(
                WireMessage.Invocation.class, readNextMessage(recoveryDec, recoveryBuf));
        assertFalse(extInv.arguments().get(0).isBindable());
        assertThrows(IllegalStateException.class, () -> extInv.arguments().get(0).toHubValue());

        WireMessage.Invocation nanInv = assertInstanceOf(
                WireMessage.Invocation.class, readNextMessage(recoveryDec, recoveryBuf));
        assertFalse(nanInv.arguments().get(0).isBindable());

        // Fourth frame on the exact same decoder succeeds cleanly!
        WireMessage.Invocation okAfter = assertInstanceOf(
                WireMessage.Invocation.class, readNextMessage(recoveryDec, recoveryBuf));
        assertEquals(Optional.of("ok-after"), okAfter.invocationId());
        assertEquals("recovered", HubCodecs.text().decode(okAfter.arguments().get(0).toHubValue()));
        assertEquals(WireDecodeResult.End.INSTANCE, recoveryDec.feed(recoveryBuf, true));

        // 4. Terminal structural failure terminates the decoder and rejects any trailing valid Echo frame.
        byte[] badVoidExtraNil = fromHex("07950380a16902c0");
        WireDecoder terminalDec = WireDecoder.active(codec, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
        ByteBuffer terminalBuf = ByteBuffer.wrap(concat(badVoidExtraNil, validEchoFrame));
        WireDecodeResult.Failure termFail = assertInstanceOf(
                WireDecodeResult.Failure.class, terminalDec.feed(terminalBuf, true));
        assertEquals(WireErrorCode.MALFORMED_FRAME, termFail.code());
        assertThrows(IllegalStateException.class, () -> terminalDec.feed(terminalBuf, true));
    }

    /**
     * Encodes a {@link WireMessage} into framed MessagePack bytes using {@link WireEncoder}.
     *
     * @param message message to encode
     * @return framed MessagePack bytes
     */
    private byte[] encode(WireMessage message) {
        WireEncodeResult.Encoded enc = assertInstanceOf(
                WireEncodeResult.Encoded.class, WireEncoder.encode(codec, message));
        return enc.payload().toByteArray();
    }

    /**
     * Reads the next decoded {@link WireMessage} from {@code decoder} and {@code buf}.
     *
     * @param decoder active wire decoder
     * @param buf readable byte buffer
     * @return decoded wire message
     */
    private static WireMessage readNextMessage(WireDecoder decoder, ByteBuffer buf) {
        WireDecodeResult.Message msg = assertInstanceOf(WireDecodeResult.Message.class, decoder.feed(buf, true));
        return msg.message();
    }

    /**
     * Converts bindable {@link WireValue} arguments to {@link HubValue} instances and binds them through
     * {@code registration}.
     *
     * @param registration hub target registration
     * @param arguments positional wire arguments
     * @param streamIds upload stream identifiers
     * @return bound invocation
     */
    private static BoundInvocation bind(
            TargetRegistration registration, List<WireValue> arguments, List<String> streamIds) {
        return registration.bind(
                toHubValues(arguments),
                streamIds,
                PackTestSupport.recordingUploadFactory(null));
    }

    /**
     * Unwraps a list of {@link WireValue} items into {@link HubValue} items.
     *
     * @param wireValues positional wire values
     * @return unwrapped Hub values
     */
    private static List<HubValue> toHubValues(List<WireValue> wireValues) {
        List<HubValue> out = new ArrayList<>(wireValues.size());
        for (WireValue wv : wireValues) {
            out.add(wv.toHubValue());
        }
        return out;
    }
}
