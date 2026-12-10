package io.github.izuloom.korda.mxc.config;

import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Per-request instrumentation preference, independent of experimental authorization. Validation:
 * Non-null Optional wrappers and immutable-value rules apply; native semantic validation remains
 * authoritative. Values own defensive immutable copies; byte-array inputs and outputs are cloned.
 * Collections preserve order, reject null members and are unmodifiable. No native resource is
 * retained. Immutable values may be freely shared across threads.
 *
 * @param enabled Optional request telemetry compatibility preference; not a permission to collect
 *     on Linux. Returns the immutable component without native access.
 */
public record TelemetryOptions(Optional<Boolean> enabled) {
  /**
   * Creates an immutable value. Non-null Optional wrappers and immutable-value rules apply; native
   * semantic validation remains authoritative. Values own defensive immutable copies; byte-array
   * inputs and outputs are cloned. Collections preserve order, reject null members and are
   * unmodifiable. No native resource is retained. Immutable values may be freely shared across
   * threads.
   *
   * @param enabled Optional request telemetry compatibility preference; not a permission to collect
   *     on Linux.
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
   *     violated
   */
  public TelemetryOptions(Optional<Boolean> enabled) {
    Objects.requireNonNull(enabled, "enabled");

    this.enabled = enabled;
  }

  /**
   * Optional request telemetry compatibility preference; not a permission to collect on Linux.
   * Returns the immutable component without native access. Values own defensive immutable copies;
   * byte-array inputs and outputs are cloned. Collections preserve order, reject null members and
   * are unmodifiable. No native resource is retained. Immutable values may be freely shared across
   * threads.
   *
   * @return the observed result described above
   */
  public Optional<Boolean> enabled() {
    return enabled;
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
    return other instanceof TelemetryOptions that && Objects.equals(this.enabled, that.enabled);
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
    return Objects.hash(enabled);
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
    return "TelemetryOptions[redacted]";
  }

  /**
   * Returns a value whose optional fields are all omitted; it does not rewrite omission to
   * permissive values. Values own defensive immutable copies; byte-array inputs and outputs are
   * cloned. Collections preserve order, reject null members and are unmodifiable. No native
   * resource is retained. Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public static TelemetryOptions defaults() {
    return new TelemetryOptions(Optional.empty());
  }
}
