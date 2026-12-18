package io.github.izuloom.korda.harness.adk;

import io.github.izuloom.korda.harness.adk.internal.AdkChecks;

import io.github.izuloom.korda.harness.RunId;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Immutable committed ADK journal event metadata linking protected encrypted payloads for one
 * contiguous sequence entry.
 *
 * <p>A missing ADK {@code Event.branch} is encoded as the reserved empty string {@code ""}; all
 * other identifiers are strictly validated. {@code resultingState} always refers to this event's
 * own committed state snapshot so historical reads remain self-verifying.</p>
 *
 * @param eventId strict source event identifier matching {@code [A-Za-z0-9_-]{1,128}}
 * @param seq strictly positive contiguous event sequence number
 * @param runId originating HNS run identifier
 * @param invocationId non-blank ADK invocation identifier
 * @param author non-blank event author identifier
 * @param agentBranch valid UTF-8 ADK agent branch name, or {@code ""} when absent
 * @param digest lowercase 64-character SHA-256 canonical event digest
 * @param event protected reference to the encrypted canonical event envelope
 * @param stateDelta optional protected reference to the encrypted canonical state delta
 * @param resultingState protected reference to the encrypted canonical post-event session state
 * @param actionRefs immutable list of non-blank replay-safe action references
 * @param occurredAt UTC timestamp when the event was recorded
 */
public record JournalEvent(
        String eventId,
        long seq,
        RunId runId,
        String invocationId,
        String author,
        String agentBranch,
        String digest,
        ProtectedValue event,
        Optional<ProtectedValue> stateDelta,
        ProtectedValue resultingState,
        List<String> actionRefs,
        Instant occurredAt) {

    /**
     * Validates all event metadata fields, digests, and defensively copies {@code actionRefs}.
     *
     * @throws NullPointerException if any reference component or {@code actionRefs} element is null
     * @throws IllegalArgumentException if any identifier, sequence ({@code <= 0}), digest, or
     *     UTF-8 string violates contract constraints
     */
    public JournalEvent {
        AdkChecks.requireSafeId(eventId, "eventId");
        AdkChecks.requirePositive(seq, "seq");
        AdkChecks.requireNonNull(runId, "runId");
        AdkChecks.requireNonBlank(invocationId, "invocationId");
        AdkChecks.requireNonBlank(author, "author");
        AdkChecks.requireUtf8(agentBranch, "agentBranch");
        AdkChecks.requireSha256(digest, "digest");
        AdkChecks.requireNonNull(event, "event");
        AdkChecks.requireOptional(stateDelta, "stateDelta");
        AdkChecks.requireNonNull(resultingState, "resultingState");
        actionRefs = AdkChecks.copyNonBlankList(actionRefs, "actionRefs");
        AdkChecks.requireNonNull(occurredAt, "occurredAt");
    }
}
