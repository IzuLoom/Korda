package io.github.izuloom.korda.mxc.config;

import io.github.izuloom.korda.mxc.internal.json.Values;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Protocol and optional port/range selector. Each present port is 1..65535; endPort requires port
 * and must be &gt;= port. ICMP cannot carry port or endPort. Invalid combinations throw
 * IllegalArgumentException. Instances are immutable.
 *
 * @param protocol Omission preserves the native protocol default.
 * @param port Optional inclusive start port in 1..65535.
 * @param endPort Optional inclusive end port in 1..65535; requires port and cannot precede it.
 */
public record NetworkPort(
    Optional<NetworkProtocol> protocol, Optional<Integer> port, Optional<Integer> endPort) {
  /**
   * Each present port is 1..65535; endPort requires port and must be &gt;= port. ICMP cannot carry
   * port or endPort. Invalid combinations throw IllegalArgumentException.
   *
   * @param protocol Omission preserves the native protocol default.
   * @param port Optional inclusive start port in 1..65535.
   * @param endPort Optional inclusive end port in 1..65535; requires port and cannot precede it.
   * @throws NullPointerException if a required argument or collection entry is {@code null}
   * @throws IllegalArgumentException if a port is outside 1 to 65535, the range is invalid or ICMP
   *     is combined with a port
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
   * Omission preserves the native protocol default.
   *
   * @return the selected protocol, or an empty optional for the backend default
   */
  public Optional<NetworkProtocol> protocol() {
    return protocol;
  }

  /**
   * {@return optional inclusive start port in 1..65535}
   */
  public Optional<Integer> port() {
    return port;
  }

  /**
   * Optional inclusive end port in 1..65535; requires port and cannot precede it.
   *
   * @return optional inclusive end port in 1..65535
   */
  public Optional<Integer> endPort() {
    return endPort;
  }

  /**
   * Compares this value to another for structural equality.
   *
   * @param other the object to compare, which may be {@code null}
   * @return {@code true} when the other object has the same value
   */
  public boolean equals(@Nullable Object other) {
    return other instanceof NetworkPort that
        && Objects.equals(this.protocol, that.protocol)
        && Objects.equals(this.port, that.port)
        && Objects.equals(this.endPort, that.endPort);
  }

  /**
   * Computes the hash code from the components used by {@link #equals(Object)}.
   *
   * @return the structural hash code
   */
  public int hashCode() {
    return Objects.hash(protocol, port, endPort);
  }

  /**
   * Returns a diagnostic label with the value's contents redacted.
   *
   * @return a diagnostic label with redacted contents
   */
  public String toString() {
    return "NetworkPort[redacted]";
  }
}
