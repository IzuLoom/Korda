package io.github.izuloom.korda.mxc.config;

import io.github.izuloom.korda.mxc.internal.json.Values;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Closed immutable JSON value algebra for annotation and extension payloads. Validation: Non-null
 * and immutable-value rules apply. Trees are deeply immutable; objects preserve insertion order and
 * arrays preserve element order. Numeric values use exact BigDecimal. Values and
 * parsing/serialization helpers are thread-safe.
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
   * value in a native request reapplies the separate 1048576-byte aggregate request limit. Trees
   * are deeply immutable; objects preserve insertion order and arrays preserve element order.
   * Numeric values use exact BigDecimal. Values and parsing/serialization helpers are thread-safe.
   *
   * @param json One complete JSON value, at most 4194304 UTF-8 bytes.
   * @return the observed result described above
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
   *     violated
   */
  public static JsonValue parse(String json) {
    return io.github.izuloom.korda.mxc.internal.json.JsonSupport.parse(json);
  }

  /**
   * Returns deterministic compact JSON with preserved object insertion order and valid escaping; no
   * arbitrary object reflection is involved. Trees are deeply immutable; objects preserve insertion
   * order and arrays preserve element order. Numeric values use exact BigDecimal. Values and
   * parsing/serialization helpers are thread-safe.
   *
   * @return the value described above
   */
  public default String toJson() {
    return io.github.izuloom.korda.mxc.internal.json.JsonSupport.write(this, 4194304);
  }

  /**
   * Singleton JSON null. Validation: Non-null and immutable-value rules apply. Trees are deeply
   * immutable; objects preserve insertion order and arrays preserve element order. Numeric values
   * use exact BigDecimal. Values and parsing/serialization helpers are thread-safe.
   */
  public enum NullValue implements JsonValue {
    /**
     * The JSON null literal; it is a non-null Java value. Trees are deeply immutable; objects
     * preserve insertion order and arrays preserve element order. Numeric values use exact
     * BigDecimal. Values and parsing/serialization helpers are thread-safe.
     */
    INSTANCE;
  }

  /**
   * Exact JSON boolean. Validation: Non-null and immutable-value rules apply. Trees are deeply
   * immutable; objects preserve insertion order and arrays preserve element order. Numeric values
   * use exact BigDecimal. Values and parsing/serialization helpers are thread-safe.
   *
   * @param value Exact JSON boolean. Returns the immutable component without native access.
   */
  public record BooleanValue(boolean value) implements JsonValue {
    /**
     * Creates an immutable value. Non-null and immutable-value rules apply. Trees are deeply
     * immutable; objects preserve insertion order and arrays preserve element order. Numeric values
     * use exact BigDecimal. Values and parsing/serialization helpers are thread-safe.
     *
     * @param value Exact JSON boolean.
     * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
     *     violated
     */
    public BooleanValue(boolean value) {

      this.value = value;
    }

    /**
     * Exact JSON boolean. Returns the immutable component without native access. Trees are deeply
     * immutable; objects preserve insertion order and arrays preserve element order. Numeric values
     * use exact BigDecimal. Values and parsing/serialization helpers are thread-safe.
     *
     * @return the value described above
     */
    public boolean value() {
      return value;
    }

    /**
     * Uses structural value equality; arrays compare by content. Null and another type compare
     * false. Trees are deeply immutable; objects preserve insertion order and arrays preserve
     * element order. Numeric values use exact BigDecimal. Values and parsing/serialization helpers
     * are thread-safe.
     *
     * @param other Compared object, including null.
     * @return the value described above
     */
    public boolean equals(@Nullable Object other) {
      return other instanceof BooleanValue that && this.value == that.value;
    }

    /**
     * Returns the structural hash corresponding to equals, using array content where applicable.
     * Trees are deeply immutable; objects preserve insertion order and arrays preserve element
     * order. Numeric values use exact BigDecimal. Values and parsing/serialization helpers are
     * thread-safe.
     *
     * @return the observed result described above
     */
    public int hashCode() {
      return Objects.hash(value);
    }

    /**
     * Returns a diagnostic type/shape summary without environment values, input/output bytes, JSON
     * contents or raw native messages. Trees are deeply immutable; objects preserve insertion order
     * and arrays preserve element order. Numeric values use exact BigDecimal. Values and
     * parsing/serialization helpers are thread-safe.
     *
     * @return the value described above
     */
    public String toString() {
      return "BooleanValue[redacted]";
    }
  }

  /**
   * Exact finite decimal JSON number. Equality compares numeric value using BigDecimal.compareTo,
   * independent of scale; hashing uses the canonical coefficient and long adjusted scale specified
   * below. The stored BigDecimal component is not expanded or rounded. Explicit equals/hashCode
   * overrides are required. Validation: Non-null and immutable-value rules apply. Trees are deeply
   * immutable; objects preserve insertion order and arrays preserve element order. Numeric values
   * use exact BigDecimal. Values and parsing/serialization helpers are thread-safe.
   *
   * @param value Returns the stored exact BigDecimal without expansion, rounding or normalization.
   *     Numeric equality and hashing use the separately specified canonical numeric-value
   *     semantics.
   */
  public record NumberValue(BigDecimal value) implements JsonValue {
    /**
     * Creates an immutable value. Non-null and immutable-value rules apply. Trees are deeply
     * immutable; objects preserve insertion order and arrays preserve element order. Numeric values
     * use exact BigDecimal. Values and parsing/serialization helpers are thread-safe.
     *
     * @param value The exact finite BigDecimal component, retained without rounding or
     *     normalization; equality and hashing follow the specified numeric-value rules.
     * @throws NullPointerException if a non-null argument or collection element is null
     * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
     *     violated
     */
    public NumberValue(BigDecimal value) {
      Objects.requireNonNull(value, "value");

      this.value = value;
    }

    /**
     * Returns the stored exact BigDecimal without expansion, rounding or normalization. Numeric
     * equality and hashing use the separately specified canonical numeric-value semantics. Trees
     * are deeply immutable; objects preserve insertion order and arrays preserve element order.
     * Numeric values use exact BigDecimal. Values and parsing/serialization helpers are
     * thread-safe.
     *
     * @return the observed result described above
     */
    public BigDecimal value() {
      return value;
    }

    /**
     * Returns true only for another NumberValue whose BigDecimal value compares as zero with this
     * value using compareTo. Decimal scale and trailing-zero spelling do not affect numeric
     * equality. Null and another type compare false. Trees are deeply immutable; objects preserve
     * insertion order and arrays preserve element order. Numeric values use exact BigDecimal.
     * Values and parsing/serialization helpers are thread-safe.
     *
     * @param other Compared object, including null.
     * @return the value described above
     */
    public boolean equals(@Nullable Object other) {
      return other instanceof NumberValue number && value.compareTo(number.value) == 0;
    }

    /**
     * Canonicalize to coefficient=value.unscaledValue() and a long scale=value.scale(). Zero uses
     * coefficient BigInteger.ZERO and scale 0. For nonzero values, remove every factor of ten from
     * the coefficient with exact BigInteger division and decrement the long scale for each removed
     * factor. Return 31 * coefficient.hashCode() + Long.hashCode(scale), using ordinary Java int
     * overflow. Do not expand to a plain decimal string or rely on BigDecimal.stripTrailingZeros(),
     * which can overflow its int scale. Trees are deeply immutable; objects preserve insertion
     * order and arrays preserve element order. Numeric values use exact BigDecimal. Values and
     * parsing/serialization helpers are thread-safe.
     *
     * @return the observed result described above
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
     * Returns a diagnostic type/shape summary without environment values, input/output bytes, JSON
     * contents or raw native messages. Trees are deeply immutable; objects preserve insertion order
     * and arrays preserve element order. Numeric values use exact BigDecimal. Values and
     * parsing/serialization helpers are thread-safe.
     *
     * @return the value described above
     */
    public String toString() {
      return "NumberValue[redacted]";
    }
  }

  /**
   * Well-formed Unicode JSON string; escaped U+0000 is allowed here. Validation: Non-null and
   * immutable-value rules apply. Trees are deeply immutable; objects preserve insertion order and
   * arrays preserve element order. Numeric values use exact BigDecimal. Values and
   * parsing/serialization helpers are thread-safe.
   *
   * @param value Well-formed Unicode JSON string; escaped U+0000 is allowed here. Returns the
   *     immutable component without native access.
   */
  public record StringValue(String value) implements JsonValue {
    /**
     * Creates an immutable value. Non-null and immutable-value rules apply. Trees are deeply
     * immutable; objects preserve insertion order and arrays preserve element order. Numeric values
     * use exact BigDecimal. Values and parsing/serialization helpers are thread-safe.
     *
     * @param value Well-formed Unicode JSON string; escaped U+0000 is allowed here.
     * @throws NullPointerException if a non-null argument or collection element is null
     * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
     *     violated
     */
    public StringValue(String value) {
      Objects.requireNonNull(value, "value");
      Values.text(value, true, false);
      this.value = value;
    }

    /**
     * Well-formed Unicode JSON string; escaped U+0000 is allowed here. Returns the immutable
     * component without native access. Trees are deeply immutable; objects preserve insertion order
     * and arrays preserve element order. Numeric values use exact BigDecimal. Values and
     * parsing/serialization helpers are thread-safe.
     *
     * @return the value described above
     */
    public String value() {
      return value;
    }

    /**
     * Uses structural value equality; arrays compare by content. Null and another type compare
     * false. Trees are deeply immutable; objects preserve insertion order and arrays preserve
     * element order. Numeric values use exact BigDecimal. Values and parsing/serialization helpers
     * are thread-safe.
     *
     * @param other Compared object, including null.
     * @return the value described above
     */
    public boolean equals(@Nullable Object other) {
      return other instanceof StringValue that && Objects.equals(this.value, that.value);
    }

    /**
     * Returns the structural hash corresponding to equals, using array content where applicable.
     * Trees are deeply immutable; objects preserve insertion order and arrays preserve element
     * order. Numeric values use exact BigDecimal. Values and parsing/serialization helpers are
     * thread-safe.
     *
     * @return the observed result described above
     */
    public int hashCode() {
      return Objects.hash(value);
    }

    /**
     * Returns a diagnostic type/shape summary without environment values, input/output bytes, JSON
     * contents or raw native messages. Trees are deeply immutable; objects preserve insertion order
     * and arrays preserve element order. Numeric values use exact BigDecimal. Values and
     * parsing/serialization helpers are thread-safe.
     *
     * @return the value described above
     */
    public String toString() {
      return "StringValue[redacted]";
    }
  }

  /**
   * Ordered, deeply immutable JSON array. Validation: Non-null and immutable-value rules apply.
   * Trees are deeply immutable; objects preserve insertion order and arrays preserve element order.
   * Numeric values use exact BigDecimal. Values and parsing/serialization helpers are thread-safe.
   *
   * @param values Ordered, deeply immutable JSON array. Returns the immutable component without
   *     native access.
   */
  public record ArrayValue(List<JsonValue> values) implements JsonValue {
    /**
     * Creates an immutable value. Non-null and immutable-value rules apply. Trees are deeply
     * immutable; objects preserve insertion order and arrays preserve element order. Numeric values
     * use exact BigDecimal. Values and parsing/serialization helpers are thread-safe.
     *
     * @param values Ordered, deeply immutable JSON array.
     * @throws NullPointerException if a non-null argument or collection element is null
     * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
     *     violated
     */
    public ArrayValue(List<JsonValue> values) {
      values = List.copyOf(values);

      this.values = values;
    }

    /**
     * Ordered, deeply immutable JSON array. Returns the immutable component without native access.
     * Trees are deeply immutable; objects preserve insertion order and arrays preserve element
     * order. Numeric values use exact BigDecimal. Values and parsing/serialization helpers are
     * thread-safe.
     *
     * @return the observed result described above
     */
    public List<JsonValue> values() {
      return values;
    }

    /**
     * Uses structural value equality; arrays compare by content. Null and another type compare
     * false. Trees are deeply immutable; objects preserve insertion order and arrays preserve
     * element order. Numeric values use exact BigDecimal. Values and parsing/serialization helpers
     * are thread-safe.
     *
     * @param other Compared object, including null.
     * @return the value described above
     */
    public boolean equals(@Nullable Object other) {
      return other instanceof ArrayValue that && Objects.equals(this.values, that.values);
    }

    /**
     * Returns the structural hash corresponding to equals, using array content where applicable.
     * Trees are deeply immutable; objects preserve insertion order and arrays preserve element
     * order. Numeric values use exact BigDecimal. Values and parsing/serialization helpers are
     * thread-safe.
     *
     * @return the observed result described above
     */
    public int hashCode() {
      return Objects.hash(values);
    }

    /**
     * Returns a diagnostic type/shape summary without environment values, input/output bytes, JSON
     * contents or raw native messages. Trees are deeply immutable; objects preserve insertion order
     * and arrays preserve element order. Numeric values use exact BigDecimal. Values and
     * parsing/serialization helpers are thread-safe.
     *
     * @return the value described above
     */
    public String toString() {
      return "ArrayValue[redacted]";
    }
  }

  /**
   * Insertion-ordered, deeply immutable JSON object with non-null well-formed Unicode keys.
   * Validation: Non-null and immutable-value rules apply. Trees are deeply immutable; objects
   * preserve insertion order and arrays preserve element order. Numeric values use exact
   * BigDecimal. Values and parsing/serialization helpers are thread-safe.
   *
   * @param values Insertion-ordered, deeply immutable JSON object with non-null well-formed Unicode
   *     keys. Returns the immutable component without native access.
   */
  public record ObjectValue(Map<String, JsonValue> values) implements JsonValue {
    /**
     * Creates an immutable value. Non-null and immutable-value rules apply. Trees are deeply
     * immutable; objects preserve insertion order and arrays preserve element order. Numeric values
     * use exact BigDecimal. Values and parsing/serialization helpers are thread-safe.
     *
     * @param values Insertion-ordered, deeply immutable JSON object with non-null well-formed
     *     Unicode keys.
     * @throws NullPointerException if a non-null argument or collection element is null
     * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
     *     violated
     */
    public ObjectValue(Map<String, JsonValue> values) {
      values = Values.immutableMap(values);
      for (String key : values.keySet()) Values.text(key, true, false);
      this.values = values;
    }

    /**
     * Insertion-ordered, deeply immutable JSON object with non-null well-formed Unicode keys.
     * Returns the immutable component without native access. Trees are deeply immutable; objects
     * preserve insertion order and arrays preserve element order. Numeric values use exact
     * BigDecimal. Values and parsing/serialization helpers are thread-safe.
     *
     * @return the observed result described above
     */
    public Map<String, JsonValue> values() {
      return values;
    }

    /**
     * Uses structural value equality; arrays compare by content. Null and another type compare
     * false. Trees are deeply immutable; objects preserve insertion order and arrays preserve
     * element order. Numeric values use exact BigDecimal. Values and parsing/serialization helpers
     * are thread-safe.
     *
     * @param other Compared object, including null.
     * @return the value described above
     */
    public boolean equals(@Nullable Object other) {
      return other instanceof ObjectValue that && Objects.equals(this.values, that.values);
    }

    /**
     * Returns the structural hash corresponding to equals, using array content where applicable.
     * Trees are deeply immutable; objects preserve insertion order and arrays preserve element
     * order. Numeric values use exact BigDecimal. Values and parsing/serialization helpers are
     * thread-safe.
     *
     * @return the observed result described above
     */
    public int hashCode() {
      return Objects.hash(values);
    }

    /**
     * Returns a diagnostic type/shape summary without environment values, input/output bytes, JSON
     * contents or raw native messages. Trees are deeply immutable; objects preserve insertion order
     * and arrays preserve element order. Numeric values use exact BigDecimal. Values and
     * parsing/serialization helpers are thread-safe.
     *
     * @return the value described above
     */
    public String toString() {
      return "ObjectValue[redacted]";
    }
  }
}
