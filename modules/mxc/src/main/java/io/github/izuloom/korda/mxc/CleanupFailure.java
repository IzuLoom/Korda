package io.github.izuloom.korda.mxc;

import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * One cleanup failure; successful native deallocation and backend cleanup warnings remain
 * distinguishable. Instances are immutable.
 *
 * @param code Stable cleanup failure category.
 * @param message Sanitized SDK explanation without request/environment content.
 * @param nativeDetail Explicit copied native context, if available.
 */
public record CleanupFailure(
    ErrorCode code, String message, Optional<NativeErrorDetail> nativeDetail) {
  /**
   * Records a cleanup failure and its available native diagnostic.
   *
   * @param code Stable cleanup failure category.
   * @param message Sanitized SDK explanation without request/environment content.
   * @param nativeDetail Explicit copied native context, if available.
   * @throws NullPointerException if a required argument or collection entry is {@code null}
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
   * {@return stable cleanup failure category}
   */
  public ErrorCode code() {
    return code;
  }

  /**
   * {@return sanitized SDK explanation without request/environment content}
   */
  public String message() {
    return message;
  }

  /**
   * Explicit copied native context, if available.
   *
   * @return the copied native diagnostic, if available
   */
  public Optional<NativeErrorDetail> nativeDetail() {
    return nativeDetail;
  }

  /**
   * Compares this value to another for structural equality.
   *
   * @param other the object to compare, which may be {@code null}
   * @return {@code true} when the other object has the same value
   */
  public boolean equals(@Nullable Object other) {
    return other instanceof CleanupFailure that
        && Objects.equals(this.code, that.code)
        && Objects.equals(this.message, that.message)
        && Objects.equals(this.nativeDetail, that.nativeDetail);
  }

  /**
   * Computes the hash code from the components used by {@link #equals(Object)}.
   *
   * @return the structural hash code
   */
  public int hashCode() {
    return Objects.hash(code, message, nativeDetail);
  }

  /**
   * Returns a diagnostic label with the value's contents redacted.
   *
   * @return a diagnostic label with redacted contents
   */
  public String toString() {
    return "CleanupFailure[redacted]";
  }
}
