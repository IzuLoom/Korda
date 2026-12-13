package io.github.izuloom.korda.mxc;

/**
 * Explicit capture overflow policy; neither choice silently loses the truncation observation.
 * Instances are immutable.
 */
public enum CaptureOverflow {
  /**
   * Terminate the owned workload on the first over-limit byte and complete exceptionally with
   * retained partial bytes.
   */
  FAIL,
  /**
   * Keep the prefix, mark truncation, and continue draining/discarding overflow until completion.
   */
  TRUNCATE;
}
