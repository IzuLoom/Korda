package io.github.izuloom.korda.mxc.config;

import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Compatibility-only field. It never authorizes reduced isolation or unsandboxed execution.
 * Non-null Optional wrappers and immutable-value rules apply; native semantic validation remains
 * authoritative.
 *
 * @param allowDaclMutation Legacy compatibility-only value; the pinned parser ignores it for
 *     normalized runtime policy.
 */
public record LegacyFallback(Optional<Boolean> allowDaclMutation) {
  /**
   * Non-null Optional wrappers and immutable-value rules apply; native semantic validation remains
   * authoritative.
   *
   * @param allowDaclMutation Legacy compatibility-only value; the pinned parser ignores it for
   *     normalized runtime policy.
   * @throws NullPointerException if {@code allowDaclMutation} is {@code null}
   */
  public LegacyFallback(Optional<Boolean> allowDaclMutation) {
    Objects.requireNonNull(allowDaclMutation, "allowDaclMutation");

    this.allowDaclMutation = allowDaclMutation;
  }

  /**
   * Legacy compatibility-only value; the pinned parser ignores it for normalized runtime policy.
   *
   * @return legacy compatibility-only value
   */
  public Optional<Boolean> allowDaclMutation() {
    return allowDaclMutation;
  }

  /**
   * Compares this value to another for structural equality.
   *
   * @param other the object to compare, which may be {@code null}
   * @return {@code true} when the other object has the same value
   */
  public boolean equals(@Nullable Object other) {
    return other instanceof LegacyFallback that
        && Objects.equals(this.allowDaclMutation, that.allowDaclMutation);
  }

  /**
   * Computes the hash code from the components used by {@link #equals(Object)}.
   *
   * @return the structural hash code
   */
  public int hashCode() {
    return Objects.hash(allowDaclMutation);
  }

  /**
   * Returns a diagnostic label with the value's contents redacted.
   *
   * @return a diagnostic label with redacted contents
   */
  public String toString() {
    return "LegacyFallback[redacted]";
  }

  /**
   * Returns a value whose optional fields are all omitted; it does not rewrite omission to
   * permissive values.
   *
   * @return a value with every optional field omitted
   */
  public static LegacyFallback defaults() {
    return new LegacyFallback(Optional.empty());
  }
}
