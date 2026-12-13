package io.github.izuloom.korda.mxc.config;

import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Directional network policy. No omitted field grants unrestricted networking. Non-null Optional
 * wrappers and immutable-value rules apply; native semantic validation remains authoritative.
 *
 * @param egress Optional egress object; an empty present object remains present.
 * @param ingress Optional ingress object; an empty present object remains present.
 */
public record NetworkPolicy(Optional<NetworkEgress> egress, Optional<NetworkIngress> ingress) {
  /**
   * Non-null Optional wrappers and immutable-value rules apply; native semantic validation remains
   * authoritative.
   *
   * @param egress Optional egress object; an empty present object remains present.
   * @param ingress Optional ingress object; an empty present object remains present.
   * @throws NullPointerException if a required argument or collection entry is {@code null}
   */
  public NetworkPolicy(Optional<NetworkEgress> egress, Optional<NetworkIngress> ingress) {
    Objects.requireNonNull(egress, "egress");
    Objects.requireNonNull(ingress, "ingress");

    this.egress = egress;
    this.ingress = ingress;
  }

  /**
   * Optional egress object; an empty present object remains present.
   *
   * @return optional egress object
   */
  public Optional<NetworkEgress> egress() {
    return egress;
  }

  /**
   * Optional ingress object; an empty present object remains present.
   *
   * @return optional ingress object
   */
  public Optional<NetworkIngress> ingress() {
    return ingress;
  }

  /**
   * Compares this value to another for structural equality.
   *
   * @param other the object to compare, which may be {@code null}
   * @return {@code true} when the other object has the same value
   */
  public boolean equals(@Nullable Object other) {
    return other instanceof NetworkPolicy that
        && Objects.equals(this.egress, that.egress)
        && Objects.equals(this.ingress, that.ingress);
  }

  /**
   * Computes the hash code from the components used by {@link #equals(Object)}.
   *
   * @return the structural hash code
   */
  public int hashCode() {
    return Objects.hash(egress, ingress);
  }

  /**
   * Returns a diagnostic label with the value's contents redacted.
   *
   * @return a diagnostic label with redacted contents
   */
  public String toString() {
    return "NetworkPolicy[redacted]";
  }

  /**
   * Returns a value whose optional fields are all omitted; it does not rewrite omission to
   * permissive values.
   *
   * @return a value with every optional field omitted
   */
  public static NetworkPolicy defaults() {
    return new NetworkPolicy(Optional.empty(), Optional.empty());
  }
}
