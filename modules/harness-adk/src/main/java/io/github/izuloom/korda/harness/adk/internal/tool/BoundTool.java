package io.github.izuloom.korda.harness.adk.internal.tool;

import com.google.adk.events.ToolConfirmation;
import com.google.adk.tools.BaseTool;
import com.google.adk.tools.ToolContext;
import com.google.genai.types.FunctionDeclaration;
import io.github.izuloom.korda.harness.ApprovalId;
import io.github.izuloom.korda.harness.RegisteredTool;
import io.github.izuloom.korda.harness.ToolDefinition;
import io.github.izuloom.korda.harness.adk.internal.AdkChecks;
import io.github.izuloom.korda.harness.adk.internal.cloud.PolicyCheck;
import io.reactivex.rxjava3.core.Single;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Explicit ADK {@link BaseTool} adapter wrapping one frozen {@link RegisteredTool} under its
 * deterministic SDK-safe alias ({@code k_<60 hex>}) (AD-5 / AD-S03 / AD-R02 / AD-R03).
 *
 * <p>Never performs reflective method discovery or executes tool handlers during registration.
 * Returns a deferred {@link Single} that validates invocation/call IDs on subscription, prepares
 * through {@link ProposalDispatcher}, emits {@code requestConfirmation("Review tool", approvalId)}
 * for gated effects with {@code skipSummarization(true)}, and verifies the durable approval
 * receipt independently on confirmation reentry.</p>
 */
public final class BoundTool<I, O> extends BaseTool {
    private final String alias;
    private final RegisteredTool<I, O> registered;
    private final ProposalDispatcher dispatcher;

    /**
     * Constructs a {@link BoundTool} for one frozen registered tool without performing I/O.
     *
     * @param alias deterministic SDK-safe function alias ({@code k_...})
     * @param registered frozen typed tool binding
     * @param dispatcher run-scoped proposal and approval dispatcher
     */
    public BoundTool(String alias, RegisteredTool<I, O> registered, ProposalDispatcher dispatcher) {
        super(AdkChecks.requireNonBlank(alias, "alias"),
                AdkChecks.requireNonNull(registered, "registered").definition().description());
        this.alias = alias;
        this.registered = registered;
        this.dispatcher = AdkChecks.requireNonNull(dispatcher, "dispatcher");
    }

    /** Returns the frozen underlying {@link ToolDefinition}. */
    public ToolDefinition<I, O> definition() {
        return registered.definition();
    }

    /** Declares the tool to ADK using the deterministic alias and trusted frozen input schema. */
    @Override
    public Optional<FunctionDeclaration> declaration() {
        FunctionDeclaration decl = FunctionDeclaration.builder()
                .name(alias)
                .description(registered.definition().description())
                .parametersJsonSchema(registered.definition().input().schemaJson())
                .build();
        return Optional.of(decl);
    }

    /**
     * Executes the prepare → optional confirmation → verified invoke pipeline on subscription.
     */
    @Override
    public Single<Map<String, Object>> runAsync(Map<String, Object> args, ToolContext toolContext) {
        return Single.defer(() -> {
            if (toolContext == null) {
                return Single.error(AdkChecks.failure(
                        "INVALID_ARGUMENT", "Missing ADK ToolContext", false, AdkChecks.randomTraceId()));
            }
            String invocationId = toolContext.invocationId();
            Optional<String> optCallId = toolContext.functionCallId();
            if (invocationId == null || invocationId.isBlank() || optCallId.isEmpty() || optCallId.get().isBlank()) {
                return Single.error(AdkChecks.failure(
                        "INVALID_ARGUMENT", "Missing ADK invocationId or original functionCallId", false, AdkChecks.randomTraceId()));
            }
            String originalCallId = optCallId.get();
            Map<String, Object> safeArgs = args == null ? Map.of() : args;
            Optional<ToolConfirmation> confirmation = toolContext.toolConfirmation();

            return Single.fromCompletionStage(
                    dispatcher.prepareProposal(registered, safeArgs, invocationId, originalCallId)
                            .thenCompose(gate -> {
                                if (gate.completed().isPresent()) {
                                    return dispatcher.projectForModel(
                                            registered.definition(),
                                            gate.completed().get(),
                                            dispatcher.callerScope(),
                                            AdkChecks.randomTraceId());
                                }
                                if (gate.approval().isPresent()) {
                                    ApprovalId approvalId = gate.approval().get().request().id();
                                    if (confirmation.isEmpty()) {
                                        toolContext.requestConfirmation("Review tool", approvalId.value());
                                        toolContext.actions().setSkipSummarization(true);
                                        Map<String, Object> waiting = new LinkedHashMap<>();
                                        waiting.put("status", "AWAITING_APPROVAL");
                                        waiting.put("approvalId", approvalId.value());
                                        return java.util.concurrent.CompletableFuture.completedFuture(Map.copyOf(waiting));
                                    }
                                    ToolConfirmation tc = confirmation.get();
                                    if (!tc.confirmed()) {
                                        Map<String, Object> denied = new LinkedHashMap<>();
                                        denied.put("status", "DENIED");
                                        denied.put("reasonCode", "USER_DENIED");
                                        return java.util.concurrent.CompletableFuture.completedFuture(Map.copyOf(denied));
                                    }
                                    Optional<String> payloadId = tc.payload() instanceof String s
                                            ? Optional.of(s)
                                            : Optional.empty();
                                    return dispatcher.invokeVerified(
                                            registered.definition(), gate.id(), Optional.of(approvalId), payloadId);
                                }
                                return dispatcher.invokeVerified(
                                        registered.definition(), gate.id(), Optional.empty(), Optional.empty());
                            }));
        });
    }
}
