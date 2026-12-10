package io.github.izuloom.korda.mxc;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * One native host-discovery row. Discovery is advisory and distinct from final launch permission.
 * Validation: Non-null and immutable-value rules apply. Values own defensive immutable copies;
 * byte-array inputs and outputs are cloned. Collections preserve order, reject null members and are
 * unmodifiable. No native resource is retained. Immutable values may be freely shared across
 * threads.
 *
 * @param backend Exact host-discovered backend name; Hyperlight may be discoverable but not
 *     executable through this SDK. Returns the immutable component without native access.
 * @param tier Exact native tier when present. Returns the immutable component without native
 *     access.
 * @param capabilities Reported optional capabilities; absence is not evidence of every failure
 *     reason. Returns the immutable component without native access.
 * @param warnings Copied native capability diagnostics. Returns the immutable component without
 *     native access.
 */
public record AvailableBackend(
    BackendId backend,
    Optional<IsolationTier> tier,
    List<BackendCapability> capabilities,
    List<String> warnings) {
  /**
   * Creates an immutable value. Non-null and immutable-value rules apply. Values own defensive
   * immutable copies; byte-array inputs and outputs are cloned. Collections preserve order, reject
   * null members and are unmodifiable. No native resource is retained. Immutable values may be
   * freely shared across threads.
   *
   * @param backend Exact host-discovered backend name; Hyperlight may be discoverable but not
   *     executable through this SDK.
   * @param tier Exact native tier when present.
   * @param capabilities Reported optional capabilities; absence is not evidence of every failure
   *     reason.
   * @param warnings Copied native capability diagnostics.
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
   *     violated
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
   * this SDK. Returns the immutable component without native access. Values own defensive immutable
   * copies; byte-array inputs and outputs are cloned. Collections preserve order, reject null
   * members and are unmodifiable. No native resource is retained. Immutable values may be freely
   * shared across threads.
   *
   * @return the observed result described above
   */
  public BackendId backend() {
    return backend;
  }

  /**
   * Exact native tier when present. Returns the immutable component without native access. Values
   * own defensive immutable copies; byte-array inputs and outputs are cloned. Collections preserve
   * order, reject null members and are unmodifiable. No native resource is retained. Immutable
   * values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public Optional<IsolationTier> tier() {
    return tier;
  }

  /**
   * Reported optional capabilities; absence is not evidence of every failure reason. Returns the
   * immutable component without native access. Values own defensive immutable copies; byte-array
   * inputs and outputs are cloned. Collections preserve order, reject null members and are
   * unmodifiable. No native resource is retained. Immutable values may be freely shared across
   * threads.
   *
   * @return the observed result described above
   */
  public List<BackendCapability> capabilities() {
    return capabilities;
  }

  /**
   * Copied native capability diagnostics. Returns the immutable component without native access.
   * Values own defensive immutable copies; byte-array inputs and outputs are cloned. Collections
   * preserve order, reject null members and are unmodifiable. No native resource is retained.
   * Immutable values may be freely shared across threads.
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
    return other instanceof AvailableBackend that
        && Objects.equals(this.backend, that.backend)
        && Objects.equals(this.tier, that.tier)
        && Objects.equals(this.capabilities, that.capabilities)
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
    return Objects.hash(backend, tier, capabilities, warnings);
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
    return "AvailableBackend[redacted]";
  }
}
