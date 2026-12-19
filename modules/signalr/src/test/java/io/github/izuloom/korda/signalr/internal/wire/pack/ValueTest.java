package io.github.izuloom.korda.signalr.internal.wire.pack;

import static io.github.izuloom.korda.signalr.internal.wire.pack.PackTestSupport.buildDeeplyNestedCompletionUnframed;
import static io.github.izuloom.korda.signalr.internal.wire.pack.PackTestSupport.concat;
import static io.github.izuloom.korda.signalr.internal.wire.pack.PackTestSupport.frameBinary;
import static io.github.izuloom.korda.signalr.internal.wire.pack.PackTestSupport.fromHex;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.signalr.HubValue;
import io.github.izuloom.korda.signalr.internal.wire.frame.BodyReadResult;
import io.github.izuloom.korda.signalr.internal.wire.frame.BodyWriteResult;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireDecodeResult;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireDecoder;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireErrorCode;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireMessage;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireValue;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Verifies SR-WIRE W10, SR-P11, payload value conversions, exact integer/decimal limits, binary/text isolation,
 * extension handling, anti-DoS count guards, container depth 63/64/65 limits, and the 100,000-deep skip probe.
 */
final class ValueTest {

    private static final BigInteger MIN_INT64 = BigInteger.valueOf(Long.MIN_VALUE);
    private static final BigInteger MAX_UINT64 = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);

    private final MessagePackBodyCodec codec = MessagePackBodyCodec.instance();

    /**
     * Verifies that the byte budget stops traversal of shared subtrees and large values before an invalid tail.
     * A larger budget exposes the invalid integer, proving that the earlier failure used the first exhausted limit.
     */
    @Test
    void stopAtOutboundBudget() {
        HubValue shared = HubValue.Null.INSTANCE;
        for (int level = 0; level < 12; level++) {
            shared = new HubValue.Sequence(List.of(shared, shared));
        }
        HubValue invalid = new HubValue.Int(MAX_UINT64.add(BigInteger.ONE));
        for (HubValue prefix : List.of(
                shared,
                new HubValue.Text("界".repeat(20)),
                new HubValue.Binary(new byte[64]),
                new HubValue.ObjectValue(Map.of("k".repeat(64), HubValue.Null.INSTANCE)))) {
            WireMessage.StreamItem item = new WireMessage.StreamItem(
                    Map.of(), "i", WireValue.of(new HubValue.Sequence(List.of(prefix, invalid))));
            assertEquals(WireErrorCode.FRAME_TOO_LARGE,
                    assertInstanceOf(BodyWriteResult.Failure.class, codec.write(item, 64)).code());
            assertEquals(WireErrorCode.VALUE_LIMIT_EXCEEDED,
                    assertInstanceOf(BodyWriteResult.Failure.class, codec.write(item, 16_384)).code());
        }

        // One budget spans the envelope and every argument, including repeated references to the same value.
        WireValue text = WireValue.of(new HubValue.Text("x".repeat(28)));
        WireMessage.Invocation call = new WireMessage.Invocation(
                Map.of(), Optional.empty(), "T", List.of(text, text, WireValue.of(invalid)), List.of());
        assertEquals(WireErrorCode.FRAME_TOO_LARGE,
                assertInstanceOf(BodyWriteResult.Failure.class, codec.write(call, 64)).code());
    }

    /**
     * The envelope and first argument consume exactly 64 bytes. An exhausted budget must stop the
     * writer before it tries to bind the next argument. With more room that argument fails on its own.
     */
    @Test
    void stopBeforeUnbindableArgumentAtExactLimit() {
        int length = 64 - 7 - 2; // Seven envelope bytes and a two-byte str8 header.
        WireMessage.Invocation call = new WireMessage.Invocation(Map.of(), Optional.empty(), "T",
                List.of(WireValue.of(new HubValue.Text("x".repeat(length))), WireValue.unbindable("invalid")), List.of());
        assertEquals(WireErrorCode.FRAME_TOO_LARGE,
                assertInstanceOf(BodyWriteResult.Failure.class, codec.write(call, 64)).code());
        assertEquals(WireErrorCode.SERIALIZATION_FAILED,
                assertInstanceOf(BodyWriteResult.Failure.class, codec.write(call, 128)).code());
    }

    /**
     * Checks exact byte limits across UTF-8 scalar widths and the fixstr, str8 and str16 header transitions.
     */
    @Test
    void countEncodedTextBytes() {
        for (int length : new int[] {31, 32, 255, 256, 65_525}) {
            String text = "😀界" + "x".repeat(length - 7);
            WireMessage.StreamItem item = new WireMessage.StreamItem(Map.of(), "i", WireValue.of(new HubValue.Text(text)));
            int budget = 5 + (length < 32 ? 1 : length < 256 ? 2 : 3) + length;
            byte[] encoded = assertInstanceOf(BodyWriteResult.Encoded.class, codec.write(item, budget)).unframedBytes();
            assertEquals(budget, encoded.length);
            assertEquals(new BodyReadResult.Decoded(item), codec.read(ByteBuffer.wrap(encoded)));
            assertEquals(WireErrorCode.FRAME_TOO_LARGE,
                    assertInstanceOf(BodyWriteResult.Failure.class, codec.write(item, budget - 1)).code());
        }
    }

    /**
     * Accepts an empty peer error as a distinct Completion outcome and prevents it from being sent as a local failure.
     */
    @Test
    void rejectEmptyOutboundCompletionError() {
        WireMessage.Completion empty = new WireMessage.Completion(
                Map.of(), "i", new WireMessage.Completion.Outcome.Error(""));
        assertEquals(new BodyReadResult.Decoded(empty), codec.read(ByteBuffer.wrap(fromHex("950380a16901a0"))));
        assertEquals(WireErrorCode.SERIALIZATION_FAILED,
                assertInstanceOf(BodyWriteResult.Failure.class, codec.write(empty, 64)).code());
    }

    /**
     * W10: exercises every {@link HubValue} mapping, signed/unsigned 64-bit extrema, decimal representability,
     * non-finite floats, binary vs text non-coercion, extension handling, anti-DoS huge declared counts, depth
     * 63/64/65 in arguments, results, and ignored fields, and exact {@code maxBodyBytes} enforcement.
     */
    @Test
    void boundaries() {
        // 1. Integers: [-2^63 .. 2^64-1] accepted & emitted in smallest valid width; outside rejected on write.
        BigInteger[] validInts = new BigInteger[] {
            MIN_INT64,
            BigInteger.valueOf(Integer.MIN_VALUE),
            BigInteger.valueOf(-32_768),
            BigInteger.valueOf(-128),
            BigInteger.valueOf(-33),
            BigInteger.valueOf(-32),
            BigInteger.valueOf(-1),
            BigInteger.ZERO,
            BigInteger.valueOf(127),
            BigInteger.valueOf(128),
            BigInteger.valueOf(255),
            BigInteger.valueOf(256),
            BigInteger.valueOf(65_535),
            BigInteger.valueOf(65_536),
            BigInteger.valueOf(Integer.MAX_VALUE),
            BigInteger.valueOf(4_294_967_295L),
            BigInteger.valueOf(Long.MAX_VALUE),
            BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.ONE),
            MAX_UINT64
        };
        int[] expectedIntWireSizes = new int[] {
            9, 5, 3, 2, 2, 1, 1, 1, 1, 2, 2, 3, 3, 5, 5, 5, 9, 9, 9
        };
        for (int i = 0; i < validInts.length; i++) {
            WireMessage.StreamItem msg = new WireMessage.StreamItem(
                    Map.of(), "i", WireValue.of(new HubValue.Int(validInts[i])));
            BodyWriteResult.Encoded enc = assertInstanceOf(BodyWriteResult.Encoded.class, codec.write(msg, 1024));
            // 94 02 80 a1 69 = 5 bytes envelope prefix + int encoding
            assertEquals(5 + expectedIntWireSizes[i], enc.unframedBytes().length, "int width for " + validInts[i]);
            BodyReadResult.Decoded dec = assertInstanceOf(
                    BodyReadResult.Decoded.class, codec.read(ByteBuffer.wrap(enc.unframedBytes())));
            assertEquals(msg, dec.message(), "int round-trip for " + validInts[i]);
        }

        // Integers outside [-2^63, 2^64-1] fail with VALUE_LIMIT_EXCEEDED and zero bytes.
        for (BigInteger outOfRange : new BigInteger[] {
            MIN_INT64.subtract(BigInteger.ONE),
            MAX_UINT64.add(BigInteger.ONE)
        }) {
            WireMessage.StreamItem msg = new WireMessage.StreamItem(
                    Map.of(), "i", WireValue.of(new HubValue.Int(outOfRange)));
            BodyWriteResult.Failure fail = assertInstanceOf(BodyWriteResult.Failure.class, codec.write(msg, 1024));
            assertEquals(WireErrorCode.VALUE_LIMIT_EXCEEDED, fail.code());
        }

        // 2. Decimals: finite float32/float64 read -> BigDecimal.valueOf(double); write emits float64 when exact.
        BodyReadResult.Decoded f32Dec = assertInstanceOf(
                BodyReadResult.Decoded.class,
                codec.read(ByteBuffer.wrap(fromHex("940280a169ca3fc00000")))); // 1.5f
        WireMessage.StreamItem f32Item = assertInstanceOf(WireMessage.StreamItem.class, f32Dec.message());
        assertEquals(new HubValue.Decimal(BigDecimal.valueOf(1.5d)), f32Item.item().toHubValue());

        // -0.0 float64 reads as finite Decimal(0.0); writes back cleanly as float64.
        BodyReadResult.Decoded negZeroDec = assertInstanceOf(
                BodyReadResult.Decoded.class,
                codec.read(ByteBuffer.wrap(fromHex("940280a169cb8000000000000000"))));
        WireMessage.StreamItem negZeroItem = assertInstanceOf(WireMessage.StreamItem.class, negZeroDec.message());
        HubValue.Decimal negZeroVal = assertInstanceOf(HubValue.Decimal.class, negZeroItem.item().toHubValue());
        assertEquals(0, BigDecimal.ZERO.compareTo(negZeroVal.value()));

        // Exact float64 decimal round-trip (0.1, 3.141592653589793, -123.456).
        for (String decStr : new String[] { "0.0", "0.1", "42.0", "3.141592653589793", "-123.456" }) {
            BigDecimal bd = new BigDecimal(decStr);
            WireMessage.StreamItem msg = new WireMessage.StreamItem(Map.of(), "i", WireValue.of(new HubValue.Decimal(bd)));
            BodyWriteResult.Encoded enc = assertInstanceOf(BodyWriteResult.Encoded.class, codec.write(msg, 1024));
            assertEquals((byte) 0xCB, enc.unframedBytes()[5], "Decimal write must emit float64 (0xCB)");
            BodyReadResult.Decoded dec = assertInstanceOf(
                    BodyReadResult.Decoded.class, codec.read(ByteBuffer.wrap(enc.unframedBytes())));
            WireMessage.StreamItem decodedItem = assertInstanceOf(WireMessage.StreamItem.class, dec.message());
            HubValue.Decimal decodedBd = assertInstanceOf(HubValue.Decimal.class, decodedItem.item().toHubValue());
            assertEquals(0, bd.compareTo(decodedBd.value()));
        }

        // Unrepresentable decimals (precision loss, overflow, underflow) fail VALUE_LIMIT_EXCEEDED with zero bytes.
        for (String badDec : new String[] {
            "1234567890123456789012345.6789",
            "0.1000000000000000055511151231257827021181583404541015625",
            "1e400",
            "-1e400",
            "1e-400"
        }) {
            WireMessage.StreamItem msg = new WireMessage.StreamItem(
                    Map.of(), "i", WireValue.of(new HubValue.Decimal(new BigDecimal(badDec))));
            BodyWriteResult.Failure fail = assertInstanceOf(BodyWriteResult.Failure.class, codec.write(msg, 1024));
            assertEquals(WireErrorCode.VALUE_LIMIT_EXCEEDED, fail.code(), badDec);
        }

        // Non-finite floats (float32 & float64 NaN, +Infinity, -Infinity) produce WireValue.Unbindable (NOT envelope failure).
        String[] nonFiniteHex = new String[] {
            "ca7fc00000", // float32 NaN
            "ca7f800000", // float32 +Inf
            "caff800000", // float32 -Inf
            "cb7ff8000000000000", // float64 NaN
            "cb7ff0000000000000", // float64 +Inf
            "cbfff0000000000000"  // float64 -Inf
        };
        for (String hex : nonFiniteHex) {
            BodyReadResult.Decoded dec = assertInstanceOf(
                    BodyReadResult.Decoded.class, codec.read(ByteBuffer.wrap(fromHex("940280a169" + hex))), hex);
            WireMessage.StreamItem item = assertInstanceOf(WireMessage.StreamItem.class, dec.message());
            assertFalse(item.item().isBindable(), "Non-finite float must yield Unbindable: " + hex);
            assertThrows(IllegalStateException.class, () -> item.item().toHubValue());
        }

        // Nested non-finite float inside an array or map yields Unbindable, yet structural error in sibling STILL fails!
        BodyReadResult.Decoded nestedNan = assertInstanceOf(
                BodyReadResult.Decoded.class,
                codec.read(ByteBuffer.wrap(fromHex("940280a1699201ca7fc00000"))));
        assertFalse(((WireMessage.StreamItem) nestedNan.message()).item().isBindable());

        BodyReadResult.Failure nanThenReserved = assertInstanceOf(
                BodyReadResult.Failure.class,
                codec.read(ByteBuffer.wrap(fromHex("940280a16992ca7fc00000c1"))));
        assertEquals(WireErrorCode.MALFORMED_FRAME, nanThenReserved.code());

        // 3. Binary vs Text isolation (no str/bin coercion!) and defensive copying on mutation.
        byte[] binPayload = new byte[] { 0x01, 0x02, 0x1E, (byte) 0xFF, 0x00 };
        HubValue.Binary binVal = new HubValue.Binary(binPayload);
        binPayload[0] = 0x7F; // mutate caller array after construction
        WireMessage.StreamItem binMsg = new WireMessage.StreamItem(Map.of(), "i", WireValue.of(binVal));
        BodyWriteResult.Encoded encBin = assertInstanceOf(BodyWriteResult.Encoded.class, codec.write(binMsg, 1024));
        BodyReadResult.Decoded decBin = assertInstanceOf(
                BodyReadResult.Decoded.class, codec.read(ByteBuffer.wrap(encBin.unframedBytes())));
        HubValue.Binary decodedBin = assertInstanceOf(
                HubValue.Binary.class, ((WireMessage.StreamItem) decBin.message()).item().toHubValue());
        assertArrayEquals(new byte[] { 0x01, 0x02, 0x1E, (byte) 0xFF, 0x00 }, decodedBin.value());

        // BIN8 containing ASCII "a" (c4 01 61) decodes strictly as Binary, NEVER Text; and rejected where String required.
        BodyReadResult.Decoded binA = assertInstanceOf(
                BodyReadResult.Decoded.class, codec.read(ByteBuffer.wrap(fromHex("940280a169c40161"))));
        assertInstanceOf(HubValue.Binary.class, ((WireMessage.StreamItem) binA.message()).item().toHubValue());
        BodyReadResult.Failure binAsTarget = assertInstanceOf(
                BodyReadResult.Failure.class, codec.read(ByteBuffer.wrap(fromHex("960180a169c401619090"))));
        assertEquals(WireErrorCode.MALFORMED_FRAME, binAsTarget.code());

        // 4. Extensions: all 8 ext formats consumed cleanly -> Unbindable in payload, skipped in ignored fields;
        // truncated ext fails MALFORMED_FRAME; writing Unbindable fails SERIALIZATION_FAILED.
        String[] extHexCases = new String[] {
            "d401aa", // fixext1
            "d502aabb", // fixext2
            "d6ff58ec1c80", // fixext4
            "d7030102030405060708", // fixext8
            "d8040102030405060708090a0b0c0d0e0f10", // fixext16
            "c70005", // ext8 len 0
            "c70205aabb", // ext8 len 2
            "c8000206ccdd", // ext16 len 2
            "c90000000207eeff" // ext32 len 2
        };
        for (String extHex : extHexCases) {
            BodyReadResult.Decoded decExt = assertInstanceOf(
                    BodyReadResult.Decoded.class, codec.read(ByteBuffer.wrap(fromHex("940280a169" + extHex))), extHex);
            assertFalse(((WireMessage.StreamItem) decExt.message()).item().isBindable(), extHex);

            // In an ignored Ping trailing slot, the extension is cleanly skipped.
            BodyReadResult.Decoded skipExt = assertInstanceOf(
                    BodyReadResult.Decoded.class, codec.read(ByteBuffer.wrap(fromHex("9206" + extHex))), extHex);
            assertEquals(WireMessage.Ping.INSTANCE, skipExt.message(), extHex);
        }
        // Truncated extension (declares 10 bytes, only 2 present) -> MALFORMED_FRAME.
        assertEquals(WireErrorCode.MALFORMED_FRAME,
                assertInstanceOf(BodyReadResult.Failure.class,
                        codec.read(ByteBuffer.wrap(fromHex("940280a169c70a01aabb")))).code());

        // Writing WireValue.Unbindable fails SERIALIZATION_FAILED with zero bytes.
        BodyWriteResult writeUnbindable = codec.write(
                new WireMessage.StreamItem(Map.of(), "i", WireValue.unbindable("unsupported extension")), 1024);
        assertEquals(WireErrorCode.SERIALIZATION_FAILED,
                assertInstanceOf(BodyWriteResult.Failure.class, writeUnbindable).code());

        // 5. Depth boundaries 63, 64, 65 (including root message array at depth 1) for read, skip, and write!
        // StreamItem: root=1, so 62 nested arrays -> depth 63 (OK), 63 -> depth 64 (OK), 64 -> depth 65 (DEPTH_EXCEEDED).
        verifyDepthStreamItem(62, true);
        verifyDepthStreamItem(63, true);
        verifyDepthStreamItem(64, false);

        // Invocation argument: root=1, arguments array=2, so 61 nested -> depth 63 (OK), 62 -> depth 64 (OK), 63 -> 65 (FAIL).
        verifyDepthInvocationArg(61, true);
        verifyDepthInvocationArg(62, true);
        verifyDepthInvocationArg(63, false);

        // Ignored field in Ping: root=1, so 62 nested -> depth 63 (OK), 63 -> depth 64 (OK), 64 -> depth 65 (DEPTH_EXCEEDED).
        verifyDepthIgnoredPing(62, true);
        verifyDepthIgnoredPing(63, true);
        verifyDepthIgnoredPing(64, false);

        // Nested maps also count toward the 64-container cap.
        verifyDepthMapInStreamItem(63, true);
        verifyDepthMapInStreamItem(64, false);

        // 6. Anti-DoS huge declared counts fail immediately with MALFORMED_FRAME without OOM.
        String[] hugeCountPayloads = new String[] {
            "dd7fffffff06", // ARRAY32 claiming 2^31-1 elements at root
            "940280a169dd7fffffff", // ARRAY32 claiming 2^31-1 elements in payload
            "940280a169df7fffffff", // MAP32 claiming 2^31-1 entries in payload
            "940280a169db7fffffff", // STR32 claiming 2^31-1 bytes
            "940280a169c67fffffff", // BIN32 claiming 2^31-1 bytes
            "940280a169c97fffffff01", // EXT32 claiming 2^31-1 bytes
            "940280a16985a16101", // FIXMAP(5) needing >=10 bytes with only 3 remaining
            "920185a161a162" // headers FIXMAP(5) needing >=10 bytes with only 4 remaining
        };
        for (String hex : hugeCountPayloads) {
            BodyReadResult.Failure fail = assertInstanceOf(
                    BodyReadResult.Failure.class, codec.read(ByteBuffer.wrap(fromHex(hex))), hex);
            assertEquals(WireErrorCode.MALFORMED_FRAME, fail.code(), hex);
        }

        // 7. Exact maxBodyBytes boundary on write: exact fits, exact - 1 fails FRAME_TOO_LARGE.
        WireMessage.Invocation f01 = (WireMessage.Invocation) PackTestSupport.expectedReferenceMessage("F01");
        BodyWriteResult.Encoded exact = assertInstanceOf(BodyWriteResult.Encoded.class, codec.write(f01, 14));
        assertEquals(14, exact.unframedBytes().length);
        BodyWriteResult.Failure tooSmall = assertInstanceOf(BodyWriteResult.Failure.class, codec.write(f01, 13));
        assertEquals(WireErrorCode.FRAME_TOO_LARGE, tooSmall.code());

        // 8. Empty collections and key-order preservation in ObjectValue.
        LinkedHashMap<String, HubValue> ordered = new LinkedHashMap<>();
        ordered.put("Z", new HubValue.Sequence(List.of()));
        ordered.put("a", new HubValue.ObjectValue(Map.of()));
        ordered.put("M", new HubValue.Binary(new byte[0]));
        WireMessage.StreamItem mapMsg = new WireMessage.StreamItem(
                Map.of(), "i", WireValue.of(new HubValue.ObjectValue(ordered)));
        BodyWriteResult.Encoded encMap = assertInstanceOf(BodyWriteResult.Encoded.class, codec.write(mapMsg, 1024));
        BodyReadResult.Decoded decMap = assertInstanceOf(
                BodyReadResult.Decoded.class, codec.read(ByteBuffer.wrap(encMap.unframedBytes())));
        HubValue.ObjectValue decodedObj = assertInstanceOf(
                HubValue.ObjectValue.class, ((WireMessage.StreamItem) decMap.message()).item().toHubValue());
        assertEquals(List.of("Z", "a", "M"), List.copyOf(decodedObj.fields().keySet()));
    }

    /**
     * Isolated {@code SkipResult_WithDeeplyNestedStructure} probe: 100,000 nested 1-element arrays ending in {@code nil}
     * must fail cleanly with {@link WireErrorCode#DEPTH_EXCEEDED} (and {@link WireErrorCode#FRAME_TOO_LARGE} under the
     * 32 KiB default frame cap) with bounded stack and memory, never throwing {@link StackOverflowError} or OOM.
     */
    @Test
    void skipResultWithDeeplyNestedStructure100k() {
        byte[] unframed = buildDeeplyNestedCompletionUnframed(100_000);
        BodyReadResult.Failure directFail = assertInstanceOf(
                BodyReadResult.Failure.class, codec.read(ByteBuffer.wrap(unframed)));
        assertEquals(WireErrorCode.DEPTH_EXCEEDED, directFail.code());

        byte[] framed = frameBinary(unframed);
        assertEquals(100_012, framed.length);

        // Under high frame limit (isolated codec-only check), framing accepts the body and codec fails DEPTH_EXCEEDED.
        WireDecoder largeCapDecoder = WireDecoder.active(codec, 200_000);
        WireDecodeResult.Failure depthFail = assertInstanceOf(
                WireDecodeResult.Failure.class, largeCapDecoder.feed(ByteBuffer.wrap(framed), false));
        assertEquals(WireErrorCode.DEPTH_EXCEEDED, depthFail.code());

        // Under default 32 KiB server profile, the size gate rejects on the prefix alone.
        WireDecoder defaultDecoder = WireDecoder.active(codec, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
        WireDecodeResult.Failure sizeFail = assertInstanceOf(
                WireDecodeResult.Failure.class, defaultDecoder.feed(ByteBuffer.wrap(framed), false));
        assertEquals(WireErrorCode.FRAME_TOO_LARGE, sizeFail.code());
    }

    /**
     * Tests both read and write depth enforcement on a {@link WireMessage.StreamItem} with {@code nestedArrays}
     * nested single-element arrays inside the item slot (total container depth = {@code 1 + nestedArrays}).
     *
     * @param nestedArrays number of nested arrays inside the item payload
     * @param shouldSucceed {@code true} if total depth is at most 64
     */
    private void verifyDepthStreamItem(int nestedArrays, boolean shouldSucceed) {
        HubValue value = HubValue.Null.INSTANCE;
        for (int i = 0; i < nestedArrays; i++) {
            value = new HubValue.Sequence(List.of(value));
        }
        WireMessage.StreamItem msg = new WireMessage.StreamItem(Map.of(), "i", WireValue.of(value));

        byte[] wire = concat(fromHex("940280a169"), repeatByte((byte) 0x91, nestedArrays), new byte[] { (byte) 0xC0 });
        if (shouldSucceed) {
            BodyReadResult.Decoded dec = assertInstanceOf(
                    BodyReadResult.Decoded.class, codec.read(ByteBuffer.wrap(wire)), "read depth=" + (1 + nestedArrays));
            assertEquals(msg, dec.message());
            BodyWriteResult.Encoded enc = assertInstanceOf(
                    BodyWriteResult.Encoded.class, codec.write(msg, 4096), "write depth=" + (1 + nestedArrays));
            assertArrayEquals(wire, enc.unframedBytes());
        } else {
            BodyReadResult.Failure readFail = assertInstanceOf(
                    BodyReadResult.Failure.class, codec.read(ByteBuffer.wrap(wire)), "read depth=" + (1 + nestedArrays));
            assertEquals(WireErrorCode.DEPTH_EXCEEDED, readFail.code());
            BodyWriteResult.Failure writeFail = assertInstanceOf(
                    BodyWriteResult.Failure.class, codec.write(msg, 4096), "write depth=" + (1 + nestedArrays));
            assertEquals(WireErrorCode.DEPTH_EXCEEDED, writeFail.code());
        }
    }

    /**
     * Tests both read and write depth enforcement on an {@link WireMessage.Invocation} argument (root=1, arguments=2,
     * total container depth = {@code 2 + nestedArrays}).
     *
     * @param nestedArrays number of nested arrays inside the argument value
     * @param shouldSucceed {@code true} if total depth is at most 64
     */
    private void verifyDepthInvocationArg(int nestedArrays, boolean shouldSucceed) {
        HubValue value = HubValue.Null.INSTANCE;
        for (int i = 0; i < nestedArrays; i++) {
            value = new HubValue.Sequence(List.of(value));
        }
        WireMessage.Invocation msg = new WireMessage.Invocation(
                Map.of(), Optional.of("i"), "T", List.of(WireValue.of(value)), List.of());

        byte[] wire = concat(
                fromHex("960180a169a15491"),
                repeatByte((byte) 0x91, nestedArrays),
                new byte[] { (byte) 0xC0, (byte) 0x90 });
        if (shouldSucceed) {
            BodyReadResult.Decoded dec = assertInstanceOf(
                    BodyReadResult.Decoded.class, codec.read(ByteBuffer.wrap(wire)), "arg read depth=" + (2 + nestedArrays));
            assertEquals(msg, dec.message());
            BodyWriteResult.Encoded enc = assertInstanceOf(
                    BodyWriteResult.Encoded.class, codec.write(msg, 4096), "arg write depth=" + (2 + nestedArrays));
            assertArrayEquals(wire, enc.unframedBytes());
        } else {
            assertEquals(WireErrorCode.DEPTH_EXCEEDED,
                    assertInstanceOf(BodyReadResult.Failure.class, codec.read(ByteBuffer.wrap(wire))).code());
            assertEquals(WireErrorCode.DEPTH_EXCEEDED,
                    assertInstanceOf(BodyWriteResult.Failure.class, codec.write(msg, 4096)).code());
        }
    }

    /**
     * Tests depth enforcement on an ignored trailing field inside a Ping envelope (total container depth =
     * {@code 1 + nestedArrays}).
     *
     * @param nestedArrays number of nested arrays in the ignored trailing slot
     * @param shouldSucceed {@code true} if total depth is at most 64
     */
    private void verifyDepthIgnoredPing(int nestedArrays, boolean shouldSucceed) {
        byte[] wire = concat(fromHex("9206"), repeatByte((byte) 0x91, nestedArrays), new byte[] { (byte) 0xC0 });
        if (shouldSucceed) {
            BodyReadResult.Decoded dec = assertInstanceOf(
                    BodyReadResult.Decoded.class, codec.read(ByteBuffer.wrap(wire)));
            assertEquals(WireMessage.Ping.INSTANCE, dec.message());
        } else {
            BodyReadResult.Failure fail = assertInstanceOf(
                    BodyReadResult.Failure.class, codec.read(ByteBuffer.wrap(wire)));
            assertEquals(WireErrorCode.DEPTH_EXCEEDED, fail.code());
        }
    }

    /**
     * Tests depth enforcement for nested maps inside a {@link WireMessage.StreamItem}.
     *
     * @param nestedMaps number of nested single-entry maps
     * @param shouldSucceed {@code true} if total depth ({@code 1 + nestedMaps}) is at most 64
     */
    private void verifyDepthMapInStreamItem(int nestedMaps, boolean shouldSucceed) {
        HubValue value = HubValue.Null.INSTANCE;
        byte[] mapPrefix = new byte[nestedMaps * 3];
        for (int i = 0; i < nestedMaps; i++) {
            value = new HubValue.ObjectValue(Map.of("k", value));
            mapPrefix[i * 3] = (byte) 0x81;
            mapPrefix[i * 3 + 1] = (byte) 0xA1;
            mapPrefix[i * 3 + 2] = (byte) 'k';
        }
        WireMessage.StreamItem msg = new WireMessage.StreamItem(Map.of(), "i", WireValue.of(value));
        byte[] wire = concat(fromHex("940280a169"), mapPrefix, new byte[] { (byte) 0xC0 });
        if (shouldSucceed) {
            assertEquals(new BodyReadResult.Decoded(msg), codec.read(ByteBuffer.wrap(wire)));
            assertTrue(codec.write(msg, 4096) instanceof BodyWriteResult.Encoded);
        } else {
            assertEquals(WireErrorCode.DEPTH_EXCEEDED,
                    assertInstanceOf(BodyReadResult.Failure.class, codec.read(ByteBuffer.wrap(wire))).code());
            assertEquals(WireErrorCode.DEPTH_EXCEEDED,
                    assertInstanceOf(BodyWriteResult.Failure.class, codec.write(msg, 4096)).code());
        }
    }

    /**
     * Allocates a byte array repeating {@code b} {@code count} times.
     *
     * @param b byte to repeat
     * @param count length of array
     * @return repeated byte array
     */
    private static byte[] repeatByte(byte b, int count) {
        byte[] out = new byte[count];
        for (int i = 0; i < count; i++) {
            out[i] = b;
        }
        return out;
    }
}
