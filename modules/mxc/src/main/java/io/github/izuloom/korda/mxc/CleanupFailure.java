package io.github.izuloom.korda.mxc;

import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * One cleanup failure; successful native deallocation and backend cleanup warnings remain
 * distinguishable. Validation: Non-null and immutable-value rules apply. Values own defensive
 * immutable copies; byte-array inputs and outputs are cloned. Collections preserve order, reject
 * null members and are unmodifiable. No native resource is retained. Immutable values may be freely
 * shared across threads.
 *
 * @param code Stable cleanup failure category. Returns the immutable component without native
 *     access.
 * @param message Sanitized SDK explanation without request/environment content. Returns the
 *     immutable component without native access.
 * @param nativeDetail Explicit copied native context, if available. Returns the immutable component
 *     without native access.
 */
public record CleanupFailure(
    ErrorCode code, String message, Optional<NativeErrorDetail> nativeDetail) {
  /**
   * Creates an immutable value. Non-null and immutable-value rules apply. Values own defensive
   * immutable copies; byte-array inputs and outputs are cloned. Collections preserve order, reject
   * null members and are unmodifiable. No native resource is retained. Immutable values may be
   * freely shared across threads.
   *
   * @param code Stable cleanup failure category.
   * @param message Sanitized SDK explanation without request/environment content.
   * @param nativeDetail Explicit copied native context, if available.
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
   *     violated
   */
  public CleanupFailure(ErrorCode code, String message, Optional<NativeErrorDetail> nativeDetail) {
    Objects.requireNonNull(code, "code");
    Objects.requireNonNull(message, "message");
    Objects.requireNonNull(nativeDetail, "nativeDetail");

    this.code = code;
    this.message = message;
    this.nativeDetail = nativeDetail;
  }

  /**
   * Stable cleanup failure category. Returns the immutable component without native access. Values
   * own defensive immutable copies; byte-array inputs and outputs are cloned. Collections preserve
   * order, reject null members and are unmodifiable. No native resource is retained. Immutable
   * values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public ErrorCode code() {
    return code;
  }

  /**
   * Sanitized SDK explanation without request/environment content. Returns the immutable component
   * without native access. Values own defensive immutable copies; byte-array inputs and outputs are
   * cloned. Collections preserve order, reject null members and are unmodifiable. No native
   * resource is retained. Immutable values may be freely shared across threads.
   *
   * @return the value described above
   */
  public String message() {
    return message;
  }

  /**
   * Explicit copied native context, if available. Returns the immutable component without native
   * access. Values own defensive immutable copies; byte-array inputs and outputs are cloned.
   * Collections preserve order, reject null members and are unmodifiable. No native resource is
   * retained. Immutable values may be freely shared across threads.
   *
   * @return the observed result described above
   */
  public Optional<NativeErrorDetail> nativeDetail() {
    return nativeDetail;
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
    return other instanceof CleanupFailure that
        && Objects.equals(this.code, that.code)
        && Objects.equals(this.message, that.message)
        && Objects.equals(this.nativeDetail, that.nativeDetail);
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
    return Objects.hash(code, message, nativeDetail);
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
    return "CleanupFailure[redacted]";
  }
}
