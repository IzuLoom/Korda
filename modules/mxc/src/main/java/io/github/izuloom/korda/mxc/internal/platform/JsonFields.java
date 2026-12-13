package io.github.izuloom.korda.mxc.internal.platform;

import io.github.izuloom.korda.mxc.config.JsonValue;
import io.github.izuloom.korda.mxc.internal.errors.NativeStrings;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Native result shape checks, separate from exact request-schema validation. */
public final class JsonFields {
    /** Prevents construction of the native JSON field decoder. */
    private JsonFields() {}
    /** Returns the properties of a JSON object or reports a native protocol violation. */
    public static Map<String, JsonValue> object(JsonValue value) {
        if (value instanceof JsonValue.ObjectValue object) return object.values();
        throw NativeStrings.protocol("Native result must contain an object");
    }
    /** Returns the elements of a JSON array or reports a native protocol violation. */
    public static List<JsonValue> array(JsonValue value) {
        if (value instanceof JsonValue.ArrayValue array) return array.values();
        throw NativeStrings.protocol("Native result must contain an array");
    }
    /** Returns the payload of a JSON string or reports a native protocol violation. */
    public static String string(JsonValue value) {
        if (value instanceof JsonValue.StringValue string) return string.value();
        throw NativeStrings.protocol("Native result must contain a string");
    }
    /** Returns the payload of a JSON boolean or reports a native protocol violation. */
    public static boolean bool(JsonValue value) {
        if (value instanceof JsonValue.BooleanValue bool) return bool.value();
        throw NativeStrings.protocol("Native result must contain a boolean");
    }
    /** Returns a JSON number without losing decimal precision. */
    public static BigDecimal number(JsonValue value) {
        if (value instanceof JsonValue.NumberValue number) return number.value();
        throw NativeStrings.protocol("Native result must contain a number");
    }
    /** Returns empty for a missing or null field and validates the type of any present value. */
    public static Optional<String> optionalString(Map<String, JsonValue> object, String field) {
        JsonValue value = object.get(field);
        return value == null || value == JsonValue.NullValue.INSTANCE ? Optional.empty() : Optional.of(string(value));
    }
    /** Converts a JSON array to a list of string values, rejecting non-string elements. */
    public static List<String> strings(JsonValue value) { return array(value).stream().map(JsonFields::string).toList(); }
}
