package io.github.izuloom.korda.mxc.dev;

import io.github.izuloom.korda.mxc.internal.json.Values;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Complete typed Linux-common Dev TestFeature; it is not a new sandbox mechanism. Validation:
 * Non-null and immutable-value rules apply. Values own defensive immutable copies; byte-array
 * inputs and outputs are cloned. Collections preserve order, reject null members and are
 * unmodifiable. No native resource is retained. Immutable values may be freely shared across
 * threads.
 *
 * @param message Optional development placeholder message, preserving empty versus omitted. Returns
 *     the immutable component without native access.
 */
public record TestFeature(Optional<String> message) {
  /**
   * Creates an immutable value. Non-null and immutable-value rules apply. Values own defensive
   * immutable copies; byte-array inputs and outputs are cloned. Collections preserve order, reject
   * null members and are unmodifiable. No native resource is retained. Immutable values may be
   * freely shared across threads.
   *
   * @param message Optional development placeholder message, preserving empty versus omitted.
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
   *     violated
   */
  public TestFeature(Optional<String> message) {
    Objects.requireNonNull(message, "message");
    message.ifPresent(x -> Values.text(x, false, false));
    this.message = message;
  }

  /**
   * Optional development placeholder message, preserving empty versus omitted. Returns the
   * immutable component without native access. Values own defensive immutable copies; byte-array
   * inputs and outputs are cloned. Collections preserve order, reject null members and are
   * unmodifiable. No native resource is retained. Immutable values may be freely shared across
   * threads.
   *
   * @return the observed result described above
   */
  public Optional<String> message() {
    return message;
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
    return other instanceof TestFeature that && Objects.equals(this.message, that.message);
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
    return Objects.hash(message);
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
    return "TestFeature[redacted]";
  }
}
