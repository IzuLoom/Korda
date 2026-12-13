package io.github.izuloom.korda.mxc;

import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Terminal observation. A nonzero code is data, not an SDK exception. Retain the supplied fields
 * without inferring native timeout from a Java reason or inventing a POSIX signal number. SDK
 * publication follows the explicit native-timeout-first terminal-cause rule; standalone value
 * construction does not execute that state machine. Instances are immutable.
 *
 * @param exitCode Exact signed native exit value, including native timeout/signal encoding; never
 *     invent an exit success.
 * @param timedOut Exact native timeout flag; an observer timeout never sets it.
 * @param reason For SDK-produced results: EXECUTION_TIMEOUT when the native flag is true; otherwise
 *     the first successfully issued owner-kill cause, or EXITED when native termination was
 *     observed first.
 */
public record WaitResult(int exitCode, boolean timedOut, TerminationReason reason) {
  /**
   * Retain the supplied fields without inferring native timeout from a Java reason or inventing a
   * POSIX signal number. SDK publication follows the explicit native-timeout-first terminal-cause
   * rule; standalone value construction does not execute that state machine.
   *
   * @param exitCode Exact signed native exit value, including native timeout/signal encoding; never
   *     invent an exit success.
   * @param timedOut Exact native timeout flag; an observer timeout never sets it.
   * @param reason For SDK-produced results: EXECUTION_TIMEOUT when the native flag is true;
   *     otherwise the first successfully issued owner-kill cause, or EXITED when native termination
   *     was observed first.
   * @throws NullPointerException if a required argument or collection entry is {@code null}
   */
  public WaitResult(int exitCode, boolean timedOut, TerminationReason reason) {
    Objects.requireNonNull(reason, "reason");

    this.exitCode = exitCode;
    this.timedOut = timedOut;
    this.reason = reason;
  }

  /**
   * {@return the signed native exit code, including any native timeout or signal encoding}
   */
  public int exitCode() {
    return exitCode;
  }

  /**
   * Indicates whether native execution timed out. An observation deadline leaves this flag
   * unchanged.
   *
   * @return {@code true} when native execution timed out
   */
  public boolean timedOut() {
    return timedOut;
  }

  /**
   * Identifies the recorded terminal reason. For SDK-produced results, native timeouts take
   * precedence. Otherwise the result records the first successfully issued termination cause, or
   * {@link TerminationReason#EXITED} when native exit was observed first.
   *
   * @return the recorded terminal reason
   */
  public TerminationReason reason() {
    return reason;
  }

  /**
   * Compares this value to another for structural equality.
   *
   * @param other the object to compare, which may be {@code null}
   * @return {@code true} when the other object has the same value
   */
  public boolean equals(@Nullable Object other) {
    return other instanceof WaitResult that
        && this.exitCode == that.exitCode
        && this.timedOut == that.timedOut
        && Objects.equals(this.reason, that.reason);
  }

  /**
   * Computes the hash code from the components used by {@link #equals(Object)}.
   *
   * @return the structural hash code
   */
  public int hashCode() {
    return Objects.hash(exitCode, timedOut, reason);
  }

  /**
   * Returns a diagnostic label with the value's contents redacted.
   *
   * @return a diagnostic label with redacted contents
   */
  public String toString() {
    return "WaitResult[redacted]";
  }

  /**
   * Returns true only when exitCode is zero, timedOut is false and reason is EXITED. This does not
   * certify isolation beyond the executed backend outcome or complete delivery through the upstream
   * PTY bridge.
   *
   * @return {@code true} for a zero exit with no timeout and the reason {@link
   *     TerminationReason#EXITED}
   */
  public boolean succeeded() {
    return exitCode == 0 && !timedOut && reason == TerminationReason.EXITED;
  }
}
