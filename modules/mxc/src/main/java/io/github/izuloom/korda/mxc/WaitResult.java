package io.github.izuloom.korda.mxc;

import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Terminal observation. A nonzero code is data, not an SDK exception. Validation: Retain the
 * supplied fields without inferring native timeout from a Java reason or inventing a POSIX signal
 * number. SDK publication follows the explicit native-timeout-first terminal-cause rule; standalone
 * value construction does not execute that state machine. Values own defensive immutable copies;
 * byte-array inputs and outputs are cloned. Collections preserve order, reject null members and are
 * unmodifiable. No native resource is retained. Immutable values may be freely shared across
 * threads.
 *
 * @param exitCode Exact signed native exit value, including native timeout/signal encoding; never
 *     invent an exit success. Returns the immutable component without native access.
 * @param timedOut Exact native timeout flag; an observer timeout never sets it. Returns the
 *     immutable component without native access.
 * @param reason For SDK-produced results: EXECUTION_TIMEOUT when the native flag is true; otherwise
 *     the first successfully issued owner-kill cause, or EXITED when native termination was
 *     observed first. Returns the immutable component without native access.
 */
public record WaitResult(int exitCode, boolean timedOut, TerminationReason reason) {
  /**
   * Creates an immutable value. Retain the supplied fields without inferring native timeout from a
   * Java reason or inventing a POSIX signal number. SDK publication follows the explicit
   * native-timeout-first terminal-cause rule; standalone value construction does not execute that
   * state machine. Values own defensive immutable copies; byte-array inputs and outputs are cloned.
   * Collections preserve order, reject null members and are unmodifiable. No native resource is
   * retained. Immutable values may be freely shared across threads.
   *
   * @param exitCode Exact signed native exit value, including native timeout/signal encoding; never
   *     invent an exit success.
   * @param timedOut Exact native timeout flag; an observer timeout never sets it.
   * @param reason For SDK-produced results: EXECUTION_TIMEOUT when the native flag is true;
   *     otherwise the first successfully issued owner-kill cause, or EXITED when native termination
   *     was observed first.
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
   *     violated
   */
  public WaitResult(int exitCode, boolean timedOut, TerminationReason reason) {
    Objects.requireNonNull(reason, "reason");

    this.exitCode = exitCode;
    this.timedOut = timedOut;
    this.reason = reason;
  }

  /**
   * Exact signed native exit value, including native timeout/signal encoding; never invent an exit
   * success. Returns the immutable component without native access. Values own defensive immutable
   * copies; byte-array inputs and outputs are cloned. Collections preserve order, reject null
   * members and are unmodifiable. No native resource is retained. Immutable values may be freely
   * shared across threads.
   *
   * @return the observed result described above
   */
  public int exitCode() {
    return exitCode;
  }

  /**
   * Exact native timeout flag; an observer timeout never sets it. Returns the immutable component
   * without native access. Values own defensive immutable copies; byte-array inputs and outputs are
   * cloned. Collections preserve order, reject null members and are unmodifiable. No native
   * resource is retained. Immutable values may be freely shared across threads.
   *
   * @return the value described above
   */
  public boolean timedOut() {
    return timedOut;
  }

  /**
   * For SDK-produced results: EXECUTION_TIMEOUT when the native flag is true; otherwise the first
   * successfully issued owner-kill cause, or EXITED when native termination was observed first.
   * Returns the immutable component without native access. Values own defensive immutable copies;
   * byte-array inputs and outputs are cloned. Collections preserve order, reject null members and
   * are unmodifiable. No native resource is retained. Immutable values may be freely shared across
   * threads.
   *
   * @return the observed result described above
   */
  public TerminationReason reason() {
    return reason;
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
    return other instanceof WaitResult that
        && this.exitCode == that.exitCode
        && this.timedOut == that.timedOut
        && Objects.equals(this.reason, that.reason);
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
    return Objects.hash(exitCode, timedOut, reason);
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
    return "WaitResult[redacted]";
  }

  /**
   * Returns true only when exitCode is zero, timedOut is false and reason is EXITED. This does not
   * certify isolation beyond the executed backend outcome or complete delivery through the upstream
   * PTY bridge. Values own defensive immutable copies; byte-array inputs and outputs are cloned.
   * Collections preserve order, reject null members and are unmodifiable. No native resource is
   * retained. Immutable values may be freely shared across threads.
   *
   * @return the value described above
   */
  public boolean succeeded() {
    return exitCode == 0 && !timedOut && reason == TerminationReason.EXITED;
  }
}
