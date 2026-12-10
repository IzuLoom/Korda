package io.github.izuloom.korda.mxc.config;

import io.github.izuloom.korda.mxc.internal.json.Values;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * An ordered environment assignment. Values are never printed by toString. Validation: Reject empty
 * keys, equals in keys, NUL, or malformed UTF-16. Preserve spelling, ordering, duplicates and empty
 * values. Values own defensive immutable copies; byte-array inputs and outputs are cloned.
 * Collections preserve order, reject null members and are unmodifiable. No native resource is
 * retained. Immutable values may be freely shared across threads.
 *
 * @param name Nonempty environment key without equals or NUL. Returns the immutable component
 *     without native access.
 * @param value Exact value, which may contain equals and newline but never NUL. Returns the
 *     immutable component without native access.
 */
public record EnvironmentEntry(String name, String value) {
  /**
   * Creates an immutable value. Reject empty keys, equals in keys, NUL, or malformed UTF-16.
   * Preserve spelling, ordering, duplicates and empty values. Values own defensive immutable
   * copies; byte-array inputs and outputs are cloned. Collections preserve order, reject null
   * members and are unmodifiable. No native resource is retained. Immutable values may be freely
   * shared across threads.
   *
   * @param name Nonempty environment key without equals or NUL.
   * @param value Exact value, which may contain equals and newline but never NUL.
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
   *     violated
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
   * Nonempty environment key without equals or NUL. Returns the immutable component without native
   * access. Values own defensive immutable copies; byte-array inputs and outputs are cloned.
   * Collections preserve order, reject null members and are unmodifiable. No native resource is
   * retained. Immutable values may be freely shared across threads.
   *
   * @return the value described above
   */
  public String name() {
    return name;
  }

  /**
   * Exact value, which may contain equals and newline but never NUL. Returns the immutable
   * component without native access. Values own defensive immutable copies; byte-array inputs and
   * outputs are cloned. Collections preserve order, reject null members and are unmodifiable. No
   * native resource is retained. Immutable values may be freely shared across threads.
   *
   * @return the value described above
   */
  public String value() {
    return value;
  }

  /**
   * Uses structural value equality; arrays compare by content. Null and another type compare false.
   * Values own defensive immutable copies; byte-array inputs and outputs are cloned. Collections
   * preserve order, reject null members and are unmodifiable. No native resource is retained.
   * Immutable values may be freely shared across threads.
   *
   * @param other Compared object, including null.
   * @return the value described above
   */
  public boolean equals(@Nullable Object other) {
    return other instanceof EnvironmentEntry that
        && Objects.equals(this.name, that.name)
        && Objects.equals(this.value, that.value);
  }

  /**
   * Returns the structural hash corresponding to equals, using array content where applicable.
   * Values own defensive immutable copies; byte-array inputs and outputs are cloned. Collections
   * preserve order, reject null members and are unmodifiable. No native resource is retained.
   * Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public int hashCode() {
    return Objects.hash(name, value);
  }

  /**
   * Returns a diagnostic type/shape summary without environment values, input/output bytes, JSON
   * contents or raw native messages. Values own defensive immutable copies; byte-array inputs and
   * outputs are cloned. Collections preserve order, reject null members and are unmodifiable. No
   * native resource is retained. Immutable values may be freely shared across threads.
   *
   * @return the value described above
   */
  public String toString() {
    return "EnvironmentEntry[redacted]";
  }
}
