package io.github.izuloom.korda.mxc.config;

import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Per-request instrumentation preference, independent of experimental authorization. Non-null
 * Optional wrappers and immutable-value rules apply; native semantic validation remains
 * authoritative.
 *
 * @param enabled Optional request telemetry compatibility preference; not a permission to collect
 *     on Linux.
 */
public record TelemetryOptions(Optional<Boolean> enabled) {
  /**
   * Non-null Optional wrappers and immutable-value rules apply; native semantic validation remains
   * authoritative.
   *
   * @param enabled Optional request telemetry compatibility preference; not a permission to collect
   *     on Linux.
   * @throws NullPointerException if {@code enabled} is {@code null}
   */
  public TelemetryOptions(Optional<Boolean> enabled) {
    Objects.requireNonNull(enabled, "enabled");

    this.enabled = enabled;
  }

  /**
   * Optional request telemetry compatibility preference; not a permission to collect on Linux.
   *
   * @return optional request telemetry compatibility preference
   */
  public Optional<Boolean> enabled() {
    return enabled;
  }

  /**
   * Compares this value to another for structural equality.
   *
   * @param other the object to compare, which may be {@code null}
   * @return {@code true} when the other object has the same value
   */
  public boolean equals(@Nullable Object other) {
    return other instanceof TelemetryOptions that && Objects.equals(this.enabled, that.enabled);
  }

  /**
   * Computes the hash code from the components used by {@link #equals(Object)}.
   *
   * @return the structural hash code
   */
  public int hashCode() {
    return Objects.hash(enabled);
  }

  /**
   * Returns a diagnostic label with the value's contents redacted.
   *
   * @return a diagnostic label with redacted contents
   */
  public String toString() {
    return "TelemetryOptions[redacted]";
  }

  /**
   * Returns a value whose optional fields are all omitted; it does not rewrite omission to
   * permissive values.
   *
   * @return a value with every optional field omitted
   */
  public static TelemetryOptions defaults() {
    return new TelemetryOptions(Optional.empty());
  }
}
