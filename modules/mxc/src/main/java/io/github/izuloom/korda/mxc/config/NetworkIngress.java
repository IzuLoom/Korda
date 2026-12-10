package io.github.izuloom.korda.mxc.config;

import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Typed ingress and host-loopback intent. Validation: Non-null Optional wrappers and
 * immutable-value rules apply; native semantic validation remains authoritative. Values own
 * defensive immutable copies; byte-array inputs and outputs are cloned. Collections preserve order,
 * reject null members and are unmodifiable. No native resource is retained. Immutable values may be
 * freely shared across threads.
 *
 * @param defaultAction Exact ingress.default action or omission. Returns the immutable component
 *     without native access.
 * @param hostLoopback Exact hostLoopback action or omission. Returns the immutable component
 *     without native access.
 */
public record NetworkIngress(
    Optional<NetworkAction> defaultAction, Optional<NetworkAction> hostLoopback) {
  /**
   * Creates an immutable value. Non-null Optional wrappers and immutable-value rules apply; native
   * semantic validation remains authoritative. Values own defensive immutable copies; byte-array
   * inputs and outputs are cloned. Collections preserve order, reject null members and are
   * unmodifiable. No native resource is retained. Immutable values may be freely shared across
   * threads.
   *
   * @param defaultAction Exact ingress.default action or omission.
   * @param hostLoopback Exact hostLoopback action or omission.
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
   *     violated
   */
  public NetworkIngress(
      Optional<NetworkAction> defaultAction, Optional<NetworkAction> hostLoopback) {
    Objects.requireNonNull(defaultAction, "defaultAction");
    Objects.requireNonNull(hostLoopback, "hostLoopback");

    this.defaultAction = defaultAction;
    this.hostLoopback = hostLoopback;
  }

  /**
   * Exact ingress.default action or omission. Returns the immutable component without native
   * access. Values own defensive immutable copies; byte-array inputs and outputs are cloned.
   * Collections preserve order, reject null members and are unmodifiable. No native resource is
   * retained. Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public Optional<NetworkAction> defaultAction() {
    return defaultAction;
  }

  /**
   * Exact hostLoopback action or omission. Returns the immutable component without native access.
   * Values own defensive immutable copies; byte-array inputs and outputs are cloned. Collections
   * preserve order, reject null members and are unmodifiable. No native resource is retained.
   * Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public Optional<NetworkAction> hostLoopback() {
    return hostLoopback;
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
    return other instanceof NetworkIngress that
        && Objects.equals(this.defaultAction, that.defaultAction)
        && Objects.equals(this.hostLoopback, that.hostLoopback);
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
    return Objects.hash(defaultAction, hostLoopback);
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
    return "NetworkIngress[redacted]";
  }
}
