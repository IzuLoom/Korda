package io.github.izuloom.korda.mxc.config;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * A typed outbound rule preserving omitted selectors. Present to and ports lists must be nonempty.
 * No null elements. An entirely empty rule is preserved for native semantic validation. Instances
 * are immutable.
 *
 * @param to Absent means no peer selector; a present list must be nonempty.
 * @param ports Absent means no port selector; a present list must be nonempty.
 */
public record NetworkRule(Optional<List<NetworkPeer>> to, Optional<List<NetworkPort>> ports) {
  /**
   * Present to and ports lists must be nonempty. No null elements. An entirely empty rule is
   * preserved for native semantic validation.
   *
   * @param to Absent means no peer selector; a present list must be nonempty.
   * @param ports Absent means no port selector; a present list must be nonempty.
   * @throws NullPointerException if a required argument or collection entry is {@code null}
   * @throws IllegalArgumentException if a present selector list is empty
   */
  public NetworkRule(Optional<List<NetworkPeer>> to, Optional<List<NetworkPort>> ports) {
    to = Objects.requireNonNull(to, "to").map(List::copyOf);
    ports = Objects.requireNonNull(ports, "ports").map(List::copyOf);
    if (to.isPresent() && to.get().isEmpty() || ports.isPresent() && ports.get().isEmpty())
      throw new IllegalArgumentException("Present rule selectors must be nonempty");
    this.to = to;
    this.ports = ports;
  }

  /**
   * Absent means no peer selector; a present list must be nonempty.
   *
   * @return the ordered peer selectors, or an empty optional if there is no selector
   */
  public Optional<List<NetworkPeer>> to() {
    return to;
  }

  /**
   * Absent means no port selector; a present list must be nonempty.
   *
   * @return the ordered port selectors, or an empty optional if there is no selector
   */
  public Optional<List<NetworkPort>> ports() {
    return ports;
  }

  /**
   * Compares this value to another for structural equality.
   *
   * @param other the object to compare, which may be {@code null}
   * @return {@code true} when the other object has the same value
   */
  public boolean equals(@Nullable Object other) {
    return other instanceof NetworkRule that
        && Objects.equals(this.to, that.to)
        && Objects.equals(this.ports, that.ports);
  }

  /**
   * Computes the hash code from the components used by {@link #equals(Object)}.
   *
   * @return the structural hash code
   */
  public int hashCode() {
    return Objects.hash(to, ports);
  }

  /**
   * Returns a diagnostic label with the value's contents redacted.
   *
   * @return a diagnostic label with redacted contents
   */
  public String toString() {
    return "NetworkRule[redacted]";
  }
}
