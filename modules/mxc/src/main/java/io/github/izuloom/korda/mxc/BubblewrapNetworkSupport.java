package io.github.izuloom.korda.mxc;

import java.util.List;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Advisory Bubblewrap private-network tooling capability; runtime namespace policy can still reject
 * launch. Validation: Non-null and immutable-value rules apply. Values own defensive immutable
 * copies; byte-array inputs and outputs are cloned. Collections preserve order, reject null members
 * and are unmodifiable. No native resource is retained. Immutable values may be freely shared
 * across threads.
 *
 * @param proxyEnforcement Exact native proxy enforcement result. Returns the immutable component
 *     without native access.
 * @param warnings Copied native missing-prerequisite reasons. Returns the immutable component
 *     without native access.
 */
public record BubblewrapNetworkSupport(ProxyEnforcement proxyEnforcement, List<String> warnings) {
  /**
   * Creates an immutable value. Non-null and immutable-value rules apply. Values own defensive
   * immutable copies; byte-array inputs and outputs are cloned. Collections preserve order, reject
   * null members and are unmodifiable. No native resource is retained. Immutable values may be
   * freely shared across threads.
   *
   * @param proxyEnforcement Exact native proxy enforcement result.
   * @param warnings Copied native missing-prerequisite reasons.
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
   *     violated
   */
  public BubblewrapNetworkSupport(ProxyEnforcement proxyEnforcement, List<String> warnings) {
    Objects.requireNonNull(proxyEnforcement, "proxyEnforcement");
    warnings = List.copyOf(warnings);

    this.proxyEnforcement = proxyEnforcement;
    this.warnings = warnings;
  }

  /**
   * Exact native proxy enforcement result. Returns the immutable component without native access.
   * Values own defensive immutable copies; byte-array inputs and outputs are cloned. Collections
   * preserve order, reject null members and are unmodifiable. No native resource is retained.
   * Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public ProxyEnforcement proxyEnforcement() {
    return proxyEnforcement;
  }

  /**
   * Copied native missing-prerequisite reasons. Returns the immutable component without native
   * access. Values own defensive immutable copies; byte-array inputs and outputs are cloned.
   * Collections preserve order, reject null members and are unmodifiable. No native resource is
   * retained. Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public List<String> warnings() {
    return warnings;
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
    return other instanceof BubblewrapNetworkSupport that
        && Objects.equals(this.proxyEnforcement, that.proxyEnforcement)
        && Objects.equals(this.warnings, that.warnings);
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
    return Objects.hash(proxyEnforcement, warnings);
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
    return "BubblewrapNetworkSupport[redacted]";
  }
}
