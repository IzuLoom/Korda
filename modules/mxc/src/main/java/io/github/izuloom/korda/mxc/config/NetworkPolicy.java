package io.github.izuloom.korda.mxc.config;

import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Directional network policy. No omitted field grants unrestricted networking. Validation: Non-null
 * Optional wrappers and immutable-value rules apply; native semantic validation remains
 * authoritative. Values own defensive immutable copies; byte-array inputs and outputs are cloned.
 * Collections preserve order, reject null members and are unmodifiable. No native resource is
 * retained. Immutable values may be freely shared across threads.
 *
 * @param egress Optional egress object; an empty present object remains present. Returns the
 *     immutable component without native access.
 * @param ingress Optional ingress object; an empty present object remains present. Returns the
 *     immutable component without native access.
 */
public record NetworkPolicy(Optional<NetworkEgress> egress, Optional<NetworkIngress> ingress) {
  /**
   * Creates an immutable value. Non-null Optional wrappers and immutable-value rules apply; native
   * semantic validation remains authoritative. Values own defensive immutable copies; byte-array
   * inputs and outputs are cloned. Collections preserve order, reject null members and are
   * unmodifiable. No native resource is retained. Immutable values may be freely shared across
   * threads.
   *
   * @param egress Optional egress object; an empty present object remains present.
   * @param ingress Optional ingress object; an empty present object remains present.
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
   *     violated
   */
  public NetworkPolicy(Optional<NetworkEgress> egress, Optional<NetworkIngress> ingress) {
    Objects.requireNonNull(egress, "egress");
    Objects.requireNonNull(ingress, "ingress");

    this.egress = egress;
    this.ingress = ingress;
  }

  /**
   * Optional egress object; an empty present object remains present. Returns the immutable
   * component without native access. Values own defensive immutable copies; byte-array inputs and
   * outputs are cloned. Collections preserve order, reject null members and are unmodifiable. No
   * native resource is retained. Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public Optional<NetworkEgress> egress() {
    return egress;
  }

  /**
   * Optional ingress object; an empty present object remains present. Returns the immutable
   * component without native access. Values own defensive immutable copies; byte-array inputs and
   * outputs are cloned. Collections preserve order, reject null members and are unmodifiable. No
   * native resource is retained. Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public Optional<NetworkIngress> ingress() {
    return ingress;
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
    return other instanceof NetworkPolicy that
        && Objects.equals(this.egress, that.egress)
        && Objects.equals(this.ingress, that.ingress);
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
    return Objects.hash(egress, ingress);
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
    return "NetworkPolicy[redacted]";
  }

  /**
   * Returns a value whose optional fields are all omitted; it does not rewrite omission to
   * permissive values. Values own defensive immutable copies; byte-array inputs and outputs are
   * cloned. Collections preserve order, reject null members and are unmodifiable. No native
   * resource is retained. Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public static NetworkPolicy defaults() {
    return new NetworkPolicy(Optional.empty(), Optional.empty());
  }
}
