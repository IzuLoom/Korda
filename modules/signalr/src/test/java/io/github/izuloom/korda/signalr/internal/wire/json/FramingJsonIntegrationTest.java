package io.github.izuloom.korda.signalr.internal.wire.json;

import static io.github.izuloom.korda.signalr.internal.wire.json.JsonTestSupport.F12_JSON_FRAMED;
import static io.github.izuloom.korda.signalr.internal.wire.json.JsonTestSupport.appendRs;
import static io.github.izuloom.korda.signalr.internal.wire.json.JsonTestSupport.asList;
import static io.github.izuloom.korda.signalr.internal.wire.json.JsonTestSupport.asMap;
import static io.github.izuloom.korda.signalr.internal.wire.json.JsonTestSupport.buildReferenceMessage;
import static io.github.izuloom.korda.signalr.internal.wire.json.JsonTestSupport.concat;
import static io.github.izuloom.korda.signalr.internal.wire.json.JsonTestSupport.fromHex;
import static io.github.izuloom.korda.signalr.internal.wire.json.JsonTestSupport.loadWireFCases;
import static io.github.izuloom.korda.signalr.internal.wire.json.JsonTestSupport.sha256Hex;
import static io.github.izuloom.korda.signalr.internal.wire.json.JsonTestSupport.utf8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.signalr.HubValue;
import io.github.izuloom.korda.signalr.internal.wire.frame.BodyReadResult;
import io.github.izuloom.korda.signalr.internal.wire.frame.HubProtocol;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireDecodeResult;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireDecoder;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireEncodeResult;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireEncoder;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireErrorCode;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireMessage;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireValue;
import io.github.izuloom.korda.signalr.spi.Format;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * Verifies SR-WIRE W12 framing-plus-JSON integration (handshake switch, arbitrary splits, detach/reattach cleanup,
 * deterministic seeded fuzzing), SR-P11 exact framed size boundaries (32,767/32,768/32,769 inbound and
 * 65,535/65,536/65,537 outbound), and SR-P12 corrupted-body negative controls.
 */
final class FramingJsonIntegrationTest {

    private static final JsonBodyCodec CODEC = JsonBodyCodec.instance();

    /**
     * W12 & SR-P11: Verifies coalesced handshake-to-JSON switch, arbitrary byte-level splits and detach/reattach
     * cleanup across all 16 JSON F01..F16 vectors, deterministic seeded mutation fuzzing (seed 114514), exact
     * 32,767/32,768/32,769 inbound and 65,535/65,536/65,537 outbound framed limits, and
     * {@code ManyHubMessagesOneOverTheMaxMessageSizeThrows}.
     *
     * @throws IOException if frozen reference vectors cannot be read
     */
    @Test
    void disconnectAndFuzz() throws IOException {
        // 1. Handshake coalesced with F01 Invocation and F12 Ping fed byte-by-byte.
        byte[] handshake = appendRs(utf8("{\"protocol\":\"json\",\"version\":2}"));
        byte[] f01 = appendRs(utf8("{\"type\":1,\"invocationId\":\"i\",\"target\":\"Echo\",\"arguments\":[\"a\"]}"));
        byte[] coalesced = concat(handshake, f01, F12_JSON_FRAMED);
        WireDecoder hsDec = new WireDecoder(EnumSet.of(Format.TEXT));
        boolean switched = false;
        int decodedMessages = 0;
        for (int i = 0; i < coalesced.length; i++) {
            ByteBuffer one = ByteBuffer.wrap(coalesced, i, 1);
            WireDecodeResult step = hsDec.feed(one, false);
            assertEquals(0, one.remaining());
            if (step instanceof WireDecodeResult.Handshake hs) {
                assertEquals(HubProtocol.JSON, hs.protocol());
                assertEquals(2, hs.version());
                hsDec.switchTo(CODEC);
                switched = true;
            } else if (step instanceof WireDecodeResult.Message msg) {
                if (decodedMessages == 0) {
                    assertEquals(buildReferenceMessage("F01"), msg.message());
                } else {
                    assertEquals(WireMessage.Ping.INSTANCE, msg.message());
                }
                decodedMessages++;
            } else {
                assertEquals(WireDecodeResult.NeedMore.INSTANCE, step);
            }
        }
        assertTrue(switched);
        assertEquals(2, decodedMessages);
        assertEquals(WireDecodeResult.End.INSTANCE, hsDec.feed(ByteBuffer.allocate(0), true));

        // 2. Detach at every partial offset of all 16 JSON F01..F16 fixtures leaves no stale suffix on reattach.
        Map<String, Object> root = loadWireFCases();
        for (Object item : asList(root.get("cases"))) {
            Map<String, Object> c = asMap(item);
            if (!"json".equals(c.get("variant"))) {
                continue;
            }
            String caseId = (String) c.get("caseId");
            byte[] framed = fromHex((String) c.get("framedHex"));
            WireMessage expected = buildReferenceMessage(caseId);
            for (int cut = 1; cut < framed.length; cut++) {
                WireDecoder dec = WireDecoder.active(CODEC, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
                assertEquals(WireDecodeResult.NeedMore.INSTANCE, dec.feed(ByteBuffer.wrap(framed, 0, cut), false));
                dec.discardPartialOnDetach();
                WireDecodeResult.Message resent = assertInstanceOf(
                        WireDecodeResult.Message.class, dec.feed(ByteBuffer.wrap(framed), false), caseId);
                assertEquals(expected, resent.message(), caseId);
            }
        }

        // 3. Exact inbound framed limits 32,767, 32,768 (pass), and 32,769 (fail FRAME_TOO_LARGE) with ASCII and
        //    multi-byte UTF-8 payloads.
        int inboundCap = WireDecoder.DEFAULT_MAX_INBOUND_BYTES; // 32,768
        String prefix = "{\"type\":1,\"target\":\"Echo\",\"arguments\":[\"";
        String suffix = "\"]}";
        int overheadWithRs = utf8(prefix).length + utf8(suffix).length + 1;
        for (int targetFramed : new int[] { inboundCap - 1, inboundCap, inboundCap + 1 }) {
            int padLen = targetFramed - overheadWithRs;
            byte[] framed = appendRs(utf8(prefix + "a".repeat(padLen) + suffix));
            assertEquals(targetFramed, framed.length);
            WireDecoder dec = WireDecoder.active(CODEC, inboundCap);
            WireDecodeResult res = dec.feed(ByteBuffer.wrap(framed), true);
            if (targetFramed <= inboundCap) {
                assertInstanceOf(WireDecodeResult.Message.class, res, "Inbound framed=" + targetFramed);
            } else {
                WireDecodeResult.Failure fail = assertInstanceOf(WireDecodeResult.Failure.class, res);
                assertEquals(WireErrorCode.FRAME_TOO_LARGE, fail.code());
            }
        }

        // 4. ManyHubMessagesOneOverTheMaxMessageSizeThrows: 2 legal frames + 1 oversized 32,769-byte frame.
        int overPad = (inboundCap + 1) - overheadWithRs;
        byte[] overFrame = appendRs(utf8(prefix + "x".repeat(overPad) + suffix));
        byte[] manyBatch = concat(f01, F12_JSON_FRAMED, overFrame);
        WireDecoder manyDec = WireDecoder.active(CODEC, inboundCap);
        ByteBuffer manyBuf = ByteBuffer.wrap(manyBatch);
        assertEquals(new WireDecodeResult.Message(buildReferenceMessage("F01")), manyDec.feed(manyBuf, true));
        assertEquals(new WireDecodeResult.Message(WireMessage.Ping.INSTANCE), manyDec.feed(manyBuf, true));
        WireDecodeResult.Failure thirdFail = assertInstanceOf(
                WireDecodeResult.Failure.class, manyDec.feed(manyBuf, true));
        assertEquals(WireErrorCode.FRAME_TOO_LARGE, thirdFail.code());

        // 5. Exact outbound framed limits 65,535, 65,536 (pass), and 65,537 (fail FRAME_TOO_LARGE with zero bytes).
        int outboundCap = WireEncoder.MAX_OUTBOUND_FRAMED_BYTES; // 65,536
        for (int targetFramed : new int[] { outboundCap - 1, outboundCap, outboundCap + 1 }) {
            int padLen = targetFramed - overheadWithRs;
            WireMessage.Invocation msg = new WireMessage.Invocation(
                    Map.of(), Optional.empty(), "Echo", List.of(WireValue.of(new HubValue.Text("b".repeat(padLen)))),
                    List.of());
            WireEncodeResult res = WireEncoder.encode(CODEC, msg);
            if (targetFramed <= outboundCap) {
                WireEncodeResult.Encoded enc = assertInstanceOf(
                        WireEncodeResult.Encoded.class, res, "Outbound framed=" + targetFramed);
                assertEquals(targetFramed, enc.payload().length());
            } else {
                WireEncodeResult.Failure fail = assertInstanceOf(WireEncodeResult.Failure.class, res);
                assertEquals(WireErrorCode.FRAME_TOO_LARGE, fail.code());
            }
        }

        // 6. Deterministic seeded fuzzing (seed 114514): mutate bytes and feed random chunks; never throws uncaught.
        Random rng = new Random(114_514L);
        byte[] template = utf8("{\"type\":1,\"headers\":{\"h\":\"v\"},\"invocationId\":\"i\","
                + "\"target\":\"Echo\",\"arguments\":[1,2.5,true,null,\"abc\",{\"k\":[0]}],\"streamIds\":[\"u\"]}");
        for (int trial = 0; trial < 200; trial++) {
            byte[] mutated = template.clone();
            int flips = 1 + rng.nextInt(4);
            for (int f = 0; f < flips; f++) {
                mutated[rng.nextInt(mutated.length)] = (byte) rng.nextInt(256);
            }
            // Direct BodyCodec.read must NEVER throw an uncaught exception.
            BodyReadResult directRes = CODEC.read(ByteBuffer.wrap(mutated));
            assertTrue(
                    directRes instanceof BodyReadResult.Decoded
                            || directRes instanceof BodyReadResult.Skipped
                            || directRes instanceof BodyReadResult.Failure,
                    "Trial " + trial);

            // Incremental WireDecoder must terminate cleanly in bounded steps without infinite loops.
            byte[] framedMut = appendRs(mutated);
            WireDecoder dec = WireDecoder.active(CODEC, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
            int offset = 0;
            int steps = 0;
            boolean terminated = false;
            while (offset < framedMut.length && !terminated) {
                int chunk = 1 + rng.nextInt(Math.min(16, framedMut.length - offset));
                ByteBuffer buf = ByteBuffer.wrap(framedMut, offset, chunk);
                while (buf.hasRemaining() && !terminated) {
                    steps++;
                    assertTrue(steps < 10_000, "Decoder must make bounded progress on trial " + trial);
                    WireDecodeResult step = dec.feed(buf, false);
                    if (step instanceof WireDecodeResult.Failure
                            || step instanceof WireDecodeResult.End
                            || (step instanceof WireDecodeResult.Message m && m.message() instanceof WireMessage.Close)) {
                        terminated = true;
                    }
                }
                offset += chunk;
            }
        }
    }

    /**
     * SR-P12: Proves that individual corruptions of valid JSON Hub messages (mutated octet, swapped null vs void
     * completion, altered digest, shifted framing offset, truncated body, injected duplicate key) are each rejected
     * cleanly by independent assertions.
     */
    @Test
    void corruptionNegativeControls() {
        // 1. Corrupting a valid encoded F01 body breaks both SHA-256 and JSON parsing.
        WireEncodeResult.Encoded f01 = assertInstanceOf(
                WireEncodeResult.Encoded.class, WireEncoder.encode(CODEC, buildReferenceMessage("F01")));
        byte[] validFramed = f01.payload().toByteArray();
        String validSha = sha256Hex(validFramed);
        byte[] corrupted = validFramed.clone();
        corrupted[0] = '['; // Break root '{' into '[' -> mismatched brackets
        assertNotEquals(validSha, sha256Hex(corrupted));
        WireDecoder dec = WireDecoder.active(CODEC, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
        assertInstanceOf(WireDecodeResult.Failure.class, dec.feed(ByteBuffer.wrap(corrupted), true));

        // 2. Swapping F07 (void completion) and F09 (null result completion) fails semantic equality.
        WireMessage f07 = buildReferenceMessage("F07");
        WireMessage f09 = buildReferenceMessage("F09");
        WireEncodeResult.Encoded f07Enc = assertInstanceOf(WireEncodeResult.Encoded.class, WireEncoder.encode(CODEC, f07));
        WireEncodeResult.Encoded f09Enc = assertInstanceOf(WireEncodeResult.Encoded.class, WireEncoder.encode(CODEC, f09));
        assertFalse(Arrays.equals(f07Enc.payload().toByteArray(), f09Enc.payload().toByteArray()));
        BodyReadResult.Decoded f07Dec = assertInstanceOf(
                BodyReadResult.Decoded.class,
                CODEC.read(ByteBuffer.wrap(utf8("{\"type\":3,\"invocationId\":\"i\"}"))));
        BodyReadResult.Decoded f09Dec = assertInstanceOf(
                BodyReadResult.Decoded.class,
                CODEC.read(ByteBuffer.wrap(utf8("{\"type\":3,\"invocationId\":\"i\",\"result\":null}"))));
        assertNotEquals(f07Dec.message(), f09Dec.message());

        // 3. Moving framing separator one byte earlier truncates the JSON object -> MALFORMED_FRAME.
        byte[] shiftedRs = Arrays.copyOf(validFramed, validFramed.length - 1);
        shiftedRs[shiftedRs.length - 1] = JsonTestSupport.RECORD_SEPARATOR;
        WireDecoder shiftedDec = WireDecoder.active(CODEC, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
        WireDecodeResult.Failure shiftedFail = assertInstanceOf(
                WireDecodeResult.Failure.class, shiftedDec.feed(ByteBuffer.wrap(shiftedRs), true));
        assertEquals(WireErrorCode.MALFORMED_FRAME, shiftedFail.code());

        // 4. Injecting a duplicate key into an otherwise valid Ping body fails MALFORMED_FRAME.
        String dupPing = "{\"type\":6,\"\\u0074ype\":6}";
        BodyReadResult.Failure dupFail = assertInstanceOf(
                BodyReadResult.Failure.class,
                CODEC.read(ByteBuffer.wrap(dupPing.getBytes(StandardCharsets.UTF_8))));
        assertEquals(WireErrorCode.MALFORMED_FRAME, dupFail.code());
    }
}
