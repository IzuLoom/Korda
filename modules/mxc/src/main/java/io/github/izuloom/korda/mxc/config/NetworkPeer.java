package io.github.izuloom.korda.mxc.config;

import io.github.izuloom.korda.mxc.internal.json.Values;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * A network peer and optional CIDR exclusions. Non-null Optional wrappers and immutable-value rules
 * apply; native semantic validation remains authoritative.
 *
 * @param cidr Required CIDR text; no DNS lookup or address-family conversion is performed by Java.
 * @param except Omitted or explicitly empty exclusions remain distinct.
 */
public record NetworkPeer(String cidr, Optional<List<String>> except) {
  /**
   * Non-null Optional wrappers and immutable-value rules apply; native semantic validation remains
   * authoritative.
   *
   * @param cidr Required CIDR text; no DNS lookup or address-family conversion is performed by
   *     Java.
   * @param except Omitted or explicitly empty exclusions remain distinct.
   * @throws NullPointerException if a required argument or collection entry is {@code null}
   * @throws IllegalArgumentException if a CIDR or exclusion string contains NUL, is malformed
   *     Unicode or exceeds the UTF-8 budget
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
   * Required CIDR text; no DNS lookup or address-family conversion is performed by Java.
   *
   * @return required CIDR text
   */
  public String cidr() {
    return cidr;
  }

  /**
   * Omitted or explicitly empty exclusions remain distinct.
   *
   * @return the ordered exclusions, or an empty optional if the list was omitted
   */
  public Optional<List<String>> except() {
    return except;
  }

  /**
   * Compares this value to another for structural equality.
   *
   * @param other the object to compare, which may be {@code null}
   * @return {@code true} when the other object has the same value
   */
  public boolean equals(@Nullable Object other) {
    return other instanceof NetworkPeer that
        && Objects.equals(this.cidr, that.cidr)
        && Objects.equals(this.except, that.except);
  }

  /**
   * Computes the hash code from the components used by {@link #equals(Object)}.
   *
   * @return the structural hash code
   */
  public int hashCode() {
    return Objects.hash(cidr, except);
  }

  /**
   * Returns a diagnostic label with the value's contents redacted.
   *
   * @return a diagnostic label with redacted contents
   */
  public String toString() {
    return "NetworkPeer[redacted]";
  }

  /**
   * Creates a peer with omitted exclusions.
   *
   * @param cidr CIDR text.
   * @return a peer with omitted exclusions
   * @throws NullPointerException if {@code cidr} is {@code null}
   * @throws IllegalArgumentException if the CIDR text contains NUL, is malformed Unicode or exceeds
   *     the UTF-8 budget
   */
  public static NetworkPeer of(String cidr) {
    return new NetworkPeer(cidr, Optional.empty());
  }
}
