package example.korda.harness;

import io.github.izuloom.korda.harness.AgentDriver;
import io.github.izuloom.korda.harness.ApprovalDecision;
import io.github.izuloom.korda.harness.ApprovalMode;
import io.github.izuloom.korda.harness.ApprovalRequest;
import io.github.izuloom.korda.harness.ApprovalState;
import io.github.izuloom.korda.harness.ApprovalView;
import io.github.izuloom.korda.harness.AttemptId;
import io.github.izuloom.korda.harness.BranchId;
import io.github.izuloom.korda.harness.CallContext;
import io.github.izuloom.korda.harness.Checkpoint;
import io.github.izuloom.korda.harness.Commit;
import io.github.izuloom.korda.harness.ContextPolicy;
import io.github.izuloom.korda.harness.ContextQuery;
import io.github.izuloom.korda.harness.ContextSnapshot;
import io.github.izuloom.korda.harness.Cursor;
import io.github.izuloom.korda.harness.DecisionKind;
import io.github.izuloom.korda.harness.DecisionReceipt;
import io.github.izuloom.korda.harness.Direction;
import io.github.izuloom.korda.harness.Effect;
import io.github.izuloom.korda.harness.EnginePorts;
import io.github.izuloom.korda.harness.EventHeader;
import io.github.izuloom.korda.harness.GenerationOptions;
import io.github.izuloom.korda.harness.Harness;
import io.github.izuloom.korda.harness.HarnessException;
import io.github.izuloom.korda.harness.Harnesses;
import io.github.izuloom.korda.harness.Head;
import io.github.izuloom.korda.harness.Hit;
import io.github.izuloom.korda.harness.Lease;
import io.github.izuloom.korda.harness.Locator;
import io.github.izuloom.korda.harness.Memories;
import io.github.izuloom.korda.harness.Memory;
import io.github.izuloom.korda.harness.MemoryDraft;
import io.github.izuloom.korda.harness.MemoryEdit;
import io.github.izuloom.korda.harness.MemoryId;
import io.github.izuloom.korda.harness.MemoryQuery;
import io.github.izuloom.korda.harness.MemoryScope;
import io.github.izuloom.korda.harness.Message;
import io.github.izuloom.korda.harness.MessageDraft;
import io.github.izuloom.korda.harness.MessageId;
import io.github.izuloom.korda.harness.ModelCallId;
import io.github.izuloom.korda.harness.ModelCard;
import io.github.izuloom.korda.harness.ModelCatalog;
import io.github.izuloom.korda.harness.ModelCheck;
import io.github.izuloom.korda.harness.ModelFeature;
import io.github.izuloom.korda.harness.ModelFilter;
import io.github.izuloom.korda.harness.ModelReason;
import io.github.izuloom.korda.harness.ModelRef;
import io.github.izuloom.korda.harness.ModelSelection;
import io.github.izuloom.korda.harness.Mutation;
import io.github.izuloom.korda.harness.Page;
import io.github.izuloom.korda.harness.Part;
import io.github.izuloom.korda.harness.Problem;
import io.github.izuloom.korda.harness.PurgeReceipt;
import io.github.izuloom.korda.harness.QuerySpec;
import io.github.izuloom.korda.harness.RegisteredTool;
import io.github.izuloom.korda.harness.RetrievalPage;
import io.github.izuloom.korda.harness.RetrievalPlan;
import io.github.izuloom.korda.harness.RetryClass;
import io.github.izuloom.korda.harness.Role;
import io.github.izuloom.korda.harness.Row;
import io.github.izuloom.korda.harness.RowKey;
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
import io.github.izuloom.korda.harness.SkillBinding;
import io.github.izuloom.korda.harness.SkillSelection;
import io.github.izuloom.korda.harness.SkillSummary;
import io.github.izuloom.korda.harness.Skills;
import io.github.izuloom.korda.harness.SnapshotId;
import io.github.izuloom.korda.harness.SourceRef;
import io.github.izuloom.korda.harness.StoreScope;
import io.github.izuloom.korda.harness.Support;
import io.github.izuloom.korda.harness.Table;
import io.github.izuloom.korda.harness.ToolCall;
import io.github.izuloom.korda.harness.ToolCallId;
import io.github.izuloom.korda.harness.ToolCodec;
import io.github.izuloom.korda.harness.ToolDefinition;
import io.github.izuloom.korda.harness.ToolGate;
import io.github.izuloom.korda.harness.ToolHandler;
import io.github.izuloom.korda.harness.ToolKey;
import io.github.izuloom.korda.harness.ToolPreparation;
import io.github.izuloom.korda.harness.ToolProposal;
import io.github.izuloom.korda.harness.ToolRegistry;
import io.github.izuloom.korda.harness.ToolResult;
import io.github.izuloom.korda.harness.ToolStatus;
import io.github.izuloom.korda.harness.ToolTarget;
import io.github.izuloom.korda.harness.usage.AttemptStatus;
import io.github.izuloom.korda.harness.usage.AttemptUsage;
import io.github.izuloom.korda.harness.usage.BudgetCalculator;
import io.github.izuloom.korda.harness.usage.BudgetInput;
import io.github.izuloom.korda.harness.usage.CallTimings;
import io.github.izuloom.korda.harness.usage.ContextBudget;
import io.github.izuloom.korda.harness.usage.Count;
import io.github.izuloom.korda.harness.usage.CountState;
import io.github.izuloom.korda.harness.usage.Coverage;
import io.github.izuloom.korda.harness.usage.Grouping;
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
import io.github.izuloom.korda.harness.usage.UsageBreakdown;
import io.github.izuloom.korda.harness.usage.UsageCorrection;
import io.github.izuloom.korda.harness.usage.UsageLedger;
import io.github.izuloom.korda.harness.usage.UsageLedgers;
import io.github.izuloom.korda.harness.usage.UsageObservation;
import io.github.izuloom.korda.harness.usage.UsageQuery;
import io.github.izuloom.korda.harness.usage.UsageScope;
import io.github.izuloom.korda.harness.usage.UsageStore;
import io.github.izuloom.korda.harness.usage.UsageSummary;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/**
 * Standalone external integration application exercising acceptance closure scenarios
 * {@code HA-R01..HA-R06} and {@code US-R01..US-R02} against the sealed {@code harness-api} candidate JAR.
 */
public final class HarnessApiIntegrationApp {
    private static final HexFormat HEX = HexFormat.of();
    private static final Instant BASE_TIME = Instant.parse("2030-01-01T00:00:00Z");
    private static final ModelRef PRIMARY_MODEL = new ModelRef("google", "gemini-2.5-pro", "001");
    private static final String WINNING_KEY = java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString(new byte[] {0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15});
    private static final String RETRY_KEY = java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString(new byte[] {16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31});
    private static final String EXPECTED_PARTITION_NUW =
            "2b53bc48213f16eb269425e6d83629340d9b2547afdc7bfac26296c0669ed850";
    private static final String EXPECTED_FACT_A =
            "f879c1a2b8e7833fa6cdd0e3c0b9d177ef2fcaaf546f2a32555c755ff00ff8c2";
    private static final String EXPECTED_FACT_B =
            "3578216b28ab22f1186712db007ca405cb29e9912cc4edd7bb43de1bb9a366c8";
    private static final String EXPECTED_FACT_G =
            "f2b1b758b116d5f0f377579bee247ece557b716f3a16375bff4a2ccd1f018a63";
    private static final String EXPECTED_FACT_GAP =
            "f5bac88d758324af1140748526b4d778630f3a45ef78f3e90102e644cc88213e";

    /** Prevents instantiation of this integration entry point. */
    private HarnessApiIntegrationApp() {}

    /**
     * Runs all rehearsal acceptance scenarios {@code HA-R01..HA-R06} and {@code US-R01..US-R02}
     * sequentially on deterministic fixtures and prints a concise summary.
     *
     * @param args unused command-line arguments
     * @throws Exception if any scenario fails or is interrupted
     */
    public static void main(String[] args) throws Exception {
        ExecutorService worker = Executors.newFixedThreadPool(6);
        try {
            verifyHaR01(worker);
            verifyHaR02(worker);
            verifyHaR03(worker);
            verifyHaR04(worker);
            verifyHaR05();
            verifyHaR06(worker);
            verifyUsR01(worker);
            verifyUsR02(worker);
            System.out.println("harness-api-integration: OK HA-R01..HA-R06 US-R01..US-R02");
        } finally {
            worker.shutdownNow();
            worker.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    /**
     * HA-R01: Verifies partition digest {@code ["n","u","worker"]}, single drive/reserveModel,
     * single head advancement, double-finish terminal uniqueness, and {@code DRIVER_INCOMPLETE}.
     *
     * @param worker shared worker executor
     * @throws Exception if waiting for completion is interrupted
     */
    private static void verifyHaR01(ExecutorService worker) throws Exception {
        assertEquals(EXPECTED_PARTITION_NUW, sha256("[\"n\",\"u\",\"worker\"]"), "HA-R01 partition digest");
        MutableClock clock = new MutableClock(BASE_TIME);
        ToolRegistry registry = Harnesses.registry();
        RunStore store = Harnesses.memoryStore(clock, worker);
        UsageLedger ledger = openLedger("ha-r01-usage", clock, worker);
        AtomicInteger driveCalls = new AtomicInteger();
        AtomicInteger reserveCalls = new AtomicInteger();
        AtomicReference<Boolean> omitFinish = new AtomicReference<>(Boolean.FALSE);

        AgentDriver driver = new ScriptedDriver(clock, channel -> {
            driveCalls.incrementAndGet();
            if (Boolean.TRUE.equals(omitFinish.get())) {
                return CompletableFuture.completedFuture(null);
            }
            return channel.reserveModel("worker-agent", PRIMARY_MODEL, channel.context().requestDigest())
                    .thenCompose(mc -> {
                        reserveCalls.incrementAndGet();
                        MessageDraft draft = new MessageDraft(
                                channel.request().branchId(), Role.ASSISTANT,
                                List.of(new Part.Text("p1", "Reply " + mc.value())), "worker-agent");
                        return channel.finish(Optional.of(draft), Optional.empty())
                                .thenCompose(ignored -> channel.finish(Optional.empty(), Optional.empty())
                                        .handle((ok, err) -> null));
                    });
        });

        EnginePorts ports = new EnginePorts(
                "worker", store, new FixedModelCatalog(clock), ledger.service(), registry,
                Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(),
                Optional.empty(), Optional.empty(), clock, worker);
        Harness harness = Harnesses.open(ports, driver);
        try {
            assertEquals(0, driveCalls.get(), "HA-R01 zero drives before start");
            join(harness.start());
            CallContext caller = caller("u", "n", "r01-1", "k01-1", clock);
            Session session = join(harness.sessions().create(
                    new SessionSpec("worker", "HA-R01", Duration.ofDays(1)), caller));
            Head h0 = join(harness.branches().head(session.defaultBranch(), caller));
            Message u1 = join(harness.messages().append(
                    new MessageDraft(session.defaultBranch(), Role.USER, List.of(new Part.Text("u1", "ping")), "user"),
                    h0, caller("u", "n", "r01-2", "k01-2", clock)));
            Head h1 = join(harness.branches().head(session.defaultBranch(), caller));

            RunHandle handle = join(harness.runs().submit(
                    basicRequest(session.id(), session.defaultBranch(), h1, u1.id(), Set.of(), Optional.empty(), clock),
                    caller("u", "n", "r01-3", "k01-run-1", clock)));
            RunSnapshot snap = handle.completion().toCompletableFuture().get(10, TimeUnit.SECONDS);
            assertEquals(RunState.COMPLETED, snap.state(), "HA-R01 completed");
            assertEquals(1, driveCalls.get(), "HA-R01 one drive call");
            assertEquals(1, reserveCalls.get(), "HA-R01 one reserveModel call");
            assertTrue(snap.finalMessageId().isPresent(), "HA-R01 final message present");
            Head h2 = join(harness.branches().head(session.defaultBranch(), caller));
            assertEquals(snap.finalMessageId(), h2.messageId(), "HA-R01 head advanced once");

            // Confirm only one RunFinished event exists in the durable stream despite double finish.
            Page<RunEvent> events = join(store.readAfter(new StoreScope("n", "u", "worker"), handle.id(), 0L, 100));
            long finishedCount = events.items().stream().filter(e -> e instanceof RunEvent.RunFinished).count();
            assertEquals(1L, finishedCount, "HA-R01 exactly one terminal event");

            // Driver returning without finish or suspend must fail run with DRIVER_INCOMPLETE.
            omitFinish.set(Boolean.TRUE);
            Message u2 = join(harness.messages().append(
                    new MessageDraft(session.defaultBranch(), Role.USER, List.of(new Part.Text("u2", "incomplete")), "user"),
                    h2, caller("u", "n", "r01-4", "k01-4", clock)));
            Head h3 = join(harness.branches().head(session.defaultBranch(), caller));
            RunHandle incompleteHandle = join(harness.runs().submit(
                    basicRequest(session.id(), session.defaultBranch(), h3, u2.id(), Set.of(), Optional.empty(), clock),
                    caller("u", "n", "r01-5", "k01-run-2", clock)));
            RunSnapshot failed = incompleteHandle.completion().toCompletableFuture().get(10, TimeUnit.SECONDS);
            assertEquals(RunState.FAILED, failed.state(), "HA-R01 incomplete driver fails run");
            assertEquals("DRIVER_INCOMPLETE", failed.problem().orElseThrow().code(), "HA-R01 DRIVER_INCOMPLETE code");

            join(harness.drain(Duration.ofSeconds(5)));
        } finally {
            harness.close();
            ledger.close();
        }
    }

    /**
     * HA-R02: Verifies composed context selection vs preview rejection ({@code CONTEXT_STALE}),
     * skill revocation staleness, absent {@code contextId} minimal context, and post-advancement
     * idempotency replay.
     *
     * @param worker shared worker executor
     * @throws Exception if waiting for completion is interrupted
     */
    private static void verifyHaR02(ExecutorService worker) throws Exception {
        MutableClock clock = new MutableClock(BASE_TIME);
        ToolRegistry registry = Harnesses.registry();
        RunStore store = Harnesses.memoryStore(clock, worker);
        UsageLedger ledger = openLedger("ha-r02-usage", clock, worker);
        FixtureSkills skills = new FixtureSkills();
        FixtureMemories memories = new FixtureMemories(clock);
        AtomicInteger driveCount = new AtomicInteger();
        AtomicReference<List<Message>> observedHistory = new AtomicReference<>();
        AtomicReference<ContextSnapshot> observedContext = new AtomicReference<>();

        AgentDriver driver = new ScriptedDriver(clock, channel -> {
            driveCount.incrementAndGet();
            observedContext.set(channel.context());
            return channel.history().thenCompose(hist -> {
                observedHistory.set(hist);
                return channel.finish(
                        Optional.of(new MessageDraft(
                                channel.request().branchId(), Role.ASSISTANT,
                                List.of(new Part.Text("a1", "Context verified")), "agent-v1")),
                        Optional.empty());
            });
        });

        EnginePorts ports = new EnginePorts(
                "ctx-app", store, new FixedModelCatalog(clock), ledger.service(), registry,
                Optional.of(skills), Optional.of(memories), Optional.empty(), Optional.empty(),
                Optional.empty(), Optional.empty(), clock, worker);
        Harness harness = Harnesses.open(ports, driver);
        try {
            join(harness.start());
            CallContext caller = caller("u", "n", "r02-1", "k02-1", clock);
            Session session = join(harness.sessions().create(
                    new SessionSpec("ctx-app", "HA-R02", Duration.ofDays(1)), caller));
            Head h0 = join(harness.branches().head(session.defaultBranch(), caller));
            Message u1 = join(harness.messages().append(
                    new MessageDraft(session.defaultBranch(), Role.USER, List.of(new Part.Text("u1", "question")), "user"),
                    h0, caller("u", "n", "r02-2", "k02-2", clock)));
            Head h1 = join(harness.branches().head(session.defaultBranch(), caller));

            SkillSelection skillA = new SkillSelection("fixture", "skill-a", "1", sha256("skill-a-v1"), 0L);
            skills.register(skillA, "Instructions A");
            join(harness.skills().activate(skillA, caller("u", "n", "r02-sk", "k02-sk", clock)));

            Memory memA = join(harness.memories().put(
                    new MemoryDraft(new MemoryScope("n", "u", "default"), "Fact A", "fixture", "consent-1",
                            BASE_TIME.plus(Duration.ofDays(7))),
                    caller("u", "n", "r02-mem", "k02-mem", clock)));

            ModelSelection sel = defaultSelection();
            ContextPolicy pol = new ContextPolicy("v1", 256L, 64L, false, false, 4);
            ContextQuery queryA = new ContextQuery(
                    session.id(), session.defaultBranch(), h1, sel, pol,
                    Set.of(), List.of(skillA), List.of(memA.id()), List.of(), List.of(), Optional.empty());
            ContextQuery queryB = new ContextQuery(
                    session.id(), session.defaultBranch(), h1, sel, pol,
                    Set.of(), List.of(), List.of(), List.of(), List.of(), Optional.empty());

            ContextSnapshot composedA = join(harness.contexts().compose(queryA, caller("u", "n", "r02-ca", "k02-ca", clock)));
            ContextSnapshot previewB = join(harness.contexts().preview(queryB, caller("u", "n", "r02-pb", "k02-pb", clock)));

            // Preview snapshot must be rejected as CONTEXT_STALE with zero drive calls.
            HarnessException previewErr = expectHarnessException(() -> join(harness.runs().submit(
                    basicRequest(session.id(), session.defaultBranch(), h1, u1.id(), Set.of(), Optional.of(previewB.id()), clock),
                    caller("u", "n", "r02-bad", "k02-bad", clock))));
            assertEquals("CONTEXT_STALE", previewErr.problem().code(), "HA-R02 preview rejected CONTEXT_STALE");
            assertEquals(0, driveCount.get(), "HA-R02 zero drives on preview rejection");

            // Valid composed snapshot A executes once, input u1 appears last once.
            RunRequest reqA = basicRequest(
                    session.id(), session.defaultBranch(), h1, u1.id(), Set.of(), Optional.of(composedA.id()), clock);
            RunHandle handleA = join(harness.runs().submit(reqA, caller("u", "n", "r02-ok", "k02-idem-a", clock)));
            RunSnapshot doneA = handleA.completion().toCompletableFuture().get(10, TimeUnit.SECONDS);
            assertEquals(RunState.COMPLETED, doneA.state(), "HA-R02 run A completed");
            assertEquals(composedA.id(), observedContext.get().id(), "HA-R02 bound snapshot A");
            List<Message> hist = observedHistory.get();
            assertEquals(u1.id(), hist.get(hist.size() - 1).id(), "HA-R02 u1 is last in history");
            long u1Count = hist.stream().filter(m -> m.id().equals(u1.id())).count();
            assertEquals(1L, u1Count, "HA-R02 u1 occurs exactly once");

            // Replay original accepted idempotency key after head advancement returns original RunId.
            RunHandle replayed = join(harness.runs().submit(reqA, caller("u", "n", "r02-rep", "k02-idem-a", clock)));
            assertEquals(handleA.id(), replayed.id(), "HA-R02 replay returns original RunId");

            // Fresh run omitting contextId runs with minimal context (no skills/memories).
            Head h2 = join(harness.branches().head(session.defaultBranch(), caller));
            Message u2 = join(harness.messages().append(
                    new MessageDraft(session.defaultBranch(), Role.USER, List.of(new Part.Text("u2", "minimal")), "user"),
                    h2, caller("u", "n", "r02-u2", "k02-u2", clock)));
            Head h3 = join(harness.branches().head(session.defaultBranch(), caller));
            RunHandle minimalHandle = join(harness.runs().submit(
                    basicRequest(session.id(), session.defaultBranch(), h3, u2.id(), Set.of(), Optional.empty(), clock),
                    caller("u", "n", "r02-min", "k02-min", clock)));
            RunSnapshot doneMin = minimalHandle.completion().toCompletableFuture().get(10, TimeUnit.SECONDS);
            assertEquals(RunState.COMPLETED, doneMin.state(), "HA-R02 minimal run completed");
            assertTrue(observedContext.get().query().skills().isEmpty(), "HA-R02 minimal context has no skills");
            assertTrue(observedContext.get().query().memories().isEmpty(), "HA-R02 minimal context has no memories");

            // Revoking skill invalidates a newly composed snapshot before admission.
            Head h4 = join(harness.branches().head(session.defaultBranch(), caller));
            Message u3 = join(harness.messages().append(
                    new MessageDraft(session.defaultBranch(), Role.USER, List.of(new Part.Text("u3", "stale")), "user"),
                    h4, caller("u", "n", "r02-u3", "k02-u3", clock)));
            Head h5 = join(harness.branches().head(session.defaultBranch(), caller));
            ContextSnapshot snapC = join(harness.contexts().compose(
                    new ContextQuery(session.id(), session.defaultBranch(), h5, sel, pol,
                            Set.of(), List.of(skillA), List.of(), List.of(), List.of(), Optional.empty()),
                    caller("u", "n", "r02-cc", "k02-cc", clock)));
            join(harness.skills().disable(
                    new SkillSelection(skillA.origin(), skillA.name(), skillA.version(), skillA.digest(), 1L),
                    caller("u", "n", "r02-dis", "k02-dis", clock)));
            int drivesBeforeRevoked = driveCount.get();
            HarnessException staleErr = expectHarnessException(() -> join(harness.runs().submit(
                    basicRequest(session.id(), session.defaultBranch(), h5, u3.id(), Set.of(), Optional.of(snapC.id()), clock),
                    caller("u", "n", "r02-st", "k02-st", clock))));
            assertEquals("CONTEXT_STALE", staleErr.problem().code(), "HA-R02 revoked skill yields CONTEXT_STALE");
            assertEquals(drivesBeforeRevoked, driveCount.get(), "HA-R02 zero drives on revoked skill");

            join(harness.drain(Duration.ofSeconds(5)));
        } finally {
            harness.close();
            ledger.close();
        }
    }

    /**
     * HA-R03: Verifies lease epoch 7 expiry boundary at {@code 29999 ms} vs {@code 30000 ms},
     * partition paging with page size 1, racing takeover yielding exactly one epoch-8 winner,
     * stale-epoch rejection, and epoch-0 requirement on a fresh run.
     *
     * @param worker shared worker executor
     * @throws Exception if concurrent takeover tasks fail
     */
    private static void verifyHaR03(ExecutorService worker) throws Exception {
        MutableClock clock = new MutableClock(BASE_TIME);
        RunStore store = Harnesses.memoryStore(clock, worker);
        StoreScope scope = new StoreScope("n", "u", "lease-app");
        RunId runId = new RunId("run-lease-1");

        // Advance sequentially from epoch 0 to epoch 7.
        Lease lease = join(store.claim(scope, runId, "owner-1", 0L));
        assertEquals(1L, lease.epoch(), "HA-R03 initial epoch 1");
        for (long e = 1L; e < 7L; e++) {
            clock.advance(Duration.ofMillis(30_000L));
            lease = join(store.claim(scope, runId, "owner-" + (e + 1), e));
            assertEquals(e + 1L, lease.epoch(), "HA-R03 epoch advance");
        }
        assertEquals(7L, lease.epoch(), "HA-R03 reached epoch 7");

        // Partition paging with page size 1 must expose the registered scope.
        Page<StoreScope> page1 = join(store.partitions("lease-app", new Cursor(""), 1));
        assertEquals(1, page1.items().size(), "HA-R03 partition page size 1");
        assertEquals(scope, page1.items().get(0), "HA-R03 partition scope matches");

        // At 29999 ms before expiry, epoch 7 is still valid and claim(7) must fail.
        clock.advance(Duration.ofMillis(29_999L));
        assertEquals(7L, join(store.currentLease(scope, runId)).orElseThrow().epoch(), "HA-R03 epoch 7 at 29999ms");
        expectHarnessException(() -> join(store.claim(scope, runId, "early-writer", 7L)));

        // At exact 30000 ms equality, two writers race claim(7): exactly one wins epoch 8.
        clock.advance(Duration.ofMillis(1L));
        assertEquals(7L, join(store.currentLease(scope, runId)).orElseThrow().epoch(), "HA-R03 epoch 7 at 30000ms");

        CyclicBarrier barrier = new CyclicBarrier(2);
        Future<Lease> f1 = worker.submit(() -> {
            barrier.await(5, TimeUnit.SECONDS);
            return join(store.claim(scope, runId, "takeover-a", 7L));
        });
        Future<Lease> f2 = worker.submit(() -> {
            barrier.await(5, TimeUnit.SECONDS);
            return join(store.claim(scope, runId, "takeover-b", 7L));
        });

        int winners = 0;
        int conflicts = 0;
        Lease winningLease = null;
        for (Future<Lease> f : List.of(f1, f2)) {
            try {
                winningLease = f.get(10, TimeUnit.SECONDS);
                winners++;
            } catch (Exception e) {
                conflicts++;
            }
        }
        assertEquals(1, winners, "HA-R03 exactly one epoch-8 winner");
        assertEquals(1, conflicts, "HA-R03 one loser on takeover race");
        assertEquals(8L, winningLease.epoch(), "HA-R03 winning epoch is 8");

        // Stale epoch-7 lease cannot commit a mutation.
        RowKey rowKey = new RowKey(Table.OUTBOX, "stale-write");
        Row writeRow = new Row(rowKey, 1L, 1, Optional.of("{\"type\":\"OUTBOX\",\"value\":{},\"meta\":{}}"));
        Mutation staleMut = new Mutation(
                "mut-stale-7", sha256("mut-stale-7"), Map.of(rowKey, 0L),
                Optional.of(lease), List.of(writeRow), List.of());
        expectHarnessException(() -> join(store.transact(scope, staleMut)));

        // Separate run with no lease permits only epoch-0 first claim.
        RunId freshRun = new RunId("run-fresh-2");
        assertTrue(join(store.currentLease(scope, freshRun)).isEmpty(), "HA-R03 missing lease empty");
        expectHarnessException(() -> join(store.claim(scope, freshRun, "owner-x", 1L)));
        assertEquals(1L, join(store.claim(scope, freshRun, "owner-x", 0L)).epoch(), "HA-R03 epoch-0 first claim");
    }

    /**
     * HA-R04: Verifies projection batch commit, lost-ACK replay returning the same watermark with
     * zero additional factory calls, proof lookup, and rejection of changed digest, replaced header,
     * and injected {@link RunEvent.RunFinished}.
     *
     * @param worker shared worker executor
     * @throws Exception if waiting for run completion is interrupted
     */
    private static void verifyHaR04(ExecutorService worker) throws Exception {
        MutableClock clock = new MutableClock(BASE_TIME);
        ToolRegistry registry = Harnesses.registry();
        RunStore store = Harnesses.memoryStore(clock, worker);
        UsageLedger ledger = openLedger("ha-r04-usage", clock, worker);
        AtomicReference<Throwable> driverFailure = new AtomicReference<>();

        AgentDriver driver = new ScriptedDriver(clock, channel -> {
            try {
                MessageId msgId = new MessageId("msg-proj-1");
                String sessionRef = "adk-sess-1";
                // Commit MessageStarted first.
                join(channel.project(sessionRef, "src-ev-1", sha256("src-ev-1"), 1L,
                        List.of(hdr -> new RunEvent.MessageStarted(hdr, msgId, 1L))));

                // Project two text fragments under the started message.
                String batchDigest = sha256("src-ev-2-deltas");
                AtomicInteger firstCalls = new AtomicInteger();
                Commit c1 = join(channel.project(sessionRef, "src-ev-2", batchDigest, 2L, List.of(
                        hdr -> {
                            firstCalls.incrementAndGet();
                            return new RunEvent.TextDelta(hdr, msgId, "p1", 0L, 1L, "Hel");
                        },
                        hdr -> {
                            firstCalls.incrementAndGet();
                            return new RunEvent.TextDelta(hdr, msgId, "p1", 3L, 1L, "lo");
                        })));
                assertEquals(2, firstCalls.get(), "HA-R04 factories called once initially");

                // Simulate lost ACK: replay identical projection with new factories -> same watermark, 0 factory calls.
                AtomicInteger replayCalls = new AtomicInteger();
                Commit c2 = join(channel.project(sessionRef, "src-ev-2", batchDigest, 2L, List.of(
                        hdr -> {
                            replayCalls.incrementAndGet();
                            return new RunEvent.TextDelta(hdr, msgId, "p1", 0L, 1L, "Hel");
                        },
                        hdr -> {
                            replayCalls.incrementAndGet();
                            return new RunEvent.TextDelta(hdr, msgId, "p1", 3L, 1L, "lo");
                        })));
                assertEquals(c1.watermark(), c2.watermark(), "HA-R04 lost ACK replay returns same watermark");
                assertEquals(0, replayCalls.get(), "HA-R04 zero factory calls on replay");

                // Verify store.proof returns the same committed watermark for j_ + sha256([P, sessionRef, eventId]).
                StoreScope scope = new StoreScope("n", "u", "proj-app");
                String p = sha256("[\"n\",\"u\",\"proj-app\"]");
                String mutId = "j_" + sha256("[\"" + p + "\",\"" + sessionRef + "\",\"src-ev-2\"]");
                Optional<Commit> proof = join(store.proof(scope, mutId));
                assertTrue(proof.isPresent(), "HA-R04 proof present");
                assertEquals(c1.watermark(), proof.orElseThrow().watermark(), "HA-R04 proof watermark matches");

                long countBeforeBad = join(store.readAfter(scope, channel.id(), 0L, 100)).items().size();

                // 1. Changed digest for the same source key must fail with JOURNAL_CONFLICT.
                HarnessException conflictErr = expectHarnessException(() -> join(channel.project(
                        sessionRef, "src-ev-2", sha256("different-digest"), 2L,
                        List.of(hdr -> new RunEvent.TextDelta(hdr, msgId, "p1", 0L, 1L, "X")))));
                assertEquals("JOURNAL_CONFLICT", conflictErr.problem().code(), "HA-R04 changed digest JOURNAL_CONFLICT");

                // 2. Replaced EventHeader must be rejected.
                expectHarnessException(() -> join(channel.project(
                        sessionRef, "src-ev-3", sha256("src-ev-3"), 3L,
                        List.of(hdr -> new RunEvent.TextDelta(
                                new EventHeader(1, channel.id(), hdr.seq() + 99L, "forged-id",
                                        hdr.occurredAt(), hdr.correlationId(), hdr.causationId(), hdr.cursor()),
                                msgId, "p1", 5L, 1L, "!")))));

                // 3. Injected RunFinished subtype must be rejected.
                RunSnapshot synthetic = new RunSnapshot(
                        channel.id(), channel.request().sessionId(), channel.request().branchId(),
                        RunState.COMPLETED, 99L, channel.request().expectedHead(), 99L, new Cursor(""),
                        List.of(), List.of(), 0L, Coverage.UNKNOWN, Optional.empty(), Optional.empty());
                expectHarnessException(() -> join(channel.project(
                        sessionRef, "src-ev-4", sha256("src-ev-4"), 4L,
                        List.of(hdr -> new RunEvent.RunFinished(hdr, synthetic)))));

                long countAfterBad = join(store.readAfter(scope, channel.id(), 0L, 100)).items().size();
                assertEquals(countBeforeBad, countAfterBad, "HA-R04 rejected projections left prefix unchanged");

                return channel.finish(
                        Optional.of(new MessageDraft(
                                channel.request().branchId(), Role.ASSISTANT,
                                List.of(new Part.Text("p1", "Hello")), "agent-v1")),
                        Optional.empty());
            } catch (Throwable t) {
                driverFailure.set(t);
                return CompletableFuture.failedFuture(t);
            }
        });

        EnginePorts ports = new EnginePorts(
                "proj-app", store, new FixedModelCatalog(clock), ledger.service(), registry,
                Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(),
                Optional.empty(), Optional.empty(), clock, worker);
        Harness harness = Harnesses.open(ports, driver);
        try {
            join(harness.start());
            CallContext caller = caller("u", "n", "r04-1", "k04-1", clock);
            Session session = join(harness.sessions().create(
                    new SessionSpec("proj-app", "HA-R04", Duration.ofDays(1)), caller));
            Head h0 = join(harness.branches().head(session.defaultBranch(), caller));
            Message u1 = join(harness.messages().append(
                    new MessageDraft(session.defaultBranch(), Role.USER, List.of(new Part.Text("u1", "proj")), "user"),
                    h0, caller("u", "n", "r04-2", "k04-2", clock)));
            Head h1 = join(harness.branches().head(session.defaultBranch(), caller));
            RunHandle handle = join(harness.runs().submit(
                    basicRequest(session.id(), session.defaultBranch(), h1, u1.id(), Set.of(), Optional.empty(), clock),
                    caller("u", "n", "r04-3", "k04-run", clock)));
            RunSnapshot snap = handle.completion().toCompletableFuture().get(10, TimeUnit.SECONDS);
            if (driverFailure.get() != null) {
                throw new AssertionError("HA-R04 driver assertion failed", driverFailure.get());
            }
            assertEquals(RunState.COMPLETED, snap.state(), "HA-R04 run completed cleanly");
            join(harness.drain(Duration.ofSeconds(5)));
        } finally {
            harness.close();
            ledger.close();
        }
    }

    /**
     * HA-R05: Verifies exact RRF60 scores ({@code 2/61} and {@code 125/3906}), lexical tie-break,
     * stream insertion-order independence, unavailable source reporting, and {@code SOURCE_CONFLICT}.
     */
    private static void verifyHaR05() {
        SourceRef s1 = new SourceRef("origin-a", "doc-1", "1", sha256("doc-1"));
        SourceRef sFail = new SourceRef("origin-b", "doc-fail", "1", sha256("doc-fail"));
        Hit x = makeHit("X", s1, "content-x", 10.0);
        Hit y = makeHit("Y", s1, "content-y", 9.0);
        Hit z = makeHit("Z", s1, "content-z", 8.0);
        Problem timeout = new Problem("TIMEOUT", "timed out", true, Optional.empty(), "trace-r05", Map.of());

        QuerySpec spec = new QuerySpec("q", Set.of(s1, sFail), Set.of("read"), Map.of(), 2, BASE_TIME.plusSeconds(30), true);
        RetrievalPlan plan = new RetrievalPlan(spec, List.of(s1, sFail), sha256("pol-r05"), 1L);

        Map<String, RetrievalPage> forward = new LinkedHashMap<>();
        forward.put("a", new RetrievalPage(List.of(x, x, y, z), Map.of(), Optional.empty()));
        forward.put("b", new RetrievalPage(List.of(x, z, y), Map.of(sFail, timeout), Optional.empty()));

        Map<String, RetrievalPage> reversed = new LinkedHashMap<>();
        reversed.put("b", new RetrievalPage(List.of(x, z, y), Map.of(sFail, timeout), Optional.empty()));
        reversed.put("a", new RetrievalPage(List.of(x, x, y, z), Map.of(), Optional.empty()));

        for (Map<String, RetrievalPage> streams : List.of(forward, reversed)) {
            RetrievalPage fused = Harnesses.fuse(plan, streams);
            assertEquals(2, fused.hits().size(), "HA-R05 topK=2");
            assertEquals("X", fused.hits().get(0).chunkId(), "HA-R05 rank 1 is X");
            assertEquals("Y", fused.hits().get(1).chunkId(), "HA-R05 rank 2 is Y (beats Z)");
            assertEquals("0x1.0c9714fbcda3bp-5", Double.toHexString(fused.hits().get(0).score()), "HA-R05 2/61 hex");
            assertEquals("0x1.062928c418a4ap-5", Double.toHexString(fused.hits().get(1).score()), "HA-R05 125/3906 hex");
            assertTrue(fused.unavailable().containsKey(sFail), "HA-R05 timeout preserved");
        }

        // Substitute a second digest for X in stream b -> SOURCE_CONFLICT.
        Hit conflictingX = new Hit("X", s1, x.locator(), Optional.of("tampered-x"), Optional.empty(),
                "bm25", Direction.HIGHER_FIRST, 10.0, sha256("tampered-x"));
        Map<String, RetrievalPage> conflictStreams = new LinkedHashMap<>();
        conflictStreams.put("a", new RetrievalPage(List.of(x, y), Map.of(), Optional.empty()));
        conflictStreams.put("b", new RetrievalPage(List.of(conflictingX, z), Map.of(), Optional.empty()));
        HarnessException conflict = expectHarnessException(() -> Harnesses.fuse(plan, conflictStreams));
        assertEquals("SOURCE_CONFLICT", conflict.problem().code(), "HA-R05 SOURCE_CONFLICT on digest mismatch");
    }

    /**
     * HA-R06: Verifies winning proposal key {@code AAECAwQFBgcICQoLDA0ODw} over retry key
     * {@code EBESExQVFhcYGRobHB0eHw}, {@code TOOL_CONFLICT} on changed model call, concurrent
     * {@code ALLOW_ONCE} approval race yielding one winner, single handler invoke on re-entry,
     * zero handler invokes on denial, and observer cancellation independence.
     *
     * @param worker shared worker executor
     * @throws Exception if waiting for synchronization fails
     */
    private static void verifyHaR06(ExecutorService worker) throws Exception {
        MutableClock clock = new MutableClock(BASE_TIME);
        ToolRegistry registry = Harnesses.registry();
        ToolKey writeKey = new ToolKey("r06", "deploy", "1");
        SimpleStringCodec codec = new SimpleStringCodec();
        ToolDefinition<String, String> def = new ToolDefinition<>(
                writeKey, "Gated deploy tool", codec, codec, Effect.WRITE, Set.of(),
                ApprovalMode.ONCE, Duration.ofSeconds(30), 4096, true);

        AtomicInteger plannerCalls = new AtomicInteger();
        AtomicReference<String> plannerSawKey = new AtomicReference<>();
        AtomicInteger handlerCalls = new AtomicInteger();
        AtomicReference<String> handlerSawKey = new AtomicReference<>();

        ToolPreparation<String> preparation = (call, ctx) -> {
            plannerCalls.incrementAndGet();
            plannerSawKey.set(call.idempotencyKey());
            return CompletableFuture.completedFuture(new ToolProposal(
                    "prop-r06-1", sha256("plan:" + call.argumentsDigest()),
                    sha256("policy-r06"), Set.of(call.argumentsDigest()),
                    Map.of("ops", 1L), call.deadline(), "Deploy artifact"));
        };
        ToolHandler<String, String> handler = (call, ctx) -> {
            handlerCalls.incrementAndGet();
            handlerSawKey.set(call.idempotencyKey());
            return CompletableFuture.completedFuture(new ToolResult<>(
                    ToolStatus.SUCCESS, Optional.of("deployed"), "deployed", List.of(), List.of(),
                    Map.of("ops", 1L), Optional.of("rcpt-r06"), false, RetryClass.NEVER));
        };
        registry.register(new RegisteredTool<>(def, Optional.of(preparation), handler));

        RunStore store = Harnesses.memoryStore(clock, worker);
        UsageLedger ledger = openLedger("ha-r06-usage", clock, worker);
        CountDownLatch allowApprovalReady = new CountDownLatch(1);
        AtomicReference<ApprovalView> allowViewRef = new AtomicReference<>();
        CountDownLatch denyApprovalReady = new CountDownLatch(1);
        AtomicReference<ApprovalView> denyViewRef = new AtomicReference<>();
        AtomicReference<Throwable> driverError = new AtomicReference<>();

        AgentDriver driver = new ScriptedDriver(clock, channel -> {
            try {
                ModelCallId mc1 = join(channel.reserveModel("agent-r06", PRIMARY_MODEL, channel.context().requestDigest()));
                ModelCallId mc2 = join(channel.reserveModel("agent-r06", PRIMARY_MODEL, sha256("second-call")));
                String argsJson = "{\"value\":\"prod\"}";
                String argsDigest = sha256(argsJson);

                ToolCall<String> firstCall = new ToolCall<>(
                        new ToolCallId("tc-r06-1"), channel.id(), mc1, Optional.of("p-call-1"),
                        writeKey, "prod", argsDigest, Optional.empty(), Optional.empty(),
                        WINNING_KEY, channel.request().deadline());
                ToolGate gate1 = join(channel.prepare(firstCall));
                ApprovalView view1 = gate1.approval().orElseThrow();
                assertEquals(1, plannerCalls.get(), "HA-R06 planner called once");
                assertEquals(WINNING_KEY, plannerSawKey.get(), "HA-R06 planner saw winning key");

                // Retry identical logical call with different candidate key -> winning key kept, no second planner call.
                ToolCall<String> retryCall = new ToolCall<>(
                        new ToolCallId("tc-r06-1"), channel.id(), mc1, Optional.of("p-call-1"),
                        writeKey, "prod", argsDigest, Optional.empty(), Optional.empty(),
                        RETRY_KEY, channel.request().deadline());
                ToolGate gate2 = join(channel.prepare(retryCall));
                assertEquals(view1.request().id(), gate2.approval().orElseThrow().request().id(), "HA-R06 same approval");
                assertEquals(1, plannerCalls.get(), "HA-R06 retry did not reinvoke planner");

                // Changed modelCallId for the same logical toolCallId -> TOOL_CONFLICT before planner.
                ToolCall<String> changedModelCall = new ToolCall<>(
                        new ToolCallId("tc-r06-1"), channel.id(), mc2, Optional.of("p-call-1"),
                        writeKey, "prod", argsDigest, Optional.empty(), Optional.empty(),
                        RETRY_KEY, channel.request().deadline());
                HarnessException toolConflict = expectHarnessException(() -> join(channel.prepare(changedModelCall)));
                assertEquals("TOOL_CONFLICT", toolConflict.problem().code(), "HA-R06 changed modelCallId TOOL_CONFLICT");
                assertEquals(1, plannerCalls.get(), "HA-R06 TOOL_CONFLICT occurred before planner");

                join(channel.correlate(firstCall.toolCallId(), "inv-r06-1", "conf-r06-1"));
                allowViewRef.set(view1);
                allowApprovalReady.countDown();

                DecisionReceipt allowReceipt = join(channel.decision(view1.request().id()));
                assertEquals(ApprovalState.ALLOWED, allowReceipt.state(), "HA-R06 approval ALLOWED");

                ToolResult<?> res1 = join(channel.invoke(firstCall.toolCallId()));
                assertEquals(ToolStatus.SUCCESS, res1.status(), "HA-R06 tool succeeded");
                assertEquals(1, handlerCalls.get(), "HA-R06 handler invoked once");
                assertEquals(WINNING_KEY, handlerSawKey.get(), "HA-R06 handler saw winning key");

                // Re-entry invoke must return stored receipt without invoking handler again.
                ToolResult<?> res2 = join(channel.invoke(firstCall.toolCallId()));
                assertEquals(ToolStatus.SUCCESS, res2.status(), "HA-R06 re-entry returns cached success");
                assertEquals(1, handlerCalls.get(), "HA-R06 no second handler invoke");

                // Second call denied before consumption -> zero handler invokes.
                ToolCall<String> deniedCall = new ToolCall<>(
                        new ToolCallId("tc-r06-2"), channel.id(), mc2, Optional.of("p-call-2"),
                        writeKey, "staging", sha256("{\"value\":\"staging\"}"), Optional.empty(), Optional.empty(),
                        RETRY_KEY, channel.request().deadline());
                ToolGate denyGate = join(channel.prepare(deniedCall));
                ApprovalView denyView = denyGate.approval().orElseThrow();
                join(channel.correlate(deniedCall.toolCallId(), "inv-r06-2", "conf-r06-2"));
                denyViewRef.set(denyView);
                denyApprovalReady.countDown();

                DecisionReceipt denyReceipt = join(channel.decision(denyView.request().id()));
                assertEquals(ApprovalState.DENIED, denyReceipt.state(), "HA-R06 second approval DENIED");
                expectHarnessException(() -> join(channel.invoke(deniedCall.toolCallId())));
                assertEquals(1, handlerCalls.get(), "HA-R06 denied call caused zero invokes");

                return channel.finish(
                        Optional.of(new MessageDraft(
                                channel.request().branchId(), Role.ASSISTANT,
                                List.of(new Part.Text("a1", "HA-R06 complete")), "agent-r06")),
                        Optional.empty());
            } catch (Throwable t) {
                driverError.set(t);
                return CompletableFuture.failedFuture(t);
            }
        });

        EnginePorts ports = new EnginePorts(
                "tool-app", store, new FixedModelCatalog(clock), ledger.service(), registry,
                Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(),
                Optional.empty(), Optional.empty(), clock, worker);
        Harness harness = Harnesses.open(ports, driver);
        try {
            join(harness.start());
            CallContext caller = caller("u", "n", "r06-1", "k06-1", clock);
            Session session = join(harness.sessions().create(
                    new SessionSpec("tool-app", "HA-R06", Duration.ofDays(1)), caller));
            Head h0 = join(harness.branches().head(session.defaultBranch(), caller));
            Message u1 = join(harness.messages().append(
                    new MessageDraft(session.defaultBranch(), Role.USER, List.of(new Part.Text("u1", "deploy")), "user"),
                    h0, caller("u", "n", "r06-2", "k06-2", clock)));
            Head h1 = join(harness.branches().head(session.defaultBranch(), caller));

            RunHandle handle = join(harness.runs().submit(
                    basicRequest(session.id(), session.defaultBranch(), h1, u1.id(), Set.of(writeKey), Optional.empty(), clock),
                    caller("u", "n", "r06-3", "k06-run", clock)));

            // Subscribe and cancel an observer immediately; cancelling observer must not cancel the run.
            CancelImmediatelySubscriber cancelledObserver = new CancelImmediatelySubscriber();
            handle.events(new Cursor("")).subscribe(cancelledObserver);
            assertTrue(cancelledObserver.cancelledLatch.await(5, TimeUnit.SECONDS), "HA-R06 observer subscribed and cancelled");

            // Race two ALLOW_ONCE decisions at the same revision -> exactly one wins.
            assertTrue(allowApprovalReady.await(10, TimeUnit.SECONDS), "HA-R06 allow approval pending");
            ApprovalView allowView = allowViewRef.get();
            String allowDigest = approvalRequestDigest(allowView.request());
            CyclicBarrier decisionBarrier = new CyclicBarrier(2);
            Future<DecisionReceipt> d1 = worker.submit(() -> {
                decisionBarrier.await(5, TimeUnit.SECONDS);
                return join(harness.approvals().decide(
                        new ApprovalDecision(allowView.request().id(), allowView.revision(),
                                DecisionKind.ALLOW_ONCE, allowDigest, 1, clock.instant().plusSeconds(60)),
                        caller("u", "n", "r06-dec-1", "k06-dec-1", clock)));
            });
            Future<DecisionReceipt> d2 = worker.submit(() -> {
                decisionBarrier.await(5, TimeUnit.SECONDS);
                return join(harness.approvals().decide(
                        new ApprovalDecision(allowView.request().id(), allowView.revision(),
                                DecisionKind.ALLOW_ONCE, allowDigest, 1, clock.instant().plusSeconds(60)),
                        caller("u", "n", "r06-dec-2", "k06-dec-2", clock)));
            });
            int allowWinners = 0;
            int allowFailures = 0;
            for (Future<DecisionReceipt> f : List.of(d1, d2)) {
                try {
                    DecisionReceipt rec = f.get(10, TimeUnit.SECONDS);
                    assertEquals(ApprovalState.ALLOWED, rec.state(), "HA-R06 winner state ALLOWED");
                    allowWinners++;
                } catch (Exception e) {
                    allowFailures++;
                }
            }
            assertEquals(1, allowWinners, "HA-R06 exactly one ALLOW_ONCE winner");
            assertEquals(1, allowFailures, "HA-R06 losing ALLOW_ONCE rejected");

            // Deny the second approval.
            assertTrue(denyApprovalReady.await(10, TimeUnit.SECONDS), "HA-R06 deny approval pending");
            ApprovalView denyView = denyViewRef.get();
            String denyDigest = approvalRequestDigest(denyView.request());
            DecisionReceipt denyRec = join(harness.approvals().decide(
                    new ApprovalDecision(denyView.request().id(), denyView.revision(),
                            DecisionKind.DENY, denyDigest, 0, clock.instant().plusSeconds(60)),
                    caller("u", "n", "r06-deny", "k06-deny", clock)));
            assertEquals(ApprovalState.DENIED, denyRec.state(), "HA-R06 second decision DENIED");

            RunSnapshot done = handle.completion().toCompletableFuture().get(10, TimeUnit.SECONDS);
            if (driverError.get() != null) {
                throw new AssertionError("HA-R06 driver failed", driverError.get());
            }
            assertEquals(RunState.COMPLETED, done.state(), "HA-R06 run completed cleanly");
            join(harness.drain(Duration.ofSeconds(5)));
        } finally {
            harness.close();
            ledger.close();
        }
    }

    /**
     * US-R01: Runs all 6 permutations of positive {@link StreamMode#DELTA} chunks {@code (1,2)},
     * {@code (2,0)}, {@code (3,3)} with terminal index 3, verifies cut-and-reopen across an early
     * terminal gap, verifies duplicate corroboration and conflicting chunk quarantine.
     *
     * @param worker shared worker executor
     */
    private static void verifyUsR01(ExecutorService worker) {
        MutableClock clock = new MutableClock(BASE_TIME);
        int[][] perms = {
            {1, 2, 3}, {1, 3, 2}, {2, 1, 3}, {2, 3, 1}, {3, 1, 2}, {3, 2, 1}
        };
        long[] counts = {0L, 2L, 0L, 3L};
        CallContext caller = caller("u", "ns-u1", "us-r01", "k-us-r01", clock);
        RollupOptions opts = new RollupOptions(true, OptionalLong.empty(), Optional.empty(), Optional.empty());

        for (int p = 0; p < perms.length; p++) {
            InMemoryUsageStore store = new InMemoryUsageStore();
            AllowMatchingNamespaceAccess access = new AllowMatchingNamespaceAccess(clock);
            SessionId sid = new SessionId("sess-usr01-" + p);
            RunId rid = new RunId("run-usr01-" + p);
            ModelCallId mcid = new ModelCallId("mc-usr01-" + p);
            AttemptId aid = new AttemptId("att-usr01-" + p);

            // Feed first two chunks, close, reopen and recover, confirm provisional, then feed third chunk.
            UsageLedger first = UsageLedgers.open("usr01-part-" + p, store, access, clock, worker);
            try {
                join(first.recover());
                for (int i = 0; i < 2; i++) {
                    int seq = perms[p][i];
                    join(first.sink().record(deltaObs(
                            "obs-" + p + "-" + seq, "ns-u1", sid, rid, mcid, aid, seq, counts[seq], seq == 3)));
                }
                UsageSummary mid = join(first.service().run(rid, opts, caller));
                assertEquals(0L, mid.confirmedAttempts(), "US-R01 incomplete prefix not confirmed");
            } finally {
                first.close();
            }

            UsageLedger reopened = UsageLedgers.open("usr01-part-" + p, store, access, clock, worker);
            try {
                join(reopened.recover());
                int lastSeq = perms[p][2];
                join(reopened.sink().record(deltaObs(
                        "obs-" + p + "-" + lastSeq, "ns-u1", sid, rid, mcid, aid, lastSeq, counts[lastSeq], lastSeq == 3)));
                UsageSummary done = join(reopened.service().run(rid, opts, caller));
                assertEquals(1L, done.confirmedAttempts(), "US-R01 perm " + p + " confirmed once");
                assertEquals(5L, subtotal(done, "providerTotal"), "US-R01 perm " + p + " total=5");

                if (p == 0) {
                    // Duplicate chunk 2 under a second observation ID adds no amount.
                    join(reopened.sink().record(deltaObs(
                            "obs-dup-2", "ns-u1", sid, rid, mcid, aid, 2L, 0L, false)));
                    assertEquals(5L, subtotal(join(reopened.service().run(rid, opts, caller)), "providerTotal"),
                            "US-R01 duplicate chunk 2 leaves total 5");

                    // Conflicting chunk 2 with count 1 is quarantined with unchanged known total 5.
                    IngestResult conflict = join(reopened.sink().record(deltaObs(
                            "obs-bad-2", "ns-u1", sid, rid, mcid, aid, 2L, 1L, false)));
                    assertEquals(IngestStatus.QUARANTINED, conflict.status(), "US-R01 conflicting chunk 2 quarantined");
                    assertEquals(5L, subtotal(join(reopened.service().run(rid, opts, caller)), "providerTotal"),
                            "US-R01 quarantined chunk leaves total 5");
                }
            } finally {
                reopened.close();
            }
        }
    }

    /**
     * US-R02: Verifies exact fact keys ({@code a}, {@code b}, {@code g}, and blind-spot gap),
     * generation vs COUNT separation, watermarked correction across {@code [10,20)}, distinct model
     * grouping keys, blind-spot {@code UNKNOWN} coverage, and cross-namespace denial.
     *
     * @param worker shared worker executor
     */
    private static void verifyUsR02(ExecutorService worker) {
        MutableClock clock = new MutableClock(BASE_TIME);
        InMemoryUsageStore store = new InMemoryUsageStore();
        AllowMatchingNamespaceAccess access = new AllowMatchingNamespaceAccess(clock);
        UsageLedger ledger = UsageLedgers.open("unit", store, access, clock, worker);
        try {
            join(ledger.recover());
            CallContext caller = caller("u", "ns-u2", "us-r02", "k-us-r02", clock);
            SessionId sessionId = new SessionId("sess-usr02");
            RunId runId = new RunId("run-usr02");

            ModelRef model1 = new ModelRef("a", "b:c", "d");
            ModelRef model2 = new ModelRef("a:b", "c", "d");

            IngestResult resA = join(ledger.sink().record(singleObs(
                    "obs-a", "ns-u2", "cloud", sessionId, runId, new ModelCallId("mc-a"), new AttemptId("a"),
                    Operation.GENERATE, model1, genVec(7L), Instant.ofEpochMilli(10L))));
            assertEquals(EXPECTED_FACT_A, resA.factId().value(), "US-R02 fact key a");

            IngestResult resB = join(ledger.sink().record(singleObs(
                    "obs-b", "ns-u2", "cloud", sessionId, runId, new ModelCallId("mc-b"), new AttemptId("b"),
                    Operation.GENERATE, model2, genVec(11L), Instant.ofEpochMilli(20L))));
            assertEquals(EXPECTED_FACT_B, resB.factId().value(), "US-R02 fact key b");

            TokenVector countVec = new TokenVector(
                    new Count(OptionalLong.of(41L), CountState.COUNTED, "provider", Instant.ofEpochMilli(25L), Optional.empty()),
                    notApplicable("count_op"), notApplicable("count_op"), notApplicable("count_op"),
                    notApplicable("count_op"), notApplicable("count_op"), notApplicable("count_op"),
                    notApplicable("count_op"), Map.of(), Optional.empty(), OptionalLong.empty(), List.of());
            IngestResult resG = join(ledger.sink().record(singleObs(
                    "obs-g", "ns-u2", "cloud", sessionId, runId, new ModelCallId("mc-g"), new AttemptId("g"),
                    Operation.COUNT, model1, countVec, Instant.ofEpochMilli(25L))));
            assertEquals(EXPECTED_FACT_G, resG.factId().value(), "US-R02 fact key g");

            // At watermark 3: known generation 18, COUNT.input 41.
            RollupOptions wm3 = new RollupOptions(true, OptionalLong.of(3L), Optional.empty(), Optional.empty());
            UsageSummary sum3 = join(ledger.service().session(sessionId, wm3, caller));
            assertEquals(18L, subtotal(sum3, "providerTotal"), "US-R02 watermark 3 gen=18");
            assertEquals(41L, sum3.byOperation().get(Operation.COUNT).fields().get("input").value().orElseThrow(),
                    "US-R02 COUNT.input=41");

            // Correct a from 7 to 9 at commit 4.
            join(ledger.sink().correct(new UsageCorrection(
                    resA.factId(), "corr-a-2", 1L, genVec(9L), sha256("proof-a-9"),
                    Instant.ofEpochMilli(30L), "reconciled")));

            // Range [10ms, 20ms): 7 at watermark 3, 9 at watermark 4.
            RollupOptions rangeWm3 = new RollupOptions(true, OptionalLong.of(3L),
                    Optional.of(Instant.ofEpochMilli(10L)), Optional.of(Instant.ofEpochMilli(20L)));
            RollupOptions rangeWm4 = new RollupOptions(true, OptionalLong.of(4L),
                    Optional.of(Instant.ofEpochMilli(10L)), Optional.of(Instant.ofEpochMilli(20L)));
            assertEquals(7L, subtotal(join(ledger.service().session(sessionId, rangeWm3, caller)), "providerTotal"),
                    "US-R02 [10,20) at wm3 = 7");
            assertEquals(9L, subtotal(join(ledger.service().session(sessionId, rangeWm4, caller)), "providerTotal"),
                    "US-R02 [10,20) at wm4 = 9");

            // Unbounded generation at watermark 4 = 20.
            RollupOptions wm4 = new RollupOptions(true, OptionalLong.of(4L), Optional.empty(), Optional.empty());
            assertEquals(20L, subtotal(join(ledger.service().session(sessionId, wm4, caller)), "providerTotal"),
                    "US-R02 unbounded at wm4 = 20");

            // Model grouping keys for ("a","b:c","d") and ("a:b","c","d") remain distinct.
            UsageScope sessionScope = new UsageScope(sessionId, Optional.empty(), Optional.empty(), "ns-u2");
            UsageBreakdown byModel = join(ledger.service().breakdown(
                    new UsageQuery(sessionScope, wm4, Grouping.MODEL), caller));
            assertEquals(2, byModel.groups().size(), "US-R02 distinct model group keys");

            // Blind spot in separate session: modelCallId=c, observationId=o1 -> exact gap key, UNKNOWN coverage, 0 attempts.
            SessionId gapSession = new SessionId("sess-gap");
            RunId gapRun = new RunId("run-gap");
            ModelCallId gapCall = new ModelCallId("c");
            UsageScope gapScope = new UsageScope(gapSession, Optional.of(gapRun), Optional.of(gapCall), "ns-u2");
            UsageObservation gapObs = new UsageObservation(
                    "o1", gapScope, List.of(), "cloud", gapCall, "agent-gap",
                    Operation.GENERATE, Purpose.ANSWER, Optional.empty(),
                    "transport", 1L, StreamMode.SINGLE, Instant.ofEpochMilli(40L),
                    false, false, Optional.of("opaque_sdk_retry"), Optional.empty());
            IngestResult gapRes = join(ledger.sink().record(gapObs));
            assertEquals(EXPECTED_FACT_GAP, gapRes.factId().value(), "US-R02 exact blind spot fact key");

            RollupOptions latest = new RollupOptions(true, OptionalLong.empty(), Optional.empty(), Optional.empty());
            UsageSummary gapSummary = join(ledger.service().session(gapSession, latest, caller));
            assertEquals(Coverage.UNKNOWN, gapSummary.coverage(), "US-R02 blind spot UNKNOWN coverage");
            assertEquals(0L, gapSummary.observedAttempts(), "US-R02 blind spot 0 physical attempts");

            // Unauthorized caller in another namespace sees no counts (denied).
            CallContext foreignCaller = caller("mallory", "ns-other", "us-r02-for", "k-for", clock);
            expectHarnessException(() -> join(ledger.service().session(sessionId, latest, foreignCaller)));
        } finally {
            ledger.close();
        }
    }

    /** Computes the canonical HNS-01 SHA-256 digest of an {@link ApprovalRequest} excluding {@code safeDiff}. */
    private static String approvalRequestDigest(ApprovalRequest req) {
        TreeMap<String, Object> m = new TreeMap<>();
        m.put("argumentsDigest", req.argumentsDigest());
        TreeMap<String, Object> ceilings = new TreeMap<>();
        for (Map.Entry<String, Long> e : req.ceilings().entrySet()) {
            ceilings.put(e.getKey(), Long.toString(e.getValue()));
        }
        m.put("ceilings", ceilings);
        m.put("effect", req.effect().name());
        m.put("expiresAt", formatInstant9(req.expiresAt()));
        m.put("id", req.id().value());
        m.put("inputDigests", sortedStrings(req.inputDigests()));
        m.put("planDigest", req.planDigest());
        m.put("policyDigest", req.policyDigest());
        m.put("runId", req.runId().value());
        m.put("scopes", sortedStrings(req.scopes()));
        req.target().ifPresent(t -> m.put("target", targetMap(t)));
        TreeMap<String, Object> tool = new TreeMap<>();
        tool.put("name", req.tool().name());
        tool.put("namespace", req.tool().namespace());
        tool.put("version", req.tool().version());
        m.put("tool", tool);
        m.put("toolCallId", req.toolCallId().value());
        req.workspace().ifPresent(w -> {
            TreeMap<String, Object> wm = new TreeMap<>();
            wm.put("generation", Long.toString(w.generation()));
            wm.put("target", targetMap(w.target()));
            wm.put("workspaceId", w.workspaceId());
            m.put("workspace", wm);
        });
        return sha256(encodeJson(m));
    }

    /** Encodes a {@link ToolTarget} as a sorted map for canonical digest computation. */
    private static Map<String, Object> targetMap(ToolTarget t) {
        TreeMap<String, Object> m = new TreeMap<>();
        m.put("applicationId", t.applicationId());
        m.put("deviceId", t.deviceId());
        m.put("instanceId", t.instanceId());
        return m;
    }

    /** Sorts strings by unsigned UTF-8 byte order. */
    private static List<String> sortedStrings(Set<String> items) {
        List<String> list = new ArrayList<>(items);
        list.sort((a, b) -> Arrays.compareUnsigned(
                a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8)));
        return list;
    }

    /** Formats a UTC instant with exactly 9 fractional second digits per HNS-01. */
    private static String formatInstant9(Instant instant) {
        String iso = instant.toString();
        int z = iso.length() - 1;
        int dot = iso.indexOf('.');
        if (dot < 0) {
            return iso.substring(0, z) + ".000000000Z";
        }
        int frac = z - dot - 1;
        StringBuilder sb = new StringBuilder(iso.substring(0, z));
        for (int i = frac; i < 9; i++) {
            sb.append('0');
        }
        return sb.append('Z').toString();
    }

    /** Encodes nested maps, lists, and strings as compact canonical JSON. */
    private static String encodeJson(Object value) {
        StringBuilder sb = new StringBuilder();
        writeJson(value, sb);
        return sb.toString();
    }

    /** Recursively appends compact canonical JSON to {@code sb}. */
    private static void writeJson(Object value, StringBuilder sb) {
        if (value instanceof String s) {
            sb.append('"');
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                switch (c) {
                    case '"' -> sb.append("\\\"");
                    case '\\' -> sb.append("\\\\");
                    case '\b' -> sb.append("\\b");
                    case '\f' -> sb.append("\\f");
                    case '\n' -> sb.append("\\n");
                    case '\r' -> sb.append("\\r");
                    case '\t' -> sb.append("\\t");
                    default -> {
                        if (c < 0x20) {
                            sb.append(String.format("\\u%04x", (int) c));
                        } else {
                            sb.append(c);
                        }
                    }
                }
            }
            sb.append('"');
        } else if (value instanceof List<?> list) {
            sb.append('[');
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) {
                    sb.append(',');
                }
                writeJson(list.get(i), sb);
            }
            sb.append(']');
        } else if (value instanceof Map<?, ?> map) {
            TreeMap<String, Object> sorted = new TreeMap<>();
            for (Map.Entry<?, ?> e : map.entrySet()) {
                sorted.put((String) e.getKey(), e.getValue());
            }
            sb.append('{');
            boolean first = true;
            for (Map.Entry<String, Object> e : sorted.entrySet()) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                writeJson(e.getKey(), sb);
                sb.append(':');
                writeJson(e.getValue(), sb);
            }
            sb.append('}');
        } else {
            throw new IllegalArgumentException("Unsupported JSON value: " + value);
        }
    }

    /** Opens and recovers a fresh in-memory {@link UsageLedger}. */
    private static UsageLedger openLedger(String partition, Clock clock, ExecutorService worker) {
        UsageLedger ledger = UsageLedgers.open(
                partition, new InMemoryUsageStore(), new AllowMatchingNamespaceAccess(clock), clock, worker);
        join(ledger.recover());
        return ledger;
    }

    /** Creates a default {@link ModelSelection} for {@link #PRIMARY_MODEL}. */
    private static ModelSelection defaultSelection() {
        return new ModelSelection(
                PRIMARY_MODEL,
                new GenerationOptions(OptionalDouble.of(0.0), OptionalDouble.empty(), 256,
                        Optional.empty(), Optional.empty(), Optional.empty(), "AUTO", Map.of()),
                Set.of(ModelFeature.GENERATE, ModelFeature.TOOLS));
    }

    /** Creates a standard {@link RunRequest} on the supplied head. */
    private static RunRequest basicRequest(
            SessionId sessionId, BranchId branchId, Head head, MessageId inputId,
            Set<ToolKey> allowedTools, Optional<SnapshotId> contextId, Clock clock) {
        return new RunRequest(
                sessionId, branchId, head, inputId, "agent-v1", defaultSelection(),
                new ContextPolicy("v1", 256L, 64L, false, false, 4),
                allowedTools, Optional.empty(), Optional.empty(),
                new RunLimits(16, 32, 4, 1_048_576L, Duration.ofSeconds(60)),
                clock.instant().plusSeconds(180), contextId);
    }

    /** Builds an authenticated {@link CallContext}. */
    private static CallContext caller(String subject, String namespace, String reqId, String idemKey, Clock clock) {
        return new CallContext(
                subject, namespace,
                Set.of("harness:read", "harness:write", "tools:invoke", "approvals:decide", "usage:read", "usage:audit"),
                1L, reqId, "trace-" + reqId, clock.instant().plus(Duration.ofHours(1)), idemKey);
    }

    /** Builds a text {@link Hit} with deterministic SHA-256 digests. */
    private static Hit makeHit(String chunkId, SourceRef source, String text, double score) {
        Locator loc = new Locator(OptionalInt.of(1), OptionalInt.of(0), 0L, text.length(), sha256(chunkId + ":loc"));
        return new Hit(chunkId, source, loc, Optional.of(text), Optional.empty(),
                "bm25", Direction.HIGHER_FIRST, score, sha256(text));
    }

    /** Builds a consistent generation {@link TokenVector} with total equal to {@code total}. */
    private static TokenVector genVec(long total) {
        return new TokenVector(
                confirmed(total), confirmed(0L), derived(total), confirmed(0L), confirmed(0L), confirmed(0L),
                confirmed(total), notApplicable("provider_total_present"),
                Map.of(), Optional.of("ON_DEMAND"), OptionalLong.empty(), List.of());
    }

    /** Builds a {@link StreamMode#SINGLE} confirmed observation. */
    private static UsageObservation singleObs(
            String obsId, String namespace, String providerScope, SessionId sessionId, RunId runId,
            ModelCallId mcId, AttemptId attemptId, Operation op, ModelRef model, TokenVector vector, Instant submittedAt) {
        UsageScope scope = new UsageScope(sessionId, Optional.of(runId), Optional.of(mcId), namespace);
        CallTimings timings = new CallTimings(
                submittedAt, Optional.of(submittedAt), Optional.empty(), Optional.empty(),
                Optional.empty(), Optional.of(submittedAt.plusMillis(1)), Optional.of(Duration.ofMillis(1)),
                Duration.ZERO, Duration.ZERO, Duration.ZERO, Set.of());
        AttemptUsage attempt = new AttemptUsage(
                scope, mcId, attemptId, Optional.of("resp-" + obsId), op, Purpose.ANSWER,
                model, Optional.of(model), "proj-1", "us-central1", AttemptStatus.SUCCEEDED,
                vector, timings, Optional.empty(), 0L, Coverage.COMPLETE, List.of());
        return new UsageObservation(
                obsId, scope, List.of(), providerScope, mcId, "agent-1", op, Purpose.ANSWER,
                Optional.of(attempt), "transport", 1L, StreamMode.SINGLE, submittedAt.plusMillis(1),
                true, false, Optional.empty(), Optional.empty());
    }

    /** Builds a {@link StreamMode#DELTA} observation for the given positive chunk index. */
    private static UsageObservation deltaObs(
            String obsId, String namespace, SessionId sid, RunId rid, ModelCallId mcid,
            AttemptId aid, long seq, long tokens, boolean terminal) {
        UsageScope scope = new UsageScope(sid, Optional.of(rid), Optional.of(mcid), namespace);
        Instant t = BASE_TIME.plusMillis(seq);
        CallTimings timings = new CallTimings(
                BASE_TIME, Optional.of(BASE_TIME), Optional.empty(), Optional.empty(),
                Optional.of(t), terminal ? Optional.of(t) : Optional.empty(), Optional.empty(),
                Duration.ZERO, Duration.ZERO, Duration.ZERO, Set.of());
        AttemptUsage attempt = new AttemptUsage(
                scope, mcid, aid, Optional.of("resp-delta"), Operation.GENERATE, Purpose.ANSWER,
                PRIMARY_MODEL, Optional.of(PRIMARY_MODEL), "proj-1", "us-central1",
                terminal ? AttemptStatus.SUCCEEDED : AttemptStatus.STREAMING,
                genVec(tokens), timings, Optional.empty(), 0L, Coverage.COMPLETE, List.of());
        return new UsageObservation(
                obsId, scope, List.of(), "cloud", mcid, "agent-1", Operation.GENERATE, Purpose.ANSWER,
                Optional.of(attempt), "stream", seq, StreamMode.DELTA, t, terminal, false,
                Optional.empty(), Optional.empty());
    }

    /** Creates a {@link CountState#COUNTED} count. */
    private static Count counted(long value) {
        return new Count(OptionalLong.of(value), CountState.COUNTED, "fixture", BASE_TIME, Optional.empty());
    }

    /** Creates a {@link CountState#CONFIRMED} count. */
    private static Count confirmed(long value) {
        return new Count(OptionalLong.of(value), CountState.CONFIRMED, "provider", BASE_TIME, Optional.empty());
    }

    /** Creates a {@link CountState#DERIVED} count. */
    private static Count derived(long value) {
        return new Count(OptionalLong.of(value), CountState.DERIVED, "derived", BASE_TIME, Optional.empty());
    }

    /** Creates a {@link CountState#NOT_APPLICABLE} count. */
    private static Count notApplicable(String reason) {
        return new Count(OptionalLong.empty(), CountState.NOT_APPLICABLE, "fixture", BASE_TIME, Optional.of(reason));
    }

    /** Extracts a known subtotal field from {@link UsageSummary}. */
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

    /** Joins a {@link CompletionStage} synchronously and unwraps {@link CompletionException}. */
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

    /** Expects a {@link HarnessException} from {@code action}. */
    private static HarnessException expectHarnessException(Runnable action) {
        try {
            action.run();
        } catch (HarnessException e) {
            return e;
        }
        throw new AssertionError("Expected HarnessException");
    }

    /** Asserts that {@code condition} is true. */
    private static void assertTrue(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError("Assertion failed: " + message);
        }
    }

    /** Asserts equality between expected and actual values. */
    private static void assertEquals(Object expected, Object actual, String message) {
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError(message + " expected=<" + expected + "> actual=<" + actual + ">");
        }
    }

    /** Deterministic controllable UTC {@link Clock} for lease and deadline boundary tests. */
    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        /** Creates a mutable UTC clock initialized to {@code initial}. */
        private MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        /** Advances the clock forward by {@code delta}. */
        private void advance(Duration delta) {
            current.updateAndGet(t -> t.plus(delta));
        }

        /** Returns UTC zone. */
        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        /** Returns this clock in UTC. */
        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        /** Returns the current deterministic instant. */
        @Override
        public Instant instant() {
            return current.get();
        }
    }

    /** Observer that immediately cancels its subscription upon {@link #onSubscribe}. */
    private static final class CancelImmediatelySubscriber implements Flow.Subscriber<RunEvent> {
        private final CountDownLatch cancelledLatch = new CountDownLatch(1);

        /** Creates a cancelling observer. */
        private CancelImmediatelySubscriber() {}

        /** Cancels the subscription immediately and signals completion. */
        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            subscription.cancel();
            cancelledLatch.countDown();
        }

        /** Ignores any event. */
        @Override
        public void onNext(RunEvent item) {}

        /** Ignores any error after cancel. */
        @Override
        public void onError(Throwable throwable) {}

        /** Ignores stream completion after cancel. */
        @Override
        public void onComplete() {}
    }

    /** Closed JSON object codec for single-string values. */
    private static final class SimpleStringCodec implements ToolCodec<String> {
        private static final String SCHEMA =
                "{\"type\":\"object\",\"properties\":{\"value\":{\"type\":\"string\"}},"
                        + "\"required\":[\"value\"],\"additionalProperties\":false}";
        private static final String DIGEST = sha256(SCHEMA);

        /** Creates a string codec. */
        private SimpleStringCodec() {}

        /** Returns the closed JSON object schema. */
        @Override
        public String schemaJson() {
            return SCHEMA;
        }

        /** Returns the SHA-256 digest of the schema. */
        @Override
        public String schemaDigest() {
            return DIGEST;
        }

        /** Decodes a simple JSON string object. */
        @Override
        public String decode(String json) {
            if (json == null || !json.startsWith("{\"value\":\"") || !json.endsWith("\"}")) {
                throw new IllegalArgumentException("Invalid JSON payload");
            }
            return json.substring(10, json.length() - 2);
        }

        /** Encodes a string value into canonical JSON. */
        @Override
        public String encode(String value) {
            return "{\"value\":\"" + value + "\"}";
        }
    }

    /** Fixed in-memory {@link ModelCatalog} supporting {@link #PRIMARY_MODEL}. */
    private static final class FixedModelCatalog implements ModelCatalog {
        private final Clock clock;

        /** Creates a catalog backed by {@code clock}. */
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

        /** Confirms feature support for the fixed model. */
        @Override
        public CompletionStage<ModelCheck> check(ModelSelection selection, CallContext caller) {
            return CompletableFuture.completedFuture(card().check());
        }

        /** Rejects direct selection on the host catalog. */
        @Override
        public CompletionStage<Head> select(BranchId branch, ModelSelection selection, Head expectedHead, CallContext caller) {
            return CompletableFuture.failedFuture(new HarnessException(
                    new Problem("UNSUPPORTED", "Select handled by coordinator", false, Optional.empty(), caller.traceId(), Map.of())));
        }

        /** Builds the model card for {@link #PRIMARY_MODEL}. */
        private ModelCard card() {
            Map<ModelFeature, Support> map = new EnumMap<>(ModelFeature.class);
            for (ModelFeature f : ModelFeature.values()) {
                map.put(f, Support.SUPPORTED);
            }
            return new ModelCard(PRIMARY_MODEL, OptionalLong.of(8192L), OptionalLong.of(2048L), OptionalLong.empty(),
                    new ModelCheck(PRIMARY_MODEL, map, ModelReason.AVAILABLE, "integration", "us-central1", clock.instant(), List.of()));
        }
    }

    /** Scriptable {@link AgentDriver} delegating {@link #drive} to a test lambda. */
    private static final class ScriptedDriver implements AgentDriver {
        private final Clock clock;
        private final Function<RunChannel, CompletionStage<Void>> handler;

        /** Creates a scripted driver with the supplied clock and drive callback. */
        private ScriptedDriver(Clock clock, Function<RunChannel, CompletionStage<Void>> handler) {
            this.clock = clock;
            this.handler = handler;
        }

        /** Completes startup cleanly. */
        @Override
        public CompletionStage<Void> start() {
            return CompletableFuture.completedFuture(null);
        }

        /** Permits all local integration fixture operations. */
        @Override
        public CompletionStage<Boolean> permits(String operation, String resourceDigest, CallContext caller) {
            return CompletableFuture.completedFuture(Boolean.TRUE);
        }

        /** Computes deterministic exact context capacity. */
        @Override
        public CompletionStage<ContextBudget> measure(ContextSnapshot snapshot, CallContext caller) {
            ContextQuery q = snapshot.query();
            return CompletableFuture.completedFuture(BudgetCalculator.calculate(new BudgetInput(
                    q.model().model(), q.head(), counted(8192L), counted(2048L), notApplicable("independent"),
                    false, q.policy().reservedOutput(), q.policy().safetyMargin(), counted(512L),
                    Optional.empty(), snapshot.components(), snapshot.requestDigest(), snapshot.requestDigest(),
                    clock.instant(), q.policy().hardLimit())));
        }

        /** Returns the snapshot unchanged. */
        @Override
        public CompletionStage<ContextSnapshot> compact(ContextSnapshot snapshot, ContextPolicy policy, CallContext caller) {
            return CompletableFuture.completedFuture(snapshot);
        }

        /** Executes the scripted drive function for the run channel. */
        @Override
        public CompletionStage<Void> drive(RunChannel channel, Optional<Checkpoint> resume) {
            return handler.apply(channel);
        }

        /** Completes shutdown cleanly. */
        @Override
        public CompletionStage<Void> stop() {
            return CompletableFuture.completedFuture(null);
        }
    }

    /** Minimal in-memory {@link Skills} port supporting activation and revocation for HA-R02. */
    private static final class FixtureSkills implements Skills {
        private final Map<String, SkillState> states = new ConcurrentHashMap<>();

        /** Creates an empty fixture skills port. */
        private FixtureSkills() {}

        /** Registers an inactive skill selection and its projected instruction text. */
        private void register(SkillSelection selection, String text) {
            states.put(key(selection), new SkillState(selection, text, 0L, false));
        }

        /** Lists registered skills. */
        @Override
        public CompletionStage<Page<SkillSummary>> list(Cursor cursor, CallContext caller) {
            List<SkillSummary> items = new ArrayList<>();
            for (SkillState st : states.values()) {
                items.add(new SkillSummary(st.selection, "Fixture skill", st.active));
            }
            return CompletableFuture.completedFuture(new Page<>(List.copyOf(items), Optional.empty(), 1L));
        }

        /** Activates a registered skill at its expected revision. */
        @Override
        public synchronized CompletionStage<SkillBinding> activate(SkillSelection selection, CallContext caller) {
            SkillState st = states.get(key(selection));
            if (st == null || st.revision != selection.expectedRevision()) {
                return CompletableFuture.failedFuture(new HarnessException(
                        new Problem("CONFLICT", "Skill revision mismatch", false, Optional.empty(), caller.traceId(), Map.of())));
            }
            long nextRev = st.revision + 1L;
            states.put(key(selection), new SkillState(selection, st.text, nextRev, true));
            return CompletableFuture.completedFuture(new SkillBinding(selection, nextRev, caller.grantRevision()));
        }

        /** Returns projected instruction text if currently active. */
        @Override
        public synchronized CompletionStage<String> instructions(SkillSelection selection, CallContext caller) {
            SkillState st = states.get(key(selection));
            if (st == null || !st.active || !st.selection.digest().equals(selection.digest())) {
                return CompletableFuture.failedFuture(new HarnessException(
                        new Problem("DENIED", "Skill is not active", false, Optional.empty(), caller.traceId(), Map.of())));
            }
            return CompletableFuture.completedFuture(st.text);
        }

        /** Disables an active skill at its expected revision. */
        @Override
        public synchronized CompletionStage<Long> disable(SkillSelection selection, CallContext caller) {
            SkillState st = states.get(key(selection));
            if (st == null || st.revision != selection.expectedRevision()) {
                return CompletableFuture.failedFuture(new HarnessException(
                        new Problem("CONFLICT", "Skill revision mismatch", false, Optional.empty(), caller.traceId(), Map.of())));
            }
            long nextRev = st.revision + 1L;
            states.put(key(selection), new SkillState(selection, st.text, nextRev, false));
            return CompletableFuture.completedFuture(nextRev);
        }

        /** Computes a stable map key for a skill selection. */
        private static String key(SkillSelection s) {
            return s.origin() + "/" + s.name() + "/" + s.version();
        }

        /** Mutable state for one fixture skill entry. */
        private record SkillState(SkillSelection selection, String text, long revision, boolean active) {}
    }

    /** Minimal in-memory {@link Memories} port for HA-R02 context composition. */
    private static final class FixtureMemories implements Memories {
        private final Clock clock;
        private final AtomicInteger seq = new AtomicInteger();
        private final Map<MemoryId, Memory> entries = new ConcurrentHashMap<>();

        /** Creates a fixture memories port backed by {@code clock}. */
        private FixtureMemories(Clock clock) {
            this.clock = clock;
        }

        /** Stores a new versioned memory entry. */
        @Override
        public CompletionStage<Memory> put(MemoryDraft draft, CallContext caller) {
            MemoryId id = new MemoryId("mem-" + seq.incrementAndGet());
            Memory mem = new Memory(id, draft, 1L, clock.instant());
            entries.put(id, mem);
            return CompletableFuture.completedFuture(mem);
        }

        /** Retrieves a stored memory by ID. */
        @Override
        public CompletionStage<Memory> get(MemoryId id, CallContext caller) {
            Memory mem = entries.get(id);
            if (mem == null) {
                return CompletableFuture.failedFuture(new HarnessException(
                        new Problem("NOT_FOUND", "Memory not found", false, Optional.empty(), caller.traceId(), Map.of())));
            }
            return CompletableFuture.completedFuture(mem);
        }

        /** Finds memories matching the requested scope. */
        @Override
        public CompletionStage<Page<Memory>> find(MemoryQuery query, CallContext caller) {
            return list(query.scope(), query.cursor(), caller);
        }

        /** Lists all memories in the requested scope. */
        @Override
        public CompletionStage<Page<Memory>> list(MemoryScope scope, Cursor cursor, CallContext caller) {
            List<Memory> matched = entries.values().stream()
                    .filter(m -> m.value().scope().equals(scope))
                    .toList();
            return CompletableFuture.completedFuture(new Page<>(matched, Optional.empty(), seq.get()));
        }

        /** Replaces an existing memory version by CAS. */
        @Override
        public CompletionStage<Memory> correct(MemoryEdit edit, CallContext caller) {
            Memory cur = entries.get(edit.id());
            if (cur == null || cur.version() != edit.expectedRevision()) {
                return CompletableFuture.failedFuture(new HarnessException(
                        new Problem("CONFLICT", "Memory revision conflict", false, Optional.empty(), caller.traceId(), Map.of())));
            }
            Memory updated = new Memory(edit.id(), edit.replacement(), cur.version() + 1L, clock.instant());
            entries.put(edit.id(), updated);
            return CompletableFuture.completedFuture(updated);
        }

        /** Tombstones a memory entry by ID. */
        @Override
        public CompletionStage<PurgeReceipt> forget(MemoryId id, long expectedRevision, CallContext caller) {
            entries.remove(id);
            return CompletableFuture.completedFuture(new PurgeReceipt(List.of(id), List.of(), expectedRevision + 1L));
        }

        /** Purges expired memories through the given instant. */
        @Override
        public CompletionStage<PurgeReceipt> purgeExpired(Instant through, CallContext caller) {
            List<MemoryId> revoked = new ArrayList<>();
            entries.entrySet().removeIf(e -> {
                if (!e.getValue().value().expiresAt().isAfter(through)) {
                    revoked.add(e.getKey());
                    return true;
                }
                return false;
            });
            return CompletableFuture.completedFuture(new PurgeReceipt(List.copyOf(revoked), List.of(), seq.incrementAndGet()));
        }
    }

    /** In-memory {@link UsageAccess} enforcing namespace equality. */
    private static final class AllowMatchingNamespaceAccess implements UsageAccess {
        private final Clock clock;

        /** Creates a namespace-scoped usage access policy. */
        private AllowMatchingNamespaceAccess(Clock clock) {
            this.clock = clock;
        }

        /** Permits access only when the caller namespace matches the queried scope namespace. */
        @Override
        public CompletionStage<Boolean> permits(UsageScope scope, boolean raw, CallContext caller) {
            return CompletableFuture.completedFuture(scope.namespace().equals(caller.namespace()));
        }

        /** Computes a deterministic preview budget for context queries. */
        @Override
        public CompletionStage<ContextBudget> context(ContextQuery query, CallContext caller) {
            String d = sha256("ctx-" + query.branchId().value());
            return CompletableFuture.completedFuture(BudgetCalculator.calculate(new BudgetInput(
                    query.model().model(), query.head(), counted(8192L), counted(2048L),
                    notApplicable("independent"), false, query.policy().reservedOutput(),
                    query.policy().safetyMargin(), counted(256L), Optional.empty(), List.of(),
                    d, d, clock.instant(), query.policy().hardLimit())));
        }
    }

    /** Thread-safe in-memory {@link UsageStore} conforming to USG-01 append, dedup, read, and ACK semantics. */
    private static final class InMemoryUsageStore implements UsageStore {
        private final Map<String, PartitionState> partitions = new HashMap<>();

        /** Creates an empty in-memory usage store. */
        private InMemoryUsageStore() {}

        /** Returns the current head of the partition. */
        @Override
        public synchronized CompletionStage<StoreHead> head(String partition) {
            PartitionState p = state(partition);
            return CompletableFuture.completedFuture(new StoreHead(1, false, p.committed, p.acknowledged));
        }

        /** Appends a new entry with duplicate detection before sequence CAS. */
        @Override
        public synchronized CompletionStage<StoreCommit> append(String partition, long expectedSeq, StoreEntry entry) {
            PartitionState p = state(partition);
            StoreEntry existing = p.bySource.get(entry.sourceId());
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
                        new Problem("STORE_CONFLICT", "Expected seq mismatch", false, Optional.empty(), "trace-store", Map.of())));
            }
            p.entries.put(entry.seq(), entry);
            p.bySource.put(entry.sourceId(), entry);
            p.committed = entry.seq();
            return CompletableFuture.completedFuture(
                    new StoreCommit(false, entry.seq(), entry.factId(), entry.revision()));
        }

        /** Reads committed entries in {@code (after, through]}. */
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
                            new Problem("STORE_GAP", "Missing seq " + seq, false, Optional.empty(), "trace-store", Map.of())));
                }
                out.add(entry);
            }
            return CompletableFuture.completedFuture(List.copyOf(out));
        }

        /** Advances acknowledged watermark by CAS. */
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

        /** Confirms local flush through {@code through}. */
        @Override
        public synchronized CompletionStage<Void> flush(String partition, long through) {
            PartitionState p = state(partition);
            if (through < 0 || through > p.committed) {
                return CompletableFuture.failedFuture(new IllegalArgumentException("Invalid flush watermark"));
            }
            return CompletableFuture.completedFuture(null);
        }

        /** Looks up or initializes partition state. */
        private PartitionState state(String partition) {
            return partitions.computeIfAbsent(partition, k -> new PartitionState());
        }

        /** Mutable in-memory state for one usage partition. */
        private static final class PartitionState {
            private long committed;
            private long acknowledged;
            private final Map<Long, StoreEntry> entries = new HashMap<>();
            private final Map<String, StoreEntry> bySource = new HashMap<>();

            /** Creates an empty partition state. */
            private PartitionState() {}
        }
    }
}
