package io.github.izuloom.korda.mxc.config;

import io.github.izuloom.korda.mxc.internal.json.Values;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * A network peer and optional CIDR exclusions. Validation: Non-null Optional wrappers and
 * immutable-value rules apply; native semantic validation remains authoritative. Values own
 * defensive immutable copies; byte-array inputs and outputs are cloned. Collections preserve order,
 * reject null members and are unmodifiable. No native resource is retained. Immutable values may be
 * freely shared across threads.
 *
 * @param cidr Required CIDR text; no DNS lookup or address-family conversion is performed by Java.
 *     Returns the immutable component without native access.
 * @param except Omitted or explicitly empty exclusions remain distinct. Returns the immutable
 *     component without native access.
 */
public record NetworkPeer(String cidr, Optional<List<String>> except) {
  /**
   * Creates an immutable value. Non-null Optional wrappers and immutable-value rules apply; native
   * semantic validation remains authoritative. Values own defensive immutable copies; byte-array
   * inputs and outputs are cloned. Collections preserve order, reject null members and are
   * unmodifiable. No native resource is retained. Immutable values may be freely shared across
   * threads.
   *
   * @param cidr Required CIDR text; no DNS lookup or address-family conversion is performed by
   *     Java.
   * @param except Omitted or explicitly empty exclusions remain distinct.
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
   *     violated
   */
  public NetworkPeer(String cidr, Optional<List<String>> except) {
    Objects.requireNonNull(cidr, "cidr");
    except = Objects.requireNonNull(except, "except").map(List::copyOf);
    Values.text(cidr, false, false);
    except.ifPresent(xs -> xs.forEach(x -> Values.text(x, false, false)));
    this.cidr = cidr;
    this.except = except;
  }

  /**
   * Required CIDR text; no DNS lookup or address-family conversion is performed by Java. Returns
   * the immutable component without native access. Values own defensive immutable copies;
   * byte-array inputs and outputs are cloned. Collections preserve order, reject null members and
   * are unmodifiable. No native resource is retained. Immutable values may be freely shared across
   * threads.
   *
   * @return the value described above
   */
  public String cidr() {
    return cidr;
  }

  /**
   * Omitted or explicitly empty exclusions remain distinct. Returns the immutable component without
   * native access. Values own defensive immutable copies; byte-array inputs and outputs are cloned.
   * Collections preserve order, reject null members and are unmodifiable. No native resource is
   * retained. Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public Optional<List<String>> except() {
    return except;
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
    return other instanceof NetworkPeer that
        && Objects.equals(this.cidr, that.cidr)
        && Objects.equals(this.except, that.except);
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
    return Objects.hash(cidr, except);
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
    return "NetworkPeer[redacted]";
  }

  /**
   * Creates a peer with omitted exclusions. Values own defensive immutable copies; byte-array
   * inputs and outputs are cloned. Collections preserve order, reject null members and are
   * unmodifiable. No native resource is retained. Immutable values may be freely shared across
   * threads.
   *
   * @param cidr CIDR text.
   * @return the observed result described above
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
   *     violated
   */
  public static NetworkPeer of(String cidr) {
    return new NetworkPeer(cidr, Optional.empty());
  }
}
