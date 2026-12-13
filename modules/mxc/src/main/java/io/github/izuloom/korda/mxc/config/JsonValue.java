package io.github.izuloom.korda.mxc.config;

import io.github.izuloom.korda.mxc.internal.json.Values;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Closed immutable JSON value algebra for annotation and extension payloads. Trees are deeply
 * immutable; objects preserve insertion order and arrays preserve element order. Numeric values use
 * exact BigDecimal. Values and parsing/serialization helpers are thread-safe.
 */
public sealed interface JsonValue
    permits JsonValue.NullValue,
        JsonValue.BooleanValue,
        JsonValue.NumberValue,
        JsonValue.StringValue,
        JsonValue.ArrayValue,
        JsonValue.ObjectValue {
  /**
   * Parses one complete value. Rejects duplicate object keys, malformed UTF-16/JSON, trailing data,
   * unsupported numeric syntax or budget excess with IllegalArgumentException. The complete input
   * is limited to 4194304 UTF-8 bytes, with at most 64 nested containers, 1048576 UTF-8 bytes per
   * string and 1024 characters per number token; escaped NUL remains valid JSON data. Embedding the
   * value in a native request reapplies the separate 1048576-byte aggregate request limit.
   *
   * @param json One complete JSON value, at most 4194304 UTF-8 bytes.
   * @return the parsed immutable JSON value
   * @throws NullPointerException if {@code json} is {@code null}
   * @throws IllegalArgumentException if the text is not one supported JSON value or exceeds a
   *     parsing limit
   */
  public static JsonValue parse(String json) {
    return io.github.izuloom.korda.mxc.internal.json.JsonSupport.parse(json);
  }

  /**
   * Returns deterministic compact JSON with preserved object insertion order and valid escaping; no
   * arbitrary object reflection is involved.
   *
   * @return deterministic compact JSON with preserved object insertion order and valid escaping
   */
  public default String toJson() {
    return io.github.izuloom.korda.mxc.internal.json.JsonSupport.write(this, 4194304);
  }

  /**
   * Singleton JSON null. Trees are deeply immutable; objects preserve insertion order and arrays
   * preserve element order. Numeric values use exact BigDecimal. Values and parsing/serialization
   * helpers are thread-safe.
   */
  public enum NullValue implements JsonValue {
    /**
     * The JSON null literal; it is a non-null Java value.
     */
    INSTANCE;
  }

  /**
   * Exact JSON boolean. Trees are deeply immutable; objects preserve insertion order and arrays
   * preserve element order. Numeric values use exact BigDecimal. Values and parsing/serialization
   * helpers are thread-safe.
   *
   * @param value Exact JSON boolean.
   */
  public record BooleanValue(boolean value) implements JsonValue {
    /**
     * Wraps a boolean as a JSON value.
     *
     * @param value Exact JSON boolean.
     */
    public BooleanValue(boolean value) {

      this.value = value;
    }

    /**
     * {@return exact JSON boolean}
     */
    public boolean value() {
      return value;
    }

    /**
     * Compares this value to another for structural equality.
     *
     * @param other the object to compare, which may be {@code null}
     * @return {@code true} when the other object has the same value
     */
    public boolean equals(@Nullable Object other) {
      return other instanceof BooleanValue that && this.value == that.value;
    }

    /**
     * Computes the hash code from the components used by {@link #equals(Object)}.
     *
     * @return the structural hash code
     */
    public int hashCode() {
      return Objects.hash(value);
    }

    /**
     * Returns a diagnostic label with the value's contents redacted.
     *
     * @return a diagnostic label with redacted contents
     */
    public String toString() {
      return "BooleanValue[redacted]";
    }
  }

  /**
   * Exact finite decimal JSON number. Equality compares numeric value using BigDecimal.compareTo,
   * independent of scale; hashing uses the canonical coefficient and long adjusted scale specified
   * below. The stored BigDecimal component is not expanded or rounded. Explicit equals/hashCode
   * overrides are required. Trees are deeply immutable; objects preserve insertion order and arrays
   * preserve element order. Numeric values use exact BigDecimal. Values and parsing/serialization
   * helpers are thread-safe.
   *
   * @param value Returns the stored exact BigDecimal without expansion, rounding or normalization.
   *     Numeric equality and hashing use the separately specified canonical numeric-value
   *     semantics.
   */
  public record NumberValue(BigDecimal value) implements JsonValue {
    /**
     * Wraps an exact decimal number as a JSON value.
     *
     * @param value The exact finite BigDecimal component, retained without rounding or
     *     normalization; equality and hashing follow the specified numeric-value rules.
     * @throws NullPointerException if {@code value} is {@code null}
     */
    public NumberValue(BigDecimal value) {
      Objects.requireNonNull(value, "value");

      this.value = value;
    }

    /**
     * Returns the stored exact BigDecimal without expansion, rounding or normalization. Numeric
     * equality and hashing use the separately specified canonical numeric-value semantics.
     *
     * @return the stored exact BigDecimal without expansion, rounding or normalization
     */
    public BigDecimal value() {
      return value;
    }

    /**
     * Compares this value to another for structural equality.
     *
     * @param other the object to compare, which may be {@code null}
     * @return {@code true} when the other object has the same value
     */
    public boolean equals(@Nullable Object other) {
      return other instanceof NumberValue number && value.compareTo(number.value) == 0;
    }

    /**
     * Computes the hash code from the components used by {@link #equals(Object)}.
     *
     * @return the structural hash code
     */
    public int hashCode() {
      BigInteger coefficient = value.unscaledValue();
      long scale = value.scale();
      if (coefficient.signum() == 0) return 0;
      while (true) {
        BigInteger[] pair = coefficient.divideAndRemainder(BigInteger.TEN);
        if (pair[1].signum() != 0) break;
        coefficient = pair[0];
        scale--;
      }
      return 31 * coefficient.hashCode() + Long.hashCode(scale);
    }

    /**
     * Returns a diagnostic label with the value's contents redacted.
     *
     * @return a diagnostic label with redacted contents
     */
    public String toString() {
      return "NumberValue[redacted]";
    }
  }

  /**
   * Well-formed Unicode JSON string; escaped U+0000 is allowed here. Trees are deeply immutable;
   * objects preserve insertion order and arrays preserve element order. Numeric values use exact
   * BigDecimal. Values and parsing/serialization helpers are thread-safe.
   *
   * @param value Well-formed Unicode JSON string; escaped U+0000 is allowed here.
   */
  public record StringValue(String value) implements JsonValue {
    /**
     * Wraps well-formed Unicode text as a JSON string.
     *
     * @param value Well-formed Unicode JSON string; escaped U+0000 is allowed here.
     * @throws NullPointerException if {@code value} is {@code null}
     * @throws IllegalArgumentException if the string is malformed Unicode or exceeds the UTF-8
     *     budget
     */
    public StringValue(String value) {
      Objects.requireNonNull(value, "value");
      Values.text(value, true, false);
      this.value = value;
    }

    /**
     * Well-formed Unicode JSON string; escaped U+0000 is allowed here.
     *
     * @return well-formed Unicode JSON string
     */
    public String value() {
      return value;
    }

    /**
     * Compares this value to another for structural equality.
     *
     * @param other the object to compare, which may be {@code null}
     * @return {@code true} when the other object has the same value
     */
    public boolean equals(@Nullable Object other) {
      return other instanceof StringValue that && Objects.equals(this.value, that.value);
    }

    /**
     * Computes the hash code from the components used by {@link #equals(Object)}.
     *
     * @return the structural hash code
     */
    public int hashCode() {
      return Objects.hash(value);
    }

    /**
     * Returns a diagnostic label with the value's contents redacted.
     *
     * @return a diagnostic label with redacted contents
     */
    public String toString() {
      return "StringValue[redacted]";
    }
  }

  /**
   * Ordered, deeply immutable JSON array. Trees are deeply immutable; objects preserve insertion
   * order and arrays preserve element order. Numeric values use exact BigDecimal. Values and
   * parsing/serialization helpers are thread-safe.
   *
   * @param values Ordered, deeply immutable JSON array.
   */
  public record ArrayValue(List<JsonValue> values) implements JsonValue {
    /**
     * Snapshots the ordered elements as an immutable JSON array.
     *
     * @param values Ordered, deeply immutable JSON array.
     * @throws NullPointerException if {@code values} or an entry is {@code null}
     */
    public ArrayValue(List<JsonValue> values) {
      values = List.copyOf(values);

      this.values = values;
    }

    /**
     * {@return ordered, deeply immutable JSON array}
     */
    public List<JsonValue> values() {
      return values;
    }

    /**
     * Compares this value to another for structural equality.
     *
     * @param other the object to compare, which may be {@code null}
     * @return {@code true} when the other object has the same value
     */
    public boolean equals(@Nullable Object other) {
      return other instanceof ArrayValue that && Objects.equals(this.values, that.values);
    }

    /**
     * Computes the hash code from the components used by {@link #equals(Object)}.
     *
     * @return the structural hash code
     */
    public int hashCode() {
      return Objects.hash(values);
    }

    /**
     * Returns a diagnostic label with the value's contents redacted.
     *
     * @return a diagnostic label with redacted contents
     */
    public String toString() {
      return "ArrayValue[redacted]";
    }
  }

  /**
   * Insertion-ordered, deeply immutable JSON object with non-null well-formed Unicode keys. Trees
   * are deeply immutable; objects preserve insertion order and arrays preserve element order.
   * Numeric values use exact BigDecimal. Values and parsing/serialization helpers are thread-safe.
   *
   * @param values Insertion-ordered, deeply immutable JSON object with non-null well-formed Unicode
   *     keys.
   */
  public record ObjectValue(Map<String, JsonValue> values) implements JsonValue {
    /**
     * Snapshots the entries in insertion order as an immutable JSON object.
     *
     * @param values Insertion-ordered, deeply immutable JSON object with non-null well-formed
     *     Unicode keys.
     * @throws NullPointerException if a required argument or collection entry is {@code null}
     * @throws IllegalArgumentException if an object key is malformed Unicode or exceeds the UTF-8
     *     budget
     */
    public ObjectValue(Map<String, JsonValue> values) {
      values = Values.immutableMap(values);
      for (String key : values.keySet()) Values.text(key, true, false);
      this.values = values;
    }

    /**
     * {@return insertion-ordered, deeply immutable JSON object with non-null well-formed Unicode
     * keys}
     */
    public Map<String, JsonValue> values() {
      return values;
    }

    /**
     * Compares this value to another for structural equality.
     *
     * @param other the object to compare, which may be {@code null}
     * @return {@code true} when the other object has the same value
     */
    public boolean equals(@Nullable Object other) {
      return other instanceof ObjectValue that && Objects.equals(this.values, that.values);
    }

    /**
     * Computes the hash code from the components used by {@link #equals(Object)}.
     *
     * @return the structural hash code
     */
    public int hashCode() {
      return Objects.hash(values);
    }

    /**
     * Returns a diagnostic label with the value's contents redacted.
     *
     * @return a diagnostic label with redacted contents
     */
    public String toString() {
      return "ObjectValue[redacted]";
    }
  }
}
