package io.github.izuloom.korda.mxc;

/**
 * Java terminal-cause observation accompanying the native exit code and timeout bit. Later drain
 * timeout is a separate failure and never rewrites this published outcome. Instances are immutable.
 */
public enum TerminationReason {
  /**
   * Observed native termination before an owner-issued kill, including nonzero exit or backend
   * signal encoding.
   */
  EXITED,
  /**
   * The native timeout marker is true; this reason takes precedence over competing Java kill
   * requests.
   */
  EXECUTION_TIMEOUT,
  /**
   * Owned run/capture cancellation was the first cause for which the control owner successfully
   * issued kill.
   */
  CANCELLED,
  /**
   * Explicit termination was the first cause for which the control owner successfully issued kill.
   */
  TERMINATED,
  /**
   * Client/process close was the first cause for which the control owner successfully issued kill.
   */
  CLIENT_CLOSED,
  /**
   * FAIL capture overflow was the first cause for which the control owner successfully issued kill.
   */
  CAPTURE_LIMIT;
}
