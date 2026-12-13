package io.github.izuloom.korda.mxc;

/**
 * Explicit process stdio selection; PTY is a separate operation. Instances are immutable.
 */
public enum StdioMode {
  /**
   * Create independently owned pipe endpoints managed by the bounded pump.
   */
  PIPE,
  /**
   * Inherit host stdio; Bubblewrap supports this, while the pinned LXC route rejects it.
   */
  INHERIT;
}
