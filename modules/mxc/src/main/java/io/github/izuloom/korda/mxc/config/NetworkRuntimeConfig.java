package io.github.izuloom.korda.mxc.config;

import io.github.izuloom.korda.mxc.internal.json.Values;
import java.net.URI;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Runtime proxy input, separate from network policy. Native Linux locality, routing and enforcement
 * validation remains authoritative. Validation: Non-null Optional wrappers and immutable-value
 * rules apply; native semantic validation remains authoritative. Values own defensive immutable
 * copies; byte-array inputs and outputs are cloned. Collections preserve order, reject null members
 * and are unmodifiable. No native resource is retained. Immutable values may be freely shared
 * across threads.
 *
 * @param networkProxy Explicit cooperative proxy URI or omission; serialize its supplied textual
 *     spelling. Returns the immutable component without native access.
 */
public record NetworkRuntimeConfig(Optional<URI> networkProxy) {
  /**
   * Creates an immutable value. Non-null Optional wrappers and immutable-value rules apply; native
   * semantic validation remains authoritative. Values own defensive immutable copies; byte-array
   * inputs and outputs are cloned. Collections preserve order, reject null members and are
   * unmodifiable. No native resource is retained. Immutable values may be freely shared across
   * threads.
   *
   * @param networkProxy Explicit cooperative proxy URI or omission; serialize its supplied textual
   *     spelling.
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
   *     violated
   */
  public NetworkRuntimeConfig(Optional<URI> networkProxy) {
    Objects.requireNonNull(networkProxy, "networkProxy");
    networkProxy.ifPresent(u -> Values.text(u.toString(), false, false));
    this.networkProxy = networkProxy;
  }

  /**
   * Explicit cooperative proxy URI or omission; serialize its supplied textual spelling. Returns
   * the immutable component without native access. Values own defensive immutable copies;
   * byte-array inputs and outputs are cloned. Collections preserve order, reject null members and
   * are unmodifiable. No native resource is retained. Immutable values may be freely shared across
   * threads.
   *
   * @return the observed result described above
   */
  public Optional<URI> networkProxy() {
    return networkProxy;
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
    return other instanceof NetworkRuntimeConfig that
        && Objects.equals(this.networkProxy, that.networkProxy);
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
    return Objects.hash(networkProxy);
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
    return "NetworkRuntimeConfig[redacted]";
  }

  /**
   * Returns a value whose optional fields are all omitted; it does not rewrite omission to
   * permissive values. Values own defensive immutable copies; byte-array inputs and outputs are
   * cloned. Collections preserve order, reject null members and are unmodifiable. No native
   * resource is retained. Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public static NetworkRuntimeConfig defaults() {
    return new NetworkRuntimeConfig(Optional.empty());
  }
}
