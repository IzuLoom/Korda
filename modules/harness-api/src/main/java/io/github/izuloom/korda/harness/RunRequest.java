package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;

/**
 * Immutable admission request submitted to {@link Runs#submit(RunRequest, CallContext)}.
 *
 * <p>Admission requires a present {@code expectedHead} matching {@code inputMessageId}. An absent
 * {@code contextId} requests a minimal context; a present {@code contextId} must reference an
 * authorized snapshot produced by compose, truncate, or compact (never a preview).
 *
 * @param sessionId owning session identifier
 * @param branchId target branch identifier
 * @param expectedHead expected branch head at admission for optimistic concurrency validation
 * @param inputMessageId committed input message identifier that must match {@code expectedHead}
 * @param agentVersion non-blank logical agent version identifier
 * @param modelSelection immutable model selection bound for the duration of this run
 * @param contextPolicy context sizing and compaction policy
 * @param allowedTools immutable set of tool keys permitted for this run
 * @param toolTarget optional host-bound execution target reference
 * @param workspace optional host-bound workspace binding
 * @param limits positive resource and timeout limits
 * @param deadline UTC deadline instant; the earliest of deadline and limits timeout applies
 * @param contextId optional pre-composed authorized context snapshot identifier
 */
public record RunRequest(
        SessionId sessionId,
        BranchId branchId,
        Head expectedHead,
        MessageId inputMessageId,
        String agentVersion,
        ModelSelection modelSelection,
        ContextPolicy contextPolicy,
        Set<ToolKey> allowedTools,
        Optional<ToolTarget> toolTarget,
        Optional<WorkspaceBinding> workspace,
        RunLimits limits,
        Instant deadline,
        Optional<SnapshotId> contextId) {
    /**
     * Validates non-null components, non-blank {@code agentVersion}, and defensively copies {@code allowedTools}.
     *
     * @throws NullPointerException if any component or element of {@code allowedTools} is null
     * @throws IllegalArgumentException if {@code agentVersion} is blank or invalid UTF-8
     */
    public RunRequest {
        Validation.requireNonNull(sessionId, "sessionId");
        Validation.requireNonNull(branchId, "branchId");
        Validation.requireNonNull(expectedHead, "expectedHead");
        Validation.requireNonNull(inputMessageId, "inputMessageId");
        Validation.requireNonBlank(agentVersion, "agentVersion");
        Validation.requireNonNull(modelSelection, "modelSelection");
        Validation.requireNonNull(contextPolicy, "contextPolicy");
        allowedTools = Validation.copySet(allowedTools, "allowedTools");
        Validation.requireOptional(toolTarget, "toolTarget");
        Validation.requireOptional(workspace, "workspace");
        Validation.requireNonNull(limits, "limits");
        Validation.requireNonNull(deadline, "deadline");
        Validation.requireOptional(contextId, "contextId");
    }
}
