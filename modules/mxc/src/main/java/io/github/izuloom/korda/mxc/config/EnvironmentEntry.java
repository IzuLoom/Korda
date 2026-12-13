package io.github.izuloom.korda.mxc.config;

import io.github.izuloom.korda.mxc.internal.json.Values;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * An ordered environment assignment. Values are never printed by toString. Reject empty keys,
 * equals in keys, NUL, or malformed UTF-16. Preserve spelling, ordering, duplicates and empty
 * values. Instances are immutable.
 *
 * @param name Nonempty environment key without equals or NUL.
 * @param value Exact value, which may contain equals and newline but never NUL.
 */
public record EnvironmentEntry(String name, String value) {
  /**
   * Reject empty keys, equals in keys, NUL, or malformed UTF-16. Preserve spelling, ordering,
   * duplicates and empty values.
   *
   * @param name Nonempty environment key without equals or NUL.
   * @param value Exact value, which may contain equals and newline but never NUL.
   * @throws NullPointerException if a required argument or collection entry is {@code null}
   * @throws IllegalArgumentException if the key is empty or contains equals, or a field contains
   *     NUL or invalid or oversized text
   */
  public EnvironmentEntry(String name, String value) {
    Objects.requireNonNull(name, "name");
    Objects.requireNonNull(value, "value");
    Values.text(name, false, true);
    Values.text(value, false, false);
    if (name.indexOf('=') >= 0)
      throw new IllegalArgumentException("Environment name contains equals");
    this.name = name;
    this.value = value;
  }

  /**
   * {@return nonempty environment key without equals or NUL}
   */
  public String name() {
    return name;
  }

  /**
   * {@return exact value, which may contain equals and newline but never NUL}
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
    return other instanceof EnvironmentEntry that
        && Objects.equals(this.name, that.name)
        && Objects.equals(this.value, that.value);
  }

  /**
   * Computes the hash code from the components used by {@link #equals(Object)}.
   *
   * @return the structural hash code
   */
  public int hashCode() {
    return Objects.hash(name, value);
  }

  /**
   * Returns a diagnostic label with the value's contents redacted.
   *
   * @return a diagnostic label with redacted contents
   */
  public String toString() {
    return "EnvironmentEntry[redacted]";
  }
}
