package example.korda.harness;

import io.github.izuloom.korda.harness.AgentDriver;
import io.github.izuloom.korda.harness.ApprovalMode;
import io.github.izuloom.korda.harness.AttemptId;
import io.github.izuloom.korda.harness.Branch;
import io.github.izuloom.korda.harness.BranchDiff;
import io.github.izuloom.korda.harness.BranchId;
import io.github.izuloom.korda.harness.CallContext;
import io.github.izuloom.korda.harness.Checkpoint;
import io.github.izuloom.korda.harness.CheckpointId;
import io.github.izuloom.korda.harness.ContextPolicy;
import io.github.izuloom.korda.harness.ContextQuery;
import io.github.izuloom.korda.harness.ContextSnapshot;
import io.github.izuloom.korda.harness.Cursor;
import io.github.izuloom.korda.harness.Direction;
import io.github.izuloom.korda.harness.DrainReport;
import io.github.izuloom.korda.harness.Durability;
import io.github.izuloom.korda.harness.Effect;
import io.github.izuloom.korda.harness.EnginePorts;
import io.github.izuloom.korda.harness.GenerationOptions;
import io.github.izuloom.korda.harness.Harness;
import io.github.izuloom.korda.harness.HarnessException;
import io.github.izuloom.korda.harness.HarnessState;
import io.github.izuloom.korda.harness.Harnesses;
import io.github.izuloom.korda.harness.Head;
import io.github.izuloom.korda.harness.Hit;
import io.github.izuloom.korda.harness.Locator;
import io.github.izuloom.korda.harness.Message;
import io.github.izuloom.korda.harness.MessageDraft;
import io.github.izuloom.korda.harness.ModelCallId;
import io.github.izuloom.korda.harness.ModelCard;
import io.github.izuloom.korda.harness.ModelCatalog;
import io.github.izuloom.korda.harness.ModelCheck;
import io.github.izuloom.korda.harness.ModelFeature;
import io.github.izuloom.korda.harness.ModelFilter;
import io.github.izuloom.korda.harness.ModelReason;
import io.github.izuloom.korda.harness.ModelRef;
import io.github.izuloom.korda.harness.ModelSelection;
import io.github.izuloom.korda.harness.Page;
import io.github.izuloom.korda.harness.Part;
import io.github.izuloom.korda.harness.Problem;
import io.github.izuloom.korda.harness.QuerySpec;
import io.github.izuloom.korda.harness.ReadyReport;
import io.github.izuloom.korda.harness.ResumeDecision;
import io.github.izuloom.korda.harness.ResumeRequest;
import io.github.izuloom.korda.harness.ResumeStatus;
import io.github.izuloom.korda.harness.RetrievalPage;
import io.github.izuloom.korda.harness.RetrievalPlan;
import io.github.izuloom.korda.harness.RetryClass;
import io.github.izuloom.korda.harness.Role;
import io.github.izuloom.korda.harness.RunChannel;
import io.github.izuloom.korda.harness.RunEvent;
import io.github.izuloom.korda.harness.RunHandle;
import io.github.izuloom.korda.harness.RunId;
import io.github.izuloom.korda.harness.RunLimits;
import io.github.izuloom.korda.harness.RunRequest;
import io.github.izuloom.korda.harness.RunSnapshot;
import io.github.izuloom.korda.harness.RunState;
import io.github.izuloom.korda.harness.RunStore;
import io.github.izuloom.korda.harness.Session;
import io.github.izuloom.korda.harness.SessionId;
import io.github.izuloom.korda.harness.SessionSpec;
import io.github.izuloom.korda.harness.SessionState;
import io.github.izuloom.korda.harness.SourceRef;
import io.github.izuloom.korda.harness.Support;
import io.github.izuloom.korda.harness.ToolCodec;
import io.github.izuloom.korda.harness.ToolDefinition;
import io.github.izuloom.korda.harness.ToolHandler;
import io.github.izuloom.korda.harness.ToolKey;
import io.github.izuloom.korda.harness.ToolRegistry;
import io.github.izuloom.korda.harness.ToolResult;
import io.github.izuloom.korda.harness.ToolStatus;
import io.github.izuloom.korda.harness.usage.AttemptStatus;
import io.github.izuloom.korda.harness.usage.AttemptUsage;
import io.github.izuloom.korda.harness.usage.BudgetCalculator;
import io.github.izuloom.korda.harness.usage.BudgetInput;
import io.github.izuloom.korda.harness.usage.CallTimings;
import io.github.izuloom.korda.harness.usage.Confidence;
import io.github.izuloom.korda.harness.usage.ContextBudget;
import io.github.izuloom.korda.harness.usage.CorrectionReceipt;
import io.github.izuloom.korda.harness.usage.Count;
import io.github.izuloom.korda.harness.usage.CountState;
import io.github.izuloom.korda.harness.usage.Coverage;
import io.github.izuloom.korda.harness.usage.IngestResult;
import io.github.izuloom.korda.harness.usage.IngestStatus;
import io.github.izuloom.korda.harness.usage.Operation;
import io.github.izuloom.korda.harness.usage.Purpose;
import io.github.izuloom.korda.harness.usage.RollupOptions;
import io.github.izuloom.korda.harness.usage.StoreCommit;
import io.github.izuloom.korda.harness.usage.StoreEntry;
import io.github.izuloom.korda.harness.usage.StoreHead;
import io.github.izuloom.korda.harness.usage.StreamMode;
import io.github.izuloom.korda.harness.usage.TokenVector;
import io.github.izuloom.korda.harness.usage.UsageAccess;
import io.github.izuloom.korda.harness.usage.UsageCorrection;
import io.github.izuloom.korda.harness.usage.UsageLedger;
import io.github.izuloom.korda.harness.usage.UsageLedgers;
import io.github.izuloom.korda.harness.usage.UsageObservation;
import io.github.izuloom.korda.harness.usage.UsageScope;
import io.github.izuloom.korda.harness.usage.UsageStore;
import io.github.izuloom.korda.harness.usage.UsageSummary;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Standalone external consumer verifying the full public {@code harness-api} and
 * {@code harness-api.usage} surface across JVM and GraalVM Native Image runtimes.
 */
public final class HarnessApiConsumerApp {
    private static final HexFormat HEX = HexFormat.of();
    private static final Instant BASE_TIME = Instant.parse("2030-01-01T00:00:00Z");
    private static final ModelRef PRIMARY_MODEL = new ModelRef("google", "gemini-2.5-pro", "001");
    private static final String EXPECTED_RRF_X_HEX = "0x1.0c9714fbcda3bp-5";
    private static final String EXPECTED_RRF_Y_HEX = "0x1.062928c418a4ap-5";

    /** Prevents instantiation of this standalone consumer entry point. */
    private HarnessApiConsumerApp() {}

    /**
     * Runs end-to-end public API checks for retrieval fusion, harness lifecycle, event streaming,
     * tool registry security boundaries, capacity budgeting, and usage ledger accounting.
     *
     * @param args unused command-line arguments
     * @throws Exception if any verification step fails unexpectedly
     */
    public static void main(String[] args) throws Exception {
        Clock clock = Clock.fixed(BASE_TIME, ZoneOffset.UTC);
        ExecutorService worker = Executors.newFixedThreadPool(4);
        try {
            verifyRrfFusion();
            verifyBudgetCalculator();
            verifyUsageLedger(clock, worker);
            verifyHarnessLifecycle(clock, worker);
            System.out.println("harness-api-consumer: OK rrf=" + EXPECTED_RRF_X_HEX + "," + EXPECTED_RRF_Y_HEX
                    + " budget=6100/5076/24 ledger=3050/3060/18/5");
        } finally {
            worker.shutdownNow();
            worker.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    /** Verifies exact RRF60 reciprocal-rank fusion scores and lexical tie-breaking via {@link Harnesses#fuse}. */
    private static void verifyRrfFusion() {
        SourceRef source = new SourceRef("corpus", "doc-1", "v1", sha256("doc-1-v1"));
        SourceRef failedSource = new SourceRef("corpus", "doc-timeout", "v1", sha256("doc-timeout-v1"));
        Hit hitX = makeHit("chunk-x", source, "alpha", 0.95);
        Hit hitY = makeHit("chunk-y", source, "beta", 0.80);
        Hit hitZ = makeHit("chunk-z", source, "gamma", 0.70);

        QuerySpec query = new QuerySpec(
                "exact fusion",
                Set.of(source, failedSource),
                Set.of("retrieval:read"),
                Map.of("lang", "en"),
                2,
                BASE_TIME.plusSeconds(60),
                true);
        RetrievalPlan plan = new RetrievalPlan(query, List.of(source, failedSource), sha256("policy-v1"), 1L);

        Problem timeout = new Problem("TIMEOUT", "Source timed out", true, Optional.empty(), "trace-rrf", Map.of());
        Map<String, RetrievalPage> streams = new LinkedHashMap<>();
        streams.put("a", new RetrievalPage(List.of(hitX, hitX, hitY, hitZ), Map.of(), Optional.empty()));
        streams.put("b", new RetrievalPage(List.of(hitX, hitZ, hitY), Map.of(failedSource, timeout), Optional.empty()));

        RetrievalPage fused = Harnesses.fuse(plan, streams);
        assertEquals(2, fused.hits().size(), "topK=2 fused hit count");
        assertEquals("chunk-x", fused.hits().get(0).chunkId(), "rank 1 chunk");
        assertEquals("chunk-y", fused.hits().get(1).chunkId(), "rank 2 tie-break winner");
        assertEquals("RRF60", fused.hits().get(0).scoreKind(), "RRF60 scoreKind");
        assertEquals(Direction.HIGHER_FIRST, fused.hits().get(0).direction(), "RRF60 direction");
        assertEquals(EXPECTED_RRF_X_HEX, Double.toHexString(fused.hits().get(0).score()), "exact 2/61 hex score");
        assertEquals(EXPECTED_RRF_Y_HEX, Double.toHexString(fused.hits().get(1).score()), "exact 125/3906 hex score");
        assertTrue(fused.unavailable().containsKey(failedSource), "unavailable source preserved");
        assertTrue(fused.next().isEmpty(), "fuse returns terminal page");
    }

    /** Verifies pure capacity admission arithmetic for independent, shared, overflow, and invalid reserve cases. */
    private static void verifyBudgetCalculator() {
        Head head = new Head(Optional.empty(), 0L);
        String digest = sha256("budget-request-v1");
        Count inputLimit = counted(8192L);
        Count outputLimit = counted(2048L);
        Count sharedLimit = counted(8192L);
        Count noCombined = notApplicable("independent_limits");

        ContextBudget independent = BudgetCalculator.calculate(new BudgetInput(
                PRIMARY_MODEL, head, inputLimit, outputLimit, noCombined, false,
                1024L, 192L, counted(1900L), Optional.empty(), List.of(), digest, digest, BASE_TIME, true));
        assertEquals(6100L, independent.remainingInput().value().orElseThrow(), "independent remaining 6100");
        assertEquals(0L, independent.overflow().value().orElseThrow(), "independent overflow 0");
        assertEquals(Confidence.EXACT, independent.confidence(), "independent exact confidence");

        ContextBudget shared = BudgetCalculator.calculate(new BudgetInput(
                PRIMARY_MODEL, head, inputLimit, outputLimit, sharedLimit, true,
                1024L, 192L, counted(1900L), Optional.empty(), List.of(), digest, digest, BASE_TIME, true));
        assertEquals(5076L, shared.remainingInput().value().orElseThrow(), "shared remaining 5076");
        assertEquals(0L, shared.overflow().value().orElseThrow(), "shared overflow 0");
        assertEquals(Confidence.EXACT, shared.confidence(), "shared exact confidence");

        ContextBudget overflow = BudgetCalculator.calculate(new BudgetInput(
                PRIMARY_MODEL, head, inputLimit, outputLimit, sharedLimit, true,
                1024L, 192L, counted(7000L), Optional.empty(), List.of(), digest, digest, BASE_TIME, true));
        assertEquals(0L, overflow.remainingInput().value().orElseThrow(), "overflow remaining 0");
        assertEquals(24L, overflow.overflow().value().orElseThrow(), "shared overflow 24");
        assertEquals(Confidence.EXACT, overflow.confidence(), "overflow exact confidence");

        HarnessException reserveError = expectHarnessException(() -> BudgetCalculator.calculate(new BudgetInput(
                PRIMARY_MODEL, head, inputLimit, counted(512L), noCombined, false,
                1024L, 192L, counted(1900L), Optional.empty(), List.of(), digest, digest, BASE_TIME, true)));
        assertEquals("INVALID_RESERVE", reserveError.problem().code(), "invalid reserve error code");
    }

    /**
     * Verifies {@link UsageLedgers#open}, authoritative recording, revision corrections across
     * watermarks, ancestor run rollups, and out-of-order {@link StreamMode#DELTA} confirmation.
     *
     * @param clock deterministic UTC clock
     * @param worker shared worker executor
     */
    private static void verifyUsageLedger(Clock clock, ExecutorService worker) {
        InMemoryUsageStore store = new InMemoryUsageStore(false);
        AllowAllUsageAccess access = new AllowAllUsageAccess();
        UsageLedger ledger = UsageLedgers.open("consumer-part", store, access, clock, worker);
        try {
            join(ledger.recover());
            CallContext caller = caller("req-usage", "idem-usage");
            SessionId sessionId = new SessionId("sess-usage-1");
            RunId runId = new RunId("run-usage-1");
            ModelCallId mcA = new ModelCallId("mc-a");
            ModelCallId mcB = new ModelCallId("mc-b");

            TokenVector vecA = generateVector(1200L, 300L, 80L, 20L, 0L, 1300L);
            TokenVector vecB = generateVector(1600L, 300L, 100L, 40L, 10L, 1750L);
            TokenVector vecB2 = generateVector(1600L, 300L, 110L, 40L, 10L, 1760L);

            IngestResult resA = join(ledger.sink().record(singleObs(
                    "obs-a", sessionId, runId, List.of(), mcA, new AttemptId("att-a"),
                    vecA, BASE_TIME.plusMillis(10))));
            assertEquals(IngestStatus.RECORDED, resA.status(), "record A");

            IngestResult resB = join(ledger.sink().record(singleObs(
                    "obs-b", sessionId, runId, List.of(), mcB, new AttemptId("att-b"),
                    vecB, BASE_TIME.plusMillis(20))));
            assertEquals(IngestStatus.RECORDED, resB.status(), "record B");

            RollupOptions current = new RollupOptions(true, OptionalLong.empty(), Optional.empty(), Optional.empty());
            UsageSummary sumAB = join(ledger.service().session(sessionId, current, caller));
            assertEquals(3050L, subtotal(sumAB, "providerTotal"), "A + B total 3050");
            assertEquals(2200L, subtotal(sumAB, "uncachedInput"), "A + B uncached input 2200");

            CorrectionReceipt receipt = join(ledger.sink().correct(new UsageCorrection(
                    resB.factId(), "corr-b-2", 1L, vecB2, sha256("proof-b-rev2"),
                    BASE_TIME.plusMillis(30), "provider_reconciliation")));
            assertEquals(2L, receipt.revision(), "B revision 2");

            RollupOptions wm2 = new RollupOptions(true, OptionalLong.of(2L), Optional.empty(), Optional.empty());
            RollupOptions wm3 = new RollupOptions(true, OptionalLong.of(3L), Optional.empty(), Optional.empty());
            assertEquals(3050L, subtotal(join(ledger.service().session(sessionId, wm2, caller)), "providerTotal"),
                    "watermark 2 stays 3050");
            assertEquals(3060L, subtotal(join(ledger.service().session(sessionId, wm3, caller)), "providerTotal"),
                    "watermark 3 advances to 3060");

            // Ancestor rollup: root r0 (7), middle r1 (no direct call), leaf r2 (11) -> r0 inclusive 18, direct 7, r1 inclusive 11.
            SessionId treeSession = new SessionId("sess-tree");
            RunId r0 = new RunId("run-r0");
            RunId r1 = new RunId("run-r1");
            RunId r2 = new RunId("run-r2");
            join(ledger.sink().record(singleObs(
                    "obs-r0", treeSession, r0, List.of(), new ModelCallId("mc-r0"), new AttemptId("att-r0"),
                    generateVector(7L, 0L, 0L, 0L, 0L, 7L), BASE_TIME.plusMillis(40))));
            join(ledger.sink().record(singleObs(
                    "obs-r2", treeSession, r2, List.of(r0, r1), new ModelCallId("mc-r2"), new AttemptId("att-r2"),
                    generateVector(11L, 0L, 0L, 0L, 0L, 11L), BASE_TIME.plusMillis(50))));

            RollupOptions directOnly = new RollupOptions(false, OptionalLong.empty(), Optional.empty(), Optional.empty());
            assertEquals(18L, subtotal(join(ledger.service().run(r0, current, caller)), "providerTotal"), "r0 inclusive 18");
            assertEquals(7L, subtotal(join(ledger.service().run(r0, directOnly, caller)), "providerTotal"), "r0 direct 7");
            assertEquals(11L, subtotal(join(ledger.service().run(r1, current, caller)), "providerTotal"), "r1 inclusive 11");
            assertEquals(18L, subtotal(join(ledger.service().session(treeSession, current, caller)), "providerTotal"),
                    "tree session inclusive 18");

            // Out-of-order DELTA chunks: (1, 2), (3, 3, final), (2, 0) -> confirmed providerTotal = 5.
            SessionId deltaSession = new SessionId("sess-delta");
            RunId deltaRun = new RunId("run-delta");
            ModelCallId deltaCall = new ModelCallId("mc-delta");
            AttemptId deltaAttempt = new AttemptId("att-delta");
            join(ledger.sink().record(deltaObs(
                    "obs-d1", deltaSession, deltaRun, deltaCall, deltaAttempt, 1L, 2L, false)));
            join(ledger.sink().record(deltaObs(
                    "obs-d3", deltaSession, deltaRun, deltaCall, deltaAttempt, 3L, 3L, true)));
            UsageSummary beforeGapClosed = join(ledger.service().run(deltaRun, current, caller));
            assertEquals(0L, beforeGapClosed.confirmedAttempts(), "gap keeps DELTA provisional");

            join(ledger.sink().record(deltaObs(
                    "obs-d2", deltaSession, deltaRun, deltaCall, deltaAttempt, 2L, 0L, false)));
            UsageSummary afterGapClosed = join(ledger.service().run(deltaRun, current, caller));
            assertEquals(1L, afterGapClosed.confirmedAttempts(), "DELTA confirmed after chunk 2");
            assertEquals(5L, subtotal(afterGapClosed, "providerTotal"), "DELTA 2+0+3=5");

            join(ledger.flush());
        } finally {
            ledger.close();
            ledger.close();
        }
    }

    /**
     * Verifies full {@link Harness} lifecycle, sessions, messages, branching, deterministic run
     * execution with {@link Flow.Subscriber} streaming, facade security enforcement, ephemeral resume
     * refusal, and graceful drain/close.
     *
     * @param clock deterministic UTC clock
     * @param worker shared worker executor
     * @throws Exception if waiting for streamed events is interrupted
     */
    private static void verifyHarnessLifecycle(Clock clock, ExecutorService worker) throws Exception {
        ToolRegistry registry = Harnesses.registry();
        ToolKey echoKey = new ToolKey("consumer", "echo", "1");
        ToolCodec<String> codec = new SimpleStringCodec();
        ToolDefinition<String, String> echoDef = new ToolDefinition<>(
                echoKey, "Read-only echo", codec, codec, Effect.READ, Set.of(),
                ApprovalMode.NEVER, Duration.ofSeconds(10), 4096, true);
        ToolHandler<String, String> echoHandler = (call, ctx) -> CompletableFuture.completedFuture(
                new ToolResult<>(ToolStatus.SUCCESS, Optional.of(call.arguments()), call.arguments(),
                        List.of(), List.of(), Map.of(), Optional.of("rcpt-echo"), false, RetryClass.SAFE_READ));
        registry.register(echoDef, echoHandler);

        RunStore store = Harnesses.memoryStore(clock, worker);
        UsageLedger usageLedger = UsageLedgers.open(
                "harness-consumer-usage", new InMemoryUsageStore(false), new AllowAllUsageAccess(), clock, worker);
        join(usageLedger.recover());

        DeterministicDriver driver = new DeterministicDriver(clock);
        EnginePorts ports = new EnginePorts(
                "consumer-app", store, new FixedModelCatalog(clock), usageLedger.service(), registry,
                Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(),
                Optional.empty(), Optional.empty(), clock, worker);

        Harness harness = Harnesses.open(ports, driver);
        try {
            assertEquals(HarnessState.NEW, harness.state(), "initial state NEW");
            assertEquals(0, driver.driveCount.get(), "zero drive calls before start");

            ReadyReport ready = join(harness.start());
            assertEquals(HarnessState.READY, harness.state(), "state READY after start");
            assertEquals(Durability.EPHEMERAL, ready.durability(), "ephemeral durability");
            assertEquals(1, ready.schemaVersion(), "schema version 1");

            // User-facing Harness.tools() must reject register, freeze, and resolve with SecurityException.
            CallContext caller = caller("req-1", "idem-1");
            expectSecurityException(() -> harness.tools().register(echoDef, echoHandler));
            expectSecurityException(() -> harness.tools().freeze());
            expectSecurityException(() -> harness.tools().resolve(echoKey, caller));

            Session session = join(harness.sessions().create(
                    new SessionSpec("consumer-app", "Consumer Demo", Duration.ofDays(7)), caller));
            assertEquals(SessionState.ACTIVE, session.state(), "session ACTIVE");

            Head initialHead = join(harness.branches().head(session.defaultBranch(), caller));
            Message userMsg = join(harness.messages().append(
                    new MessageDraft(session.defaultBranch(), Role.USER,
                            List.of(new Part.Text("p1", "Hello Korda")), "user"),
                    initialHead, caller("req-2", "idem-2")));
            Head afterUser = join(harness.branches().head(session.defaultBranch(), caller));
            assertEquals(Optional.of(userMsg.id()), afterUser.messageId(), "head at user message");

            // Fork at userMsg and append an alternate message on the forked branch to verify compare().
            Branch forked = join(harness.branches().fork(userMsg.id(), afterUser, caller("req-3", "idem-3")));
            Message forkAlt = join(harness.messages().append(
                    new MessageDraft(forked.id(), Role.USER,
                            List.of(new Part.Text("p2", "Fork branch prompt")), "user"),
                    forked.head(), caller("req-4", "idem-4")));
            assertTrue(forkAlt.parentId().equals(Optional.of(userMsg.id())), "fork message parent is userMsg");

            ModelSelection selection = new ModelSelection(
                    PRIMARY_MODEL,
                    new GenerationOptions(OptionalDouble.of(0.0), OptionalDouble.empty(), 512,
                            Optional.empty(), Optional.empty(), Optional.empty(), "AUTO", Map.of()),
                    Set.of(ModelFeature.GENERATE));
            ContextPolicy policy = new ContextPolicy("v1", 512L, 128L, false, false, 4);
            RunRequest request = new RunRequest(
                    session.id(), session.defaultBranch(), afterUser, userMsg.id(), "agent-v1",
                    selection, policy, Set.of(echoKey), Optional.empty(), Optional.empty(),
                    new RunLimits(16, 32, 4, 1_048_576L, Duration.ofSeconds(60)),
                    BASE_TIME.plusSeconds(120), Optional.empty());

            RunHandle handle = join(harness.runs().submit(request, caller("req-5", "idem-run-1")));
            CollectingSubscriber subscriber = new CollectingSubscriber();
            handle.events(new Cursor("")).subscribe(subscriber);

            RunSnapshot terminal = handle.completion().toCompletableFuture().get(10, TimeUnit.SECONDS);
            assertEquals(RunState.COMPLETED, terminal.state(), "run COMPLETED");
            assertTrue(terminal.finalMessageId().isPresent(), "final assistant message present");
            assertEquals(1, driver.driveCount.get(), "exactly one drive invocation");

            assertTrue(subscriber.awaitTerminal(10, TimeUnit.SECONDS), "event subscriber received RunFinished");
            assertTrue(subscriber.error.get() == null, "event subscriber saw no error");
            assertTrue(subscriber.events.size() >= 2, "observed run events");
            verifyEventStreamOrder(subscriber.events);

            Message finalMsg = join(harness.messages().get(terminal.finalMessageId().orElseThrow(), caller));
            assertEquals(Role.ASSISTANT, finalMsg.role(), "final message role ASSISTANT");

            Head afterRun = join(harness.branches().head(session.defaultBranch(), caller));
            assertEquals(terminal.finalMessageId(), afterRun.messageId(), "branch head advanced to final message");

            BranchDiff diff = join(harness.branches().compare(session.defaultBranch(), forked.id(), caller));
            assertEquals(Optional.of(userMsg.id()), diff.ancestor(), "common ancestor is userMsg");
            assertEquals(List.of(finalMsg.id()), diff.left(), "left suffix has assistant reply");
            assertEquals(List.of(forkAlt.id()), diff.right(), "right suffix has fork message");

            // EPHEMERAL resume must report RESUME_UNSUPPORTED.
            ResumeDecision resumeDecision = join(harness.runs().resume(
                    new ResumeRequest(handle.id(), new CheckpointId("cp-1"), terminal.revision()),
                    caller("req-6", "idem-resume")));
            assertEquals(ResumeStatus.RESUME_UNSUPPORTED, resumeDecision.status(), "EPHEMERAL resume unsupported");

            DrainReport drain = join(harness.drain(Duration.ofSeconds(5)));
            assertEquals(HarnessState.CLOSED, harness.state(), "state CLOSED after drain");
            assertTrue(drain.flushErrors().isEmpty(), "no flush errors on drain");
            assertTrue(drain.pendingRuns().isEmpty(), "no pending runs after drain");
        } finally {
            harness.close();
            harness.close();
            usageLedger.close();
        }
    }

    /**
     * Verifies contiguous ascending sequence numbers, distinct event IDs, and presence of
     * {@link RunEvent.RunAccepted} and {@link RunEvent.RunFinished}.
     *
     * @param events captured run events
     */
    private static void verifyEventStreamOrder(List<RunEvent> events) {
        long prevSeq = 0L;
        Set<String> seenIds = new HashSet<>();
        boolean sawAccepted = false;
        boolean sawFinished = false;
        for (RunEvent event : events) {
            long seq = event.header().seq();
            assertTrue(seq > prevSeq, "strictly increasing seq");
            prevSeq = seq;
            assertTrue(seenIds.add(event.header().eventId()), "distinct eventId");
            if (event instanceof RunEvent.RunAccepted) {
                sawAccepted = true;
            }
            if (event instanceof RunEvent.RunFinished) {
                sawFinished = true;
            }
        }
        assertTrue(sawAccepted, "saw RunAccepted");
        assertTrue(sawFinished, "saw RunFinished");
    }

    /** Creates an authenticated test {@link CallContext}. */
    private static CallContext caller(String requestId, String idempotencyKey) {
        return new CallContext(
                "user-alice", "ns-main",
                Set.of("harness:read", "harness:write", "tools:invoke", "usage:read", "usage:audit"),
                1L, requestId, "trace-" + requestId, BASE_TIME.plus(Duration.ofHours(1)), idempotencyKey);
    }

    /** Creates a text {@link Hit} with valid locator and SHA-256 digests. */
    private static Hit makeHit(String chunkId, SourceRef source, String text, double score) {
        Locator loc = new Locator(OptionalInt.of(1), OptionalInt.of(0), 0L, text.length(), sha256(chunkId + ":loc"));
        return new Hit(chunkId, source, loc, Optional.of(text), Optional.empty(),
                "bm25", Direction.HIGHER_FIRST, score, sha256(text));
    }

    /** Creates a {@link CountState#COUNTED} token count. */
    private static Count counted(long value) {
        return new Count(OptionalLong.of(value), CountState.COUNTED, "fixture", BASE_TIME, Optional.empty());
    }

    /** Creates a {@link CountState#CONFIRMED} token count. */
    private static Count confirmed(long value) {
        return new Count(OptionalLong.of(value), CountState.CONFIRMED, "provider", BASE_TIME, Optional.empty());
    }

    /** Creates a {@link CountState#DERIVED} token count. */
    private static Count derived(long value) {
        return new Count(OptionalLong.of(value), CountState.DERIVED, "derived", BASE_TIME, Optional.empty());
    }

    /** Creates a {@link CountState#NOT_APPLICABLE} count with an explicit reason. */
    private static Count notApplicable(String reason) {
        return new Count(OptionalLong.empty(), CountState.NOT_APPLICABLE, "fixture", BASE_TIME, Optional.of(reason));
    }

    /** Constructs a consistent confirmed generation {@link TokenVector}. */
    private static TokenVector generateVector(long input, long cached, long candidate, long reasoning, long toolPrompt, long total) {
        return new TokenVector(
                confirmed(input), confirmed(cached), derived(input - cached),
                confirmed(candidate), confirmed(reasoning), confirmed(toolPrompt),
                confirmed(total), notApplicable("provider_total_present"),
                Map.of(), Optional.of("ON_DEMAND"), OptionalLong.empty(), List.of());
    }

    /** Constructs a confirmed {@link StreamMode#SINGLE} generation observation. */
    private static UsageObservation singleObs(
            String obsId, SessionId sessionId, RunId runId, List<RunId> ancestors,
            ModelCallId modelCallId, AttemptId attemptId, TokenVector vector, Instant submittedAt) {
        UsageScope scope = new UsageScope(sessionId, Optional.of(runId), Optional.of(modelCallId), "ns-main");
        CallTimings timings = new CallTimings(
                submittedAt, Optional.of(submittedAt), Optional.empty(), Optional.empty(),
                Optional.empty(), Optional.of(submittedAt.plusMillis(5)), Optional.of(Duration.ofMillis(5)),
                Duration.ZERO, Duration.ZERO, Duration.ZERO, Set.of());
        AttemptUsage attempt = new AttemptUsage(
                scope, modelCallId, attemptId, Optional.of("resp-" + obsId),
                Operation.GENERATE, Purpose.ANSWER, PRIMARY_MODEL, Optional.of(PRIMARY_MODEL),
                "proj-1", "us-central1", AttemptStatus.SUCCEEDED, vector, timings,
                Optional.empty(), 0L, Coverage.COMPLETE, List.of());
        return new UsageObservation(
                obsId, scope, ancestors, "cloud-scope", modelCallId, "agent-main",
                Operation.GENERATE, Purpose.ANSWER, Optional.of(attempt),
                "transport", 1L, StreamMode.SINGLE, submittedAt.plusMillis(5),
                true, true, Optional.empty(), Optional.empty());
    }

    /** Constructs a {@link StreamMode#DELTA} observation for the given positive chunk index. */
    private static UsageObservation deltaObs(
            String obsId, SessionId sessionId, RunId runId, ModelCallId modelCallId,
            AttemptId attemptId, long seq, long tokens, boolean terminal) {
        UsageScope scope = new UsageScope(sessionId, Optional.of(runId), Optional.of(modelCallId), "ns-main");
        Instant t = BASE_TIME.plusMillis(100 + seq);
        TokenVector vec = generateVector(tokens, 0L, 0L, 0L, 0L, tokens);
        CallTimings timings = new CallTimings(
                BASE_TIME.plusMillis(100), Optional.of(BASE_TIME.plusMillis(100)), Optional.empty(), Optional.empty(),
                Optional.of(t), terminal ? Optional.of(t) : Optional.empty(), Optional.empty(),
                Duration.ZERO, Duration.ZERO, Duration.ZERO, Set.of());
        AttemptUsage attempt = new AttemptUsage(
                scope, modelCallId, attemptId, Optional.of("resp-delta"),
                Operation.GENERATE, Purpose.ANSWER, PRIMARY_MODEL, Optional.of(PRIMARY_MODEL),
                "proj-1", "us-central1", terminal ? AttemptStatus.SUCCEEDED : AttemptStatus.STREAMING,
                vec, timings, Optional.empty(), 0L, Coverage.COMPLETE, List.of());
        return new UsageObservation(
                obsId, scope, List.of(), "cloud-scope", modelCallId, "agent-main",
                Operation.GENERATE, Purpose.ANSWER, Optional.of(attempt),
                "stream", seq, StreamMode.DELTA, t, terminal, false, Optional.empty(), Optional.empty());
    }

    /** Extracts a known long field subtotal from a {@link UsageSummary}. */
    private static long subtotal(UsageSummary summary, String field) {
        assertTrue(summary.knownTotals().fields().containsKey(field), "missing field " + field);
        return summary.knownTotals().fields().get(field).value().orElseThrow();
    }

    /** Computes lowercase hexadecimal SHA-256 of UTF-8 text. */
    private static String sha256(String text) {
        try {
            return HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Joins a {@link CompletionStage} synchronously and unwraps any {@link CompletionException}. */
    private static <T> T join(CompletionStage<T> stage) {
        try {
            return stage.toCompletableFuture().join();
        } catch (CompletionException e) {
            if (e.getCause() instanceof RuntimeException re) {
                throw re;
            }
            throw new AssertionError("Async failure", e.getCause());
        }
    }

    /** Asserts that {@code action} throws {@link HarnessException} and returns it. */
    private static HarnessException expectHarnessException(Runnable action) {
        try {
            action.run();
        } catch (HarnessException e) {
            return e;
        }
        throw new AssertionError("Expected HarnessException");
    }

    /** Asserts that {@code action} throws {@link SecurityException}. */
    private static void expectSecurityException(Runnable action) {
        try {
            action.run();
        } catch (SecurityException expected) {
            return;
        }
        throw new AssertionError("Expected SecurityException");
    }

    /** Asserts a boolean condition with a diagnostic message. */
    private static void assertTrue(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError("Assertion failed: " + message);
        }
    }

    /** Asserts equality between expected and actual values. */
    private static void assertEquals(Object expected, Object actual, String message) {
        if (!java.util.Objects.equals(expected, actual)) {
            throw new AssertionError(message + " expected=<" + expected + "> actual=<" + actual + ">");
        }
    }

    /** Deterministic {@link Flow.Subscriber} collecting streamed {@link RunEvent} records until terminal completion. */
    private static final class CollectingSubscriber implements Flow.Subscriber<RunEvent> {
        private final List<RunEvent> events = new CopyOnWriteArrayList<>();
        private final CountDownLatch done = new CountDownLatch(1);
        private final AtomicReference<Throwable> error = new AtomicReference<>();
        private volatile Flow.Subscription subscription;

        /** Creates a new collecting subscriber. */
        private CollectingSubscriber() {}

        /** Requests unbounded demand upon subscription. */
        @Override
        public void onSubscribe(Flow.Subscription sub) {
            this.subscription = sub;
            sub.request(Long.MAX_VALUE);
        }

        /** Records each received event and signals completion when {@link RunEvent.RunFinished} arrives. */
        @Override
        public void onNext(RunEvent item) {
            events.add(item);
            if (item instanceof RunEvent.RunFinished) {
                done.countDown();
            }
        }

        /** Records any terminal stream error and releases waiters. */
        @Override
        public void onError(Throwable throwable) {
            error.compareAndSet(null, throwable);
            done.countDown();
        }

        /** Signals completion when the publisher closes the stream. */
        @Override
        public void onComplete() {
            done.countDown();
        }

        /** Waits up to the specified timeout for terminal event delivery and cancels any active subscription. */
        private boolean awaitTerminal(long timeout, TimeUnit unit) throws InterruptedException {
            boolean ok = done.await(timeout, unit);
            Flow.Subscription sub = this.subscription;
            if (sub != null) {
                sub.cancel();
            }
            return ok;
        }
    }

    /** Closed JSON object codec for single-string arguments and outputs. */
    private static final class SimpleStringCodec implements ToolCodec<String> {
        private static final String SCHEMA =
                "{\"type\":\"object\",\"properties\":{\"value\":{\"type\":\"string\"}},"
                        + "\"required\":[\"value\"],\"additionalProperties\":false}";
        private static final String DIGEST = sha256(SCHEMA);

        /** Creates a string tool codec. */
        private SimpleStringCodec() {}

        /** Returns the pinned closed JSON object schema. */
        @Override
        public String schemaJson() {
            return SCHEMA;
        }

        /** Returns the SHA-256 digest of the pinned schema. */
        @Override
        public String schemaDigest() {
            return DIGEST;
        }

        /** Extracts the string value from a simple JSON payload. */
        @Override
        public String decode(String json) {
            if (json == null || !json.startsWith("{\"value\":\"") || !json.endsWith("\"}")) {
                throw new IllegalArgumentException("Invalid JSON object");
            }
            return json.substring(10, json.length() - 2);
        }

        /** Encodes a string value into canonical JSON object form. */
        @Override
        public String encode(String value) {
            return "{\"value\":\"" + value + "\"}";
        }
    }

    /** Fixed in-memory {@link ModelCatalog} fixture supporting {@link #PRIMARY_MODEL}. */
    private static final class FixedModelCatalog implements ModelCatalog {
        private final Clock clock;

        /** Creates a catalog backed by the supplied UTC clock. */
        private FixedModelCatalog(Clock clock) {
            this.clock = clock;
        }

        /** Lists the single supported model card. */
        @Override
        public CompletionStage<Page<ModelCard>> list(ModelFilter filter, Cursor cursor, CallContext caller) {
            return CompletableFuture.completedFuture(new Page<>(List.of(card()), Optional.empty(), 1L));
        }

        /** Describes the supported model card. */
        @Override
        public CompletionStage<ModelCard> describe(ModelRef model, CallContext caller) {
            return CompletableFuture.completedFuture(card());
        }

        /** Refreshes the supported model card. */
        @Override
        public CompletionStage<ModelCard> refresh(ModelRef model, CallContext caller) {
            return CompletableFuture.completedFuture(card());
        }

        /** Confirms that all required features are supported on the fixed model. */
        @Override
        public CompletionStage<ModelCheck> check(ModelSelection selection, CallContext caller) {
            return CompletableFuture.completedFuture(card().check());
        }

        /** Rejects direct host catalog select because branch CAS belongs to the coordinator. */
        @Override
        public CompletionStage<Head> select(BranchId branch, ModelSelection selection, Head expectedHead, CallContext caller) {
            return CompletableFuture.failedFuture(new HarnessException(
                    new Problem("UNSUPPORTED", "Select owned by coordinator", false, Optional.empty(), caller.traceId(), Map.of())));
        }

        /** Builds the authoritative model card for {@link #PRIMARY_MODEL}. */
        private ModelCard card() {
            Map<ModelFeature, Support> features = new EnumMap<>(ModelFeature.class);
            for (ModelFeature f : ModelFeature.values()) {
                features.put(f, Support.SUPPORTED);
            }
            ModelCheck check = new ModelCheck(PRIMARY_MODEL, features, ModelReason.AVAILABLE,
                    "consumer-fixture", "us-central1", clock.instant(), List.of());
            return new ModelCard(PRIMARY_MODEL, OptionalLong.of(8192L), OptionalLong.of(2048L), OptionalLong.empty(), check);
        }
    }

    /** Deterministic {@link AgentDriver} that reserves one model call and commits one assistant reply. */
    private static final class DeterministicDriver implements AgentDriver {
        private final Clock clock;
        private final AtomicInteger driveCount = new AtomicInteger();

        /** Creates a deterministic driver bound to the supplied clock. */
        private DeterministicDriver(Clock clock) {
            this.clock = clock;
        }

        /** Completes startup without opening external resources. */
        @Override
        public CompletionStage<Void> start() {
            return CompletableFuture.completedFuture(null);
        }

        /** Permits all authenticated calls in the local consumer fixture. */
        @Override
        public CompletionStage<Boolean> permits(String operation, String resourceDigest, CallContext caller) {
            return CompletableFuture.completedFuture(Boolean.TRUE);
        }

        /** Computes a deterministic exact {@link ContextBudget} for the prepared snapshot. */
        @Override
        public CompletionStage<ContextBudget> measure(ContextSnapshot snapshot, CallContext caller) {
            ContextQuery q = snapshot.query();
            ContextBudget budget = BudgetCalculator.calculate(new BudgetInput(
                    q.model().model(), q.head(), counted(8192L), counted(2048L), notApplicable("independent"),
                    false, q.policy().reservedOutput(), q.policy().safetyMargin(), counted(512L),
                    Optional.empty(), snapshot.components(), snapshot.requestDigest(), snapshot.requestDigest(),
                    clock.instant(), q.policy().hardLimit()));
            return CompletableFuture.completedFuture(budget);
        }

        /** Returns the input snapshot unchanged when compaction is invoked. */
        @Override
        public CompletionStage<ContextSnapshot> compact(ContextSnapshot snapshot, ContextPolicy policy, CallContext caller) {
            return CompletableFuture.completedFuture(snapshot);
        }

        /** Reserves one model call and finishes the run with a deterministic assistant draft. */
        @Override
        public CompletionStage<Void> drive(RunChannel channel, Optional<Checkpoint> resume) {
            driveCount.incrementAndGet();
            return channel.reserveModel("agent-v1", PRIMARY_MODEL, channel.context().requestDigest())
                    .thenCompose(mc -> channel.finish(
                            Optional.of(new MessageDraft(
                                    channel.request().branchId(), Role.ASSISTANT,
                                    List.of(new Part.Text("a1", "Deterministic response for " + mc.value())),
                                    "agent-v1")),
                            Optional.empty()));
        }

        /** Completes shutdown cleanly. */
        @Override
        public CompletionStage<Void> stop() {
            return CompletableFuture.completedFuture(null);
        }
    }

    /** In-memory {@link UsageAccess} permitting all authorized consumer scopes. */
    private static final class AllowAllUsageAccess implements UsageAccess {
        /** Creates a permissive local usage access policy. */
        private AllowAllUsageAccess() {}

        /** Grants access for the consumer subject in namespace {@code ns-main}. */
        @Override
        public CompletionStage<Boolean> permits(UsageScope scope, boolean raw, CallContext caller) {
            return CompletableFuture.completedFuture(scope.namespace().equals(caller.namespace()));
        }

        /** Computes a deterministic preview budget for context queries. */
        @Override
        public CompletionStage<ContextBudget> context(ContextQuery query, CallContext caller) {
            String digest = sha256("preview-" + query.branchId().value());
            ContextBudget budget = BudgetCalculator.calculate(new BudgetInput(
                    query.model().model(), query.head(), counted(8192L), counted(2048L),
                    notApplicable("independent"), false, query.policy().reservedOutput(),
                    query.policy().safetyMargin(), counted(256L), Optional.empty(), List.of(),
                    digest, digest, BASE_TIME, query.policy().hardLimit()));
            return CompletableFuture.completedFuture(budget);
        }
    }

    /** Thread-safe in-memory {@link UsageStore} conforming to USG-01 append, dedup, read, and ACK rules. */
    private static final class InMemoryUsageStore implements UsageStore {
        private final boolean durable;
        private final Map<String, PartitionState> partitions = new HashMap<>();

        /** Creates an in-memory usage store with the specified durability flag. */
        private InMemoryUsageStore(boolean durable) {
            this.durable = durable;
        }

        /** Returns the current partition head. */
        @Override
        public synchronized CompletionStage<StoreHead> head(String partition) {
            PartitionState p = state(partition);
            return CompletableFuture.completedFuture(new StoreHead(1, durable, p.committed, p.acknowledged));
        }

        /** Appends a new entry or deduplicates an identical source ID prior to sequence CAS. */
        @Override
        public synchronized CompletionStage<StoreCommit> append(String partition, long expectedSeq, StoreEntry entry) {
            PartitionState p = state(partition);
            StoreEntry existing = p.bySourceId.get(entry.sourceId());
            if (existing != null) {
                if (existing.sourceDigest().equals(entry.sourceDigest())) {
                    return CompletableFuture.completedFuture(
                            new StoreCommit(true, existing.seq(), existing.factId(), existing.revision()));
                }
                String code = entry.correction().isPresent() ? "REVISION_CONFLICT" : "OBSERVATION_CONFLICT";
                return CompletableFuture.failedFuture(new HarnessException(
                        new Problem(code, "Conflicting source digest", false, Optional.empty(), "trace-store", Map.of())));
            }
            if (expectedSeq != p.committed || entry.seq() != expectedSeq + 1L) {
                return CompletableFuture.failedFuture(new HarnessException(
                        new Problem("STORE_CONFLICT", "Stale expected sequence", false, Optional.empty(), "trace-store", Map.of())));
            }
            p.entries.put(entry.seq(), entry);
            p.bySourceId.put(entry.sourceId(), entry);
            p.committed = entry.seq();
            return CompletableFuture.completedFuture(
                    new StoreCommit(false, entry.seq(), entry.factId(), entry.revision()));
        }

        /** Reads entries in strictly increasing sequence order within {@code (after, through]}. */
        @Override
        public synchronized CompletionStage<List<StoreEntry>> read(String partition, long after, long through, int limit) {
            PartitionState p = state(partition);
            if (after < 0 || through < after || through > p.committed || limit < 1 || limit > 200) {
                return CompletableFuture.failedFuture(new IllegalArgumentException("Invalid read bounds"));
            }
            List<StoreEntry> out = new ArrayList<>();
            for (long seq = after + 1L; seq <= through && out.size() < limit; seq++) {
                StoreEntry entry = p.entries.get(seq);
                if (entry == null) {
                    return CompletableFuture.failedFuture(new HarnessException(
                            new Problem("STORE_GAP", "Missing sequence " + seq, false, Optional.empty(), "trace-store", Map.of())));
                }
                out.add(entry);
            }
            return CompletableFuture.completedFuture(List.copyOf(out));
        }

        /** Advances the acknowledged watermark atomically by CAS. */
        @Override
        public synchronized CompletionStage<Long> acknowledge(String partition, long expectedAck, long through) {
            PartitionState p = state(partition);
            if (expectedAck != p.acknowledged || through < expectedAck || through > p.committed) {
                return CompletableFuture.failedFuture(new HarnessException(
                        new Problem("STORE_CONFLICT", "Invalid ACK movement", false, Optional.empty(), "trace-store", Map.of())));
            }
            p.acknowledged = through;
            return CompletableFuture.completedFuture(through);
        }

        /** Confirms local durability through the supplied watermark. */
        @Override
        public synchronized CompletionStage<Void> flush(String partition, long through) {
            PartitionState p = state(partition);
            if (through < 0 || through > p.committed) {
                return CompletableFuture.failedFuture(new IllegalArgumentException("Invalid flush watermark"));
            }
            return CompletableFuture.completedFuture(null);
        }

        /** Looks up or initializes the state for a partition. */
        private PartitionState state(String partition) {
            return partitions.computeIfAbsent(partition, k -> new PartitionState());
        }

        /** Mutable in-memory state for one usage partition. */
        private static final class PartitionState {
            private long committed;
            private long acknowledged;
            private final Map<Long, StoreEntry> entries = new HashMap<>();
            private final Map<String, StoreEntry> bySourceId = new HashMap<>();

            /** Creates an empty partition starting at watermark zero. */
            private PartitionState() {}
        }
    }
}
