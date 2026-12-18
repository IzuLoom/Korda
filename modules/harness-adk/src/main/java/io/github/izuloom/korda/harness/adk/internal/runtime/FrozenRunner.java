package io.github.izuloom.korda.harness.adk.internal.runtime;

import com.google.adk.agents.BaseAgent;
import com.google.adk.agents.RunConfig;
import com.google.adk.apps.App;
import com.google.adk.apps.ResumabilityConfig;
import com.google.adk.events.Event;
import com.google.adk.models.FileUriPolicy;
import com.google.adk.platform.UuidProvider;
import com.google.adk.runner.Runner;
import com.google.adk.sessions.BaseSessionService;
import com.google.adk.summarizer.EventsCompactionConfig;
import com.google.genai.types.Content;
import io.github.izuloom.korda.harness.adk.internal.AdkChecks;
import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.core.Scheduler;
import java.time.InstantSource;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Immutable per-run ADK {@link App} and {@link Runner} lifecycle wrapper (AD-6 / AD-S01 / AD-R03).
 *
 * <p>Configures {@code FileUriPolicy.denyAll()}, passes {@link App} exclusively via
 * {@code Runner.builder().app(app)} with the journal-backed {@link BaseSessionService}, bounded
 * scheduler, injected clock, and UUID provider. Enforces {@code autoCreateSession(false)} and
 * {@code maxLlmCalls = min(remaining, 32)}, subscribes exactly once to the cold {@link Flowable},
 * and awaits {@link Runner#close()} idempotently on shutdown.</p>
 */
public final class FrozenRunner implements AutoCloseable {
    /** Hard v1 cap on ADK {@code maxLlmCalls} per invocation. */
    public static final int MAX_LLM_CALLS_CAP = 32;

    private final Runner runner;
    private final String rootAgentName;
    private final AtomicBoolean closed = new AtomicBoolean();

    /**
     * Builds an immutable {@link App} and {@link Runner} for a single active run.
     *
     * @param appName root agent name matching {@code EnginePorts.app}
     * @param rootAgent isolated ADK root agent tree for this run
     * @param sessionService journal-backed {@link BaseSessionService}
     * @param scheduler bounded RxJava scheduler
     * @param instantSource injected UTC clock
     * @param uuidProvider deterministic or secure UUID generator
     * @param resumable whether explicit ADK resumability is enabled for this durable root
     * @param compaction optional metered {@link EventsCompactionConfig}
     */
    public FrozenRunner(
            String appName,
            BaseAgent rootAgent,
            BaseSessionService sessionService,
            Scheduler scheduler,
            InstantSource instantSource,
            UuidProvider uuidProvider,
            boolean resumable,
            Optional<EventsCompactionConfig> compaction) {
        AdkChecks.requireNonBlank(appName, "appName");
        AdkChecks.requireNonNull(rootAgent, "rootAgent");
        AdkChecks.requireNonNull(sessionService, "sessionService");
        AdkChecks.requireNonNull(scheduler, "scheduler");
        AdkChecks.requireNonNull(instantSource, "instantSource");
        AdkChecks.requireNonNull(uuidProvider, "uuidProvider");
        AdkChecks.requireOptional(compaction, "compaction");

        App.Builder appBuilder = App.builder()
                .name(appName)
                .rootAgent(rootAgent)
                .fileUriPolicy(FileUriPolicy.denyAll());
        if (resumable) {
            appBuilder.resumabilityConfig(ResumabilityConfig.builder().resumable(true).build());
        }
        compaction.ifPresent(appBuilder::eventsCompactionConfig);
        App app = appBuilder.build();

        this.runner = Runner.builder()
                .app(app)
                .sessionService(sessionService)
                .scheduler(scheduler)
                .instantSource(instantSource)
                .uuidProvider(uuidProvider)
                .build();
        this.rootAgentName = rootAgent.name();
    }

    /**
     * Builds a validated {@link RunConfig} with {@code autoCreateSession(false)}, bounded
     * {@code maxLlmCalls <= 32}, explicit streaming mode, and explicit tool execution mode.
     */
    public static RunConfig buildRunConfig(
            int remainingBudget, boolean streaming, boolean hasMutatingTools) {
        if (remainingBudget <= 0) {
            throw AdkChecks.failure("LIMIT", "Remaining model call budget must be positive", false, AdkChecks.randomTraceId());
        }
        int maxCalls = Math.min(remainingBudget, MAX_LLM_CALLS_CAP);
        RunConfig.StreamingMode streamMode = streaming
                ? RunConfig.StreamingMode.SSE
                : RunConfig.StreamingMode.NONE;
        RunConfig.ToolExecutionMode toolMode = hasMutatingTools
                ? RunConfig.ToolExecutionMode.SEQUENTIAL
                : RunConfig.ToolExecutionMode.PARALLEL;
        return RunConfig.builder()
                .autoCreateSession(false)
                .maxLlmCalls(maxCalls)
                .streamingMode(streamMode)
                .toolExecutionMode(toolMode)
                .build();
    }

    /**
     * Invokes the four-argument fresh {@code Runner.runAsync(userId, sessionId, newMessage, runConfig)}
     * and subscribes exactly once via {@link OrderedSubscriber}.
     */
    public CompletionStage<OrderedSubscriber.ObservationOutcome> runFresh(
            String userId, String sessionId, Content newMessage, RunConfig runConfig, String traceId) {
        Flowable<Event> flow = runner.runAsync(userId, sessionId, newMessage, runConfig);
        OrderedSubscriber sub = new OrderedSubscriber(rootAgentName, traceId);
        flow.subscribe(sub);
        return sub.completion();
    }

    /**
     * Invokes the six-argument cold resume overload
     * {@code Runner.runAsync(userId, sessionId, invocationId, newMessage, runConfig, stateDelta)}
     * with the verified stored {@code invocationId} at position 3 (AD-R03).
     */
    public CompletionStage<OrderedSubscriber.ObservationOutcome> runColdResume(
            String userId,
            String sessionId,
            String invocationId,
            Content newMessage,
            RunConfig runConfig,
            Map<String, Object> stateDelta,
            String traceId) {
        AdkChecks.requireNonBlank(invocationId, "invocationId");
        Flowable<Event> flow = runner.runAsync(
                userId, sessionId, invocationId, newMessage, runConfig, stateDelta != null ? stateDelta : Map.of());
        OrderedSubscriber sub = new OrderedSubscriber(rootAgentName, traceId);
        flow.subscribe(sub);
        return sub.completion();
    }

    /** Returns the underlying ADK {@link Runner} for package-internal testing. */
    public Runner rawRunner() {
        return runner;
    }

    /** Idempotently awaits {@link Runner#close()} as a Completable. */
    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            try {
                runner.close().blockingAwait();
            } catch (Throwable ignored) {
                // Best-effort cleanup of runner state.
            }
        }
    }
}
