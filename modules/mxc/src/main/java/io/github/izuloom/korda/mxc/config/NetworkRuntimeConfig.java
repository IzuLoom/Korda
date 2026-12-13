package io.github.izuloom.korda.mxc.config;

import io.github.izuloom.korda.mxc.internal.json.Values;
import java.net.URI;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Runtime proxy input, separate from network policy. Native Linux locality, routing and enforcement
 * validation remains authoritative. Non-null Optional wrappers and immutable-value rules apply;
 * native semantic validation remains authoritative.
 *
 * @param networkProxy Explicit cooperative proxy URI or omission; serialize its supplied textual
 *     spelling.
 */
public record NetworkRuntimeConfig(Optional<URI> networkProxy) {
  /**
   * Non-null Optional wrappers and immutable-value rules apply; native semantic validation remains
   * authoritative.
   *
   * @param networkProxy Explicit cooperative proxy URI or omission; serialize its supplied textual
   *     spelling.
   * @throws NullPointerException if {@code networkProxy} is {@code null}
   * @throws IllegalArgumentException if the proxy URI text contains NUL, is malformed Unicode or
   *     exceeds the UTF-8 budget
   */
  public NetworkRuntimeConfig(Optional<URI> networkProxy) {
    Objects.requireNonNull(networkProxy, "networkProxy");
    networkProxy.ifPresent(u -> Values.text(u.toString(), false, false));
    this.networkProxy = networkProxy;
  }

  /**
   * Explicit cooperative proxy URI or omission; serialize its supplied textual spelling.
   *
   * @return the requested cooperative proxy URI, or an empty optional
   */
  public Optional<URI> networkProxy() {
    return networkProxy;
  }

  /**
   * Compares this value to another for structural equality.
   *
   * @param other the object to compare, which may be {@code null}
   * @return {@code true} when the other object has the same value
   */
  public boolean equals(@Nullable Object other) {
    return other instanceof NetworkRuntimeConfig that
        && Objects.equals(this.networkProxy, that.networkProxy);
  }

  /**
   * Computes the hash code from the components used by {@link #equals(Object)}.
   *
   * @return the structural hash code
   */
  public int hashCode() {
    return Objects.hash(networkProxy);
  }

  /**
   * Returns a diagnostic label with the value's contents redacted.
   *
   * @return a diagnostic label with redacted contents
   */
  public String toString() {
    return "NetworkRuntimeConfig[redacted]";
  }

  /**
   * Returns a value whose optional fields are all omitted; it does not rewrite omission to
   * permissive values.
   *
   * @return a value with every optional field omitted
   */
  public static NetworkRuntimeConfig defaults() {
    return new NetworkRuntimeConfig(Optional.empty());
  }
}
