package io.github.izuloom.korda.sandbox;

import io.github.izuloom.korda.workspace.TargetRef;
import io.github.izuloom.korda.workspace.WorkspaceLease;
import java.time.Instant;
import java.util.Optional;

/**
 * Trusted synchronous host-control SPI executed on the provider's I/O executor.
 *
 * <p>Operations act strictly on verified host group identities (never bare PIDs), enforce idempotency
 * for matching entries, and reject mismatched owners.
 */
public interface HostControls {

    /**
     * Probes host isolation controls and validates actual target policy.
     *
     * @param target concrete host target
     * @param spec optional sandbox specification; empty performs advisory discovery
     * @return fresh observed {@link CapabilityReport}
     */
    CapabilityReport verify(TargetRef target, Optional<SandboxSpec> spec);

    /**
     * Durably reserves a host-managed process group and lifecycle fence keyed by sandbox {@code id}.
     *
     * @param id opaque sandbox lease identifier (also used as pre-reserve key)
     * @param spec approved sandbox specification
     * @param expiry hard UTC millisecond expiration deadline
     * @return unique verified host group identity
     */
    String reserve(String id, SandboxSpec spec, Instant expiry);

    /**
     * Rechecks caller authority, workspace mapping, grants, expiry, tool identity, and live host
     * controls. Any exception denies admission.
     *
     * @param spec sandbox specification under verification
     * @param lease active workspace lease
     * @return {@code true} iff every authority and control check passes
     */
    boolean authorize(SandboxSpec spec, WorkspaceLease lease);

    /**
     * Queries whether the verified host group bound to {@code entry} contains zero live members.
     *
     * @param entry claimed or owned lease entry
     * @return {@code true} iff emptiness is positively proven for the matched group identity
     */
    boolean empty(LeaseEntry entry);

    /**
     * Terminates all members of the verified host group bound to {@code entry} idempotently.
     *
     * @param entry claimed or owned lease entry
     */
    void terminate(LeaseEntry entry);

    /**
     * Revokes credentials and releases the owned host group bound to {@code entry} idempotently.
     *
     * @param entry claimed or owned lease entry
     */
    void revoke(LeaseEntry entry);

    /**
     * Durably isolates the reservation bound to {@code entry} with a stable sanitized reason so it
     * remains unavailable across restarts even if the primary journal is full.
     *
     * @param entry affected lease entry
     * @param reason stable sanitized quarantine reason code
     */
    void quarantine(LeaseEntry entry, String reason);
}
