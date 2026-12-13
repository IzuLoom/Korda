package io.github.izuloom.korda.mxc;

import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * A detached snapshot of the fields returned by the native error ABI. Diagnostic text can contain
 * sensitive request data. Inspect it before writing it to a log.
 *
 * @param status Exact nonzero C ABI status.
 * @param message Copied native message, preserving absent versus empty.
 * @param operation Copied native operation, preserving absent versus empty.
 * @param nativeCode Copied native status text, preserving absent versus empty.
 * @param remediation Copied native remediation, preserving absent versus empty.
 */
public record NativeErrorDetail(
    int status,
    Optional<String> message,
    Optional<String> operation,
    Optional<String> nativeCode,
    Optional<String> remediation) {
  /**
   * Creates the value from its supplied components.
   *
   * @param status Exact nonzero C ABI status.
   * @param message Copied native message, preserving absent versus empty.
   * @param operation Copied native operation, preserving absent versus empty.
   * @param nativeCode Copied native status text, preserving absent versus empty.
   * @param remediation Copied native remediation, preserving absent versus empty.
   * @throws NullPointerException if a required argument or collection entry is {@code null}
   */
  public NativeErrorDetail(
      int status,
      Optional<String> message,
      Optional<String> operation,
      Optional<String> nativeCode,
      Optional<String> remediation) {
    Objects.requireNonNull(message, "message");
    Objects.requireNonNull(operation, "operation");
    Objects.requireNonNull(nativeCode, "nativeCode");
    Objects.requireNonNull(remediation, "remediation");

    this.status = status;
    this.message = message;
    this.operation = operation;
    this.nativeCode = nativeCode;
    this.remediation = remediation;
  }

  /**
   * {@return exact nonzero C ABI status}
   */
  public int status() {
    return status;
  }

  /**
   * {@return copied native message, preserving absent versus empty}
   */
  public Optional<String> message() {
    return message;
  }

  /**
   * {@return copied native operation, preserving absent versus empty}
   */
  public Optional<String> operation() {
    return operation;
  }

  /**
   * {@return copied native status text, preserving absent versus empty}
   */
  public Optional<String> nativeCode() {
    return nativeCode;
  }

  /**
   * {@return copied native remediation, preserving absent versus empty}
   */
  public Optional<String> remediation() {
    return remediation;
  }

  /**
   * Compares this value to another for structural equality.
   *
   * @param other the object to compare, which may be {@code null}
   * @return {@code true} when the other object has the same value
   */
  public boolean equals(@Nullable Object other) {
    return other instanceof NativeErrorDetail that
        && this.status == that.status
        && Objects.equals(this.message, that.message)
        && Objects.equals(this.operation, that.operation)
        && Objects.equals(this.nativeCode, that.nativeCode)
        && Objects.equals(this.remediation, that.remediation);
  }

  /**
   * Computes the hash code from the components used by {@link #equals(Object)}.
   *
   * @return the structural hash code
   */
  public int hashCode() {
    return Objects.hash(status, message, operation, nativeCode, remediation);
  }

  /**
   * Returns a diagnostic label with the value's contents redacted.
   *
   * @return a diagnostic label with redacted contents
   */
  public String toString() {
    return "NativeErrorDetail[redacted]";
  }
}
