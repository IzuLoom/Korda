package io.github.izuloom.korda.mxc.config;

import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Compatibility-only field. It never authorizes reduced isolation or unsandboxed execution.
 * Validation: Non-null Optional wrappers and immutable-value rules apply; native semantic
 * validation remains authoritative. Values own defensive immutable copies; byte-array inputs and
 * outputs are cloned. Collections preserve order, reject null members and are unmodifiable. No
 * native resource is retained. Immutable values may be freely shared across threads.
 *
 * @param allowDaclMutation Legacy compatibility-only value; the pinned parser ignores it for
 *     normalized runtime policy. Returns the immutable component without native access.
 */
public record LegacyFallback(Optional<Boolean> allowDaclMutation) {
  /**
   * Creates an immutable value. Non-null Optional wrappers and immutable-value rules apply; native
   * semantic validation remains authoritative. Values own defensive immutable copies; byte-array
   * inputs and outputs are cloned. Collections preserve order, reject null members and are
   * unmodifiable. No native resource is retained. Immutable values may be freely shared across
   * threads.
   *
   * @param allowDaclMutation Legacy compatibility-only value; the pinned parser ignores it for
   *     normalized runtime policy.
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
   *     violated
   */
  public LegacyFallback(Optional<Boolean> allowDaclMutation) {
    Objects.requireNonNull(allowDaclMutation, "allowDaclMutation");

    this.allowDaclMutation = allowDaclMutation;
  }

  /**
   * Legacy compatibility-only value; the pinned parser ignores it for normalized runtime policy.
   * Returns the immutable component without native access. Values own defensive immutable copies;
   * byte-array inputs and outputs are cloned. Collections preserve order, reject null members and
   * are unmodifiable. No native resource is retained. Immutable values may be freely shared across
   * threads.
   *
   * @return the observed result described above
   */
  public Optional<Boolean> allowDaclMutation() {
    return allowDaclMutation;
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
    return other instanceof LegacyFallback that
        && Objects.equals(this.allowDaclMutation, that.allowDaclMutation);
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
    return Objects.hash(allowDaclMutation);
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
    return "LegacyFallback[redacted]";
  }

  /**
   * Returns a value whose optional fields are all omitted; it does not rewrite omission to
   * permissive values. Values own defensive immutable copies; byte-array inputs and outputs are
   * cloned. Collections preserve order, reject null members and are unmodifiable. No native
   * resource is retained. Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public static LegacyFallback defaults() {
    return new LegacyFallback(Optional.empty());
  }
}
