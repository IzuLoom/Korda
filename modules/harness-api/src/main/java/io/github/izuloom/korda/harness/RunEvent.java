package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import io.github.izuloom.korda.harness.usage.UsageEvent;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Sealed algebra of immutable run lifecycle, streaming, tool, approval, usage, and telemetry events.
 *
 * <p>Each nested record is a {@code public final} subtype whose v1 wire kind equals its simple class name.
 * Durable sequence numbers start at {@code 1} per run. {@link StreamGap} is synthetic, carries the last
 * delivered sequence, and never enters durable replay. Raw streamed text in {@link TextDelta} is redacted
 * from {@link Object#toString()}.
 */
public sealed interface RunEvent permits
        RunEvent.RunAccepted,
        RunEvent.RunStateChanged,
        RunEvent.RunSuspended,
        RunEvent.RunFinished,
        RunEvent.MessageStarted,
        RunEvent.TextDelta,
        RunEvent.PartReplaced,
        RunEvent.MessageCommitted,
        RunEvent.ContextPrepared,
        RunEvent.ContextCompacted,
        RunEvent.RetrievalCompleted,
        RunEvent.ModelCallStarted,
        RunEvent.UsageEstimated,
        RunEvent.UsageConfirmed,
        RunEvent.UsageCorrected,
        RunEvent.ToolRequested,
        RunEvent.ApprovalPending,
        RunEvent.ApprovalDecided,
        RunEvent.ToolStarted,
        RunEvent.ToolFinished,
        RunEvent.ExecutionChanged,
        RunEvent.OutputAvailable,
        RunEvent.ArtifactPublished,
        RunEvent.CheckpointSaved,
        RunEvent.RetryScheduled,
        RunEvent.StreamGap,
        RunEvent.FailureReported {

    /**
     * Returns the common envelope header carrying schema version, stream identity, sequence, timestamp, and cursor.
     *
     * @return immutable event header
     */
    EventHeader header();

    /**
     * Durable event recording that a run request was accepted and reserved a branch head.
     *
     * @param header common event envelope header
     * @param sessionId owning session identifier
     * @param branchId target branch identifier
     * @param revision nonnegative run revision committed on acceptance
     */
    record RunAccepted(EventHeader header, SessionId sessionId, BranchId branchId, long revision) implements RunEvent {
        /**
         * Validates non-null components and nonnegative {@code revision}.
         *
         * @throws NullPointerException if {@code header}, {@code sessionId}, or {@code branchId} is null
         * @throws IllegalArgumentException if {@code revision} is negative
         */
        public RunAccepted {
            Validation.requireNonNull(header, "header");
            Validation.requireNonNull(sessionId, "sessionId");
            Validation.requireNonNull(branchId, "branchId");
            Validation.requireNonNegative(revision, "revision");
        }
    }

    /**
     * Durable event recording a state machine transition on a run.
     *
     * @param header common event envelope header
     * @param previous prior run state before the transition
     * @param current new run state after the transition
     * @param revision nonnegative run revision committed by this transition
     */
    record RunStateChanged(EventHeader header, RunState previous, RunState current, long revision) implements RunEvent {
        /**
         * Validates non-null components and nonnegative {@code revision}.
         *
         * @throws NullPointerException if {@code header}, {@code previous}, or {@code current} is null
         * @throws IllegalArgumentException if {@code revision} is negative
         */
        public RunStateChanged {
            Validation.requireNonNull(header, "header");
            Validation.requireNonNull(previous, "previous");
            Validation.requireNonNull(current, "current");
            Validation.requireNonNegative(revision, "revision");
        }
    }

    /**
     * Durable event recording that a run suspended cleanly at a checkpoint boundary.
     *
     * @param header common event envelope header
     * @param checkpointId durable checkpoint identifier saved for resumption
     * @param reason non-blank safe diagnostic explanation for suspension
     */
    record RunSuspended(EventHeader header, CheckpointId checkpointId, String reason) implements RunEvent {
        /**
         * Validates non-null components and non-blank {@code reason}.
         *
         * @throws NullPointerException if any component is null
         * @throws IllegalArgumentException if {@code reason} is blank or invalid UTF-8
         */
        public RunSuspended {
            Validation.requireNonNull(header, "header");
            Validation.requireNonNull(checkpointId, "checkpointId");
            Validation.requireNonBlank(reason, "reason");
        }
    }

    /**
     * Durable terminal event carrying the final {@link RunSnapshot} of a completed, failed, or cancelled run.
     *
     * @param header common event envelope header
     * @param snapshot terminal run snapshot
     */
    record RunFinished(EventHeader header, RunSnapshot snapshot) implements RunEvent {
        /**
         * Validates non-null {@code header} and {@code snapshot}.
         *
         * @throws NullPointerException if {@code header} or {@code snapshot} is null
         */
        public RunFinished {
            Validation.requireNonNull(header, "header");
            Validation.requireNonNull(snapshot, "snapshot");
        }
    }

    /**
     * Event announcing the start of a streamed draft assistant message.
     *
     * @param header common event envelope header
     * @param messageId identifier assigned to the draft message
     * @param revision nonnegative draft revision
     */
    record MessageStarted(EventHeader header, MessageId messageId, long revision) implements RunEvent {
        /**
         * Validates non-null components and nonnegative {@code revision}.
         *
         * @throws NullPointerException if {@code header} or {@code messageId} is null
         * @throws IllegalArgumentException if {@code revision} is negative
         */
        public MessageStarted {
            Validation.requireNonNull(header, "header");
            Validation.requireNonNull(messageId, "messageId");
            Validation.requireNonNegative(revision, "revision");
        }
    }

    /**
     * Streaming text delta appended to a draft message part at a Unicode scalar offset.
     *
     * <p>The raw {@code text} payload is redacted from {@link #toString()}.
     *
     * @param header common event envelope header
     * @param messageId draft message identifier
     * @param partId non-blank message-scoped part identifier
     * @param offset nonnegative Unicode scalar offset where {@code text} begins
     * @param revision nonnegative draft revision
     * @param text valid UTF-8 streamed text delta, redacted in {@link #toString()}
     */
    record TextDelta(
            EventHeader header,
            MessageId messageId,
            String partId,
            long offset,
            long revision,
            String text) implements RunEvent {
        /**
         * Validates non-null components, non-blank {@code partId}, nonnegative {@code offset} and {@code revision},
         * and valid UTF-8 {@code text}.
         *
         * @throws NullPointerException if any reference component is null
         * @throws IllegalArgumentException if {@code partId} is blank, {@code offset} or {@code revision} is negative,
         *         or {@code text} contains unpaired surrogates
         */
        public TextDelta {
            Validation.requireNonNull(header, "header");
            Validation.requireNonNull(messageId, "messageId");
            Validation.requireNonBlank(partId, "partId");
            Validation.requireNonNegative(offset, "offset");
            Validation.requireNonNegative(revision, "revision");
            Validation.requireUtf8(text, "text");
        }

        /**
         * Returns a diagnostic string with the streamed text payload redacted.
         *
         * @return safe string representation omitting raw delta text
         */
        @Override
        public final String toString() {
            return "TextDelta[header=" + header
                    + ", messageId=" + messageId
                    + ", partId=" + partId
                    + ", offset=" + offset
                    + ", revision=" + revision
                    + ", text=<redacted>]";
        }
    }

    /**
     * Event superseding a draft message part with a replacement {@link Part}.
     *
     * @param header common event envelope header
     * @param messageId draft message identifier
     * @param part replacement content part
     * @param revision nonnegative draft revision
     */
    record PartReplaced(EventHeader header, MessageId messageId, Part part, long revision) implements RunEvent {
        /**
         * Validates non-null components and nonnegative {@code revision}.
         *
         * @throws NullPointerException if {@code header}, {@code messageId}, or {@code part} is null
         * @throws IllegalArgumentException if {@code revision} is negative
         */
        public PartReplaced {
            Validation.requireNonNull(header, "header");
            Validation.requireNonNull(messageId, "messageId");
            Validation.requireNonNull(part, "part");
            Validation.requireNonNegative(revision, "revision");
        }
    }

    /**
     * Durable event recording that a final immutable {@link Message} was committed to the branch.
     *
     * @param header common event envelope header
     * @param message committed immutable message superseding any prior draft deltas
     */
    record MessageCommitted(EventHeader header, Message message) implements RunEvent {
        /**
         * Validates non-null {@code header} and {@code message}.
         *
         * @throws NullPointerException if {@code header} or {@code message} is null
         */
        public MessageCommitted {
            Validation.requireNonNull(header, "header");
            Validation.requireNonNull(message, "message");
        }
    }

    /**
     * Durable event recording that an authorized context snapshot was prepared for execution.
     *
     * @param header common event envelope header
     * @param snapshotId prepared context snapshot identifier
     * @param requestDigest lowercase 64-character SHA-256 hex digest of the prepared request
     */
    record ContextPrepared(EventHeader header, SnapshotId snapshotId, String requestDigest) implements RunEvent {
        /**
         * Validates non-null components and lowercase SHA-256 {@code requestDigest}.
         *
         * @throws NullPointerException if any component is null
         * @throws IllegalArgumentException if {@code requestDigest} is not valid SHA-256 hex
         */
        public ContextPrepared {
            Validation.requireNonNull(header, "header");
            Validation.requireNonNull(snapshotId, "snapshotId");
            Validation.requireSha256(requestDigest, "requestDigest");
        }
    }

    /**
     * Durable event recording that a context snapshot was compacted via a metered model call.
     *
     * @param header common event envelope header
     * @param before snapshot identifier prior to compaction
     * @param after snapshot identifier produced by compaction
     * @param modelCallId metered model call identifier that performed compaction
     */
    record ContextCompacted(
            EventHeader header,
            SnapshotId before,
            SnapshotId after,
            ModelCallId modelCallId) implements RunEvent {
        /**
         * Validates that all components are non-null.
         *
         * @throws NullPointerException if any component is null
         */
        public ContextCompacted {
            Validation.requireNonNull(header, "header");
            Validation.requireNonNull(before, "before");
            Validation.requireNonNull(after, "after");
            Validation.requireNonNull(modelCallId, "modelCallId");
        }
    }

    /**
     * Durable event reporting grounded citations and any unavailable sources from a retrieval step.
     *
     * @param header common event envelope header
     * @param citations immutable list of authorized source citations selected during retrieval
     * @param unavailable immutable map from unavailable sources to safe {@link Problem} details
     */
    record RetrievalCompleted(
            EventHeader header,
            List<Citation> citations,
            Map<SourceRef, Problem> unavailable) implements RunEvent {
        /**
         * Validates non-null {@code header} and defensively copies {@code citations} and {@code unavailable}.
         *
         * @throws NullPointerException if {@code header}, {@code citations}, {@code unavailable}, or any entry is null
         */
        public RetrievalCompleted {
            Validation.requireNonNull(header, "header");
            citations = Validation.copyList(citations, "citations");
            unavailable = Validation.copyMap(unavailable, "unavailable");
        }
    }

    /**
     * Durable event recording the start of a reserved model call within the run.
     *
     * @param header common event envelope header
     * @param modelCallId durable model call identifier
     * @param agentId non-blank logical agent identifier initiating the call
     * @param model exact model reference targeted by the call
     */
    record ModelCallStarted(
            EventHeader header,
            ModelCallId modelCallId,
            String agentId,
            ModelRef model) implements RunEvent {
        /**
         * Validates non-null components and non-blank {@code agentId}.
         *
         * @throws NullPointerException if any component is null
         * @throws IllegalArgumentException if {@code agentId} is blank or invalid UTF-8
         */
        public ModelCallStarted {
            Validation.requireNonNull(header, "header");
            Validation.requireNonNull(modelCallId, "modelCallId");
            Validation.requireNonBlank(agentId, "agentId");
            Validation.requireNonNull(model, "model");
        }
    }

    /**
     * Event wrapping an estimated usage fact projected into the run stream.
     *
     * @param header common event envelope header
     * @param fact estimated usage event fact
     */
    record UsageEstimated(EventHeader header, UsageEvent fact) implements RunEvent {
        /**
         * Validates non-null {@code header} and {@code fact}.
         *
         * @throws NullPointerException if {@code header} or {@code fact} is null
         */
        public UsageEstimated {
            Validation.requireNonNull(header, "header");
            Validation.requireNonNull(fact, "fact");
        }
    }

    /**
     * Event wrapping an authoritatively confirmed usage fact projected into the run stream.
     *
     * @param header common event envelope header
     * @param fact confirmed usage event fact
     */
    record UsageConfirmed(EventHeader header, UsageEvent fact) implements RunEvent {
        /**
         * Validates non-null {@code header} and {@code fact}.
         *
         * @throws NullPointerException if {@code header} or {@code fact} is null
         */
        public UsageConfirmed {
            Validation.requireNonNull(header, "header");
            Validation.requireNonNull(fact, "fact");
        }
    }

    /**
     * Event wrapping a usage correction fact projected into the run stream.
     *
     * @param header common event envelope header
     * @param fact corrected usage event fact
     */
    record UsageCorrected(EventHeader header, UsageEvent fact) implements RunEvent {
        /**
         * Validates non-null {@code header} and {@code fact}.
         *
         * @throws NullPointerException if {@code header} or {@code fact} is null
         */
        public UsageCorrected {
            Validation.requireNonNull(header, "header");
            Validation.requireNonNull(fact, "fact");
        }
    }

    /**
     * Durable event recording that a model requested a tool invocation with canonical argument digest.
     *
     * @param header common event envelope header
     * @param toolCallId durable tool call identifier
     * @param tool registered tool key requested
     * @param argumentsDigest lowercase 64-character SHA-256 hex digest of canonical tool arguments
     */
    record ToolRequested(
            EventHeader header,
            ToolCallId toolCallId,
            ToolKey tool,
            String argumentsDigest) implements RunEvent {
        /**
         * Validates non-null components and lowercase SHA-256 {@code argumentsDigest}.
         *
         * @throws NullPointerException if any component is null
         * @throws IllegalArgumentException if {@code argumentsDigest} is not valid SHA-256 hex
         */
        public ToolRequested {
            Validation.requireNonNull(header, "header");
            Validation.requireNonNull(toolCallId, "toolCallId");
            Validation.requireNonNull(tool, "tool");
            Validation.requireSha256(argumentsDigest, "argumentsDigest");
        }
    }

    /**
     * Durable event notifying observers that a tool call is awaiting human or policy approval.
     *
     * @param header common event envelope header
     * @param approval snapshot view of the pending approval request
     */
    record ApprovalPending(EventHeader header, ApprovalView approval) implements RunEvent {
        /**
         * Validates non-null {@code header} and {@code approval}.
         *
         * @throws NullPointerException if {@code header} or {@code approval} is null
         */
        public ApprovalPending {
            Validation.requireNonNull(header, "header");
            Validation.requireNonNull(approval, "approval");
        }
    }

    /**
     * Durable event recording an approval grant, denial, revocation, or expiration receipt.
     *
     * @param header common event envelope header
     * @param decision durable approval decision receipt
     */
    record ApprovalDecided(EventHeader header, DecisionReceipt decision) implements RunEvent {
        /**
         * Validates non-null {@code header} and {@code decision}.
         *
         * @throws NullPointerException if {@code header} or {@code decision} is null
         */
        public ApprovalDecided {
            Validation.requireNonNull(header, "header");
            Validation.requireNonNull(decision, "decision");
        }
    }

    /**
     * Durable intent event committed before dispatching a tool call to its handler.
     *
     * @param header common event envelope header
     * @param toolCallId durable tool call identifier
     * @param effectKey non-blank deterministic effect correlation key
     */
    record ToolStarted(EventHeader header, ToolCallId toolCallId, String effectKey) implements RunEvent {
        /**
         * Validates non-null components and non-blank {@code effectKey}.
         *
         * @throws NullPointerException if any component is null
         * @throws IllegalArgumentException if {@code effectKey} is blank or invalid UTF-8
         */
        public ToolStarted {
            Validation.requireNonNull(header, "header");
            Validation.requireNonNull(toolCallId, "toolCallId");
            Validation.requireNonBlank(effectKey, "effectKey");
        }
    }

    /**
     * Durable receipt event committed after a tool invocation finishes or reaches an uncertain outcome.
     *
     * @param header common event envelope header
     * @param toolCallId durable tool call identifier
     * @param status terminal or ambiguous tool outcome status
     * @param receiptId optional non-blank external execution receipt identifier
     */
    record ToolFinished(
            EventHeader header,
            ToolCallId toolCallId,
            ToolStatus status,
            Optional<String> receiptId) implements RunEvent {
        /**
         * Validates non-null components and non-blank {@code receiptId} when present.
         *
         * @throws NullPointerException if any component is null
         * @throws IllegalArgumentException if {@code receiptId} is present and blank
         */
        public ToolFinished {
            Validation.requireNonNull(header, "header");
            Validation.requireNonNull(toolCallId, "toolCallId");
            Validation.requireNonNull(status, "status");
            Validation.requireOptional(receiptId, "receiptId");
            receiptId.ifPresent(r -> Validation.requireNonBlank(r, "receiptId"));
        }
    }

    /**
     * Event reporting a state transition on an external or long-running tool execution.
     *
     * @param header common event envelope header
     * @param executionId non-blank execution reference identifier
     * @param revision nonnegative execution state revision
     * @param state non-blank safe execution state name
     */
    record ExecutionChanged(EventHeader header, String executionId, long revision, String state) implements RunEvent {
        /**
         * Validates non-null components, non-blank {@code executionId} and {@code state}, and nonnegative {@code revision}.
         *
         * @throws NullPointerException if any reference component is null
         * @throws IllegalArgumentException if {@code executionId} or {@code state} is blank, or {@code revision} is negative
         */
        public ExecutionChanged {
            Validation.requireNonNull(header, "header");
            Validation.requireNonBlank(executionId, "executionId");
            Validation.requireNonNegative(revision, "revision");
            Validation.requireNonBlank(state, "state");
        }
    }

    /**
     * Event signaling that a bounded range of execution output is available on a named channel.
     *
     * @param header common event envelope header
     * @param executionId non-blank execution reference identifier
     * @param channel non-blank output channel name
     * @param from nonnegative inclusive start offset
     * @param through nonnegative end offset, greater than or equal to {@code from}
     */
    record OutputAvailable(
            EventHeader header,
            String executionId,
            String channel,
            long from,
            long through) implements RunEvent {
        /**
         * Validates non-null components, non-blank identifiers, nonnegative offsets, and {@code through >= from}.
         *
         * @throws NullPointerException if any reference component is null
         * @throws IllegalArgumentException if identifiers are blank, offsets are negative, or {@code through < from}
         */
        public OutputAvailable {
            Validation.requireNonNull(header, "header");
            Validation.requireNonBlank(executionId, "executionId");
            Validation.requireNonBlank(channel, "channel");
            Validation.requireNonNegative(from, "from");
            Validation.requireNonNegative(through, "through");
            if (through < from) {
                throw new IllegalArgumentException("through must be greater than or equal to from");
            }
        }
    }

    /**
     * Durable event recording that a versioned artifact was published during the run.
     *
     * @param header common event envelope header
     * @param artifactId version-specific artifact identifier
     * @param version nonnegative published version number
     */
    record ArtifactPublished(EventHeader header, ArtifactId artifactId, long version) implements RunEvent {
        /**
         * Validates non-null components and nonnegative {@code version}.
         *
         * @throws NullPointerException if {@code header} or {@code artifactId} is null
         * @throws IllegalArgumentException if {@code version} is negative
         */
        public ArtifactPublished {
            Validation.requireNonNull(header, "header");
            Validation.requireNonNull(artifactId, "artifactId");
            Validation.requireNonNegative(version, "version");
        }
    }

    /**
     * Durable event recording that a run checkpoint was saved at this event boundary.
     *
     * @param header common event envelope header
     * @param checkpointId saved durable checkpoint identifier
     */
    record CheckpointSaved(EventHeader header, CheckpointId checkpointId) implements RunEvent {
        /**
         * Validates non-null {@code header} and {@code checkpointId}.
         *
         * @throws NullPointerException if {@code header} or {@code checkpointId} is null
         */
        public CheckpointSaved {
            Validation.requireNonNull(header, "header");
            Validation.requireNonNull(checkpointId, "checkpointId");
        }
    }

    /**
     * Event recording that a safe retry has been scheduled for a failed retryable operation.
     *
     * @param header common event envelope header
     * @param operation non-blank operation identifier being retried
     * @param attempt positive 1-based retry attempt number
     * @param retryAt UTC instant at which the retry is scheduled to run
     */
    record RetryScheduled(EventHeader header, String operation, int attempt, Instant retryAt) implements RunEvent {
        /**
         * Validates non-null components, non-blank {@code operation}, and positive {@code attempt}.
         *
         * @throws NullPointerException if {@code header}, {@code operation}, or {@code retryAt} is null
         * @throws IllegalArgumentException if {@code operation} is blank or {@code attempt} is not positive
         */
        public RetryScheduled {
            Validation.requireNonNull(header, "header");
            Validation.requireNonBlank(operation, "operation");
            Validation.requirePositive(attempt, "attempt");
            Validation.requireNonNull(retryAt, "retryAt");
        }
    }

    /**
     * Synthetic, non-durable event signaling that an observer fell behind the bounded watch buffer.
     *
     * <p>The observer must fetch a fresh {@link RunSnapshot} and resubscribe from its cursor.
     *
     * @param header synthetic event envelope header carrying the last delivered sequence
     * @param firstAvailable nonnegative earliest retained sequence number
     * @param lastAvailable nonnegative latest retained sequence number
     */
    record StreamGap(EventHeader header, long firstAvailable, long lastAvailable) implements RunEvent {
        /**
         * Validates non-null {@code header} and nonnegative sequence bounds.
         *
         * @throws NullPointerException if {@code header} is null
         * @throws IllegalArgumentException if {@code firstAvailable} or {@code lastAvailable} is negative
         */
        public StreamGap {
            Validation.requireNonNull(header, "header");
            Validation.requireNonNegative(firstAvailable, "firstAvailable");
            Validation.requireNonNegative(lastAvailable, "lastAvailable");
        }
    }

    /**
     * Event reporting a safe structured {@link Problem} encountered during run execution.
     *
     * @param header common event envelope header
     * @param problem safe structured failure descriptor
     */
    record FailureReported(EventHeader header, Problem problem) implements RunEvent {
        /**
         * Validates non-null {@code header} and {@code problem}.
         *
         * @throws NullPointerException if {@code header} or {@code problem} is null
         */
        public FailureReported {
            Validation.requireNonNull(header, "header");
            Validation.requireNonNull(problem, "problem");
        }
    }
}
