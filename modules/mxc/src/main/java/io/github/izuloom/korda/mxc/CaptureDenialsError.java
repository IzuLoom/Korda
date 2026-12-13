package io.github.izuloom.korda.mxc;

import io.github.izuloom.korda.mxc.internal.json.Values;
import java.nio.file.Path;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Typed known denial-capture failure metadata, retained for complete output decoding. Validation:
 * Non-null and immutable-value rules apply. Values own defensive immutable copies; byte-array
 * inputs and outputs are cloned. Collections preserve order, reject null members and are
 * unmodifiable. No native resource is retained. Immutable values may be freely shared across
 * threads.
 *
 * @param message Copied finalization explanation; inspect explicitly because it may contain
 *     sensitive paths. Returns the immutable component without native access.
 * @param etlPath Retained trace file path; no automatic deletion is performed. Returns the
 *     immutable component without native access.
 */
public record CaptureDenialsError(String message, Path etlPath) {
  /**
   * Creates an immutable value. Non-null and immutable-value rules apply. Values own defensive
   * immutable copies; byte-array inputs and outputs are cloned. Collections preserve order, reject
   * null members and are unmodifiable. No native resource is retained. Immutable values may be
   * freely shared across threads.
   *
   * @param message Copied finalization explanation; inspect explicitly because it may contain
   *     sensitive paths.
   * @param etlPath Retained trace file path; no automatic deletion is performed.
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
   *     violated
   */
  public CaptureDenialsError(String message, Path etlPath) {
    Objects.requireNonNull(message, "message");
    Objects.requireNonNull(etlPath, "etlPath");
    Values.text(message, true, false);
    Values.path(etlPath);
    this.message = message;
    this.etlPath = etlPath;
  }

  /**
   * Copied finalization explanation; inspect explicitly because it may contain sensitive paths.
   * Returns the immutable component without native access. Values own defensive immutable copies;
   * byte-array inputs and outputs are cloned. Collections preserve order, reject null members and
   * are unmodifiable. No native resource is retained. Immutable values may be freely shared across
   * threads.
   *
   * @return the value described above
   */
  public String message() {
    return message;
  }

  /**
   * Retained trace file path; no automatic deletion is performed. Returns the immutable component
   * without native access. Values own defensive immutable copies; byte-array inputs and outputs are
   * cloned. Collections preserve order, reject null members and are unmodifiable. No native
   * resource is retained. Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public Path etlPath() {
    return etlPath;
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
    return other instanceof CaptureDenialsError that
        && Objects.equals(this.message, that.message)
        && Objects.equals(this.etlPath, that.etlPath);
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
    return Objects.hash(message, etlPath);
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
    return "CaptureDenialsError[redacted]";
  }
}
