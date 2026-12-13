package acceptance.parity;

import io.github.izuloom.korda.mxc.config.JsonValue;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Small explicit data encoding for local evidence, without reflective serializers. */
public final class Observations {
    /** Prevents construction of the parity observation utility. */
    private Observations() {}
    /** Fails when an observed native or SDK result violates the fixture's expectation. */
    public static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
    /** Generates a deterministic byte sequence that wraps through all unsigned byte values. */
    public static byte[] sequence(int length) {
        byte[] bytes = new byte[length];
        for (int i = 0; i < length; i++) bytes[i] = (byte)i;
        return bytes;
    }
    /** Returns the lowercase SHA-256 digest of the supplied observation bytes. */
    public static String hash(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
    /** Requires the exact length and byte pattern of the deterministic payload. */
    public static void verify(byte[] bytes, int expected) {
        require(bytes.length == expected, "Wrong deterministic output length: " + bytes.length + " != " + expected);
        for (int i = 0; i < bytes.length; i++) if (bytes[i] != (byte)i)
            throw new AssertionError("Wrong binary byte at " + i);
    }
    /** Encodes a parity report value using the SDK's JSON representation. */
    public static JsonValue value(Object item) {
        if (item == null) return JsonValue.NullValue.INSTANCE;
        if (item instanceof String string) return new JsonValue.StringValue(string);
        if (item instanceof Boolean bool) return new JsonValue.BooleanValue(bool);
        if (item instanceof Number number) return new JsonValue.NumberValue(new BigDecimal(number.toString()));
        if (item instanceof List<?> list) return new JsonValue.ArrayValue(list.stream().map(Observations::value).toList());
        if (item instanceof Map<?, ?> map) {
            var fields = new LinkedHashMap<String, JsonValue>();
            map.forEach((key, data) -> fields.put((String)key, value(data)));
            return new JsonValue.ObjectValue(fields);
        }
        throw new IllegalArgumentException("Unsupported evidence value: " + item.getClass());
    }
    /** Writes the encoded observation report to the requested file. */
    public static void write(Path path, Map<String, ?> data) throws Exception {
        Files.createDirectories(path.getParent());
        Files.writeString(path, value(data).toJson() + "\n");
    }
}
