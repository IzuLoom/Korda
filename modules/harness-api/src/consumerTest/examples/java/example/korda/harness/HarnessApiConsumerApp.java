package example.korda.harness;

import io.github.izuloom.korda.harness.AgentDriver;
import io.github.izuloom.korda.harness.ApprovalDecision;
import io.github.izuloom.korda.harness.ApprovalMode;
import io.github.izuloom.korda.harness.ApprovalRequest;
import io.github.izuloom.korda.harness.ApprovalState;
import io.github.izuloom.korda.harness.ApprovalView;
import io.github.izuloom.korda.harness.AttemptId;
import io.github.izuloom.korda.harness.Branch;
import io.github.izuloom.korda.harness.BranchDiff;
import io.github.izuloom.korda.harness.BranchId;
import io.github.izuloom.korda.harness.CallContext;
import io.github.izuloom.korda.harness.Checkpoint;
import io.github.izuloom.korda.harness.ContextPolicy;
import io.github.izuloom.korda.harness.ContextQuery;
import io.github.izuloom.korda.harness.ContextSnapshot;
import io.github.izuloom.korda.harness.Cursor;
import io.github.izuloom.korda.harness.DecisionKind;
import io.github.izuloom.korda.harness.DecisionReceipt;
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
import io.github.izuloom.korda.harness.ReadyReport;
import io.github.izuloom.korda.harness.RegisteredTool;
import io.github.izuloom.korda.harness.RetryClass;
import io.github.izuloom.korda.harness.Role;
import io.github.izuloom.korda.harness.RunChannel;
import io.github.izuloom.korda.harness.RunEvent;
import io.github.izuloom.korda.harness.RunHandle;
import io.github.izuloom.korda.harness.RunLimits;
import io.github.izuloom.korda.harness.RunRequest;
import io.github.izuloom.korda.harness.RunSnapshot;
import io.github.izuloom.korda.harness.RunState;
import io.github.izuloom.korda.harness.RunStore;
import io.github.izuloom.korda.harness.Session;
import io.github.izuloom.korda.harness.SessionId;
import io.github.izuloom.korda.harness.SessionSpec;
import io.github.izuloom.korda.harness.Support;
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
import io.github.izuloom.korda.harness.usage.Confidence;
import io.github.izuloom.korda.harness.usage.ContextBudget;
import io.github.izuloom.korda.harness.usage.Count;
import io.github.izuloom.korda.harness.usage.CountState;
import io.github.izuloom.korda.harness.usage.Coverage;
import io.github.izuloom.korda.harness.usage.Operation;
import io.github.izuloom.korda.harness.usage.Purpose;
import io.github.izuloom.korda.harness.usage.RollupOptions;
import io.github.izuloom.korda.harness.usage.StoreCommit;
import io.github.izuloom.korda.harness.usage.StoreEntry;
import io.github.izuloom.korda.harness.usage.StoreHead;
import io.github.izuloom.korda.harness.usage.StreamMode;
import io.github.izuloom.korda.harness.usage.TokenVector;
import io.github.izuloom.korda.harness.usage.UsageAccess;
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
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Minimal idiomatic assembly example (HA-6) demonstrating ephemeral session setup, branch forking,
 * a denied gated write tool, observation event replay, usage budget/ledger accounting, optional
 * capability boundaries, and graceful drain. This fixture trusts a single authenticated user
 * in a single private namespace. A real driver must authorize each operation and resource
 * against current host grants and keep tenant data in separate durable partitions.
 */
public final class HarnessApiConsumerApp {
    private static final HexFormat HEX = HexFormat.of();
    private static final Instant START_TIME = Instant.parse("2030-01-01T00:00:00Z");
    private static final ModelRef MODEL = new ModelRef("google", "gemini-2.5-pro", "001");
    private static final ToolKey WRITE_TOOL = new ToolKey("example", "write_note", "1");
    private static final String PARTITION = "example-usage";
    private static final Set<String> GRANTS =
            Set.of("harness:read", "harness:write", "tools:invoke", "approvals:decide", "usage:read");

    /** Prevents instantiation of this example application. */
    private HarnessApiConsumerApp() {}

    /**
     * Executes the minimal assembly example end-to-end and asserts every observable invariant.
     *
     * @param args unused command-line arguments
     * @throws Exception if an asynchronous wait is interrupted
     */
    public static void main(String[] args) throws Exception {
        Clock clock = Clock.fixed(START_TIME, ZoneOffset.UTC);
        AtomicInteger handlerInvocations = new AtomicInteger();

        ToolRegistry registry = Harnesses.registry();
        NoteCodec codec = new NoteCodec();
        assertEquals("meeting", codec.decode(codec.encode("meeting")), "canonical tool payload");
        try {
            codec.decode("{\"note\":\"meeting\",\"extra\":\"ok\"}");
            throw new AssertionError("Undeclared tool field accepted");
        } catch (IllegalArgumentException expected) {
            // Only the two pinned payloads are admitted by this local tool.
        }
        try {
            codec.encode("meeting\",\"extra\":\"ok");
            throw new AssertionError("Unapproved note accepted");
        } catch (IllegalArgumentException expected) {
            // Arbitrary user text must never be interpolated into the JSON fixture.
        }
        ToolDefinition<String, String> writeDef = new ToolDefinition<>(
                WRITE_TOOL, "Write a note after user approval", codec, codec,
                Effect.WRITE, Set.of(), ApprovalMode.ONCE, Duration.ofSeconds(15), 4096, true);
        ToolPreparation<String> preparation = (call, ctx) -> CompletableFuture.completedFuture(
                new ToolProposal(
                        "plan-note-1", sha256("plan:" + call.argumentsDigest()),
                        sha256("policy-v1"), Set.of(call.argumentsDigest()),
                        Map.of("bytes", 256L), call.deadline(), "Write note payload"));
        ToolHandler<String, String> handler = (call, ctx) -> {
            handlerInvocations.incrementAndGet();
            return CompletableFuture.completedFuture(new ToolResult<>(
                    ToolStatus.SUCCESS, Optional.of("ok"), "written", List.of(), List.of(),
                    Map.of(), Optional.of("rcpt-1"), false, RetryClass.NEVER));
        };
        registry.register(new RegisteredTool<>(writeDef, Optional.of(preparation), handler));

        ExecutorService worker = Executors.newFixedThreadPool(4);
        RunStore store = Harnesses.memoryStore(clock, worker);
        UsageLedger ledger = UsageLedgers.open(
                PARTITION, new ExampleUsageStore(), new ExampleUsageAccess(), clock, worker);
        join(ledger.recover());

        ExampleDriver driver = new ExampleDriver(clock, ledger);
        EnginePorts ports = new EnginePorts(
                "example-app", store, new ExampleModelCatalog(clock), ledger.service(), registry,
                Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(),
                Optional.empty(), Optional.empty(), clock, worker);

        Harness harness = Harnesses.open(ports, driver);
        try {
            ReadyReport ready = join(harness.start());
            assertEquals(Durability.EPHEMERAL, ready.durability(), "ephemeral ready report");
            assertEquals(HarnessState.READY, harness.state(), "harness READY");

            CallContext caller = caller("req-ex-1", "idem-ex-1");

            // Absent optional capabilities must fail explicitly with UNSUPPORTED.
            HarnessException unsupported = expectHarnessException(() -> join(harness.skills().list(new Cursor(""), caller)));
            assertEquals("UNSUPPORTED", unsupported.problem().code(), "absent Skills reports UNSUPPORTED");

            // Create ephemeral session, append user prompt, and fork a branch.
            Session session = join(harness.sessions().create(
                    new SessionSpec("example-app", "Minimal Assembly", Duration.ofDays(1)), caller));
            UsageScope sessionScope = new UsageScope(session.id(), Optional.empty(), Optional.empty(), caller.namespace());
            assertEquals(false, join(new ExampleUsageAccess().permits(sessionScope, true, caller)),
                    "the example user has no raw audit grant");
            Head initial = join(harness.branches().head(session.defaultBranch(), caller));
            Message userMsg = join(harness.messages().append(
                    new MessageDraft(session.defaultBranch(), Role.USER,
                            List.of(new Part.Text("t1", "Save meeting notes")), "user"),
                    initial, caller("req-ex-2", "idem-ex-2")));
            Head userHead = join(harness.branches().head(session.defaultBranch(), caller));
            Branch fork = join(harness.branches().fork(userMsg.id(), userHead, caller("req-ex-3", "idem-ex-3")));
            BranchDiff beforeRunDiff = join(harness.branches().compare(session.defaultBranch(), fork.id(), caller));
            assertEquals(Optional.of(userMsg.id()), beforeRunDiff.ancestor(), "fork shares userMsg ancestor");

            // Submit a run that prepares the gated write tool, then deny approval.
            ModelSelection selection = new ModelSelection(
                    MODEL,
                    new GenerationOptions(OptionalDouble.of(0.0), OptionalDouble.empty(), 256,
                            Optional.empty(), Optional.empty(), Optional.empty(), "AUTO", Map.of()),
                    Set.of(ModelFeature.GENERATE, ModelFeature.TOOLS));
            ContextPolicy policy = new ContextPolicy("v1", 256L, 64L, false, false, 4);
            RunRequest request = new RunRequest(
                    session.id(), session.defaultBranch(), userHead, userMsg.id(), "example-agent-1",
                    selection, policy, Set.of(WRITE_TOOL), Optional.empty(), Optional.empty(),
                    new RunLimits(8, 8, 2, 65536L, Duration.ofSeconds(30)),
                    START_TIME.plusSeconds(120), Optional.empty());

            RunHandle handle = join(harness.runs().submit(request, caller("req-ex-4", "idem-run")));
            // Observe the public stream, then read the pending decision just as a UI would.
            ReplaySubscriber live = new ReplaySubscriber();
            handle.events(new Cursor("")).subscribe(live);
            RunEvent.ApprovalPending pending = live.pending.get(10, TimeUnit.SECONDS);
            RunSnapshot waiting = join(handle.snapshot());
            assertEquals(RunState.WAITING_APPROVAL, waiting.state(), "run waiting for the user");
            assertEquals(pending.header().seq(), waiting.lastSeq(), "approval and run snapshot agree");
            ApprovalView view = join(harness.approvals().get(waiting.activeApprovalIds().getFirst(), caller));
            assertEquals(pending.approval(), view, "same approval on the stream and in the snapshot");
            assertEquals(ApprovalState.PENDING, view.state(), "approval is PENDING");
            DecisionReceipt denied = join(harness.approvals().decide(
                    new ApprovalDecision(
                            view.request().id(), view.revision(), DecisionKind.DENY,
                            approvalRequestDigest(view.request()), 0, START_TIME.plusSeconds(60)),
                    caller("req-ex-5", "idem-deny")));
            assertEquals(ApprovalState.DENIED, denied.state(), "approval decided DENIED");

            RunSnapshot done = handle.completion().toCompletableFuture().get(10, TimeUnit.SECONDS);
            assertEquals(RunState.COMPLETED, done.state(), "run completed cleanly after tool denial");
            assertTrue(done.activeApprovalIds().isEmpty(), "no approvals remain");
            assertTrue(live.awaitFinished(10, TimeUnit.SECONDS), "live observation through RunFinished");
            assertTrue(live.error.get() == null, "no live stream error");
            assertEquals(done.lastSeq(), live.lastSeq, "live stream and completion agree");
            assertEquals(0, handlerInvocations.get(), "denied tool handler never invoked");

            // Observation replay from empty cursor confirms ordered durable events.
            ReplaySubscriber replay = new ReplaySubscriber();
            harness.runs().watch(handle.id(), new Cursor(""), caller("req-ex-6", "idem-watch")).subscribe(replay);
            assertTrue(replay.awaitFinished(10, TimeUnit.SECONDS), "replayed through RunFinished");
            assertTrue(replay.error.get() == null, "no replay stream error");
            assertEquals(live.count.get(), replay.count.get(), "live observation matches replay");
            assertTrue(replay.sawAccepted && replay.sawApprovalPending && replay.sawApprovalDecided && replay.sawFinished,
                    "replay observed accepted, approval lifecycle, and finished events");

            // Verify capacity budget arithmetic and recorded usage ledger summary.
            String reqDigest = sha256("example-budget");
            ContextBudget budget = BudgetCalculator.calculate(new BudgetInput(
                    MODEL, userHead, counted(8192L), counted(2048L), notApplicable("independent"), false,
                    1024L, 192L, counted(1900L), Optional.empty(), List.of(), reqDigest, reqDigest, START_TIME, true));
            assertEquals(6100L, budget.remainingInput().value().orElseThrow(), "budget remaining 6100");
            assertEquals(Confidence.EXACT, budget.confidence(), "budget exact");

            UsageSummary usageSummary = join(ledger.service().session(
                    session.id(),
                    new RollupOptions(true, OptionalLong.empty(), Optional.empty(), Optional.empty()),
                    caller("req-ex-7", "idem-usage")));
            assertEquals(1300L, usageSummary.knownTotals().fields().get("providerTotal").value().orElseThrow(),
                    "recorded session usage total 1300");

            // Drain cleanly to CLOSED.
            DrainReport drain = join(harness.drain(Duration.ofSeconds(5)));
            assertEquals(HarnessState.CLOSED, harness.state(), "harness CLOSED after drain");
            assertTrue(drain.flushErrors().isEmpty(), "no flush errors");
            System.out.println("harness-api-example: OK deniedToolInvokes=0 replayedEvents=" + replay.count.get()
                    + " budgetRemaining=6100 usageTotal=1300");
        } finally {
            harness.close();
            ledger.close();
            worker.shutdownNow();
            worker.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    /** Creates an authenticated caller context. */
    private static CallContext caller(String reqId, String idemKey) {
        return new CallContext(
                "user-example", "ns-example",
                GRANTS,
                1L, reqId, "trace-" + reqId, START_TIME.plus(Duration.ofHours(1)), idemKey);
    }

    /**
     * Checks the sole authenticated principal and grant snapshot against the fixture clock.
     *
     * @param caller context supplied by the trusted example host
     * @return whether the caller still holds exactly the example user's grants
     */
    private static boolean authorized(CallContext caller) {
        return "user-example".equals(caller.subject()) && "ns-example".equals(caller.namespace())
                && caller.grantRevision() == 1L && caller.scopes().equals(GRANTS)
                && START_TIME.isBefore(caller.deadline());
    }

    /** Creates a {@link CountState#COUNTED} count. */
    private static Count counted(long value) {
        return new Count(OptionalLong.of(value), CountState.COUNTED, "example", START_TIME, Optional.empty());
    }

    /** Creates a {@link CountState#CONFIRMED} count. */
    private static Count confirmed(long value) {
        return new Count(OptionalLong.of(value), CountState.CONFIRMED, "provider", START_TIME, Optional.empty());
    }

    /** Creates a {@link CountState#DERIVED} count. */
    private static Count derived(long value) {
        return new Count(OptionalLong.of(value), CountState.DERIVED, "derived", START_TIME, Optional.empty());
    }

    /** Creates a {@link CountState#NOT_APPLICABLE} count. */
    private static Count notApplicable(String reason) {
        return new Count(OptionalLong.empty(), CountState.NOT_APPLICABLE, "example", START_TIME, Optional.of(reason));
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

    /** Computes lowercase hexadecimal SHA-256 of UTF-8 text. */
    private static String sha256(String text) {
        try {
            return HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Joins a {@link CompletionStage} synchronously, unwrapping {@link CompletionException}. */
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

    /** Subscriber verifying ordered event replay from the durable run stream. */
    private static final class ReplaySubscriber implements Flow.Subscriber<RunEvent> {
        private final CompletableFuture<RunEvent.ApprovalPending> pending = new CompletableFuture<>();
        private final CountDownLatch finished = new CountDownLatch(1);
        private final AtomicReference<Throwable> error = new AtomicReference<>();
        private final AtomicInteger count = new AtomicInteger();
        private volatile long lastSeq;
        private volatile boolean sawAccepted;
        private volatile boolean sawApprovalPending;
        private volatile boolean sawApprovalDecided;
        private volatile boolean sawFinished;
        private volatile Flow.Subscription subscription;

        /** Creates a replay subscriber. */
        private ReplaySubscriber() {}

        /** Requests unbounded events on subscription. */
        @Override
        public void onSubscribe(Flow.Subscription sub) {
            this.subscription = sub;
            sub.request(Long.MAX_VALUE);
        }

        /** Verifies strictly increasing sequence numbers and records observed event kinds. */
        @Override
        public void onNext(RunEvent item) {
            long seq = item.header().seq();
            assertEquals(lastSeq + 1L, seq, "contiguous event sequence");
            lastSeq = seq;
            count.incrementAndGet();
            if (item instanceof RunEvent.RunAccepted) {
                sawAccepted = true;
            } else if (item instanceof RunEvent.ApprovalPending approval) {
                sawApprovalPending = true;
                pending.complete(approval);
            } else if (item instanceof RunEvent.ApprovalDecided) {
                sawApprovalDecided = true;
            } else if (item instanceof RunEvent.RunFinished) {
                sawFinished = true;
                finished.countDown();
            }
        }

        /** Records any terminal error and unblocks waiters. */
        @Override
        public void onError(Throwable t) {
            pending.completeExceptionally(t);
            error.compareAndSet(null, t);
            finished.countDown();
        }

        /** Unblocks waiters upon stream completion. */
        @Override
        public void onComplete() {
            finished.countDown();
        }

        /** Awaits {@link RunEvent.RunFinished} and cancels any active subscription. */
        private boolean awaitFinished(long timeout, TimeUnit unit) throws InterruptedException {
            boolean ok = finished.await(timeout, unit);
            Flow.Subscription sub = this.subscription;
            if (sub != null) {
                sub.cancel();
            }
            return ok;
        }
    }

    /** Closed codec for two canonical local messages. Use a strict schema codec for free-form text. */
    private static final class NoteCodec implements ToolCodec<String> {
        private static final String SCHEMA =
                "{\"type\":\"object\",\"properties\":{\"note\":{\"type\":\"string\",\"enum\":[\"meeting\",\"ok\"]}},"
                        + "\"required\":[\"note\"],\"additionalProperties\":false}";
        private static final String DIGEST = sha256(SCHEMA);

        /** Creates a note codec. */
        private NoteCodec() {}

        /** Returns the closed object JSON schema. */
        @Override
        public String schemaJson() {
            return SCHEMA;
        }

        /** Returns the SHA-256 digest of the schema. */
        @Override
        public String schemaDigest() {
            return DIGEST;
        }

        /**
         * Decodes a canonical request or acknowledgement.
         *
         * @param json exact canonical JSON
         * @return the pinned note token
         * @throws IllegalArgumentException if the payload is unknown or noncanonical
         */
        @Override
        public String decode(String json) {
            return switch (json) {
                case "{\"note\":\"meeting\"}" -> "meeting";
                case "{\"note\":\"ok\"}" -> "ok";
                case null, default -> throw new IllegalArgumentException("Invalid note payload");
            };
        }

        /**
         * Encodes a token without interpolating caller-supplied text.
         *
         * @param value request or acknowledgement token
         * @return the corresponding canonical JSON object
         * @throws IllegalArgumentException if the token is outside the pinned schema
         */
        @Override
        public String encode(String value) {
            return switch (value) {
                case "meeting" -> "{\"note\":\"meeting\"}";
                case "ok" -> "{\"note\":\"ok\"}";
                case null, default -> throw new IllegalArgumentException("Invalid note token");
            };
        }
    }

    /** Minimal fixed {@link ModelCatalog} fixture. */
    private static final class ExampleModelCatalog implements ModelCatalog {
        private final Clock clock;

        /** Creates a catalog bound to the supplied clock. */
        private ExampleModelCatalog(Clock clock) {
            this.clock = clock;
        }

        /** Lists the single example model card. */
        @Override
        public CompletionStage<Page<ModelCard>> list(ModelFilter filter, Cursor cursor, CallContext caller) {
            return CompletableFuture.completedFuture(new Page<>(List.of(card()), Optional.empty(), 1L));
        }

        /** Describes the example model. */
        @Override
        public CompletionStage<ModelCard> describe(ModelRef model, CallContext caller) {
            return CompletableFuture.completedFuture(card());
        }

        /** Refreshes the example model. */
        @Override
        public CompletionStage<ModelCard> refresh(ModelRef model, CallContext caller) {
            return CompletableFuture.completedFuture(card());
        }

        /** Confirms feature availability for the example model. */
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

        /** Builds the model card for {@link #MODEL}. */
        private ModelCard card() {
            Map<ModelFeature, Support> map = new EnumMap<>(ModelFeature.class);
            for (ModelFeature feature : ModelFeature.values()) {
                map.put(feature, Support.SUPPORTED);
            }
            return new ModelCard(MODEL, OptionalLong.of(8192L), OptionalLong.of(2048L), OptionalLong.empty(),
                    new ModelCheck(MODEL, map, ModelReason.AVAILABLE, "example", "us-central1", clock.instant(), List.of()));
        }
    }

    /** Example {@link AgentDriver} that prepares a gated tool, awaits denial, records usage, and finishes cleanly. */
    private static final class ExampleDriver implements AgentDriver {
        private final Clock clock;
        private final UsageLedger ledger;

        /**
         * Binds a deterministic agent to two host-owned resources.
         *
         * @param clock time source for context measurement
         * @param ledger trusted destination for usage evidence
         */
        private ExampleDriver(Clock clock, UsageLedger ledger) {
            this.clock = clock;
            this.ledger = ledger;
        }

        /** Completes startup immediately. */
        @Override
        public CompletionStage<Void> start() {
            return CompletableFuture.completedFuture(null);
        }

        /** Restricts all fixture resources to their sole owner at the current grant revision. */
        @Override
        public CompletionStage<Boolean> permits(String operation, String resourceDigest, CallContext caller) {
            return CompletableFuture.completedFuture(authorized(caller));
        }

        /** Measures context snapshot capacity deterministically. */
        @Override
        public CompletionStage<ContextBudget> measure(ContextSnapshot snapshot, CallContext caller) {
            ContextQuery q = snapshot.query();
            return CompletableFuture.completedFuture(BudgetCalculator.calculate(new BudgetInput(
                    q.model().model(), q.head(), counted(8192L), counted(2048L), notApplicable("independent"),
                    false, q.policy().reservedOutput(), q.policy().safetyMargin(), counted(400L),
                    Optional.empty(), snapshot.components(), snapshot.requestDigest(), snapshot.requestDigest(),
                    clock.instant(), q.policy().hardLimit())));
        }

        /** Returns the snapshot unchanged. */
        @Override
        public CompletionStage<ContextSnapshot> compact(ContextSnapshot snapshot, ContextPolicy policy, CallContext caller) {
            return CompletableFuture.completedFuture(snapshot);
        }

        /** Reserves a model call, prepares the gated write tool, handles denial, records usage, and finishes. */
        @Override
        public CompletionStage<Void> drive(RunChannel channel, Optional<Checkpoint> resume) {
            return channel.reserveModel("example-agent-1", MODEL, channel.context().requestDigest())
                    .thenCompose(mcId -> {
                        String argJson = "{\"note\":\"meeting\"}";
                        ToolCall<String> call = new ToolCall<>(
                                new ToolCallId("tc-write-1"), channel.id(), mcId, Optional.of("prov-1"),
                                WRITE_TOOL, "meeting", sha256(argJson), Optional.empty(), Optional.empty(),
                                "AAECAwQFBgcICQoLDA0ODw", channel.request().deadline());
                        return channel.prepare(call).thenCompose(gate -> handleGate(channel, mcId, gate));
                    });
        }

        /** Correlates approval, awaits decision, records usage, and commits the assistant response. */
        private CompletionStage<Void> handleGate(RunChannel channel, ModelCallId mcId, ToolGate gate) {
            ApprovalView view = gate.approval().orElseThrow();
            return channel.correlate(gate.id(), "inv-ex-1", "conf-ex-1")
                    .thenCompose(ignored -> channel.decision(view.request().id()))
                    .thenCompose(receipt -> {
                        assertEquals(ApprovalState.DENIED, receipt.state(), "driver observed DENIED decision");
                        return recordExampleUsage(channel, mcId);
                    })
                    .thenCompose(ignored -> channel.finish(
                            Optional.of(new MessageDraft(
                                    channel.request().branchId(), Role.ASSISTANT,
                                    List.of(new Part.Text("a1", "Write tool was denied by user.")),
                                    "example-agent-1")),
                            Optional.empty()));
        }

        /** Records one authoritative usage observation for the example model call. */
        private CompletionStage<Void> recordExampleUsage(RunChannel channel, ModelCallId mcId) {
            UsageScope scope = new UsageScope(
                    channel.request().sessionId(), Optional.of(channel.id()), Optional.of(mcId),
                    channel.caller().namespace());
            TokenVector vec = new TokenVector(
                    confirmed(1200L), confirmed(300L), derived(900L),
                    confirmed(80L), confirmed(20L), confirmed(0L),
                    confirmed(1300L), notApplicable("provider_total_present"),
                    Map.of(), Optional.of("ON_DEMAND"), OptionalLong.empty(), List.of());
            CallTimings timings = new CallTimings(
                    START_TIME, Optional.of(START_TIME), Optional.empty(), Optional.empty(),
                    Optional.empty(), Optional.of(START_TIME.plusMillis(10)), Optional.of(Duration.ofMillis(10)),
                    Duration.ZERO, Duration.ZERO, Duration.ZERO, Set.of());
            AttemptUsage attempt = new AttemptUsage(
                    scope, mcId, new AttemptId("att-ex-1"), Optional.of("resp-ex-1"),
                    Operation.GENERATE, Purpose.ANSWER, MODEL, Optional.of(MODEL),
                    "proj-ex", "us-central1", AttemptStatus.SUCCEEDED, vec, timings,
                    Optional.empty(), 0L, Coverage.COMPLETE, List.of());
            UsageObservation obs = new UsageObservation(
                    "obs-ex-1", scope, List.of(), "example-cloud", mcId, "example-agent-1",
                    Operation.GENERATE, Purpose.ANSWER, Optional.of(attempt),
                    "transport", 1L, StreamMode.SINGLE, START_TIME.plusMillis(10),
                    true, true, Optional.empty(), Optional.empty());
            return ledger.sink().record(obs).thenApply(ignored -> null);
        }

        /** Completes driver shutdown cleanly. */
        @Override
        public CompletionStage<Void> stop() {
            return CompletableFuture.completedFuture(null);
        }
    }

    /** Minimal {@link UsageAccess} authorizing the example namespace. */
    private static final class ExampleUsageAccess implements UsageAccess {
        /** Creates the example usage access policy. */
        private ExampleUsageAccess() {}

        /** Allows only summaries for the example owner in the matching namespace. */
        @Override
        public CompletionStage<Boolean> permits(UsageScope scope, boolean raw, CallContext caller) {
            return CompletableFuture.completedFuture(!raw && authorized(caller)
                    && scope.namespace().equals(caller.namespace()));
        }

        /** Returns an exact local preview budget. */
        @Override
        public CompletionStage<ContextBudget> context(ContextQuery query, CallContext caller) {
            String d = sha256("ctx-" + query.branchId().value());
            return CompletableFuture.completedFuture(BudgetCalculator.calculate(new BudgetInput(
                    query.model().model(), query.head(), counted(8192L), counted(2048L),
                    notApplicable("independent"), false, query.policy().reservedOutput(),
                    query.policy().safetyMargin(), counted(200L), Optional.empty(), List.of(),
                    d, d, START_TIME, query.policy().hardLimit())));
        }
    }

    /** Minimal in-memory {@link UsageStore} backing the example ledger. */
    private static final class ExampleUsageStore implements UsageStore {
        private long committed;
        private long acknowledged;
        private final Map<Long, StoreEntry> entries = new HashMap<>();
        private final Map<String, StoreEntry> bySource = new HashMap<>();

        /** Creates an empty in-memory usage store. */
        private ExampleUsageStore() {}

        /**
         * Rejects any attempt to share this private store with a second partition.
         *
         * @param partition ledger partition selected by the host
         * @throws IllegalArgumentException if the partition is unknown
         */
        private static void requirePartition(String partition) {
            if (!PARTITION.equals(partition)) {
                throw new IllegalArgumentException("Unknown ledger partition");
            }
        }

        /** Returns current head metadata. */
        @Override
        public synchronized CompletionStage<StoreHead> head(String partition) {
            requirePartition(partition);
            return CompletableFuture.completedFuture(new StoreHead(1, false, committed, acknowledged));
        }

        /** Appends a usage entry with source deduplication and sequence CAS. */
        @Override
        public synchronized CompletionStage<StoreCommit> append(String partition, long expectedSeq, StoreEntry entry) {
            requirePartition(partition);
            StoreEntry existing = bySource.get(entry.sourceId());
            if (existing != null) {
                if (existing.sourceDigest().equals(entry.sourceDigest())) {
                    return CompletableFuture.completedFuture(
                            new StoreCommit(true, existing.seq(), existing.factId(), existing.revision()));
                }
                return CompletableFuture.failedFuture(new HarnessException(
                        new Problem("OBSERVATION_CONFLICT", "Digest mismatch", false, Optional.empty(), "trace-ex", Map.of())));
            }
            if (expectedSeq != committed || entry.seq() != expectedSeq + 1L) {
                return CompletableFuture.failedFuture(new HarnessException(
                        new Problem("STORE_CONFLICT", "Expected seq mismatch", false, Optional.empty(), "trace-ex", Map.of())));
            }
            entries.put(entry.seq(), entry);
            bySource.put(entry.sourceId(), entry);
            committed = entry.seq();
            return CompletableFuture.completedFuture(
                    new StoreCommit(false, entry.seq(), entry.factId(), entry.revision()));
        }

        /** Reads committed entries in {@code (after, through]}. */
        @Override
        public synchronized CompletionStage<List<StoreEntry>> read(String partition, long after, long through, int limit) {
            requirePartition(partition);
            List<StoreEntry> out = new ArrayList<>();
            for (long seq = after + 1L; seq <= through && out.size() < limit; seq++) {
                StoreEntry e = entries.get(seq);
                if (e == null) {
                    return CompletableFuture.failedFuture(new HarnessException(
                            new Problem("STORE_GAP", "Missing seq " + seq, false, Optional.empty(), "trace-ex", Map.of())));
                }
                out.add(e);
            }
            return CompletableFuture.completedFuture(List.copyOf(out));
        }

        /** Advances acknowledged watermark by CAS. */
        @Override
        public synchronized CompletionStage<Long> acknowledge(String partition, long expectedAck, long through) {
            requirePartition(partition);
            if (expectedAck != acknowledged || through < expectedAck || through > committed) {
                return CompletableFuture.failedFuture(new HarnessException(
                        new Problem("STORE_CONFLICT", "Invalid ACK", false, Optional.empty(), "trace-ex", Map.of())));
            }
            acknowledged = through;
            return CompletableFuture.completedFuture(through);
        }

        /** Confirms local flush. */
        @Override
        public synchronized CompletionStage<Void> flush(String partition, long through) {
            requirePartition(partition);
            return CompletableFuture.completedFuture(null);
        }
    }
}
