package io.github.izuloom.korda.harness.adk.internal.usage;

import com.google.genai.types.GenerateContentResponseUsageMetadata;
import io.github.izuloom.korda.harness.AttemptId;
import io.github.izuloom.korda.harness.ModelCallId;
import io.github.izuloom.korda.harness.ModelRef;
import io.github.izuloom.korda.harness.RunId;
import io.github.izuloom.korda.harness.adk.internal.AdkChecks;
import io.github.izuloom.korda.harness.usage.AttemptStatus;
import io.github.izuloom.korda.harness.usage.AttemptUsage;
import io.github.izuloom.korda.harness.usage.CallTimings;
import io.github.izuloom.korda.harness.usage.Coverage;
import io.github.izuloom.korda.harness.usage.IngestResult;
import io.github.izuloom.korda.harness.usage.Operation;
import io.github.izuloom.korda.harness.usage.Purpose;
import io.github.izuloom.korda.harness.usage.RawUsageRef;
import io.github.izuloom.korda.harness.usage.StreamMode;
import io.github.izuloom.korda.harness.usage.TokenVector;
import io.github.izuloom.korda.harness.usage.UsageObservation;
import io.github.izuloom.korda.harness.usage.UsageScope;
import io.github.izuloom.korda.harness.usage.UsageSink;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Trusted physical-attempt usage collector bridging model dispatch lifecycle events into
 * {@link UsageSink} (UA-2).
 *
 * <p>Records intent before observable provider send, preserves cumulative streaming snapshots by
 * monotonic source sequence, records terminal status independently from count availability
 * (preserving missing counts as {@code UNKNOWN} and absent {@code firstVisibleText} on metadata-only
 * responses), and records opaque blind-spot gaps whenever individual sends cannot be proven.</p>
 */
public final class AttemptCollector {
    private final UsageSink sink;
    private final String providerScope;
    private final String projectRef;
    private final String location;
    private final RawUsageWriter rawWriter;
    private final Clock clock;
    private final AtomicLong seqGen = new AtomicLong(1L);

    /** Constructs a collector bound to one trusted {@link UsageSink} and provider scope. */
    public AttemptCollector(
            UsageSink sink,
            String providerScope,
            String projectRef,
            String location,
            RawUsageWriter rawWriter,
            Clock clock) {
        this.sink = AdkChecks.requireNonNull(sink, "sink");
        this.providerScope = AdkChecks.requireNonBlank(providerScope, "providerScope");
        this.projectRef = AdkChecks.requireNonBlank(projectRef, "projectRef");
        this.location = AdkChecks.requireNonBlank(location, "location");
        this.rawWriter = AdkChecks.requireNonNull(rawWriter, "rawWriter");
        this.clock = AdkChecks.requireNonNull(clock, "clock");
    }

    /** Records an initial {@link AttemptStatus#STARTED} intent observation prior to provider I/O. */
    public CompletionStage<IngestResult> recordIntent(
            UsageScope scope,
            List<RunId> ancestorRunIds,
            ModelCallId modelCallId,
            AttemptId attemptId,
            String agentId,
            Operation operation,
            Purpose purpose,
            ModelRef requestedModel,
            Instant submittedAt) {
        TokenVector empty = GoogleUsageMapper.emptyUnknownVector(
                GoogleUsageMapper.SOURCE_SDK_SNAPSHOT, submittedAt, "intent before response");
        CallTimings timings = new CallTimings(
                submittedAt,
                Optional.of(submittedAt),
                Optional.empty(),
                Optional.empty(),
                Optional.empty(),
                Optional.empty(),
                Optional.empty(),
                Duration.ZERO,
                Duration.ZERO,
                Duration.ZERO,
                Set.of());
        AttemptUsage usage = new AttemptUsage(
                scope,
                modelCallId,
                attemptId,
                Optional.empty(),
                operation,
                purpose,
                requestedModel,
                Optional.empty(),
                projectRef,
                location,
                AttemptStatus.STARTED,
                empty,
                timings,
                Optional.empty(),
                0L,
                Coverage.PARTIAL,
                List.of("attempt started"));
        return submit(scope, ancestorRunIds, modelCallId, agentId, operation, purpose,
                Optional.of(usage), StreamMode.CUMULATIVE, submittedAt, false, false, Optional.empty());
    }

    /** Records a terminal physical attempt observation with optional SDK usage metadata. */
    public CompletionStage<IngestResult> recordTerminal(
            UsageScope scope,
            List<RunId> ancestorRunIds,
            ModelCallId modelCallId,
            AttemptId attemptId,
            String agentId,
            Operation operation,
            Purpose purpose,
            ModelRef requestedModel,
            Optional<ModelRef> resolvedModel,
            AttemptStatus terminalStatus,
            GenerateContentResponseUsageMetadata metadata,
            Instant submittedAt,
            Optional<Instant> firstChunk,
            Optional<Instant> firstVisibleText,
            Instant finishedAt,
            boolean selectedResult,
            String captureLayer) {
        boolean hasUsage = metadata != null;
        TokenVector vector = GoogleUsageMapper.fromSdkMetadata(metadata, finishedAt, hasUsage);
        Optional<RawUsageRef> rawRef = hasUsage
                ? Optional.of(rawWriter.writeSdkSnapshot(metadata, "audit:" + scope.namespace(), captureLayer))
                : Optional.empty();
        List<String> reasons = new ArrayList<>();
        Coverage coverage;
        if (!hasUsage) {
            coverage = Coverage.PARTIAL;
            reasons.add("terminal response lacked usageMetadata");
        } else if (!vector.discrepancies().isEmpty()) {
            coverage = Coverage.PARTIAL;
            reasons.addAll(vector.discrepancies());
        } else if (vector.providerTotal().value().isEmpty()) {
            coverage = Coverage.PARTIAL;
            reasons.add("providerTotal absent");
        } else {
            coverage = Coverage.COMPLETE;
        }
        Duration latency = Duration.between(submittedAt, finishedAt);
        if (latency.isNegative()) {
            latency = Duration.ZERO;
        }
        CallTimings timings = new CallTimings(
                submittedAt,
                Optional.of(submittedAt),
                firstChunk,
                firstVisibleText,
                firstChunk.isPresent() ? Optional.of(finishedAt) : Optional.empty(),
                Optional.of(finishedAt),
                Optional.of(latency),
                Duration.ZERO,
                Duration.ZERO,
                Duration.ZERO,
                Set.of());
        AttemptUsage usage = new AttemptUsage(
                scope,
                modelCallId,
                attemptId,
                Optional.empty(),
                operation,
                purpose,
                requestedModel,
                resolvedModel,
                projectRef,
                location,
                terminalStatus,
                vector,
                timings,
                rawRef,
                0L,
                coverage,
                reasons);
        boolean authoritativeFinal = hasUsage && vector.discrepancies().isEmpty();
        return submit(scope, ancestorRunIds, modelCallId, agentId, operation, purpose,
                Optional.of(usage), StreamMode.SINGLE, finishedAt, authoritativeFinal, selectedResult, Optional.empty());
    }

    /** Records an opaque logical coverage gap (e.g. hidden SDK retries or unattributable sends). */
    public CompletionStage<IngestResult> recordGap(
            UsageScope scope,
            List<RunId> ancestorRunIds,
            ModelCallId modelCallId,
            String agentId,
            Operation operation,
            Purpose purpose,
            String gapReason) {
        Instant now = clock.instant();
        return submit(scope, ancestorRunIds, modelCallId, agentId, operation, purpose,
                Optional.empty(), StreamMode.UNKNOWN, now, false, false, Optional.of(gapReason));
    }

    /** Builds and dispatches one {@link UsageObservation} to the trusted {@link UsageSink}. */
    private CompletionStage<IngestResult> submit(
            UsageScope scope,
            List<RunId> ancestorRunIds,
            ModelCallId modelCallId,
            String agentId,
            Operation operation,
            Purpose purpose,
            Optional<AttemptUsage> attempt,
            StreamMode mode,
            Instant observedAt,
            boolean authoritativeFinal,
            boolean selectedResult,
            Optional<String> gapReason) {
        long srcSeq = seqGen.getAndIncrement();
        String obsId = "obs_" + srcSeq + "_" + AdkChecks.randomBase64Url(8);
        UsageObservation obs = new UsageObservation(
                obsId,
                scope,
                ancestorRunIds,
                providerScope,
                modelCallId,
                agentId,
                operation,
                purpose,
                attempt,
                "adk-metered-gemini",
                srcSeq,
                mode,
                observedAt,
                authoritativeFinal,
                selectedResult,
                gapReason,
                Optional.empty());
        try {
            return sink.record(obs);
        } catch (Throwable t) {
            return CompletableFuture.failedFuture(t);
        }
    }
}
