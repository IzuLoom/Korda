package io.github.izuloom.korda.mxc.config;

import io.github.izuloom.korda.mxc.internal.json.Values;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Protocol and optional port/range selector. Validation: Each present port is 1..65535; endPort
 * requires port and must be &gt;= port. ICMP cannot carry port or endPort. Invalid combinations
 * throw IllegalArgumentException. Values own defensive immutable copies; byte-array inputs and
 * outputs are cloned. Collections preserve order, reject null members and are unmodifiable. No
 * native resource is retained. Immutable values may be freely shared across threads.
 *
 * @param protocol Omission preserves the native protocol default. Returns the immutable component
 *     without native access.
 * @param port Optional inclusive start port in 1..65535. Returns the immutable component without
 *     native access.
 * @param endPort Optional inclusive end port in 1..65535; requires port and cannot precede it.
 *     Returns the immutable component without native access.
 */
public record NetworkPort(
    Optional<NetworkProtocol> protocol, Optional<Integer> port, Optional<Integer> endPort) {
  /**
   * Creates an immutable value. Each present port is 1..65535; endPort requires port and must be
   * &gt;= port. ICMP cannot carry port or endPort. Invalid combinations throw
   * IllegalArgumentException. Values own defensive immutable copies; byte-array inputs and outputs
   * are cloned. Collections preserve order, reject null members and are unmodifiable. No native
   * resource is retained. Immutable values may be freely shared across threads.
   *
   * @param protocol Omission preserves the native protocol default.
   * @param port Optional inclusive start port in 1..65535.
   * @param endPort Optional inclusive end port in 1..65535; requires port and cannot precede it.
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
   *     violated
   */
  public NetworkPort(
      Optional<NetworkProtocol> protocol, Optional<Integer> port, Optional<Integer> endPort) {
    Objects.requireNonNull(protocol, "protocol");
    Objects.requireNonNull(port, "port");
    Objects.requireNonNull(endPort, "endPort");
    port.ifPresent(p -> Values.range(p, 1, 65535, "port"));
    endPort.ifPresent(p -> Values.range(p, 1, 65535, "endPort"));
    if (endPort.isPresent() && (port.isEmpty() || endPort.get() < port.get()))
      throw new IllegalArgumentException("Invalid port range");
    if (protocol.orElse(null) == NetworkProtocol.ICMP && (port.isPresent() || endPort.isPresent()))
      throw new IllegalArgumentException("ICMP does not use ports");
    this.protocol = protocol;
    this.port = port;
    this.endPort = endPort;
  }

  /**
   * Omission preserves the native protocol default. Returns the immutable component without native
   * access. Values own defensive immutable copies; byte-array inputs and outputs are cloned.
   * Collections preserve order, reject null members and are unmodifiable. No native resource is
   * retained. Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public Optional<NetworkProtocol> protocol() {
    return protocol;
  }

  /**
   * Optional inclusive start port in 1..65535. Returns the immutable component without native
   * access. Values own defensive immutable copies; byte-array inputs and outputs are cloned.
   * Collections preserve order, reject null members and are unmodifiable. No native resource is
   * retained. Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public Optional<Integer> port() {
    return port;
  }

  /**
   * Optional inclusive end port in 1..65535; requires port and cannot precede it. Returns the
   * immutable component without native access. Values own defensive immutable copies; byte-array
   * inputs and outputs are cloned. Collections preserve order, reject null members and are
   * unmodifiable. No native resource is retained. Immutable values may be freely shared across
   * threads.
   *
   * @return the observed result described above
   */
  public Optional<Integer> endPort() {
    return endPort;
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
    return other instanceof NetworkPort that
        && Objects.equals(this.protocol, that.protocol)
        && Objects.equals(this.port, that.port)
        && Objects.equals(this.endPort, that.endPort);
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
    return Objects.hash(protocol, port, endPort);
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
    return "NetworkPort[redacted]";
  }
}
