package io.github.izuloom.korda.sandbox;

import io.github.izuloom.korda.workspace.TargetRef;
import io.github.izuloom.korda.workspace.WorkspaceLease;
import java.util.concurrent.CompletionStage;

/**
 * Authenticated host-bound sandbox provider capable of probing target capabilities, issuing
 * short-lived admission tickets, creating durable leases, and closing owned resources.
 *
 * <p>Implementations execute host callbacks outside state locks and report I/O or policy failures
 * via sanitized {@link SandboxException} stage completions.
 */
public interface SandboxProvider extends AutoCloseable {

    /**
     * Probes the target host using the actual execution identity and returns fresh capability
     * evidence.
     *
     * @param target concrete host, runtime, and instance target
     * @return stage completing with the observed {@link CapabilityReport}
     */
    CompletionStage<CapabilityReport> probe(TargetRef target);

    /**
     * Rechecks workspace validity, host authority, and live capabilities before issuing either a
     * short-lived single-use registry ticket or an unsigned denial.
     *
     * @param spec requested sandbox specification
     * @param lease active workspace lease authorizing storage access
     * @return stage completing with a {@link PolicyDecision}
     */
    CompletionStage<PolicyDecision> evaluate(SandboxSpec spec, WorkspaceLease lease);

    /**
     * Consumes one live provider-issued {@link PolicyDecision} ticket and durably reserves a
     * sandbox lease and host group.
     *
     * @param spec sandbox specification matching {@code decision}
     * @param decision live provider-issued decision ticket
     * @return stage completing with the created {@link SandboxLease}
     */
    CompletionStage<SandboxLease> create(SandboxSpec spec, PolicyDecision decision);

    /**
     * Seals new admissions, awaits in-flight compensation and owned leases, and closes owned
     * runtime clients idempotently.
     *
     * @return stage completing when shutdown and drain finish
     */
    CompletionStage<Void> closeAsync();

    /**
     * Synchronously observes {@link #closeAsync()} on an administrative thread.
     */
    @Override
    void close();
}
