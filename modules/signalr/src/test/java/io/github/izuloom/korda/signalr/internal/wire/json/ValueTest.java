package io.github.izuloom.korda.signalr.internal.wire.json;

import static io.github.izuloom.korda.signalr.internal.wire.json.JsonTestSupport.nestedArrays;
import static io.github.izuloom.korda.signalr.internal.wire.json.JsonTestSupport.nestedArraysJson;
import static io.github.izuloom.korda.signalr.internal.wire.json.JsonTestSupport.utf8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.signalr.HubCodecs;
import io.github.izuloom.korda.signalr.HubValue;
import io.github.izuloom.korda.signalr.internal.wire.frame.BodyReadResult;
import io.github.izuloom.korda.signalr.internal.wire.frame.BodyWriteResult;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireErrorCode;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireMessage;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireValue;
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
 * Verifies SR-WIRE W10 and SR-P11 JSON payload conversion rules, nesting depth caps (63/64/65), numeric token length
 * bounds (999/1,000/1,001), decimal scale bounds (9,999/10,000/10,001), 64-bit extrema, canonical Base64 binary
 * serialization, unbindable write failure, and outbound byte budgets.
 */
final class ValueTest {

    private static final JsonBodyCodec CODEC = JsonBodyCodec.instance();

    /**
     * W10: Exercises every {@link HubValue} mapping, depth boundaries 63/64/65 (arguments, items, ignored fields,
     * and writes), numeric length boundaries 999/1,000/1,001, scale boundaries +-9,999/10,000/10,001, signed/unsigned
     * 64-bit extrema, numerically integral decimals preserving decimal kind, Base64 binary encoding/decoding,
     * unbindable write refusal, mutable input isolation, and outbound body byte caps.
     */
    @Test
    void boundaries() {
        verifyDepthBoundaries();
        verifyNumericTokenLengthBoundaries();
        verifyDecimalScaleBoundaries();
        verifyAllHubValueMappingsAndExtrema();
        verifyWriteFailuresAndByteBudget();
    }

    /**
     * Preserves the exact decimal value and kind when the usual scientific notation exceeds the token limit.
     * An integral decimal still needs room for a fraction or an exponent.
     */
    @Test
    void compactDecimalTokens() {
        for (String token : List.of("9".repeat(998) + "e1", "-" + "8".repeat(994) + "e1000",
                "7".repeat(993) + "e-10000", "6".repeat(998) + "0", "0." + "5".repeat(998) + "0")) {
            BigDecimal value = new BigDecimal(token);
            WireMessage.StreamItem item = new WireMessage.StreamItem(
                    Map.of(), "i", WireValue.of(new HubValue.Decimal(value)));
            BodyWriteResult.Encoded encoded = assertInstanceOf(BodyWriteResult.Encoded.class, CODEC.write(item, 65_535));
            BodyReadResult.Decoded decoded = assertInstanceOf(
                    BodyReadResult.Decoded.class, CODEC.read(ByteBuffer.wrap(encoded.unframedBytes())));
            WireMessage.StreamItem roundTrip = assertInstanceOf(WireMessage.StreamItem.class, decoded.message());
            HubValue.Decimal decimal = assertInstanceOf(HubValue.Decimal.class, roundTrip.item().toHubValue());
            assertEquals(0, value.compareTo(decimal.value()));
        }

        WireMessage.StreamItem tooLong = new WireMessage.StreamItem(
                Map.of(), "i", WireValue.of(new HubValue.Decimal(new BigDecimal("9".repeat(999)))));
        BodyWriteResult.Failure failure = assertInstanceOf(BodyWriteResult.Failure.class, CODEC.write(tooLong, 65_535));
        assertEquals(WireErrorCode.VALUE_LIMIT_EXCEEDED, failure.code());
    }

    /**
     * An oversized first argument must stop serialization before a later unbindable argument is visited.
     * Shared subtrees expand once per occurrence in the JSON byte budget.
     */
    @Test
    void stopAtOversizedArgument() {
        HubValue shared = HubValue.Null.INSTANCE;
        for (int level = 0; level < 16; level++) {
            shared = new HubValue.Sequence(List.of(shared, shared));
        }
        for (HubValue first : List.of(shared, new HubValue.Text("x".repeat(70_000)),
                new HubValue.Binary(new byte[60_000]))) {
            WireMessage.Invocation message = new WireMessage.Invocation(Map.of(), Optional.empty(), "M",
                    List.of(WireValue.of(first), WireValue.unbindable("unreachable")), List.of());
            BodyWriteResult.Failure failure = assertInstanceOf(BodyWriteResult.Failure.class, CODEC.write(message, 65_535));
            assertEquals(WireErrorCode.FRAME_TOO_LARGE, failure.code());
        }
    }

    /**
     * The envelope and first argument consume exactly 64 bytes. An exhausted budget must stop the
     * writer before it tries to bind the next argument. With more room that argument fails on its own.
     */
    @Test
    void stopBeforeUnbindableArgumentAtExactLimit() {
        int length = 64 - utf8("{\"type\":1,\"target\":\"T\",\"arguments\":[\"\"").length;
        WireMessage.Invocation call = new WireMessage.Invocation(Map.of(), Optional.empty(), "T",
                List.of(WireValue.of(new HubValue.Text("x".repeat(length))), WireValue.unbindable("invalid")), List.of());
        assertEquals(WireErrorCode.FRAME_TOO_LARGE,
                assertInstanceOf(BodyWriteResult.Failure.class, CODEC.write(call, 64)).code());
        assertEquals(WireErrorCode.SERIALIZATION_FAILED,
                assertInstanceOf(BodyWriteResult.Failure.class, CODEC.write(call, 128)).code());
    }

    /**
     * Accepts an empty error from a peer while preventing the server from sending an empty failure description.
     */
    @Test
    void emptyCompletionErrorIsInboundOnly() {
        byte[] body = utf8("{\"type\":3,\"invocationId\":\"i\",\"error\":\"\"}");
        WireMessage.Completion failure = new WireMessage.Completion(
                Map.of(), "i", new WireMessage.Completion.Outcome.Error(""));
        assertEquals(new BodyReadResult.Decoded(failure), CODEC.read(ByteBuffer.wrap(body)));
        BodyWriteResult.Failure refused = assertInstanceOf(BodyWriteResult.Failure.class, CODEC.write(failure, 65_535));
        assertEquals(WireErrorCode.SERIALIZATION_FAILED, refused.code());
    }

    /**
     * Keeps the strict JSON grammar when decoding validated UTF-8 into a character stream.
     * Only ASCII digits are legal in a number and raw control characters are invalid inside strings.
     */
    @Test
    void strictCharacterTokens() {
        for (String token : List.of("\u0663", "0.\u096b", "1e\uff12", "\"\u0000\"", "\"\t\"", "\"\u001e\"")) {
            for (String prefix : List.of("{\"type\":6,\"ignored\":", "{\"type\":2,\"invocationId\":\"i\",\"item\":")) {
                BodyReadResult.Failure failure = assertInstanceOf(
                        BodyReadResult.Failure.class, CODEC.read(ByteBuffer.wrap(utf8(prefix + token + "}"))));
                assertEquals(WireErrorCode.MALFORMED_FRAME, failure.code());
            }
        }
    }

    /**
     * Verifies exact container nesting depth cap 64 (including root at depth 1) for arguments, stream items,
     * ignored fields, unknown message types, and outbound writes at depths 63, 64, and 65.
     */
    private static void verifyDepthBoundaries() {
        // 1. Invocation argument: root { (1) -> arguments [ (2) -> k nested [ -> total depth = 2 + k.
        for (int totalDepth : new int[] { 63, 64, 65 }) {
            int argArrayLevels = totalDepth - 2;
            String json = "{\"type\":1,\"target\":\"M\",\"arguments\":[" + nestedArraysJson(argArrayLevels, "1") + "]}";
            BodyReadResult res = CODEC.read(ByteBuffer.wrap(utf8(json)));
            if (totalDepth <= 64) {
                assertInstanceOf(BodyReadResult.Decoded.class, res, "Argument read depth " + totalDepth);
            } else {
                BodyReadResult.Failure fail = assertInstanceOf(
                        BodyReadResult.Failure.class, res, "Argument read depth " + totalDepth);
                assertEquals(WireErrorCode.DEPTH_EXCEEDED, fail.code());
            }

            WireMessage.Invocation msg = new WireMessage.Invocation(
                    Map.of(),
                    Optional.empty(),
                    "M",
                    List.of(WireValue.of(nestedArrays(argArrayLevels, new HubValue.Int(BigInteger.ONE)))),
                    List.of());
            BodyWriteResult writeRes = CODEC.write(msg, 65_535);
            if (totalDepth <= 64) {
                BodyWriteResult.Encoded enc = assertInstanceOf(
                        BodyWriteResult.Encoded.class, writeRes, "Argument write depth " + totalDepth);
                assertEquals(json, new String(enc.unframedBytes(), StandardCharsets.UTF_8));
            } else {
                BodyWriteResult.Failure fail = assertInstanceOf(
                        BodyWriteResult.Failure.class, writeRes, "Argument write depth " + totalDepth);
                assertEquals(WireErrorCode.DEPTH_EXCEEDED, fail.code());
            }
        }

        // 2. StreamItem item: root { (1) -> k nested [ -> total depth = 1 + k.
        for (int totalDepth : new int[] { 63, 64, 65 }) {
            int itemLevels = totalDepth - 1;
            String json = "{\"type\":2,\"invocationId\":\"i\",\"item\":" + nestedArraysJson(itemLevels, "true") + "}";
            BodyReadResult res = CODEC.read(ByteBuffer.wrap(utf8(json)));
            if (totalDepth <= 64) {
                assertInstanceOf(BodyReadResult.Decoded.class, res, "Item read depth " + totalDepth);
            } else {
                BodyReadResult.Failure fail = assertInstanceOf(BodyReadResult.Failure.class, res);
                assertEquals(WireErrorCode.DEPTH_EXCEEDED, fail.code());
            }

            WireMessage.StreamItem msg = new WireMessage.StreamItem(
                    Map.of(), "i", WireValue.of(nestedArrays(itemLevels, new HubValue.Bool(true))));
            BodyWriteResult writeRes = CODEC.write(msg, 65_535);
            if (totalDepth <= 64) {
                assertInstanceOf(BodyWriteResult.Encoded.class, writeRes, "Item write depth " + totalDepth);
            } else {
                BodyWriteResult.Failure fail = assertInstanceOf(BodyWriteResult.Failure.class, writeRes);
                assertEquals(WireErrorCode.DEPTH_EXCEEDED, fail.code());
            }
        }

        // 3. Ignored field on known Ping and unknown type 99: root { (1) -> k nested [ -> total depth = 1 + k.
        for (int msgType : new int[] { 6, 99 }) {
            for (int totalDepth : new int[] { 63, 64, 65 }) {
                int extraLevels = totalDepth - 1;
                String json = "{\"type\":" + msgType + ",\"ignored\":" + nestedArraysJson(extraLevels, "0") + "}";
                BodyReadResult res = CODEC.read(ByteBuffer.wrap(utf8(json)));
                if (totalDepth <= 64) {
                    if (msgType == 6) {
                        assertEquals(new BodyReadResult.Decoded(WireMessage.Ping.INSTANCE), res);
                    } else {
                        assertEquals(new BodyReadResult.Skipped(99), res);
                    }
                } else {
                    BodyReadResult.Failure fail = assertInstanceOf(
                            BodyReadResult.Failure.class, res, "Ignored depth " + totalDepth);
                    assertEquals(WireErrorCode.DEPTH_EXCEEDED, fail.code());
                }
            }
        }
    }

    /**
     * Verifies exact 1,000-character ASCII numeric token ceiling (999/1,000 pass; 1,001 fails with
     * {@link WireErrorCode#VALUE_LIMIT_EXCEEDED}) including signs, decimal points, exponents, ignored fields, and write.
     */
    private static void verifyNumericTokenLengthBoundaries() {
        for (int len : new int[] { 999, 1_000, 1_001 }) {
            // Positive integer token of exact length `len`
            String posInt = "9".repeat(len);
            String jsonPos = "{\"type\":1,\"target\":\"M\",\"arguments\":[" + posInt + "]}";
            BodyReadResult readPos = CODEC.read(ByteBuffer.wrap(utf8(jsonPos)));
            if (len <= 1_000) {
                BodyReadResult.Decoded dec = assertInstanceOf(BodyReadResult.Decoded.class, readPos, "posInt " + len);
                WireMessage.Invocation inv = assertInstanceOf(WireMessage.Invocation.class, dec.message());
                assertEquals(new HubValue.Int(new BigInteger(posInt)), inv.arguments().get(0).toHubValue());
            } else {
                BodyReadResult.Failure fail = assertInstanceOf(BodyReadResult.Failure.class, readPos);
                assertEquals(WireErrorCode.VALUE_LIMIT_EXCEEDED, fail.code());
            }

            // Negative integer token of exact length `len` (sign counts toward 1,000)
            String negInt = "-" + "8".repeat(len - 1);
            String jsonNeg = "{\"type\":1,\"target\":\"M\",\"arguments\":[" + negInt + "]}";
            BodyReadResult readNeg = CODEC.read(ByteBuffer.wrap(utf8(jsonNeg)));
            if (len <= 1_000) {
                assertInstanceOf(BodyReadResult.Decoded.class, readNeg, "negInt " + len);
            } else {
                BodyReadResult.Failure fail = assertInstanceOf(BodyReadResult.Failure.class, readNeg);
                assertEquals(WireErrorCode.VALUE_LIMIT_EXCEEDED, fail.code());
            }

            // Decimal token of exact length `len` ("1." + (len - 2) digits)
            String decToken = "1." + "5".repeat(len - 2);
            String jsonDec = "{\"type\":2,\"invocationId\":\"i\",\"item\":" + decToken + "}";
            BodyReadResult readDec = CODEC.read(ByteBuffer.wrap(utf8(jsonDec)));
            if (len <= 1_000) {
                assertInstanceOf(BodyReadResult.Decoded.class, readDec, "dec " + len);
            } else {
                BodyReadResult.Failure fail = assertInstanceOf(BodyReadResult.Failure.class, readDec);
                assertEquals(WireErrorCode.VALUE_LIMIT_EXCEEDED, fail.code());
            }

            // Same numeric length bound applies inside ignored fields
            String jsonIgnored = "{\"type\":6,\"ignored\":" + posInt + "}";
            BodyReadResult readIgn = CODEC.read(ByteBuffer.wrap(utf8(jsonIgnored)));
            if (len <= 1_000) {
                assertEquals(new BodyReadResult.Decoded(WireMessage.Ping.INSTANCE), readIgn);
            } else {
                BodyReadResult.Failure fail = assertInstanceOf(BodyReadResult.Failure.class, readIgn);
                assertEquals(WireErrorCode.VALUE_LIMIT_EXCEEDED, fail.code());
            }

            // Write path enforces the same 1,000-char numeric bound
            WireMessage.StreamItem writeIntMsg = new WireMessage.StreamItem(
                    Map.of(), "i", WireValue.of(new HubValue.Int(new BigInteger(posInt))));
            BodyWriteResult writeInt = CODEC.write(writeIntMsg, 65_535);
            if (len <= 1_000) {
                assertInstanceOf(BodyWriteResult.Encoded.class, writeInt, "writeInt " + len);
            } else {
                BodyWriteResult.Failure fail = assertInstanceOf(BodyWriteResult.Failure.class, writeInt);
                assertEquals(WireErrorCode.VALUE_LIMIT_EXCEEDED, fail.code());
            }

            WireMessage.StreamItem writeDecMsg = new WireMessage.StreamItem(
                    Map.of(), "i", WireValue.of(new HubValue.Decimal(new BigDecimal(decToken))));
            BodyWriteResult writeDec = CODEC.write(writeDecMsg, 65_535);
            if (len <= 1_000) {
                assertInstanceOf(BodyWriteResult.Encoded.class, writeDec, "writeDec " + len);
            } else {
                BodyWriteResult.Failure fail = assertInstanceOf(BodyWriteResult.Failure.class, writeDec);
                assertEquals(WireErrorCode.VALUE_LIMIT_EXCEEDED, fail.code());
            }
        }

        // Giant BigInteger (far beyond 1,000 digits) fails cleanly on write without slow base conversion.
        WireMessage.StreamItem giantInt = new WireMessage.StreamItem(
                Map.of(), "i", WireValue.of(new HubValue.Int(BigInteger.ONE.shiftLeft(100_000))));
        BodyWriteResult.Failure giantFail = assertInstanceOf(
                BodyWriteResult.Failure.class, CODEC.write(giantInt, 65_535));
        assertEquals(WireErrorCode.VALUE_LIMIT_EXCEEDED, giantFail.code());
    }

    /**
     * Verifies exact +-10,000 decimal scale ceiling (9,999 and 10,000 pass; 10,001 and huge exponents fail with
     * {@link WireErrorCode#VALUE_LIMIT_EXCEEDED}) on read, ignored fields, and write.
     */
    private static void verifyDecimalScaleBoundaries() {
        for (int scale : new int[] { 9_999, 10_000, 10_001 }) {
            for (String token : List.of("1e-" + scale, "1e+" + scale)) {
                String json = "{\"type\":2,\"invocationId\":\"i\",\"item\":" + token + "}";
                BodyReadResult res = CODEC.read(ByteBuffer.wrap(utf8(json)));
                if (scale <= 10_000) {
                    BodyReadResult.Decoded dec = assertInstanceOf(BodyReadResult.Decoded.class, res, token);
                    WireMessage.StreamItem si = assertInstanceOf(WireMessage.StreamItem.class, dec.message());
                    HubValue.Decimal dv = assertInstanceOf(HubValue.Decimal.class, si.item().toHubValue());
                    assertEquals(new BigDecimal(token), dv.value(), token);
                } else {
                    BodyReadResult.Failure fail = assertInstanceOf(BodyReadResult.Failure.class, res, token);
                    assertEquals(WireErrorCode.VALUE_LIMIT_EXCEEDED, fail.code(), token);
                }

                // Ignored field enforces the exact same scale cap.
                BodyReadResult ignRes = CODEC.read(ByteBuffer.wrap(utf8("{\"type\":6,\"x\":" + token + "}")));
                if (scale <= 10_000) {
                    assertEquals(new BodyReadResult.Decoded(WireMessage.Ping.INSTANCE), ignRes, token);
                } else {
                    BodyReadResult.Failure fail = assertInstanceOf(BodyReadResult.Failure.class, ignRes, token);
                    assertEquals(WireErrorCode.VALUE_LIMIT_EXCEEDED, fail.code(), token);
                }

                // Write path enforces the exact same scale cap and emits compact notation (<= 1,000 chars).
                WireMessage.StreamItem writeMsg = new WireMessage.StreamItem(
                        Map.of(), "i", WireValue.of(new HubValue.Decimal(new BigDecimal(token))));
                BodyWriteResult writeRes = CODEC.write(writeMsg, 65_535);
                if (scale <= 10_000) {
                    BodyWriteResult.Encoded enc = assertInstanceOf(BodyWriteResult.Encoded.class, writeRes, token);
                    assertTrue(enc.unframedBytes().length < 64, "Must emit compact scientific notation");
                } else {
                    BodyWriteResult.Failure fail = assertInstanceOf(BodyWriteResult.Failure.class, writeRes, token);
                    assertEquals(WireErrorCode.VALUE_LIMIT_EXCEEDED, fail.code(), token);
                }
            }
        }

        // Combined fractional digits + exponent: 1.00e-9999 -> scale 10,001 (fail); 1.5e+10001 -> scale -10,000 (pass).
        BodyReadResult.Failure combinedOver = assertInstanceOf(
                BodyReadResult.Failure.class,
                CODEC.read(ByteBuffer.wrap(utf8("{\"type\":2,\"invocationId\":\"i\",\"item\":1.00e-9999}"))));
        assertEquals(WireErrorCode.VALUE_LIMIT_EXCEEDED, combinedOver.code());

        BodyReadResult.Decoded combinedExact = assertInstanceOf(
                BodyReadResult.Decoded.class,
                CODEC.read(ByteBuffer.wrap(utf8("{\"type\":2,\"invocationId\":\"i\",\"item\":1.5e+10001}"))));
        WireMessage.StreamItem combinedSi = assertInstanceOf(WireMessage.StreamItem.class, combinedExact.message());
        assertEquals(-10_000, ((HubValue.Decimal) combinedSi.item().toHubValue()).value().scale());

        // Huge exponent fails immediately without BigDecimal expansion or overflow.
        BodyReadResult.Failure hugeExp = assertInstanceOf(
                BodyReadResult.Failure.class,
                CODEC.read(ByteBuffer.wrap(utf8("{\"type\":2,\"invocationId\":\"i\",\"item\":1e99999999999999999999}"))));
        assertEquals(WireErrorCode.VALUE_LIMIT_EXCEEDED, hugeExp.code());
    }

    /**
     * Verifies every {@link HubValue} variant mapping, signed/unsigned 64-bit extrema, numerically integral
     * {@link HubValue.Decimal} emitting a fraction or exponent, canonical Base64 binary encoding, malformed Base64
     * scoped failure, UTF-8 4-byte scalars, escaped {@code 0x1E}, and mutable caller input isolation.
     */
    private static void verifyAllHubValueMappingsAndExtrema() {
        byte[] rawBin = new byte[] { 1, 2, 3 };
        List<HubValue> mutableSeq = new ArrayList<>();
        mutableSeq.add(HubValue.Null.INSTANCE);
        mutableSeq.add(new HubValue.Bool(false));
        mutableSeq.add(new HubValue.Bool(true));
        mutableSeq.add(new HubValue.Text("hi\u001E\uD83D\uDE00"));
        mutableSeq.add(new HubValue.Int(BigInteger.valueOf(Long.MIN_VALUE)));
        mutableSeq.add(new HubValue.Int(BigInteger.valueOf(Long.MAX_VALUE)));
        mutableSeq.add(new HubValue.Int(new BigInteger("18446744073709551615")));
        mutableSeq.add(new HubValue.Decimal(BigDecimal.valueOf(2))); // numerically integral Decimal -> must emit 2.0
        mutableSeq.add(new HubValue.Decimal(BigDecimal.ZERO)); // numerically integral 0 -> must emit 0.0
        mutableSeq.add(new HubValue.Binary(rawBin));
        mutableSeq.add(new HubValue.Binary(new byte[0]));

        Map<String, HubValue> mutableObj = new LinkedHashMap<>();
        mutableObj.put("k1", new HubValue.Text("v1"));
        mutableObj.put("k2", new HubValue.Decimal(new BigDecimal("6.2831853071")));
        mutableSeq.add(new HubValue.ObjectValue(mutableObj));

        WireMessage.Invocation msg = new WireMessage.Invocation(
                Map.of(),
                Optional.of("007"),
                "EchoAll",
                List.of(WireValue.of(new HubValue.Sequence(mutableSeq))),
                List.of());

        // Mutate caller inputs after construction; serialized bytes must be unaffected.
        rawBin[0] = 99;
        mutableSeq.clear();
        mutableObj.clear();

        BodyWriteResult.Encoded encoded = assertInstanceOf(BodyWriteResult.Encoded.class, CODEC.write(msg, 65_535));
        byte[] bytes = encoded.unframedBytes();
        String jsonText = new String(bytes, StandardCharsets.UTF_8);

        // Must never contain raw 0x1E record separator inside JSON body.
        for (byte b : bytes) {
            assertFalse(b == JsonTestSupport.RECORD_SEPARATOR, "JSON output must escape 0x1E");
        }
        // Emoji U+1F600 must be encoded as valid 4-byte UTF-8 F0 9F 98 80 (not CESU-8 surrogates).
        assertTrue(jsonText.contains("\uD83D\uDE00"));
        // Numerically integral Decimals stay Decimal with ".0" and Binary encodes as canonical padded Base64 "AQID".
        assertTrue(jsonText.contains(",2.0,0.0,\"AQID\",\"\","));

        // Decode back and verify every element's exact type and value.
        BodyReadResult.Decoded decoded = assertInstanceOf(
                BodyReadResult.Decoded.class, CODEC.read(ByteBuffer.wrap(bytes)));
        WireMessage.Invocation round = assertInstanceOf(WireMessage.Invocation.class, decoded.message());
        assertEquals(Optional.of("007"), round.invocationId());
        HubValue.Sequence seq = assertInstanceOf(HubValue.Sequence.class, round.arguments().get(0).toHubValue());
        assertEquals(HubValue.Null.INSTANCE, seq.values().get(0));
        assertEquals(new HubValue.Bool(false), seq.values().get(1));
        assertEquals(new HubValue.Bool(true), seq.values().get(2));
        assertEquals(new HubValue.Text("hi\u001E\uD83D\uDE00"), seq.values().get(3));
        assertEquals(new HubValue.Int(BigInteger.valueOf(Long.MIN_VALUE)), seq.values().get(4));
        assertEquals(new HubValue.Int(BigInteger.valueOf(Long.MAX_VALUE)), seq.values().get(5));
        assertEquals(new HubValue.Int(new BigInteger("18446744073709551615")), seq.values().get(6));
        assertEquals(new HubValue.Decimal(new BigDecimal("2.0")), seq.values().get(7));
        assertEquals(new HubValue.Decimal(new BigDecimal("0.0")), seq.values().get(8));
        // JSON reads Base64 strings as Text until explicitly bound by HubCodecs.binary().
        assertEquals(new HubValue.Text("AQID"), seq.values().get(9));
        assertArrayEquals(new byte[] { 1, 2, 3 }, HubCodecs.binary().decode(seq.values().get(9)));
        assertArrayEquals(new byte[0], HubCodecs.binary().decode(seq.values().get(10)));

        // Malformed Base64 is structurally valid JSON Text; rejection is a scoped binding error in HubCodecs.binary().
        BodyReadResult.Decoded badB64Read = assertInstanceOf(
                BodyReadResult.Decoded.class,
                CODEC.read(ByteBuffer.wrap(utf8("{\"type\":2,\"invocationId\":\"i\",\"item\":\"not!base64==\"}"))));
        WireMessage.StreamItem badB64Si = assertInstanceOf(WireMessage.StreamItem.class, badB64Read.message());
        assertThrows(IllegalArgumentException.class, () -> HubCodecs.binary().decode(badB64Si.item().toHubValue()));

        // Negative zero: -0 decodes as Int(0), -0.0 decodes as Decimal(0.0).
        BodyReadResult.Decoded negZeroDec = assertInstanceOf(
                BodyReadResult.Decoded.class,
                CODEC.read(ByteBuffer.wrap(utf8("{\"type\":1,\"target\":\"M\",\"arguments\":[-0,-0.0]}"))));
        WireMessage.Invocation negZeroInv = assertInstanceOf(WireMessage.Invocation.class, negZeroDec.message());
        assertEquals(new HubValue.Int(BigInteger.ZERO), negZeroInv.arguments().get(0).toHubValue());
        assertEquals(0, ((HubValue.Decimal) negZeroInv.arguments().get(1).toHubValue()).value().compareTo(BigDecimal.ZERO));
    }

    /**
     * Verifies {@link WireValue.Unbindable} fails serialization with {@link WireErrorCode#SERIALIZATION_FAILED} and
     * exact {@code maxBodyBytes} boundaries fail with {@link WireErrorCode#FRAME_TOO_LARGE} publishing zero bytes.
     */
    private static void verifyWriteFailuresAndByteBudget() {
        // Unbindable value in Invocation, StreamItem, and Completion must fail SERIALIZATION_FAILED.
        WireValue unbindable = WireValue.unbindable("unsupported-extension");
        List<WireMessage> unbindableMsgs = List.of(
                new WireMessage.Invocation(Map.of(), Optional.of("1"), "M", List.of(unbindable), List.of()),
                new WireMessage.StreamItem(Map.of(), "1", unbindable),
                new WireMessage.Completion(Map.of(), "1", new WireMessage.Completion.Outcome.Result(unbindable)));
        for (WireMessage m : unbindableMsgs) {
            BodyWriteResult.Failure fail = assertInstanceOf(BodyWriteResult.Failure.class, CODEC.write(m, 65_535));
            assertEquals(WireErrorCode.SERIALIZATION_FAILED, fail.code());
        }

        // Exact maxBodyBytes boundary on Ping (10 unframed bytes: {"type":6}).
        BodyWriteResult.Failure zeroCap = assertInstanceOf(
                BodyWriteResult.Failure.class, CODEC.write(WireMessage.Ping.INSTANCE, 0));
        assertEquals(WireErrorCode.FRAME_TOO_LARGE, zeroCap.code());

        BodyWriteResult.Failure nineCap = assertInstanceOf(
                BodyWriteResult.Failure.class, CODEC.write(WireMessage.Ping.INSTANCE, 9));
        assertEquals(WireErrorCode.FRAME_TOO_LARGE, nineCap.code());

        BodyWriteResult.Encoded tenCap = assertInstanceOf(
                BodyWriteResult.Encoded.class, CODEC.write(WireMessage.Ping.INSTANCE, 10));
        assertEquals("{\"type\":6}", new String(tenCap.unframedBytes(), StandardCharsets.UTF_8));
    }
}
