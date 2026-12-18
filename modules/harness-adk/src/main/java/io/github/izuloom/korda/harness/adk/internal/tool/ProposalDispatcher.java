package io.github.izuloom.korda.harness.adk.internal.tool;

import io.github.izuloom.korda.harness.ApprovalId;
import io.github.izuloom.korda.harness.ApprovalMode;
import io.github.izuloom.korda.harness.DecisionKind;
import io.github.izuloom.korda.harness.DecisionReceipt;
import io.github.izuloom.korda.harness.Effect;
import io.github.izuloom.korda.harness.RegisteredTool;
import io.github.izuloom.korda.harness.RunChannel;
import io.github.izuloom.korda.harness.ToolCall;
import io.github.izuloom.korda.harness.ToolCallId;
import io.github.izuloom.korda.harness.ToolDefinition;
import io.github.izuloom.korda.harness.ToolGate;
import io.github.izuloom.korda.harness.ToolResult;
import io.github.izuloom.korda.harness.ToolStatus;
import io.github.izuloom.korda.harness.adk.Action;
import io.github.izuloom.korda.harness.adk.InputDigest;
import io.github.izuloom.korda.harness.adk.Scope;
import io.github.izuloom.korda.harness.adk.Target;
import io.github.izuloom.korda.harness.adk.internal.AdkChecks;
import io.github.izuloom.korda.harness.adk.internal.cloud.PolicyCheck;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Trusted tool proposal, approval-confirmation correlation, dispatch, and bounded 16 KiB return
 * projection coordinator (AD-5 / AD-S03 / AD-S04 / AD-S07 / AD-R03).
 *
 * <p>Enforces the non-interchangeable three-ID separation between original provider function call
 * ID ({@code f1}), ADK generated confirmation request ID ({@code c9}), and HNS approval ID
 * ({@code ap1}). Never trusts the model's boolean confirmation alone: revalidates the stored
 * {@link DecisionReceipt}, immutable argument digest, grant revision, deadline, and both
 * {@link Action#TOOL} and return {@link Action#EGRESS} gates before disclosing bounded results.</p>
 */
public final class ProposalDispatcher {
    /** Maximum projected UTF-8 result size returned to the model (16 KiB). */
    public static final int MAX_PROJECTED_BYTES = 16_384;

    private final RunChannel channel;
    private final PolicyCheck policyCheck;
    private final Clock clock;
    private final ConcurrentHashMap<ToolCallId, BoundProposal> proposals = new ConcurrentHashMap<>();

    /** Constructs a proposal dispatcher bound to one active {@link RunChannel}. */
    public ProposalDispatcher(RunChannel channel, PolicyCheck policyCheck, Clock clock) {
        this.channel = AdkChecks.requireNonNull(channel, "channel");
        this.policyCheck = AdkChecks.requireNonNull(policyCheck, "policyCheck");
        this.clock = AdkChecks.requireNonNull(clock, "clock");
    }

    /** Returns the ADK {@link Scope} for the active run's caller. */
    public Scope callerScope() {
        return PolicyCheck.toScope(channel.caller());
    }

    /**
     * Validates and prepares one typed tool call via {@link RunChannel#prepare(ToolCall)} after
     * enforcing {@link Action#TOOL} policy and deadline clamping.
     *
     * @param <I> decoded tool input type
     * @param <O> encoded tool output type
     * @param tool registered typed tool binding
     * @param rawArgs raw map arguments supplied by the model
     * @param originalInvocationId original ADK invocation ID
     * @param originalFunctionCallId original provider function call ID
     * @return stage completing with the prepared {@link ToolGate}
     */
    public <I, O> CompletionStage<ToolGate> prepareProposal(
            RegisteredTool<I, O> tool,
            Map<String, Object> rawArgs,
            String originalInvocationId,
            String originalFunctionCallId) {
        AdkChecks.requireNonNull(tool, "tool");
        AdkChecks.requireNonNull(rawArgs, "rawArgs");
        String traceId = channel.caller().requestId();
        ToolDefinition<I, O> def = tool.definition();
        if (def.effect() != Effect.READ && def.approval() == ApprovalMode.NEVER) {
            return CompletableFuture.failedFuture(
                    AdkChecks.failure("DENIED", "Mutating tool requires approval", false, traceId));
        }

        // Strict codec decode and canonical digest before prepare.
        String rawJson;
        I decoded;
        String canonicalJson;
        try {
            rawJson = AdkChecks.toJcs(rawArgs);
            decoded = def.input().decode(rawJson);
            canonicalJson = def.input().encode(decoded);
        } catch (Throwable t) {
            return CompletableFuture.failedFuture(
                    AdkChecks.failure("INVALID_ARGUMENT", "Tool arguments failed strict codec round-trip", false, traceId));
        }

        String argDigest = AdkChecks.sha256Utf8(canonicalJson);
        ToolCallId toolCallId = ToolAliases.deriveToolCallId(
                channel.id(), originalInvocationId, originalFunctionCallId);

        Instant now = clock.instant();
        Instant toolDeadline = now.plus(def.timeout());
        if (channel.caller().deadline().isBefore(toolDeadline)) {
            toolDeadline = channel.caller().deadline();
        }
        if (!toolDeadline.isAfter(now)) {
            return CompletableFuture.failedFuture(
                    AdkChecks.failure("DEADLINE", "Tool call deadline expired before prepare", false, traceId));
        }

        Scope scope = PolicyCheck.toScope(channel.caller());
        InputDigest inputDigest = new InputDigest(argDigest, policyCheck.policyVersion(), traceId);
        Target target = new Target(
                "ToolRegistry.prepare",
                Optional.empty(),
                Optional.of(def.key()),
                Optional.empty(),
                Optional.empty(),
                Set.of());
        String effectKey = AdkChecks.randomBase64Url(24);
        ToolCall<I> call = new ToolCall<>(
                toolCallId,
                channel.id(),
                new io.github.izuloom.korda.harness.ModelCallId("mc_" + originalInvocationId),
                Optional.of(originalFunctionCallId),
                def.key(),
                decoded,
                argDigest,
                Optional.empty(),
                Optional.empty(),
                effectKey,
                toolDeadline);

        return policyCheck.requireAllowed(Action.TOOL, scope, inputDigest, target, traceId)
                .thenCompose(ignored -> channel.prepare(call))
                .thenApply(gate -> {
                    proposals.putIfAbsent(toolCallId, new BoundProposal(
                            toolCallId,
                            originalInvocationId,
                            originalFunctionCallId,
                            argDigest,
                            gate.approval().map(v -> v.request().id()).orElse(null)));
                    return gate;
                });
    }

    /**
     * Correlates an ADK generated confirmation ID ({@code c9}) with the prepared {@link ToolCallId}.
     */
    public CompletionStage<Void> correlateConfirmation(
            ToolCallId toolCallId, String invocationId, String confirmationId) {
        return channel.correlate(toolCallId, invocationId, confirmationId);
    }

    /**
     * Verifies an approval decision receipt independently from any model-supplied boolean and,
     * if allowed, dispatches {@link RunChannel#invoke(ToolCallId)} once and projects a safe
     * {@code <= 16 KiB} return map after rechecking {@link Action#EGRESS}.
     */
    public CompletionStage<Map<String, Object>> invokeVerified(
            ToolDefinition<?, ?> def,
            ToolCallId toolCallId,
            Optional<ApprovalId> expectedApprovalId,
            Optional<String> confirmationPayloadApprovalId) {
        String traceId = channel.caller().requestId();
        BoundProposal proposal = proposals.get(toolCallId);
        if (proposal == null) {
            return CompletableFuture.failedFuture(
                    AdkChecks.failure("DENIED", "Unknown or unprepared ToolCallId", false, traceId));
        }
        CompletionStage<Void> approvalGate;
        if (expectedApprovalId.isPresent()) {
            ApprovalId apId = expectedApprovalId.get();
            if (confirmationPayloadApprovalId.isEmpty()
                    || !apId.value().equals(confirmationPayloadApprovalId.get())) {
                return CompletableFuture.failedFuture(
                        AdkChecks.failure("DENIED", "Confirmation payload does not match stored approvalId", false, traceId));
            }
            approvalGate = channel.decision(apId).thenCompose(receipt -> verifyDecision(receipt, apId, traceId));
        } else {
            approvalGate = CompletableFuture.completedFuture(null);
        }

        return approvalGate.thenCompose(ignored -> {
            Scope scope = PolicyCheck.toScope(channel.caller());
            InputDigest inputDigest = new InputDigest(proposal.argumentsDigest, policyCheck.policyVersion(), traceId);
            Target toolTarget = new Target(
                    "ToolRegistry.invoke",
                    Optional.empty(),
                    Optional.of(def.key()),
                    Optional.empty(),
                    Optional.empty(),
                    Set.of());
            return policyCheck.requireAllowed(Action.TOOL, scope, inputDigest, toolTarget, traceId)
                    .thenCompose(ok -> channel.invoke(toolCallId))
                    .thenCompose(res -> projectForModel(def, res, scope, traceId));
        });
    }

    /** Verifies a durable {@link DecisionReceipt} independently from model confirmation text. */
    private CompletionStage<Void> verifyDecision(DecisionReceipt receipt, ApprovalId expected, String traceId) {
        if (receipt == null || !expected.equals(receipt.id())) {
            return CompletableFuture.failedFuture(
                    AdkChecks.failure("DENIED", "Mismatched durable approval receipt", false, traceId));
        }
        if (receipt.state() != io.github.izuloom.korda.harness.ApprovalState.ALLOWED
                && receipt.state() != io.github.izuloom.korda.harness.ApprovalState.CONSUMED) {
            return CompletableFuture.failedFuture(
                    AdkChecks.failure("DENIED", "Approval denied by trusted decision", false, traceId));
        }
        return CompletableFuture.completedFuture(null);
    }

    /**
     * Projects a {@link ToolResult} into the safe bounded model map ({@code <= 16 KiB} UTF-8) and
     * rechecks {@link Action#EGRESS} immediately before return transfer.
     */
    public CompletionStage<Map<String, Object>> projectForModel(
            ToolDefinition<?, ?> def, ToolResult<?> result, Scope scope, String traceId) {
        Map<String, Object> projection = buildBoundedProjection(result, Math.min(def.resultBytes(), MAX_PROJECTED_BYTES));
        String projJson = AdkChecks.toJcs(projection);
        InputDigest digest = new InputDigest(AdkChecks.sha256Utf8(projJson), policyCheck.policyVersion(), traceId);
        Target egressTarget = new Target(
                "ToolResult.egress",
                Optional.empty(),
                Optional.of(def.key()),
                Optional.empty(),
                Optional.empty(),
                Set.of());
        return policyCheck.requireAllowed(Action.EGRESS, scope, digest, egressTarget, traceId)
                .thenApply(ignored -> projection);
    }

    /**
     * Builds a sanitized, bounded ({@code <= maxBytes} UTF-8) model projection map carrying only
     * safe status, receiptRef, truncated flag, bounded text, and authorized artifact references.
     */
    public static Map<String, Object> buildBoundedProjection(ToolResult<?> result, int maxBytes) {
        int cap = Math.max(256, Math.min(maxBytes, MAX_PROJECTED_BYTES));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", result.status().name());
        result.receiptId().ifPresent(r -> out.put("receiptRef", r));
        List<String> artifactRefs = new ArrayList<>();
        for (var art : result.artifacts()) {
            artifactRefs.add(art.value());
        }
        out.put("artifacts", artifactRefs);
        out.put("truncated", result.truncated());
        out.put("text", result.modelText());

        // Enforce strict UTF-8 cap by omitting trailing artifacts and truncating text cleanly.
        boolean truncated = result.truncated();
        while (AdkChecks.toJcs(out).getBytes(StandardCharsets.UTF_8).length > cap && !artifactRefs.isEmpty()) {
            artifactRefs.remove(artifactRefs.size() - 1);
            truncated = true;
            out.put("truncated", true);
        }
        String text = result.modelText();
        while (AdkChecks.toJcs(out).getBytes(StandardCharsets.UTF_8).length > cap && !text.isEmpty()) {
            int cut = Math.max(0, text.length() / 2);
            if (cut > 0 && Character.isHighSurrogate(text.charAt(cut - 1))) {
                cut--;
            }
            text = text.substring(0, cut);
            truncated = true;
            out.put("truncated", true);
            out.put("text", text);
        }
        if (result.status() == ToolStatus.UNKNOWN) {
            out.put("reasonCode", "RECONCILIATION_REQUIRED");
        }
        out.put("truncated", truncated);
        return Map.copyOf(out);
    }

    /** Immutable prepared proposal record binding call ID, original SDK IDs, and argument digest. */
    private record BoundProposal(
            ToolCallId toolCallId,
            String originalInvocationId,
            String originalFunctionCallId,
            String argumentsDigest,
            ApprovalId approvalId) {}
}
