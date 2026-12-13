package io.github.izuloom.korda.mxc;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * One native host-discovery row. Discovery is advisory and distinct from final launch permission.
 * Instances are immutable.
 *
 * @param backend Exact host-discovered backend name; Hyperlight may be discoverable but not
 *     executable through this SDK.
 * @param tier Exact native tier when present.
 * @param capabilities Reported optional capabilities; absence is not evidence of every failure
 *     reason.
 * @param warnings Copied native capability diagnostics.
 */
public record AvailableBackend(
    BackendId backend,
    Optional<IsolationTier> tier,
    List<BackendCapability> capabilities,
    List<String> warnings) {
  /**
   * Creates a backend description and snapshots its capabilities and warnings.
   *
   * @param backend Exact host-discovered backend name; Hyperlight may be discoverable but not
   *     executable through this SDK.
   * @param tier Exact native tier when present.
   * @param capabilities Reported optional capabilities; absence is not evidence of every failure
   *     reason.
   * @param warnings Copied native capability diagnostics.
   * @throws NullPointerException if a required argument or collection entry is {@code null}
   */
  public AvailableBackend(
      BackendId backend,
      Optional<IsolationTier> tier,
      List<BackendCapability> capabilities,
      List<String> warnings) {
    Objects.requireNonNull(backend, "backend");
    Objects.requireNonNull(tier, "tier");
    capabilities = List.copyOf(capabilities);
    warnings = List.copyOf(warnings);

    this.backend = backend;
    this.tier = tier;
    this.capabilities = capabilities;
    this.warnings = warnings;
  }

  /**
   * Exact host-discovered backend name; Hyperlight may be discoverable but not executable through
   * this SDK.
   *
   * @return exact host-discovered backend name
   */
  public BackendId backend() {
    return backend;
  }

  /**
   * Exact native tier when present.
   *
   * @return the reported tier, or an empty optional when the backend supplies none
   */
  public Optional<IsolationTier> tier() {
    return tier;
  }

  /**
   * Reported optional capabilities; absence is not evidence of every failure reason.
   *
   * @return reported optional capabilities
   */
  public List<BackendCapability> capabilities() {
    return capabilities;
  }

  /**
   * {@return copied native capability diagnostics}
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
    return other instanceof AvailableBackend that
        && Objects.equals(this.backend, that.backend)
        && Objects.equals(this.tier, that.tier)
        && Objects.equals(this.capabilities, that.capabilities)
        && Objects.equals(this.warnings, that.warnings);
  }

  /**
   * Computes the hash code from the components used by {@link #equals(Object)}.
   *
   * @return the structural hash code
   */
  public int hashCode() {
    return Objects.hash(backend, tier, capabilities, warnings);
  }

  /**
   * Returns a diagnostic label with the value's contents redacted.
   *
   * @return a diagnostic label with redacted contents
   */
  public String toString() {
    return "AvailableBackend[redacted]";
  }
}
