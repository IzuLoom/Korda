package io.github.izuloom.korda.harness.adk.internal.model;

import com.google.adk.models.BaseLlm;
import com.google.adk.models.BaseLlmConnection;
import com.google.adk.models.LlmCapabilities;
import com.google.adk.models.LlmRequest;
import com.google.adk.models.LlmResponse;
import com.google.genai.types.GenerateContentResponseUsageMetadata;
import com.google.genai.types.Part;
import io.github.izuloom.korda.harness.AttemptId;
import io.github.izuloom.korda.harness.ModelCallId;
import io.github.izuloom.korda.harness.ModelRef;
import io.github.izuloom.korda.harness.RunChannel;
import io.github.izuloom.korda.harness.RunId;
import io.github.izuloom.korda.harness.adk.Action;
import io.github.izuloom.korda.harness.adk.InputDigest;
import io.github.izuloom.korda.harness.adk.Scope;
import io.github.izuloom.korda.harness.adk.Target;
import io.github.izuloom.korda.harness.adk.internal.AdkChecks;
import io.github.izuloom.korda.harness.adk.internal.cloud.PolicyCheck;
import io.github.izuloom.korda.harness.adk.internal.usage.AttemptCollector;
import io.github.izuloom.korda.harness.usage.AttemptStatus;
import io.github.izuloom.korda.harness.usage.Operation;
import io.github.izuloom.korda.harness.usage.Purpose;
import io.github.izuloom.korda.harness.usage.UsageScope;
import io.reactivex.rxjava3.core.Flowable;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Per-run, per-agent {@link BaseLlm} decorator metering every physical model dispatch (AD-4 / AD-S).
 *
 * <p>Enforces the shared root call budget atomically, rejects live {@link #connect(LlmRequest)},
 * checks caller deadline, {@link Action#EGRESS}, and {@link Action#GENERATE} policy gates before
 * delegating, reserves a durable {@link ModelCallId} via {@link RunChannel#reserveModel}, allocates
 * an independent physical {@link AttemptId} prior to I/O, records intent and terminal observations
 * once through {@link AttemptCollector}, and prevents resubscription after deadline or
 * cancellation.</p>
 */
public final class MeteredGemini extends BaseLlm {
    private final BaseLlm delegate;
    private final String agentId;
    private final ModelRef modelRef;
    private final Purpose purpose;
    private final RunChannel channel;
    private final List<RunId> ancestorRunIds;
    private final AtomicInteger remainingRootCalls;
    private final PolicyCheck policyCheck;
    private final AttemptCollector collector;
    private final Clock clock;
    private final String instructionDigest;

    /**
     * Constructs a per-run, per-agent metered {@link BaseLlm} decorator.
     *
     * @param delegate underlying {@link BaseLlm} (real {@code Gemini} or test double)
     * @param agentId immutable logical agent name within the agent tree
     * @param modelRef pinned versioned model reference
     * @param purpose usage attribution purpose ({@code ANSWER}, {@code SUBAGENT}, {@code COMPACT})
     * @param channel exclusive serialized run channel
     * @param ancestorRunIds root-first ancestor run IDs excluding {@code channel.id()}
     * @param remainingRootCalls shared atomic root call budget across all nodes in the run
     * @param policyCheck fail-closed policy evaluator
     * @param collector optional trusted usage attempt collector (may be null in unit isolation)
     * @param clock UTC clock
     * @param instructionDigest SHA-256 hex digest of the node's verified instruction text
     */
    public MeteredGemini(
            BaseLlm delegate,
            String agentId,
            ModelRef modelRef,
            Purpose purpose,
            RunChannel channel,
            List<RunId> ancestorRunIds,
            AtomicInteger remainingRootCalls,
            PolicyCheck policyCheck,
            AttemptCollector collector,
            Clock clock,
            String instructionDigest) {
        super(AdkChecks.requireNonNull(delegate, "delegate").model());
        this.delegate = delegate;
        this.agentId = AdkChecks.requireNonBlank(agentId, "agentId");
        this.modelRef = AdkChecks.requireNonNull(modelRef, "modelRef");
        this.purpose = AdkChecks.requireNonNull(purpose, "purpose");
        this.channel = AdkChecks.requireNonNull(channel, "channel");
        this.ancestorRunIds = List.copyOf(AdkChecks.requireNonNull(ancestorRunIds, "ancestorRunIds"));
        this.remainingRootCalls = AdkChecks.requireNonNull(remainingRootCalls, "remainingRootCalls");
        this.policyCheck = AdkChecks.requireNonNull(policyCheck, "policyCheck");
        this.collector = collector;
        this.clock = AdkChecks.requireNonNull(clock, "clock");
        this.instructionDigest = AdkChecks.requireNonBlank(instructionDigest, "instructionDigest");
    }

    /** Delegates static capabilities to the wrapped {@link BaseLlm}. */
    @Override
    public LlmCapabilities capabilities() {
        return delegate.capabilities();
    }

    /** Live bidirectional model connections are explicitly unsupported in v1. */
    @Override
    public BaseLlmConnection connect(LlmRequest llmRequest) {
        throw AdkChecks.failure(
                "UNSUPPORTED", "Live model connections are disabled in v1", false, channel.caller().requestId());
    }

    /**
     * Enforces deadline, root call budget, policy gates, and durable call reservation before
     * subscribing exactly once to the wrapped {@link BaseLlm}.
     */
    @Override
    public Flowable<LlmResponse> generateContent(LlmRequest llmRequest, boolean stream) {
        AdkChecks.requireNonNull(llmRequest, "llmRequest");
        AtomicBoolean subscribedOnce = new AtomicBoolean(false);
        return Flowable.defer(() -> {
            String traceId = channel.caller().requestId();
            if (!subscribedOnce.compareAndSet(false, true)) {
                return Flowable.error(AdkChecks.failure(
                        "CONFLICT", "Duplicate subscription to single-use model request rejected", false, traceId));
            }
            if (channel.cancelled().toCompletableFuture().isDone()) {
                return Flowable.error(AdkChecks.failure(
                        "CANCELLED", "Run already cancelled before model dispatch", false, traceId));
            }
            Instant submittedAt = clock.instant();
            Scope scope = PolicyCheck.toScope(channel.caller());
            if (!scope.deadline().isAfter(submittedAt)) {
                return Flowable.error(AdkChecks.failure(
                        "DEADLINE", "Caller deadline expired before model dispatch", false, traceId));
            }
            if (!decrementRootBudget()) {
                return Flowable.error(AdkChecks.failure(
                        "LIMIT", "Root model call allowance exhausted", false, traceId));
            }

            String reqDigest = computeRequestDigest(llmRequest, stream);
            InputDigest inputDigest = new InputDigest(reqDigest, policyCheck.policyVersion(), traceId);
            Target target = new Target(
                    "BaseLlm.generateContent",
                    Optional.of(modelRef),
                    Optional.empty(),
                    Optional.empty(),
                    Optional.empty(),
                    Set.of("instruction:" + instructionDigest));

            // Gate both EGRESS and GENERATE independently before reserving/sending.
            try {
                policyCheck.requireAllowed(Action.EGRESS, scope, inputDigest, target, traceId)
                        .toCompletableFuture().join();
                policyCheck.requireAllowed(Action.GENERATE, scope, inputDigest, target, traceId)
                        .toCompletableFuture().join();
            } catch (RuntimeException ex) {
                Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
                return Flowable.error(cause);
            }

            ModelCallId modelCallId;
            try {
                modelCallId = channel.reserveModel(agentId, modelRef, reqDigest).toCompletableFuture().join();
            } catch (RuntimeException ex) {
                Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
                return Flowable.error(cause);
            }

            AttemptId attemptId = new AttemptId("att_" + AdkChecks.randomBase64Url(16));
            UsageScope usageScope = new UsageScope(
                    channel.request().sessionId(),
                    Optional.of(channel.id()),
                    Optional.of(modelCallId),
                    channel.caller().namespace());
            if (collector != null) {
                collector.recordIntent(
                        usageScope, ancestorRunIds, modelCallId, attemptId, agentId,
                        Operation.GENERATE, purpose, modelRef, submittedAt);
            }

            AtomicReference<Instant> firstChunk = new AtomicReference<>();
            AtomicReference<Instant> firstVisibleText = new AtomicReference<>();
            AtomicReference<GenerateContentResponseUsageMetadata> lastUsage = new AtomicReference<>();
            AtomicReference<String> resolvedModelVersion = new AtomicReference<>();
            AtomicBoolean terminalRecorded = new AtomicBoolean(false);

            return delegate.generateContent(llmRequest, stream)
                    .doOnNext(resp -> {
                        Instant now = clock.instant();
                        firstChunk.compareAndSet(null, now);
                        if (hasVisibleText(resp)) {
                            firstVisibleText.compareAndSet(null, now);
                        }
                        if (resp.usageMetadata().isPresent()) {
                            lastUsage.set(resp.usageMetadata().get());
                        }
                        if (resp.modelVersion().isPresent() && !resp.modelVersion().get().isBlank()) {
                            resolvedModelVersion.set(resp.modelVersion().get());
                        }
                    })
                    .doOnComplete(() -> {
                        if (terminalRecorded.compareAndSet(false, true) && collector != null) {
                            recordTerminal(
                                    usageScope, modelCallId, attemptId, AttemptStatus.SUCCEEDED,
                                    lastUsage.get(), resolvedModelVersion.get(),
                                    submittedAt, firstChunk.get(), firstVisibleText.get(), true);
                        }
                    })
                    .doOnError(err -> {
                        if (terminalRecorded.compareAndSet(false, true) && collector != null) {
                            recordTerminal(
                                    usageScope, modelCallId, attemptId, AttemptStatus.FAILED,
                                    lastUsage.get(), resolvedModelVersion.get(),
                                    submittedAt, firstChunk.get(), firstVisibleText.get(), false);
                        }
                    })
                    .doOnCancel(() -> {
                        if (terminalRecorded.compareAndSet(false, true) && collector != null) {
                            recordTerminal(
                                    usageScope, modelCallId, attemptId, AttemptStatus.CANCELLED,
                                    lastUsage.get(), resolvedModelVersion.get(),
                                    submittedAt, firstChunk.get(), firstVisibleText.get(), false);
                        }
                    });
        });
    }

    /** Atomically consumes one call from {@link #remainingRootCalls} if positive. */
    private boolean decrementRootBudget() {
        while (true) {
            int cur = remainingRootCalls.get();
            if (cur <= 0) {
                return false;
            }
            if (remainingRootCalls.compareAndSet(cur, cur - 1)) {
                return true;
            }
        }
    }

    /** Records one terminal attempt observation through {@link #collector}. */
    private void recordTerminal(
            UsageScope usageScope,
            ModelCallId modelCallId,
            AttemptId attemptId,
            AttemptStatus status,
            GenerateContentResponseUsageMetadata usage,
            String resolvedVersion,
            Instant submittedAt,
            Instant firstChunk,
            Instant firstVisibleText,
            boolean selected) {
        Optional<ModelRef> resolved = (resolvedVersion != null && !resolvedVersion.isBlank())
                ? Optional.of(new ModelRef(modelRef.publisher(), modelRef.name(), resolvedVersion))
                : Optional.empty();
        collector.recordTerminal(
                usageScope,
                ancestorRunIds,
                modelCallId,
                attemptId,
                agentId,
                Operation.GENERATE,
                purpose,
                modelRef,
                resolved,
                status,
                usage,
                submittedAt,
                Optional.ofNullable(firstChunk),
                Optional.ofNullable(firstVisibleText),
                clock.instant(),
                selected,
                "MeteredGemini.generateContent");
    }

    /** Computes a deterministic SHA-256 request digest binding model, instruction digest, contents, and stream flag. */
    private String computeRequestDigest(LlmRequest req, boolean stream) {
        StringBuilder sb = new StringBuilder();
        sb.append(modelRef.publisher()).append('|')
                .append(modelRef.name()).append('|')
                .append(modelRef.version()).append('|')
                .append(instructionDigest).append('|')
                .append(stream).append('|')
                .append(req.contents().size()).append('|')
                .append(req.tools().keySet());
        return AdkChecks.sha256Utf8(sb.toString());
    }

    /** Returns {@code true} iff {@code resp} contains at least one non-thought visible text part. */
    private static boolean hasVisibleText(LlmResponse resp) {
        if (resp == null || resp.content().isEmpty() || resp.content().get().parts().isEmpty()) {
            return false;
        }
        for (Part part : resp.content().get().parts().get()) {
            if (Boolean.TRUE.equals(part.thought().orElse(false))) {
                continue;
            }
            if (part.text().isPresent() && !part.text().get().isEmpty()) {
                return true;
            }
        }
        return false;
    }
}
