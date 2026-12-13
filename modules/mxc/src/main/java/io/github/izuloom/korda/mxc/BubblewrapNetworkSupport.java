package io.github.izuloom.korda.mxc;

import java.util.List;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Advisory Bubblewrap private-network tooling capability; runtime namespace policy can still reject
 * launch. Instances are immutable.
 *
 * @param proxyEnforcement Exact native proxy enforcement result.
 * @param warnings Copied native missing-prerequisite reasons.
 */
public record BubblewrapNetworkSupport(ProxyEnforcement proxyEnforcement, List<String> warnings) {
  /**
   * Records the proxy enforcement result and any native warnings.
   *
   * @param proxyEnforcement Exact native proxy enforcement result.
   * @param warnings Copied native missing-prerequisite reasons.
   * @throws NullPointerException if a required argument or collection entry is {@code null}
   */
  public BubblewrapNetworkSupport(ProxyEnforcement proxyEnforcement, List<String> warnings) {
    Objects.requireNonNull(proxyEnforcement, "proxyEnforcement");
    warnings = List.copyOf(warnings);

    this.proxyEnforcement = proxyEnforcement;
    this.warnings = warnings;
  }

  /**
   * {@return exact native proxy enforcement result}
   */
  public ProxyEnforcement proxyEnforcement() {
    return proxyEnforcement;
  }

  /**
   * {@return copied native missing-prerequisite reasons}
   */
  public List<String> warnings() {
    return warnings;
  }

  /**
   * Compares this value to another for structural equality.
   *
   * @param other the object to compare, which may be {@code null}
   * @return {@code true} when the other object has the same value
   */
  public boolean equals(@Nullable Object other) {
    return other instanceof BubblewrapNetworkSupport that
        && Objects.equals(this.proxyEnforcement, that.proxyEnforcement)
        && Objects.equals(this.warnings, that.warnings);
  }

  /**
   * Computes the hash code from the components used by {@link #equals(Object)}.
   *
   * @return the structural hash code
   */
  public int hashCode() {
    return Objects.hash(proxyEnforcement, warnings);
  }

  /**
   * Returns a diagnostic label with the value's contents redacted.
   *
   * @return a diagnostic label with redacted contents
   */
  public String toString() {
    return "BubblewrapNetworkSupport[redacted]";
  }
}
