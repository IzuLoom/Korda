package io.github.izuloom.korda.mxc;

import io.github.izuloom.korda.mxc.config.JsonValue;
import io.github.izuloom.korda.mxc.internal.json.Values;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Complete output metadata with typed known fields and explicit forward-compatible extensions; no
 * security input uses this escape hatch. Validation: Non-null and immutable-value rules apply.
 * Values own defensive immutable copies; byte-array inputs and outputs are cloned. Collections
 * preserve order, reject null members and are unmodifiable. No native resource is retained.
 * Immutable values may be freely shared across threads.
 *
 * @param captureDenials Typed known denial-capture output; normally absent in this Linux baseline.
 *     Returns the immutable component without native access.
 * @param captureDenialsError Typed known finalization failure; normally absent in this Linux
 *     baseline. Returns the immutable component without native access.
 * @param extensions Unknown output fields retained exactly as immutable JSON values; known-field
 *     collisions are rejected. Returns the immutable component without native access.
 */
public record ExecutionMetadata(
    Optional<CaptureDenialsResult> captureDenials,
    Optional<CaptureDenialsError> captureDenialsError,
    Map<String, JsonValue> extensions) {
  /**
   * Creates an immutable value. Non-null and immutable-value rules apply. Values own defensive
   * immutable copies; byte-array inputs and outputs are cloned. Collections preserve order, reject
   * null members and are unmodifiable. No native resource is retained. Immutable values may be
   * freely shared across threads.
   *
   * @param captureDenials Typed known denial-capture output; normally absent in this Linux
   *     baseline.
   * @param captureDenialsError Typed known finalization failure; normally absent in this Linux
   *     baseline.
   * @param extensions Unknown output fields retained exactly as immutable JSON values; known-field
   *     collisions are rejected.
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
   *     violated
   */
  public ExecutionMetadata(
      Optional<CaptureDenialsResult> captureDenials,
      Optional<CaptureDenialsError> captureDenialsError,
      Map<String, JsonValue> extensions) {
    Objects.requireNonNull(captureDenials, "captureDenials");
    Objects.requireNonNull(captureDenialsError, "captureDenialsError");
    extensions = Values.immutableMap(extensions);

    this.captureDenials = captureDenials;
    this.captureDenialsError = captureDenialsError;
    this.extensions = extensions;
  }

  /**
   * Typed known denial-capture output; normally absent in this Linux baseline. Returns the
   * immutable component without native access. Values own defensive immutable copies; byte-array
   * inputs and outputs are cloned. Collections preserve order, reject null members and are
   * unmodifiable. No native resource is retained. Immutable values may be freely shared across
   * threads.
   *
   * @return the observed result described above
   */
  public Optional<CaptureDenialsResult> captureDenials() {
    return captureDenials;
  }

  /**
   * Typed known finalization failure; normally absent in this Linux baseline. Returns the immutable
   * component without native access. Values own defensive immutable copies; byte-array inputs and
   * outputs are cloned. Collections preserve order, reject null members and are unmodifiable. No
   * native resource is retained. Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public Optional<CaptureDenialsError> captureDenialsError() {
    return captureDenialsError;
  }

  /**
   * Unknown output fields retained exactly as immutable JSON values; known-field collisions are
   * rejected. Returns the immutable component without native access. Values own defensive immutable
   * copies; byte-array inputs and outputs are cloned. Collections preserve order, reject null
   * members and are unmodifiable. No native resource is retained. Immutable values may be freely
   * shared across threads.
   *
   * @return the observed result described above
   */
  public Map<String, JsonValue> extensions() {
    return extensions;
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
    return other instanceof ExecutionMetadata that
        && Objects.equals(this.captureDenials, that.captureDenials)
        && Objects.equals(this.captureDenialsError, that.captureDenialsError)
        && Objects.equals(this.extensions, that.extensions);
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
    return Objects.hash(captureDenials, captureDenialsError, extensions);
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
    return "ExecutionMetadata[redacted]";
  }
}
