package io.github.izuloom.korda.harness.adk.internal.recovery;

import com.google.genai.types.Content;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.Part;
import io.github.izuloom.korda.harness.ApprovalId;
import io.github.izuloom.korda.harness.BranchId;
import io.github.izuloom.korda.harness.RunId;
import io.github.izuloom.korda.harness.ToolCallId;
import io.github.izuloom.korda.harness.adk.internal.AdkChecks;
import io.github.izuloom.korda.harness.adk.internal.tool.ToolAliases;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Correlation index keeping ADK's generated confirmation request ID ({@code c9}), the original
 * provider function call ID ({@code f1}), and the HNS approval ID ({@code ap1}) strictly distinct
 * and non-interchangeable (AD-3 / AD-S03 / AD-R03).
 *
 * <p>Builds only the canonical direct-object confirmation {@link FunctionResponse}
 * ({@code {"confirmed": boolean, "payload": approvalId}}) — never the alternate JSON-in-a-string
 * encoding — and binds every lookup to the originating branch and run.</p>
 */
public final class ConfirmationIndex {
    private final ConcurrentHashMap<String, CorrelationEntry> byConfirmationId = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<ToolCallId, CorrelationEntry> byToolCallId = new ConcurrentHashMap<>();

    /**
     * Immutable correlation record binding one pending tool approval across all three ID spaces.
     *
     * @param runId originating HNS run ID
     * @param branchId originating HNS branch ID
     * @param invocationId original ADK invocation ID
     * @param originalFunctionCallId original provider function call ID (e.g. {@code f1})
     * @param confirmationRequestId ADK-generated {@code adk_request_confirmation} call ID (e.g. {@code c9})
     * @param toolCallId deterministic HNS {@link ToolCallId}
     * @param approvalId HNS {@link ApprovalId} (e.g. {@code ap1})
     * @param policyDigest immutable policy digest bound at preparation time
     */
    public record CorrelationEntry(
            RunId runId,
            BranchId branchId,
            String invocationId,
            String originalFunctionCallId,
            String confirmationRequestId,
            ToolCallId toolCallId,
            ApprovalId approvalId,
            String policyDigest) {}

    /** Constructs an empty confirmation correlation index. */
    public ConfirmationIndex() {}

    /**
     * Registers a validated correlation entry, rejecting reuse of a confirmation ID across
     * conflicting calls or attempts to equate {@code confirmationRequestId} with
     * {@code originalFunctionCallId} or {@code approvalId}.
     */
    public void register(CorrelationEntry entry) {
        AdkChecks.requireNonNull(entry, "entry");
        if (entry.confirmationRequestId().equals(entry.originalFunctionCallId())
                || entry.confirmationRequestId().equals(entry.approvalId().value())) {
            throw new IllegalArgumentException("Confirmation ID must remain distinct from functionCallId and approvalId");
        }
        CorrelationEntry prior = byConfirmationId.putIfAbsent(entry.confirmationRequestId(), entry);
        if (prior != null && !prior.equals(entry)) {
            throw new IllegalStateException("Conflicting confirmation correlation for " + entry.confirmationRequestId());
        }
        byToolCallId.putIfAbsent(entry.toolCallId(), entry);
    }

    /**
     * Resolves a confirmation response strictly by the ADK confirmation request ID ({@code c9})
     * and validates exact branch, policy digest, and approval ID match (rejecting responses keyed
     * by {@code f1} or mismatched branches).
     */
    public Optional<CorrelationEntry> matchConfirmation(
            String confirmationRequestId,
            BranchId branchId,
            String policyDigest,
            ApprovalId approvalId) {
        if (confirmationRequestId == null || branchId == null || policyDigest == null || approvalId == null) {
            return Optional.empty();
        }
        CorrelationEntry entry = byConfirmationId.get(confirmationRequestId);
        if (entry == null) {
            return Optional.empty();
        }
        if (!entry.branchId().equals(branchId)
                || !entry.policyDigest().equals(policyDigest)
                || !entry.approvalId().equals(approvalId)) {
            return Optional.empty();
        }
        return Optional.of(entry);
    }

    /** Looks up a correlation entry by its deterministic {@link ToolCallId}. */
    public Optional<CorrelationEntry> findByToolCallId(ToolCallId toolCallId) {
        return Optional.ofNullable(byToolCallId.get(toolCallId));
    }

    /**
     * Builds the canonical ADK USER continuation {@link Content} containing a direct-object
     * {@link FunctionResponse} for {@code adk_request_confirmation} keyed by
     * {@code entry.confirmationRequestId()}.
     *
     * @param entry verified correlation entry
     * @param confirmed {@code true} for an approved decision, {@code false} for denial
     * @return USER-role {@link Content} carrying the canonical direct-object confirmation response
     */
    public static Content buildCanonicalConfirmationResponse(CorrelationEntry entry, boolean confirmed) {
        AdkChecks.requireNonNull(entry, "entry");
        Map<String, Object> directResponse = new LinkedHashMap<>();
        directResponse.put("confirmed", confirmed);
        directResponse.put("payload", entry.approvalId().value());
        FunctionResponse fr = FunctionResponse.builder()
                .id(entry.confirmationRequestId())
                .name(ToolAliases.ADK_CONFIRMATION_NAME)
                .response(Map.copyOf(directResponse))
                .build();
        Part part = Part.builder().functionResponse(fr).build();
        return Content.builder()
                .role("user")
                .parts(List.of(part))
                .build();
    }
}
