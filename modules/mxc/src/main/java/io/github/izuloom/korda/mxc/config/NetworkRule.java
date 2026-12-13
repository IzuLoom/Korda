package io.github.izuloom.korda.mxc.config;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * A typed outbound rule preserving omitted selectors. Validation: Present to and ports lists must
 * be nonempty. No null elements. An entirely empty rule is preserved for native semantic
 * validation. Values own defensive immutable copies; byte-array inputs and outputs are cloned.
 * Collections preserve order, reject null members and are unmodifiable. No native resource is
 * retained. Immutable values may be freely shared across threads.
 *
 * @param to Absent means no peer selector; a present list must be nonempty. Returns the immutable
 *     component without native access.
 * @param ports Absent means no port selector; a present list must be nonempty. Returns the
 *     immutable component without native access.
 */
public record NetworkRule(Optional<List<NetworkPeer>> to, Optional<List<NetworkPort>> ports) {
  /**
   * Creates an immutable value. Present to and ports lists must be nonempty. No null elements. An
   * entirely empty rule is preserved for native semantic validation. Values own defensive immutable
   * copies; byte-array inputs and outputs are cloned. Collections preserve order, reject null
   * members and are unmodifiable. No native resource is retained. Immutable values may be freely
   * shared across threads.
   *
   * @param to Absent means no peer selector; a present list must be nonempty.
   * @param ports Absent means no port selector; a present list must be nonempty.
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
   *     violated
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
   * Absent means no peer selector; a present list must be nonempty. Returns the immutable component
   * without native access. Values own defensive immutable copies; byte-array inputs and outputs are
   * cloned. Collections preserve order, reject null members and are unmodifiable. No native
   * resource is retained. Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public Optional<List<NetworkPeer>> to() {
    return to;
  }

  /**
   * Absent means no port selector; a present list must be nonempty. Returns the immutable component
   * without native access. Values own defensive immutable copies; byte-array inputs and outputs are
   * cloned. Collections preserve order, reject null members and are unmodifiable. No native
   * resource is retained. Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public Optional<List<NetworkPort>> ports() {
    return ports;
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
    return other instanceof NetworkRule that
        && Objects.equals(this.to, that.to)
        && Objects.equals(this.ports, that.ports);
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
    return Objects.hash(to, ports);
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
    return "NetworkRule[redacted]";
  }
}
