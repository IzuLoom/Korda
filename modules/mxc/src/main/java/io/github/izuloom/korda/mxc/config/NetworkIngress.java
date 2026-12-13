package io.github.izuloom.korda.mxc.config;

import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Typed ingress and host-loopback intent. Non-null Optional wrappers and immutable-value rules
 * apply; native semantic validation remains authoritative.
 *
 * @param defaultAction Exact ingress.default action or omission.
 * @param hostLoopback Exact hostLoopback action or omission.
 */
public record NetworkIngress(
    Optional<NetworkAction> defaultAction, Optional<NetworkAction> hostLoopback) {
  /**
   * Non-null Optional wrappers and immutable-value rules apply; native semantic validation remains
   * authoritative.
   *
   * @param defaultAction Exact ingress.default action or omission.
   * @param hostLoopback Exact hostLoopback action or omission.
   * @throws NullPointerException if a required argument or collection entry is {@code null}
   */
  public NetworkIngress(
      Optional<NetworkAction> defaultAction, Optional<NetworkAction> hostLoopback) {
    Objects.requireNonNull(defaultAction, "defaultAction");
    Objects.requireNonNull(hostLoopback, "hostLoopback");

    this.defaultAction = defaultAction;
    this.hostLoopback = hostLoopback;
  }

  /**
   * {@return exact ingress.default action or omission}
   */
  public Optional<NetworkAction> defaultAction() {
    return defaultAction;
  }

  /**
   * {@return exact hostLoopback action or omission}
   */
  public Optional<NetworkAction> hostLoopback() {
    return hostLoopback;
  }

  /**
   * Compares this value to another for structural equality.
   *
   * @param other the object to compare, which may be {@code null}
   * @return {@code true} when the other object has the same value
   */
  public boolean equals(@Nullable Object other) {
    return other instanceof NetworkIngress that
        && Objects.equals(this.defaultAction, that.defaultAction)
        && Objects.equals(this.hostLoopback, that.hostLoopback);
  }

  /**
   * Computes the hash code from the components used by {@link #equals(Object)}.
   *
   * @return the structural hash code
   */
  public int hashCode() {
    return Objects.hash(defaultAction, hostLoopback);
  }

  /**
   * Returns a diagnostic label with the value's contents redacted.
   *
   * @return a diagnostic label with redacted contents
   */
  public String toString() {
    return "NetworkIngress[redacted]";
  }
}
