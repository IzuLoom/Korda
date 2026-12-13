package io.github.izuloom.korda.mxc.internal.platform;

import io.github.izuloom.korda.mxc.config.JsonValue;
import io.github.izuloom.korda.mxc.internal.errors.NativeStrings;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Native result shape checks, separate from exact request-schema validation. */
public final class JsonFields {
    private JsonFields() {}
    public static Map<String, JsonValue> object(JsonValue value) {
        if (value instanceof JsonValue.ObjectValue object) return object.values();
        throw NativeStrings.protocol("Native result must contain an object");
    }
    public static List<JsonValue> array(JsonValue value) {
        if (value instanceof JsonValue.ArrayValue array) return array.values();
        throw NativeStrings.protocol("Native result must contain an array");
    }
    public static String string(JsonValue value) {
        if (value instanceof JsonValue.StringValue string) return string.value();
        throw NativeStrings.protocol("Native result must contain a string");
    }
    public static boolean bool(JsonValue value) {
        if (value instanceof JsonValue.BooleanValue bool) return bool.value();
        throw NativeStrings.protocol("Native result must contain a boolean");
    }
    public static BigDecimal number(JsonValue value) {
        if (value instanceof JsonValue.NumberValue number) return number.value();
        throw NativeStrings.protocol("Native result must contain a number");
    }
    public static Optional<String> optionalString(Map<String, JsonValue> object, String field) {
        JsonValue value = object.get(field);
        return value == null || value == JsonValue.NullValue.INSTANCE ? Optional.empty() : Optional.of(string(value));
    }
    public static List<String> strings(JsonValue value) { return array(value).stream().map(JsonFields::string).toList(); }
}
