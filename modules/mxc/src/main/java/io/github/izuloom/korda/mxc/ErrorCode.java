package io.github.izuloom.korda.mxc;

/**
 * Stable native and Java-layer failure categories; workload nonzero exit and observer
 * TimeoutException are separate. Instances are immutable.
 */
public enum ErrorCode {
  /**
   * Native status 1.
   */
  MALFORMED_REQUEST,
  /**
   * Native status 2; requested backend has no usable SDK route.
   */
  UNSUPPORTED_CONTAINMENT,
  /**
   * Native status 3; notably Bubblewrap/LXC generic lifecycle.
   */
  UNSUPPORTED_PHASE,
  /**
   * Native status 4.
   */
  BACKEND_UNAVAILABLE,
  /**
   * Native status 5.
   */
  MALFORMED_ID,
  /**
   * Native status 6.
   */
  STALE_ID,
  /**
   * Native status 7.
   */
  NOT_PROVISIONED,
  /**
   * Native status 8.
   */
  NOT_STARTED,
  /**
   * Native status 9.
   */
  ALREADY_STARTED,
  /**
   * Native status 10.
   */
  ALREADY_STOPPED,
  /**
   * Native status 11.
   */
  POLICY_VALIDATION,
  /**
   * Native status 12.
   */
  BACKEND_ERROR,
  /**
   * Native status 100; an adapter defect for valid Java inputs.
   */
  NATIVE_NULL_ARGUMENT,
  /**
   * Native status 101; an adapter defect for validated Java strings.
   */
  NATIVE_INVALID_UTF8,
  /**
   * Native status 102.
   */
  NATIVE_PANIC,
  /**
   * Native status 103.
   */
  CONSENT_PERSISTENCE,
  /**
   * The selected runtime/operation is outside Linux support.
   */
  UNSUPPORTED_PLATFORM,
  /**
   * The calling Java module lacks native-access permission.
   */
  NATIVE_ACCESS_DENIED,
  /**
   * No compatible verified runtime resource or override exists.
   */
  RUNTIME_NOT_FOUND,
  /**
   * ABI/version/runtimeId/checksum/ELF/dependency identity disagrees.
   */
  RUNTIME_MISMATCH,
  /**
   * The bounded process/queue/allocation budget cannot admit this work.
   */
  RESOURCE_LIMIT,
  /**
   * A client/process is closing or closed and rejects new work.
   */
  CLOSED,
  /**
   * An owned or observer operation was cancelled according to its contract.
   */
  CANCELLED,
  /**
   * FAIL capture limit was exceeded; partial output is available.
   */
  CAPTURE_LIMIT,
  /**
   * Post-exit output draining did not finish; partial output is available.
   */
  DRAIN_TIMEOUT,
  /**
   * Synchronous close exhausted its observation budget; cleanup remains observable.
   */
  CLEANUP_TIMEOUT,
  /**
   * A Java/native descriptor IO failure occurred.
   */
  IO_ERROR,
  /**
   * A violated private invariant or unknown native status failed closed.
   */
  INTERNAL_ERROR;
}
