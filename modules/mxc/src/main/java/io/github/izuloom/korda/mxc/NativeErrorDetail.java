package io.github.izuloom.korda.mxc;

import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * All C ABI diagnostic fields; there is deliberately no fabricated Rust details field. Validation:
 * Non-null and immutable-value rules apply. Native diagnostic text is copied before release.
 * Exception values never retain pointers, arenas or borrowed native strings. A cleanup exception
 * may retain an observer-only cleanup stage. Stored SDK fields are immutable; inherited Throwable
 * mutation methods retain their JDK contracts.
 *
 * @param status Exact nonzero C ABI status. Returns the immutable component without native access.
 * @param message Copied native message, preserving absent versus empty. Returns the immutable
 *     component without native access.
 * @param operation Copied native operation, preserving absent versus empty. Returns the immutable
 *     component without native access.
 * @param nativeCode Copied native status text, preserving absent versus empty. Returns the
 *     immutable component without native access.
 * @param remediation Copied native remediation, preserving absent versus empty. Returns the
 *     immutable component without native access.
 */
public record NativeErrorDetail(
    int status,
    Optional<String> message,
    Optional<String> operation,
    Optional<String> nativeCode,
    Optional<String> remediation) {
  /**
   * Creates an immutable value. Non-null and immutable-value rules apply. Native diagnostic text is
   * copied before release. Exception values never retain pointers, arenas or borrowed native
   * strings. A cleanup exception may retain an observer-only cleanup stage. Stored SDK fields are
   * immutable; inherited Throwable mutation methods retain their JDK contracts.
   *
   * @param status Exact nonzero C ABI status.
   * @param message Copied native message, preserving absent versus empty.
   * @param operation Copied native operation, preserving absent versus empty.
   * @param nativeCode Copied native status text, preserving absent versus empty.
   * @param remediation Copied native remediation, preserving absent versus empty.
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
   *     violated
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
   * Exact nonzero C ABI status. Returns the immutable component without native access. Native
   * diagnostic text is copied before release. Exception values never retain pointers, arenas or
   * borrowed native strings. A cleanup exception may retain an observer-only cleanup stage. Stored
   * SDK fields are immutable; inherited Throwable mutation methods retain their JDK contracts.
   *
   * @return the observed result described above
   */
  public int status() {
    return status;
  }

  /**
   * Copied native message, preserving absent versus empty. Returns the immutable component without
   * native access. Native diagnostic text is copied before release. Exception values never retain
   * pointers, arenas or borrowed native strings. A cleanup exception may retain an observer-only
   * cleanup stage. Stored SDK fields are immutable; inherited Throwable mutation methods retain
   * their JDK contracts.
   *
   * @return the observed result described above
   */
  public Optional<String> message() {
    return message;
  }

  /**
   * Copied native operation, preserving absent versus empty. Returns the immutable component
   * without native access. Native diagnostic text is copied before release. Exception values never
   * retain pointers, arenas or borrowed native strings. A cleanup exception may retain an
   * observer-only cleanup stage. Stored SDK fields are immutable; inherited Throwable mutation
   * methods retain their JDK contracts.
   *
   * @return the observed result described above
   */
  public Optional<String> operation() {
    return operation;
  }

  /**
   * Copied native status text, preserving absent versus empty. Returns the immutable component
   * without native access. Native diagnostic text is copied before release. Exception values never
   * retain pointers, arenas or borrowed native strings. A cleanup exception may retain an
   * observer-only cleanup stage. Stored SDK fields are immutable; inherited Throwable mutation
   * methods retain their JDK contracts.
   *
   * @return the observed result described above
   */
  public Optional<String> nativeCode() {
    return nativeCode;
  }

  /**
   * Copied native remediation, preserving absent versus empty. Returns the immutable component
   * without native access. Native diagnostic text is copied before release. Exception values never
   * retain pointers, arenas or borrowed native strings. A cleanup exception may retain an
   * observer-only cleanup stage. Stored SDK fields are immutable; inherited Throwable mutation
   * methods retain their JDK contracts.
   *
   * @return the observed result described above
   */
  public Optional<String> remediation() {
    return remediation;
  }

  /**
   * Uses structural value equality; arrays compare by content. Null and another type compare false.
   * Native diagnostic text is copied before release. Exception values never retain pointers, arenas
   * or borrowed native strings. A cleanup exception may retain an observer-only cleanup stage.
   * Stored SDK fields are immutable; inherited Throwable mutation methods retain their JDK
   * contracts.
   *
   * @param other Compared object, including null.
   * @return the value described above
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
   * Returns the structural hash corresponding to equals, using array content where applicable.
   * Native diagnostic text is copied before release. Exception values never retain pointers, arenas
   * or borrowed native strings. A cleanup exception may retain an observer-only cleanup stage.
   * Stored SDK fields are immutable; inherited Throwable mutation methods retain their JDK
   * contracts.
   *
   * @return the observed result described above
   */
  public int hashCode() {
    return Objects.hash(status, message, operation, nativeCode, remediation);
  }

  /**
   * Returns a diagnostic type/shape summary without environment values, input/output bytes, JSON
   * contents or raw native messages. Native diagnostic text is copied before release. Exception
   * values never retain pointers, arenas or borrowed native strings. A cleanup exception may retain
   * an observer-only cleanup stage. Stored SDK fields are immutable; inherited Throwable mutation
   * methods retain their JDK contracts.
   *
   * @return the value described above
   */
  public String toString() {
    return "NativeErrorDetail[redacted]";
  }
}
