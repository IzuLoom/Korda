package io.github.izuloom.korda.device;

/**
 * Policy authorization verdict returned by {@link DeviceAuthorizer}.
 *
 * <p>Only {@link #ALLOW} admits execution within live constraints. Both {@link #DENY} and
 * {@link #APPROVAL_REQUIRED} prohibit execution.
 */
public enum Verdict {
    /** Execution is permitted under live lease, grant, policy and revocation constraints. */
    ALLOW,
    /** Execution is denied without side effects. */
    DENY,
    /** Execution is paused pending explicit out-of-band approval before any effect. */
    APPROVAL_REQUIRED
}
