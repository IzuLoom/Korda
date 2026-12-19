package io.github.izuloom.korda.signalr.internal.binding;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.signalr.HubCodec;
import io.github.izuloom.korda.signalr.HubCodecs;
import io.github.izuloom.korda.signalr.HubValue;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Verifies {@link HubValue} immutability, scalar validation, defensive copying, equality, redaction, and all
 * built-in {@link HubCodecs}.
 */
final class HubValueAndCodecsTest {

    /**
     * Verifies {@link HubValue} construction rules, null precedence, unpaired surrogate rejection, defensive binary
     * cloning, ordered immutable copies, and redacted string representations.
     */
    @Test
    void hubValueValidationImmutabilityEqualityAndRedaction() {
        assertThrows(NullPointerException.class, () -> new HubValue.Text(null));
        assertThrows(IllegalArgumentException.class, () -> new HubValue.Text("bad\uD800surrogate"));
        assertThrows(IllegalArgumentException.class, () -> new HubValue.Text("bad\uDC00surrogate"));
        assertThrows(IllegalArgumentException.class, () -> new HubValue.Text("trailing\uD83D"));
        HubValue.Text emoji = new HubValue.Text("ok-\uD83D\uDE00");
        assertEquals("ok-\uD83D\uDE00", emoji.value());

        assertThrows(NullPointerException.class, () -> new HubValue.Int(null));
        assertThrows(NullPointerException.class, () -> new HubValue.Decimal(null));
        assertThrows(NullPointerException.class, () -> new HubValue.Binary(null));
        assertThrows(NullPointerException.class, () -> new HubValue.Sequence(null));
        assertThrows(NullPointerException.class, () -> new HubValue.Sequence(Arrays.asList(new HubValue.Bool(true), null)));
        assertThrows(NullPointerException.class, () -> new HubValue.ObjectValue(null));

        Map<String, HubValue> nullKeyMap = new LinkedHashMap<>();
        nullKeyMap.put(null, HubValue.Null.INSTANCE);
        assertThrows(NullPointerException.class, () -> new HubValue.ObjectValue(nullKeyMap));

        Map<String, HubValue> nullValMap = new LinkedHashMap<>();
        nullValMap.put("k", null);
        assertThrows(NullPointerException.class, () -> new HubValue.ObjectValue(nullValMap));

        Map<String, HubValue> badKeyThenNullVal = new LinkedHashMap<>();
        badKeyThenNullVal.put("\uD800", HubValue.Null.INSTANCE);
        badKeyThenNullVal.put("second", null);
        assertThrows(NullPointerException.class, () -> new HubValue.ObjectValue(badKeyThenNullVal));

        assertThrows(IllegalArgumentException.class, () -> new HubValue.ObjectValue(Map.of("\uD800", HubValue.Null.INSTANCE)));

        byte[] sourceBytes = new byte[]{1, 2, 3};
        HubValue.Binary bin1 = new HubValue.Binary(sourceBytes);
        sourceBytes[0] = 99;
        assertArrayEquals(new byte[]{1, 2, 3}, bin1.value());
        byte[] extracted = bin1.value();
        extracted[1] = 88;
        assertArrayEquals(new byte[]{1, 2, 3}, bin1.value());

        HubValue.Binary bin2 = new HubValue.Binary(new byte[]{1, 2, 3});
        HubValue.Binary bin3 = new HubValue.Binary(new byte[]{1, 2, 4});
        assertEquals(bin1, bin2);
        assertEquals(bin1.hashCode(), bin2.hashCode());
        assertNotEquals(bin1, bin3);

        List<HubValue> mutableList = new ArrayList<>(List.of(new HubValue.Text("first"), new HubValue.Bool(false)));
        HubValue.Sequence seq = new HubValue.Sequence(mutableList);
        mutableList.add(HubValue.Null.INSTANCE);
        assertEquals(2, seq.values().size());
        assertThrows(UnsupportedOperationException.class, () -> seq.values().add(HubValue.Null.INSTANCE));

        Map<String, HubValue> mutableMap = new LinkedHashMap<>();
        mutableMap.put("b", new HubValue.Text("canary-val-b"));
        mutableMap.put("a", new HubValue.Int(BigInteger.valueOf(777888)));
        HubValue.ObjectValue obj = new HubValue.ObjectValue(mutableMap);
        mutableMap.put("c", HubValue.Null.INSTANCE);
        assertEquals(List.of("b", "a"), new ArrayList<>(obj.fields().keySet()));
        assertThrows(UnsupportedOperationException.class, () -> obj.fields().put("x", HubValue.Null.INSTANCE));

        assertFalse(new HubValue.Bool(true).toString().contains("true"));
        assertFalse(new HubValue.Text("CANARY-SECRET-TEXT").toString().contains("CANARY-SECRET-TEXT"));
        assertFalse(new HubValue.Int(BigInteger.valueOf(987654321)).toString().contains("987654321"));
        assertFalse(new HubValue.Decimal(new BigDecimal("12345.6789")).toString().contains("12345.6789"));
        assertFalse(new HubValue.Binary(new byte[]{42, 43}).toString().contains("42"));
        assertFalse(seq.toString().contains("first"));
        assertFalse(obj.toString().contains("canary-val-b"));
        assertFalse(obj.toString().contains("777888"));
    }

    /**
     * Verifies primitive, integer, binary Base64, nullable, and list codecs including strict rejection controls.
     */
    @Test
    void builtInHubCodecsEncodeDecodeAndRejectInvalidInputs() {
        HubCodec<HubValue> valueCodec = HubCodecs.value();
        assertSame(HubValue.Null.INSTANCE, valueCodec.decode(HubValue.Null.INSTANCE));
        assertSame(HubValue.Null.INSTANCE, valueCodec.encode(HubValue.Null.INSTANCE));
        assertThrows(NullPointerException.class, () -> valueCodec.decode(null));
        assertThrows(NullPointerException.class, () -> valueCodec.encode(null));

        HubCodec<String> textCodec = HubCodecs.text();
        assertEquals("hello", textCodec.decode(new HubValue.Text("hello")));
        assertEquals(new HubValue.Text("hello"), textCodec.encode("hello"));
        assertThrows(NullPointerException.class, () -> textCodec.decode(null));
        assertThrows(NullPointerException.class, () -> textCodec.encode(null));
        assertThrows(IllegalArgumentException.class, () -> textCodec.decode(new HubValue.Bool(true)));
        assertThrows(IllegalArgumentException.class, () -> textCodec.encode("bad\uD800"));

        HubCodec<Boolean> boolCodec = HubCodecs.bool();
        assertEquals(Boolean.TRUE, boolCodec.decode(new HubValue.Bool(true)));
        assertEquals(new HubValue.Bool(false), boolCodec.encode(false));
        assertThrows(NullPointerException.class, () -> boolCodec.decode(null));
        assertThrows(NullPointerException.class, () -> boolCodec.encode(null));
        assertThrows(IllegalArgumentException.class, () -> boolCodec.decode(new HubValue.Text("true")));

        HubCodec<Integer> int32 = HubCodecs.int32();
        assertEquals(Integer.MIN_VALUE, int32.decode(new HubValue.Int(BigInteger.valueOf(Integer.MIN_VALUE))));
        assertEquals(Integer.MAX_VALUE, int32.decode(new HubValue.Int(BigInteger.valueOf(Integer.MAX_VALUE))));
        assertEquals(new HubValue.Int(BigInteger.valueOf(42)), int32.encode(42));
        assertThrows(IllegalArgumentException.class, () -> int32.decode(new HubValue.Int(BigInteger.valueOf((long) Integer.MAX_VALUE + 1))));
        assertThrows(IllegalArgumentException.class, () -> int32.decode(new HubValue.Int(BigInteger.valueOf((long) Integer.MIN_VALUE - 1))));
        assertThrows(IllegalArgumentException.class, () -> int32.decode(new HubValue.Decimal(new BigDecimal("1.0"))));
        assertThrows(IllegalArgumentException.class, () -> int32.decode(new HubValue.Decimal(new BigDecimal("1"))));

        HubCodec<Long> int64 = HubCodecs.int64();
        assertEquals(Long.MIN_VALUE, int64.decode(new HubValue.Int(BigInteger.valueOf(Long.MIN_VALUE))));
        assertEquals(Long.MAX_VALUE, int64.decode(new HubValue.Int(BigInteger.valueOf(Long.MAX_VALUE))));
        assertEquals(new HubValue.Int(BigInteger.valueOf(Long.MAX_VALUE)), int64.encode(Long.MAX_VALUE));
        assertThrows(IllegalArgumentException.class, () -> int64.decode(new HubValue.Int(BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.ONE))));
        assertThrows(IllegalArgumentException.class, () -> int64.decode(new HubValue.Decimal(new BigDecimal("1.0"))));

        HubCodec<byte[]> binary = HubCodecs.binary();
        byte[] raw = new byte[]{1, 2, 3};
        HubValue encodedBin = binary.encode(raw);
        raw[0] = 77;
        assertArrayEquals(new byte[]{1, 2, 3}, binary.decode(encodedBin));
        assertArrayEquals(new byte[]{1, 2, 3}, binary.decode(new HubValue.Text("AQID")));
        assertArrayEquals(new byte[]{0}, binary.decode(new HubValue.Text("AA==")));
        assertArrayEquals(new byte[0], binary.decode(new HubValue.Text("")));
        assertThrows(IllegalArgumentException.class, () -> binary.decode(new HubValue.Text("AA")));
        assertThrows(IllegalArgumentException.class, () -> binary.decode(new HubValue.Text("AB==")));
        assertThrows(IllegalArgumentException.class, () -> binary.decode(new HubValue.Text("AQID\n")));
        assertThrows(IllegalArgumentException.class, () -> binary.decode(new HubValue.Text("_-==")));
        assertThrows(IllegalArgumentException.class, () -> binary.decode(new HubValue.Int(BigInteger.ONE)));

        assertThrows(NullPointerException.class, () -> HubCodecs.nullable(null));
        assertThrows(IllegalArgumentException.class, () -> HubCodecs.nullable(HubCodecs.value()));
        HubCodec<Optional<String>> nullableText = HubCodecs.nullable(HubCodecs.text());
        assertThrows(IllegalArgumentException.class, () -> HubCodecs.nullable(nullableText));
        assertEquals(Optional.empty(), nullableText.decode(HubValue.Null.INSTANCE));
        assertEquals(Optional.of("abc"), nullableText.decode(new HubValue.Text("abc")));
        assertEquals(HubValue.Null.INSTANCE, nullableText.encode(Optional.empty()));
        assertEquals(new HubValue.Text("abc"), nullableText.encode(Optional.of("abc")));
        assertThrows(NullPointerException.class, () -> nullableText.decode(null));
        assertThrows(NullPointerException.class, () -> nullableText.encode(null));

        HubCodec<String> nullProducingCodec = new HubCodec<>() {
            /**
             * Returns null intentionally to verify nullable codec rejection.
             *
             * @param value wire value
             * @return null
             */
            @Override
            public String decode(HubValue value) {
                return null;
            }

            /**
             * Returns explicit HubValue.Null intentionally to verify nullable encode rejection.
             *
             * @param value string value
             * @return explicit null value
             */
            @Override
            public HubValue encode(String value) {
                return HubValue.Null.INSTANCE;
            }
        };
        HubCodec<Optional<String>> wrappedBad = HubCodecs.nullable(nullProducingCodec);
        assertThrows(IllegalArgumentException.class, () -> wrappedBad.encode(Optional.of("x")));
        assertThrows(IllegalArgumentException.class, () -> wrappedBad.decode(new HubValue.Text("x")));

        HubCodec<String> javaNullCodec = new HubCodec<>() {
            /**
             * Decodes text values normally.
             *
             * @param value wire value
             * @return text value
             */
            @Override
            public String decode(HubValue value) {
                return ((HubValue.Text) value).value();
            }

            /**
             * Returns Java null intentionally to verify nullable encode rejection.
             *
             * @param value string value
             * @return Java null
             */
            @Override
            public HubValue encode(String value) {
                return null;
            }
        };
        assertThrows(IllegalArgumentException.class, () -> HubCodecs.nullable(javaNullCodec).encode(Optional.of("x")));

        assertThrows(NullPointerException.class, () -> HubCodecs.list(null));
        HubCodec<List<Integer>> listInt32 = HubCodecs.list(int32);
        assertEquals(List.of(), listInt32.decode(new HubValue.Sequence(List.of())));
        List<Integer> decodedList = listInt32.decode(new HubValue.Sequence(List.of(
                new HubValue.Int(BigInteger.ONE), new HubValue.Int(BigInteger.TWO))));
        assertEquals(List.of(1, 2), decodedList);
        assertThrows(UnsupportedOperationException.class, () -> decodedList.add(3));
        assertEquals(new HubValue.Sequence(List.of(new HubValue.Int(BigInteger.TEN))), listInt32.encode(List.of(10)));
        assertThrows(NullPointerException.class, () -> listInt32.encode(Arrays.asList(1, null)));
        assertThrows(IllegalArgumentException.class, () -> listInt32.decode(new HubValue.Text("not-a-seq")));
        assertTrue(listInt32.encode(List.of()) instanceof HubValue.Sequence seqVal && seqVal.values().isEmpty());
    }
}
