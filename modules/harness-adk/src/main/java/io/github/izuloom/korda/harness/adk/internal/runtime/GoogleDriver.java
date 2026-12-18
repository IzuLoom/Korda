package io.github.izuloom.korda.harness.adk.internal.runtime;

import com.google.adk.agents.BaseAgent;
import com.google.adk.agents.RunConfig;
import com.google.adk.models.BaseLlm;
import com.google.adk.models.Gemini;
import com.google.adk.platform.UuidProvider;
import com.google.genai.Client;
import com.google.genai.types.Content;
import com.google.genai.types.Part;
import io.github.izuloom.korda.harness.AgentDriver;
import io.github.izuloom.korda.harness.CallContext;
import io.github.izuloom.korda.harness.Checkpoint;
import io.github.izuloom.korda.harness.ContextPolicy;
import io.github.izuloom.korda.harness.ContextSnapshot;
import io.github.izuloom.korda.harness.Durability;
import io.github.izuloom.korda.harness.Effect;
import io.github.izuloom.korda.harness.Message;
import io.github.izuloom.korda.harness.MessageDraft;
import io.github.izuloom.korda.harness.RegisteredTool;
import io.github.izuloom.korda.harness.Role;
import io.github.izuloom.korda.harness.RunChannel;
import io.github.izuloom.korda.harness.RunStore;
import io.github.izuloom.korda.harness.ToolKey;
import io.github.izuloom.korda.harness.ToolRegistry;
import io.github.izuloom.korda.harness.adk.AgentDefinition;
import io.github.izuloom.korda.harness.adk.CloudProfile;
import io.github.izuloom.korda.harness.adk.Scope;
import io.github.izuloom.korda.harness.adk.SessionJournal;
import io.github.izuloom.korda.harness.adk.internal.AdkChecks;
import io.github.izuloom.korda.harness.adk.internal.cloud.CloudIdentity;
import io.github.izuloom.korda.harness.adk.internal.cloud.InstructionResolver;
import io.github.izuloom.korda.harness.adk.internal.cloud.PolicyCheck;
import io.github.izuloom.korda.harness.adk.internal.context.ContextAdapter;
import io.github.izuloom.korda.harness.adk.internal.recovery.ProjectionPump;
import io.github.izuloom.korda.harness.adk.internal.session.JournalSessionService;
import io.github.izuloom.korda.harness.adk.internal.tool.ProposalDispatcher;
import io.github.izuloom.korda.harness.adk.internal.usage.AttemptCollector;
import io.github.izuloom.korda.harness.adk.internal.usage.RawUsageWriter;
import io.github.izuloom.korda.harness.adk.internal.usage.UsageRouter;
import io.github.izuloom.korda.harness.usage.ContextBudget;
import io.github.izuloom.korda.harness.usage.UsageSink;
import io.reactivex.rxjava3.core.Scheduler;
import io.reactivex.rxjava3.schedulers.Schedulers;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * Trusted {@link AgentDriver} implementation coordinating ADK {@link FrozenRunner} turns over HNS
 * {@link RunChannel} without introducing a second agent loop (AD-6 / AD-S08 / AD-R01..R04).
 *
 * <p>Performs zero cloud I/O during {@link #start()}, enforces the hard v1 admission ceilings
 * ({@code <= 16} concurrent runs per harness, {@code <= 4} per subject, failing excess with
 * {@code BUSY} before allocating any SDK session), resolves pinned instructions per admitted run,
 * delegates to {@link FrozenRunner}, and drains/closes owned resources cleanly on {@link #stop()}
 * without ever closing borrowed host stores, registries, catalogs, or executors.</p>
 */
public final class GoogleDriver implements AgentDriver {
    /** Hard v1 limit on concurrent active runs per harness instance. */
    public static final int MAX_CONCURRENT_RUNS = 16;

    /** Hard v1 limit on concurrent active runs per authenticated subject. */
    public static final int MAX_RUNS_PER_SUBJECT = 4;

    private final CloudProfile profile;
    private final CloudIdentity cloudIdentity;
    private final InstructionResolver instructionResolver;
    private final AgentDefinition rootAgent;
    private final RunStore runStore;
    private final SessionJournal sessionJournal;
    private final boolean durableMode;
    private final PolicyCheck policyCheck;
    private final ToolRegistry toolRegistry;
    private final ContextAdapter contextAdapter;
    private final UsageRouter usageRouter;
    private final RawUsageWriter rawUsageWriter;
    private final Clock clock;
    private final Executor worker;
    private final Function<AgentDefinition, BaseLlm> customLlmFactory;

    private final AtomicInteger activeRuns = new AtomicInteger();
    private final ConcurrentHashMap<String, AtomicInteger> activeBySubject = new ConcurrentHashMap<>();

    /** Constructs the trusted {@link GoogleDriver} without issuing any network calls. */
    public GoogleDriver(
            CloudProfile profile,
            CloudIdentity cloudIdentity,
            InstructionResolver instructionResolver,
            AgentDefinition rootAgent,
            RunStore runStore,
            SessionJournal sessionJournal,
            boolean durableMode,
            PolicyCheck policyCheck,
            ToolRegistry toolRegistry,
            ContextAdapter contextAdapter,
            UsageRouter usageRouter,
            Clock clock,
            Executor worker,
            Function<AgentDefinition, BaseLlm> customLlmFactory) {
        this.profile = AdkChecks.requireNonNull(profile, "profile");
        this.cloudIdentity = AdkChecks.requireNonNull(cloudIdentity, "cloudIdentity");
        this.instructionResolver = AdkChecks.requireNonNull(instructionResolver, "instructionResolver");
        this.rootAgent = AdkChecks.requireNonNull(rootAgent, "rootAgent");
        this.runStore = AdkChecks.requireNonNull(runStore, "runStore");
        this.sessionJournal = AdkChecks.requireNonNull(sessionJournal, "sessionJournal");
        this.durableMode = durableMode;
        this.policyCheck = AdkChecks.requireNonNull(policyCheck, "policyCheck");
        this.toolRegistry = AdkChecks.requireNonNull(toolRegistry, "toolRegistry");
        this.contextAdapter = AdkChecks.requireNonNull(contextAdapter, "contextAdapter");
        this.usageRouter = AdkChecks.requireNonNull(usageRouter, "usageRouter");
        this.rawUsageWriter = new RawUsageWriter(profile.apiVersion(), clock);
        this.clock = AdkChecks.requireNonNull(clock, "clock");
        this.worker = AdkChecks.requireNonNull(worker, "worker");
        this.customLlmFactory = customLlmFactory;
    }

    /**
     * Validates schema compatibility and durability configuration at startup without acquiring
     * subject credentials, resolving instructions, or sending any cloud requests.
     */
    @Override
    public CompletionStage<Void> start() {
        String traceId = AdkChecks.randomTraceId();
        if (durableMode) {
            if (runStore.schemaVersion() != 1 || runStore.durability() != Durability.DURABLE) {
                return CompletableFuture.failedFuture(AdkChecks.failure(
                        "JOURNAL_INCOMPATIBLE", "Durable mode requires schema v1 DURABLE RunStore", false, traceId));
            }
            if (sessionJournal.schemaVersion() != 1 || sessionJournal.durability() != Durability.DURABLE) {
                return CompletableFuture.failedFuture(AdkChecks.failure(
                        "JOURNAL_INCOMPATIBLE", "Durable mode requires schema v1 DURABLE SessionJournal", false, traceId));
            }
        }
        if (!profile.egressPolicy().approvedRegions().contains(profile.location())) {
            return CompletableFuture.failedFuture(AdkChecks.failure(
                    "EGRESS_DENIED", "CloudProfile location is not approved", false, traceId));
        }
        return CompletableFuture.completedFuture(null);
    }

    /** {@inheritDoc} */
    @Override
    public CompletionStage<Boolean> permits(String operation, String resourceDigest, CallContext caller) {
        return policyCheck.permitsLocal(operation, resourceDigest, caller);
    }

    /** {@inheritDoc} */
    @Override
    public CompletionStage<ContextBudget> measure(ContextSnapshot snapshot, CallContext caller) {
        return contextAdapter.measure(snapshot, caller);
    }

    /** {@inheritDoc} */
    @Override
    public CompletionStage<ContextSnapshot> compact(
            ContextSnapshot snapshot, ContextPolicy policy, CallContext caller) {
        return contextAdapter.compact(snapshot, policy, caller);
    }

    /**
     * Drives one admitted run over {@code channel}, enforcing admission concurrency ceilings,
     * resolving pinned instructions and authorized tools, running the isolated {@link FrozenRunner},
     * and committing the terminal outcome.
     */
    @Override
    public CompletionStage<Void> drive(RunChannel channel, Optional<Checkpoint> resume) {
        AdkChecks.requireNonNull(channel, "channel");
        AdkChecks.requireOptional(resume, "resume");
        String traceId = channel.caller().requestId();
        String subjectKey = channel.caller().namespace() + ":" + channel.caller().subject();

        if (!acquireRunSlot(subjectKey)) {
            return CompletableFuture.failedFuture(AdkChecks.failure(
                    "BUSY", "Concurrent run ceiling reached (max 16 per harness, 4 per subject)", true, traceId));
        }

        return CompletableFuture.runAsync(() -> executeRun(channel, resume, traceId), worker)
                .whenComplete((v, err) -> releaseRunSlot(subjectKey));
    }

    /** Executes the full run lifecycle on the bounded worker executor. */
    private void executeRun(RunChannel channel, Optional<Checkpoint> resume, String traceId) {
        List<Client> ownedClients = new ArrayList<>();
        FrozenRunner frozenRunner = null;
        try {
            if (resume.isPresent() && !durableMode) {
                throw AdkChecks.failure("RESUME_UNSUPPORTED", "Ephemeral mode cannot resume checkpoints", false, traceId);
            }
            Scope scope = PolicyCheck.toScope(channel.caller());
            if (!scope.deadline().isAfter(clock.instant())) {
                throw AdkChecks.failure("DEADLINE", "Caller deadline expired before run start", false, traceId);
            }

            // Resolve and verify all pinned instructions in the agent tree.
            Map<String, String> verifiedInstructions = new HashMap<>();
            resolveInstructions(rootAgent, scope, traceId, verifiedInstructions);

            // Resolve authorized tools declared on the agent tree.
            Map<ToolKey, RegisteredTool<?, ?>> resolvedTools = new HashMap<>();
            resolveTools(rootAgent, channel.caller(), resolvedTools);
            boolean hasMutatingTools = resolvedTools.values().stream()
                    .anyMatch(rt -> rt.definition().effect() != Effect.READ);

            // Prepare usage collector for this run's partition.
            UsageSink sink = usageRouter.sinkFor(channel.caller()).toCompletableFuture().join();
            AttemptCollector collector = new AttemptCollector(
                    sink, usageRouter.providerScope(), profile.project(), profile.location(), rawUsageWriter, clock);

            // Resolve history and isolate current input as newMessage (never duplicated).
            List<Message> history = channel.history().toCompletableFuture().join();
            Content newMessage = extractLastUserMessage(history, traceId);

            // Wire journal-backed session service and projection pump.
            ProjectionPump pump = new ProjectionPump(sessionJournal);
            JournalSessionService sessionService = new JournalSessionService(
                    sessionJournal,
                    channel.caller().namespace(),
                    channel.request().sessionId(),
                    channel.request().branchId(),
                    () -> channel.writer().toCompletableFuture().join(),
                    committed -> pump.drainPending(committed.key(), channel, ev -> List.of())
                            .toCompletableFuture().join(),
                    clock);

            String userRef = channel.caller().subject();
            String sessionRef = "s_" + channel.request().sessionId().value() + "_" + channel.request().branchId().value();
            sessionRef = sessionRef.replaceAll("[^A-Za-z0-9_-]", "_");
            if (sessionRef.length() > 128) {
                sessionRef = "s_" + AdkChecks.sha256Utf8(sessionRef);
            }
            if (sessionService.getSession(rootAgent.name(), userRef, sessionRef, Optional.empty()).blockingGet() == null) {
                sessionService.createSession(rootAgent.name(), userRef, Map.of(), sessionRef).blockingGet();
            }

            // Build per-node BaseLlm factory (either test double or real Vertex enterprise Gemini).
            Function<AgentDefinition, BaseLlm> llmFactory = customLlmFactory != null
                    ? customLlmFactory
                    : node -> {
                        var creds = cloudIdentity.resolveCredentials(scope, traceId).toCompletableFuture().join();
                        Client client = cloudIdentity.buildEnterpriseClient(creds, traceId);
                        ownedClients.add(client);
                        return Gemini.builder().modelName(node.model().name()).apiClient(client).build();
                    };

            AtomicInteger rootBudget = new AtomicInteger(Math.min(
                    Math.max(1, channel.request().limits().maxModelCalls()), FrozenRunner.MAX_LLM_CALLS_CAP));
            ProposalDispatcher dispatcher = new ProposalDispatcher(channel, policyCheck, clock);
            Scheduler rxScheduler = Schedulers.from(worker);
            BaseAgent adkRoot = RootFactory.buildTree(
                    rootAgent,
                    verifiedInstructions,
                    resolvedTools,
                    llmFactory,
                    channel,
                    rootBudget,
                    policyCheck,
                    collector,
                    dispatcher,
                    rxScheduler,
                    clock);

            frozenRunner = new FrozenRunner(
                    rootAgent.name(),
                    adkRoot,
                    sessionService,
                    rxScheduler,
                    clock,
                    UuidProvider.SYSTEM,
                    durableMode,
                    Optional.empty());

            RunConfig runConfig = FrozenRunner.buildRunConfig(rootBudget.get(), false, hasMutatingTools);
            OrderedSubscriber.ObservationOutcome outcome = frozenRunner
                    .runFresh(userRef, sessionRef, newMessage, runConfig, traceId)
                    .toCompletableFuture().join();

            if (outcome.finalText().isPresent()) {
                MessageDraft draft = new MessageDraft(
                        channel.request().branchId(),
                        Role.ASSISTANT,
                        List.of(new io.github.izuloom.korda.harness.Part.Text("p1", outcome.finalText().get())),
                        "adk");
                channel.finish(Optional.of(draft), Optional.empty()).toCompletableFuture().join();
            } else {
                channel.finish(Optional.empty(), Optional.empty()).toCompletableFuture().join();
            }
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null && t instanceof java.util.concurrent.CompletionException
                    ? t.getCause() : t;
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            throw AdkChecks.failure("UNAVAILABLE", "Run execution failed", false, traceId);
        } finally {
            if (frozenRunner != null) {
                frozenRunner.close();
            }
            for (Client client : ownedClients) {
                try {
                    client.close();
                } catch (Throwable ignored) {
                    // Best-effort close of owned SDK clients.
                }
            }
        }
    }

    /** Closes owned cloud identity cache and usage ledgers without closing borrowed host resources. */
    @Override
    public CompletionStage<Void> stop() {
        usageRouter.close();
        cloudIdentity.close();
        return CompletableFuture.completedFuture(null);
    }

    /** Atomically reserves one global and one per-subject run concurrency permit. */
    private boolean acquireRunSlot(String subjectKey) {
        while (true) {
            int cur = activeRuns.get();
            if (cur >= MAX_CONCURRENT_RUNS) {
                return false;
            }
            if (activeRuns.compareAndSet(cur, cur + 1)) {
                break;
            }
        }
        AtomicInteger subjCount = activeBySubject.computeIfAbsent(subjectKey, k -> new AtomicInteger());
        while (true) {
            int cur = subjCount.get();
            if (cur >= MAX_RUNS_PER_SUBJECT) {
                activeRuns.decrementAndGet();
                return false;
            }
            if (subjCount.compareAndSet(cur, cur + 1)) {
                return true;
            }
        }
    }

    /** Releases the global and per-subject run concurrency permits. */
    private void releaseRunSlot(String subjectKey) {
        activeRuns.decrementAndGet();
        AtomicInteger subjCount = activeBySubject.get(subjectKey);
        if (subjCount != null) {
            subjCount.decrementAndGet();
        }
    }

    /** Recursively resolves and verifies pinned instruction text for every node in {@code node}. */
    private void resolveInstructions(
            AgentDefinition node, Scope scope, String traceId, Map<String, String> out) {
        String verified = instructionResolver.resolveVerified(node.instructionRef(), scope, traceId)
                .toCompletableFuture().join();
        out.put(node.name(), verified);
        for (AgentDefinition child : node.children()) {
            resolveInstructions(child, scope, traceId, out);
        }
    }

    /** Recursively resolves authorized tools referenced by every node in {@code node}. */
    private void resolveTools(
            AgentDefinition node, CallContext caller, Map<ToolKey, RegisteredTool<?, ?>> out) {
        for (ToolKey key : node.toolKeys()) {
            if (!out.containsKey(key)) {
                RegisteredTool<?, ?> resolved = toolRegistry.resolve(key, caller).toCompletableFuture().join();
                out.put(key, resolved);
            }
        }
        for (AgentDefinition child : node.children()) {
            resolveTools(child, caller, out);
        }
    }

    /** Extracts the last committed USER message as the ADK {@code newMessage} input. */
    private static Content extractLastUserMessage(List<Message> history, String traceId) {
        if (history == null || history.isEmpty()) {
            throw AdkChecks.failure("INVALID_ARGUMENT", "Run history is empty", false, traceId);
        }
        Message last = history.getLast();
        StringBuilder sb = new StringBuilder();
        for (io.github.izuloom.korda.harness.Part p : last.parts()) {
            if (p instanceof io.github.izuloom.korda.harness.Part.Text tp) {
                if (!sb.isEmpty()) {
                    sb.append('\n');
                }
                sb.append(tp.text());
            }
        }
        return Content.builder()
                .role("user")
                .parts(List.of(Part.fromText(sb.toString())))
                .build();
    }
}
