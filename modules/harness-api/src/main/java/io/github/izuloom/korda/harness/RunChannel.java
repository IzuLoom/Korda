package io.github.izuloom.korda.harness;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletionStage;
import java.util.function.Function;

/**
 * Serialized, trusted per-run execution channel supplied exclusively to an {@link AgentDriver}.
 *
 * <p>End users, tool handlers, and stream observers never obtain a {@code RunChannel}. Stages complete
 * only after the corresponding durable state transition is committed. Snapshot-bound reads
 * ({@link #history()}, {@link #skillText(SkillSelection)}, {@link #memory(MemoryId)}) revalidate
 * authorization and cannot expose excluded components. Every active channel must be closed via
 * {@link #finish(Optional, Optional)}, {@link #suspend(CheckpointId, String)}, or an exceptional driver stage.
 */
public interface RunChannel {
    /**
     * Returns the durable identifier of the active run bound to this channel.
     *
     * @return the active run identifier
     */
    RunId id();

    /**
     * Returns the immutable admission request for this run.
     *
     * @return the originating run request
     */
    RunRequest request();

    /**
     * Returns the authenticated call context bound to this run.
     *
     * @return the run's authenticated caller context
     */
    CallContext caller();

    /**
     * Returns the frozen authorized context snapshot bound to this run.
     *
     * @return the bound context snapshot
     */
    ContextSnapshot context();

    /**
     * Loads the authorized committed message history included in the bound snapshot, with current input last once.
     *
     * @return stage completing with the immutable ordered message history, or failing with {@link HarnessException}
     */
    CompletionStage<List<Message>> history();

    /**
     * Loads the activated instruction text for a skill included in the bound context snapshot.
     *
     * @param selection exact immutable skill selection included in the snapshot
     * @return stage completing with the verified skill instructions, or failing with {@link HarnessException}
     */
    CompletionStage<String> skillText(SkillSelection selection);

    /**
     * Loads a memory record included in the bound context snapshot after revalidating authorization.
     *
     * @param id memory identifier included in the snapshot
     * @return stage completing with the authorized {@link Memory}, or failing with {@link HarnessException}
     */
    CompletionStage<Memory> memory(MemoryId id);

    /**
     * Returns the currently checked, valid exclusive writer {@link Lease} fencing mutations for this run.
     *
     * @return stage completing with the active writer lease, or failing if ownership has been lost
     */
    CompletionStage<Lease> writer();

    /**
     * Returns a stage that completes once asynchronous cancellation has been requested for this run.
     *
     * @return completion stage signaled when cancellation occurs
     */
    CompletionStage<Void> cancelled();

    /**
     * Reserves a durable {@link ModelCallId} within run limits before dispatching a model request.
     *
     * @param agent non-blank logical agent identifier initiating the model call
     * @param model exact model reference to invoke
     * @param requestDigest lowercase SHA-256 hex digest of the canonical model request
     * @return stage completing with the reserved {@link ModelCallId}, or failing with {@link HarnessException}
     */
    CompletionStage<ModelCallId> reserveModel(String agent, ModelRef model, String requestDigest);

    /**
     * Atomically projects deterministic run events into the durable run stream under an idempotent mutation key.
     *
     * @param sessionRef non-blank driver session reference
     * @param eventId non-blank idempotent source event identifier
     * @param digest lowercase SHA-256 hex digest of the source event payload
     * @param sourceSeq nonnegative monotonic driver source sequence number
     * @param events deterministic detached factories producing {@link RunEvent} instances from assigned headers
     * @return stage completing with the store {@link Commit}, or failing with {@link HarnessException}
     */
    CompletionStage<Commit> project(
            String sessionRef,
            String eventId,
            String digest,
            long sourceSeq,
            List<Function<EventHeader, RunEvent>> events);

    /**
     * Validates, prepares, and records durable intent and any approval gate for a proposed tool call.
     *
     * @param call typed tool call to prepare without dispatching side effects
     * @return stage completing with a {@link ToolGate} indicating approval, completion, or readiness to invoke
     */
    CompletionStage<ToolGate> prepare(ToolCall<?> call);

    /**
     * Correlates an adapter-side invocation and confirmation identifier with a prepared tool call.
     *
     * @param id prepared tool call identifier
     * @param invocationId non-blank adapter invocation identifier
     * @param confirmationId non-blank adapter confirmation identifier
     * @return stage completing when the correlation is durably recorded
     */
    CompletionStage<Void> correlate(ToolCallId id, String invocationId, String confirmationId);

    /**
     * Awaits and returns the durable {@link DecisionReceipt} for a pending approval gate.
     *
     * @param id approval identifier returned by {@link #prepare(ToolCall)}
     * @return stage completing with the durable {@link DecisionReceipt}, or failing on cancellation or error
     */
    CompletionStage<DecisionReceipt> decision(ApprovalId id);

    /**
     * Consumes any required approval grant and dispatches a prepared tool call through its paired handler.
     *
     * @param id prepared tool call identifier ready for dispatch
     * @return stage completing with the bounded {@link ToolResult}, or failing with {@link HarnessException}
     */
    CompletionStage<ToolResult<?>> invoke(ToolCallId id);

    /**
     * Transitions the run cleanly to {@link RunState#SUSPENDED} at a durable checkpoint boundary and closes the channel.
     *
     * @param checkpoint durable checkpoint identifier capturing the suspension boundary
     * @param reason non-blank safe diagnostic reason for suspension
     * @return stage completing once suspension is durably committed
     */
    CompletionStage<Void> suspend(CheckpointId checkpoint, String reason);

    /**
     * Commits the terminal run outcome (optional assistant output or failure problem) and closes the channel.
     *
     * @param output optional final assistant message draft to commit on completion
     * @param failure optional safe {@link Problem} describing run failure
     * @return stage completing once the terminal transition is durably committed
     */
    CompletionStage<Void> finish(Optional<MessageDraft> output, Optional<Problem> failure);
}
