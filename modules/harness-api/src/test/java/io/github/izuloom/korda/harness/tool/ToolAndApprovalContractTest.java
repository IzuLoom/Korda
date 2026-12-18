package io.github.izuloom.korda.harness.tool;

import io.github.izuloom.korda.harness.ApprovalDecision;
import io.github.izuloom.korda.harness.ApprovalId;
import io.github.izuloom.korda.harness.ApprovalMode;
import io.github.izuloom.korda.harness.ApprovalState;
import io.github.izuloom.korda.harness.ApprovalView;
import io.github.izuloom.korda.harness.CallContext;
import io.github.izuloom.korda.harness.CancelRequest;
import io.github.izuloom.korda.harness.Cursor;
import io.github.izuloom.korda.harness.DecisionKind;
import io.github.izuloom.korda.harness.DecisionReceipt;
import io.github.izuloom.korda.harness.Effect;
import io.github.izuloom.korda.harness.EnginePorts;
import io.github.izuloom.korda.harness.Harness;
import io.github.izuloom.korda.harness.HarnessException;
import io.github.izuloom.korda.harness.Harnesses;
import io.github.izuloom.korda.harness.Head;
import io.github.izuloom.korda.harness.Message;
import io.github.izuloom.korda.harness.MessageDraft;
import io.github.izuloom.korda.harness.ModelCallId;
import io.github.izuloom.korda.harness.Page;
import io.github.izuloom.korda.harness.Part;
import io.github.izuloom.korda.harness.RegisteredTool;
import io.github.izuloom.korda.harness.RetryClass;
import io.github.izuloom.korda.harness.Role;
import io.github.izuloom.korda.harness.RunHandle;
import io.github.izuloom.korda.harness.RunRequest;
import io.github.izuloom.korda.harness.RunSnapshot;
import io.github.izuloom.korda.harness.RunState;
import io.github.izuloom.korda.harness.Session;
import io.github.izuloom.korda.harness.SessionSpec;
import io.github.izuloom.korda.harness.TestFixtures;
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
import io.github.izuloom.korda.harness.ToolSummary;
import io.github.izuloom.korda.harness.ToolTarget;
import io.github.izuloom.korda.harness.WorkspaceBinding;
import io.github.izuloom.korda.harness.internal.store.StoreCodec;
import io.github.izuloom.korda.harness.usage.UsageLedger;
import io.github.izuloom.korda.harness.usage.UsageLedgers;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static io.github.izuloom.korda.harness.TestFixtures.EMPTY_OBJECT_SHA256;
import static io.github.izuloom.korda.harness.TestFixtures.SAMPLE_SHA256_A;
import static io.github.izuloom.korda.harness.TestFixtures.SAMPLE_SHA256_B;
import static io.github.izuloom.korda.harness.TestFixtures.assertHarnessProblem;
import static io.github.izuloom.korda.harness.TestFixtures.await;
import static io.github.izuloom.korda.harness.TestFixtures.defaultCaller;
import static io.github.izuloom.korda.harness.TestFixtures.defaultContextPolicy;
import static io.github.izuloom.korda.harness.TestFixtures.defaultModelRef;
import static io.github.izuloom.korda.harness.TestFixtures.defaultModelSelection;
import static io.github.izuloom.korda.harness.TestFixtures.defaultRunLimits;
import static io.github.izuloom.korda.harness.TestFixtures.sha256Hex;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contract tests for {@link ToolRegistry}, tool argument/result validation, effect preparation,
 * and {@link io.github.izuloom.korda.harness.Approvals} covering HA-D07, HA-D08, HA-R06, HA-T04,
 * HA-T07, and HA-T11.
 */
class ToolAndApprovalContractTest {
    private static final String WINNING_KEY = java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString(new byte[] {0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15});
    private static final String LOSING_RETRY_KEY = java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString(new byte[] {16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31});

    private TestFixtures.MutableClock clock;
    private ExecutorService worker;
    private UsageLedger usageLedger;

    /** Creates the tool and approval contract test suite. */
    ToolAndApprovalContractTest() {}

    /** Initializes shared clock, worker pool, and usage ledger before each test. */
    @BeforeEach
    void setUp() {
        clock = new TestFixtures.MutableClock();
        worker = TestFixtures.newWorker(8, "tool-approval-test");
        usageLedger = UsageLedgers.open(
                "tool-part",
                new TestFixtures.InMemoryUsageStore(),
                new TestFixtures.FakeUsageAccess(clock),
                clock,
                worker);
    }

    /** Closes usage ledger and shuts down test worker pool after each test. */
    @AfterEach
    void tearDown() {
        if (usageLedger != null) {
            usageLedger.close();
        }
        TestFixtures.shutdown(worker);
    }

    /**
     * HA-D07 & HA-T11: races 32 registrations against {@link ToolRegistry#freeze()}, checks
     * duplicate keys, invalid schema digest/dialect, ungated WRITE/EXECUTE rejection, pre-freeze
     * resolve refusal, and {@link SecurityException} on every mutation/resolve through the user-
     * facing {@link Harness#tools()} facade.
     *
     * @throws Exception if race barrier fails
     */
    @Test
    void enforcesRegistryFreezeRaceValidationAndUserFacadeSecurity() throws Exception {
        ToolRegistry registry = Harnesses.registry();
        ToolCodec<String> validCodec = new TestFixtures.SimpleJsonCodec();
        ToolHandler<String, String> noopHandler = (c, ctx) -> CompletableFuture.completedFuture(
                new ToolResult<>(ToolStatus.SUCCESS, Optional.of("{}"), "ok", List.of(), List.of(),
                        Map.of(), Optional.empty(), false, RetryClass.SAFE_READ));

        // Pre-freeze resolve must throw IllegalStateException
        CallContext caller = defaultCaller("reg_1", clock);
        assertThrows(IllegalStateException.class,
                () -> registry.resolve(new ToolKey("ns", "missing", "1"), caller));

        // Unsupported schema (external $ref) and mismatched schemaDigest rejected
        ToolCodec<String> remoteRefCodec = new TestFixtures.SimpleJsonCodec(
                "{\"type\":\"object\",\"$ref\":\"https://example.invalid/schema.json\"}");
        ToolDefinition<String, String> badSchemaDef = new ToolDefinition<>(
                new ToolKey("ns", "remote", "1"), "bad", remoteRefCodec, validCodec,
                Effect.READ, Set.of(), ApprovalMode.NEVER, Duration.ofSeconds(5), 1024, false);
        assertThrows(IllegalArgumentException.class, () -> registry.register(badSchemaDef, noopHandler));

        ToolCodec<String> badDigestCodec = new TestFixtures.SimpleJsonCodec(
                validCodec.schemaJson(), SAMPLE_SHA256_A);
        ToolDefinition<String, String> badDigestDef = new ToolDefinition<>(
                new ToolKey("ns", "baddigest", "1"), "bad", badDigestCodec, validCodec,
                Effect.READ, Set.of(), ApprovalMode.NEVER, Duration.ofSeconds(5), 1024, false);
        assertThrows(IllegalArgumentException.class, () -> registry.register(badDigestDef, noopHandler));

        // Duplicate key rejected
        ToolKey dupKey = new ToolKey("ns", "dup", "1");
        ToolDefinition<String, String> dupDef = new ToolDefinition<>(
                dupKey, "dup", validCodec, validCodec, Effect.READ, Set.of(), ApprovalMode.NEVER,
                Duration.ofSeconds(5), 1024, false);
        registry.register(dupDef, noopHandler);
        assertThrows(IllegalArgumentException.class, () -> registry.register(dupDef, noopHandler));

        // EXECUTE binding without preparation rejected
        ToolDefinition<String, String> execDef = new ToolDefinition<>(
                new ToolKey("ns", "exec", "1"), "exec", validCodec, validCodec,
                Effect.EXECUTE, Set.of(), ApprovalMode.ONCE, Duration.ofSeconds(5), 1024, false);
        assertThrows(IllegalArgumentException.class,
                () -> new RegisteredTool<>(execDef, Optional.empty(), noopHandler));

        // Race 32 registrations against freeze() behind a CyclicBarrier
        int racers = 32;
        ExecutorService pool = TestFixtures.newWorker(racers + 1, "reg-freeze-race");
        try {
            CyclicBarrier barrier = new CyclicBarrier(racers + 1);
            AtomicInteger accepted = new AtomicInteger();
            AtomicInteger rejectedAfterFreeze = new AtomicInteger();
            List<Future<Void>> futures = new ArrayList<>();

            for (int i = 0; i < racers; i++) {
                final int idx = i;
                futures.add(pool.submit(() -> {
                    ToolKey k = new ToolKey("race", "tool_" + idx, "1");
                    ToolDefinition<String, String> d = new ToolDefinition<>(
                            k, "racer " + idx, validCodec, validCodec, Effect.READ, Set.of(),
                            ApprovalMode.NEVER, Duration.ofSeconds(5), 1024, false);
                    barrier.await();
                    try {
                        registry.register(d, noopHandler);
                        accepted.incrementAndGet();
                    } catch (IllegalStateException ise) {
                        rejectedAfterFreeze.incrementAndGet();
                    }
                    return null;
                }));
            }
            futures.add(pool.submit(() -> {
                barrier.await();
                registry.freeze();
                registry.freeze(); // idempotent
                return null;
            }));
            for (Future<Void> f : futures) {
                f.get();
            }

            assertEquals(racers, accepted.get() + rejectedAfterFreeze.get());
            Page<ToolSummary> listed = await(registry.list(new Cursor(""), caller));
            assertEquals(accepted.get() + 1, listed.items().size(),
                    "Frozen snapshot must contain exactly the accepted registrations plus dupKey");

            // Authorized resolve on frozen registry succeeds; unknown key returns NOT_FOUND
            RegisteredTool<?, ?> resolved = await(registry.resolve(dupKey, caller));
            assertEquals(dupKey, resolved.definition().key());
            assertHarnessProblem(registry.resolve(new ToolKey("ns", "unknown", "1"), caller), "NOT_FOUND");
        } finally {
            TestFixtures.shutdown(pool);
        }

        // User-facing Harness.tools() facade must throw SecurityException on register/freeze/resolve
        EnginePorts ports = new EnginePorts(
                "app", Harnesses.memoryStore(clock, worker), new TestFixtures.FakeModelCatalog(clock),
                usageLedger.service(), registry, Optional.empty(), Optional.empty(), Optional.empty(),
                Optional.empty(), Optional.empty(), Optional.empty(), clock, worker);
        try (Harness harness = Harnesses.open(ports, new TestFixtures.FakeAgentDriver())) {
            await(harness.start());
            ToolRegistry userFacade = harness.tools();
            ToolDefinition<String, String> extraDef = new ToolDefinition<>(
                    new ToolKey("ns", "extra", "1"), "x", validCodec, validCodec,
                    Effect.READ, Set.of(), ApprovalMode.NEVER, Duration.ofSeconds(5), 1024, false);
            RegisteredTool<String, String> extraBinding = new RegisteredTool<>(extraDef, Optional.empty(), noopHandler);

            assertThrows(SecurityException.class, () -> userFacade.register(extraBinding));
            assertThrows(SecurityException.class, () -> userFacade.register(extraDef, noopHandler));
            assertThrows(SecurityException.class, userFacade::freeze);
            assertThrows(SecurityException.class, () -> userFacade.resolve(dupKey, caller));

            // Listing summaries through the user facade is permitted
            Page<ToolSummary> summaries = await(userFacade.list(new Cursor(""), caller));
            assertTrue(summaries.items().stream().anyMatch(s -> s.key().equals(dupKey)));
        }
    }

    /**
     * HA-D08 & HA-T07: verifies distinct canonical argument digests for {@code {}},
     * {@code {"x":null}}, and {@code {"x":""}}, rejects duplicate JSON keys and 65,537-byte
     * arguments before reaching the handler, and truncates a 16,385-byte result cleanly on a
     * UTF-8 Unicode scalar boundary with {@code truncated=true}.
     */
    @Test
    void validatesCanonicalArgumentDigestsRejectsInvalidArgsAndTruncatesLargeResults() {
        String emptyDigest = sha256Hex("{}");
        String nullDigest = sha256Hex("{\"x\":null}");
        String emptyStrDigest = sha256Hex("{\"x\":\"\"}");
        assertTrue(emptyDigest.startsWith("44136fa3"));
        assertTrue(nullDigest.startsWith("c6b8df5a"));
        assertTrue(emptyStrDigest.startsWith("7d73b63c"));
        assertNotEquals(emptyDigest, nullDigest);
        assertNotEquals(nullDigest, emptyStrDigest);

        ToolRegistry registry = Harnesses.registry();
        ToolCodec<String> codec = new TestFixtures.SimpleJsonCodec();
        ToolKey readKey = new ToolKey("local", "inspect", "1");
        AtomicInteger handlerInvocations = new AtomicInteger();

        // Handler returns >16 KiB text containing multi-byte supplementary emojis at boundary
        String bigOutput = "A".repeat(16_382) + "\uD83D\uDE00" + "Z"; // 16382 + 4 + 1 = 16387 UTF-8 bytes
        ToolDefinition<String, String> def = new ToolDefinition<>(
                readKey, "inspect", codec, codec, Effect.READ, Set.of(), ApprovalMode.NEVER,
                Duration.ofSeconds(10), 16_384, true);
        registry.register(def, (call, ctx) -> {
            handlerInvocations.incrementAndGet();
            return CompletableFuture.completedFuture(new ToolResult<>(
                    ToolStatus.SUCCESS, Optional.of("{}"), bigOutput, List.of(), List.of(),
                    Map.of(), Optional.of("rcpt_" + call.toolCallId().value()), false, RetryClass.SAFE_READ));
        });

        AtomicReference<Throwable> checkError = new AtomicReference<>();
        AtomicReference<ToolResult<?>> observedResult = new AtomicReference<>();
        TestFixtures.FakeAgentDriver driver = new TestFixtures.FakeAgentDriver();
        driver.setDriveAction((channel, resume) -> CompletableFuture.runAsync(() -> {
            try {
                ModelCallId mcid = await(channel.reserveModel("agent-1", defaultModelRef(), SAMPLE_SHA256_A));

                // Duplicate JSON keys must fail before handler
                ToolCall<String> dupKeyCall = new ToolCall<>(
                        new ToolCallId("tc_dup"), channel.id(), mcid, Optional.of("p1"),
                        readKey, "{\"x\":\"a\",\"x\":\"b\"}", sha256Hex("{\"x\":\"a\",\"x\":\"b\"}"),
                        Optional.empty(), Optional.empty(), WINNING_KEY, clock.instant().plusSeconds(60));
                try {
                    await(channel.prepare(dupKeyCall));
                    throw new AssertionError("Duplicate JSON keys must be rejected");
                } catch (RuntimeException expected) {
                    assertTrue(expected instanceof HarnessException || expected instanceof IllegalArgumentException);
                }

                // 65,537-byte arguments must fail before handler
                String oversizeArgs = "{\"x\":\"" + "a".repeat(65_537) + "\"}";
                ToolCall<String> oversizeCall = new ToolCall<>(
                        new ToolCallId("tc_big"), channel.id(), mcid, Optional.of("p2"),
                        readKey, oversizeArgs, sha256Hex(oversizeArgs),
                        Optional.empty(), Optional.empty(), LOSING_RETRY_KEY, clock.instant().plusSeconds(60));
                try {
                    await(channel.prepare(oversizeCall));
                    throw new AssertionError("Oversized arguments (>64 KiB) must be rejected");
                } catch (RuntimeException expected) {
                    assertTrue(expected instanceof HarnessException || expected instanceof IllegalArgumentException);
                }
                assertEquals(0, handlerInvocations.get(), "Invalid arguments must never reach handler");

                // Valid call with {} executes and returns scalar-boundary-truncated output <= 16384 bytes
                ToolCall<String> validCall = new ToolCall<>(
                        new ToolCallId("tc_ok"), channel.id(), mcid, Optional.of("p3"),
                        readKey, "{}", emptyDigest, Optional.empty(), Optional.empty(),
                        WINNING_KEY, clock.instant().plusSeconds(60));
                ToolGate gate = await(channel.prepare(validCall));
                assertTrue(gate.approval().isEmpty());
                assertTrue(gate.completed().isEmpty());

                ToolResult<?> res = await(channel.invoke(validCall.toolCallId()));
                observedResult.set(res);
            } catch (Throwable t) {
                checkError.set(t);
            }
        }, worker).thenCompose(v -> channel.finish(Optional.empty(), Optional.empty())));

        EnginePorts ports = new EnginePorts(
                "app", Harnesses.memoryStore(clock, worker), new TestFixtures.FakeModelCatalog(clock),
                usageLedger.service(), registry, Optional.empty(), Optional.empty(), Optional.empty(),
                Optional.empty(), Optional.empty(), Optional.empty(), clock, worker);
        try (Harness harness = Harnesses.open(ports, driver)) {
            await(harness.start());
            CallContext caller = defaultCaller("tool_args_1", clock);
            Session session = await(harness.sessions().create(
                    new SessionSpec("app", "ToolArgs", Duration.ofHours(1)), caller));
            Head h0 = await(harness.branches().head(session.defaultBranch(), caller));
            Message u1 = await(harness.messages().append(
                    new MessageDraft(session.defaultBranch(), Role.USER, List.of(new Part.Text("p1", "run tool")), "user"),
                    h0, caller));
            Head h1 = await(harness.branches().head(session.defaultBranch(), caller));
            RunRequest req = new RunRequest(
                    session.id(), session.defaultBranch(), h1, u1.id(),
                    "agent-v1", defaultModelSelection(), defaultContextPolicy(), Set.of(readKey),
                    Optional.empty(), Optional.empty(), defaultRunLimits(),
                    clock.instant().plusSeconds(120), Optional.empty());
            await(await(harness.runs().submit(req, caller)).completion());
            if (checkError.get() != null) {
                throw new AssertionError("Tool validation check failed", checkError.get());
            }
            ToolResult<?> res = observedResult.get();
            assertEquals(1, handlerInvocations.get());
            assertTrue(res.truncated(), "Result exceeding 16 KiB must be flagged truncated=true");
            byte[] utf8 = res.modelText().getBytes(StandardCharsets.UTF_8);
            assertTrue(utf8.length <= 16_384, "Truncated output must fit within 16,384 UTF-8 bytes");
            assertEquals(16_382, utf8.length, "4-byte emoji straddling 16384 boundary must not be split");
        }
    }

    /** Users may cancel at the pending approval's snapshot revision without racing a stale event position. */
    @Test
    void cancelDuringApprovalRevokesTheGrantAndFinishesOnce() {
        verifyPendingApproval(true);
    }

    /** A driver awaiting a decision must wake on expiry without a second caller or a poll. */
    @Test
    void unansweredApprovalExpiresWithoutPolling() {
        verifyPendingApproval(false);
    }

    /**
     * Holds a write operation at its approval gate and observes termination through the public API.
     *
     * @param cancel whether the user cancels before the grant expires
     */
    private void verifyPendingApproval(boolean cancel) {
        ToolRegistry registry = Harnesses.registry();
        ToolCodec<String> codec = new TestFixtures.SimpleJsonCodec();
        ToolKey key = new ToolKey("local", "write", "1");
        AtomicInteger calls = new AtomicInteger();
        ToolDefinition<String, String> definition = new ToolDefinition<>(
                key, "write", codec, codec, Effect.WRITE, Set.of(), ApprovalMode.ONCE,
                Duration.ofSeconds(10), 4096, true);
        ToolPreparation<String> prepare = (call, context) -> CompletableFuture.completedFuture(new ToolProposal(
                "proposal", SAMPLE_SHA256_A, SAMPLE_SHA256_B, Set.of(), Map.of(),
                clock.instant().plusMillis(cancel ? 60_000 : 500), "write"));
        registry.register(new RegisteredTool<>(definition, Optional.of(prepare), (call, context) -> {
            calls.incrementAndGet();
            return CompletableFuture.failedFuture(new AssertionError("unexpected dispatch"));
        }));
        TestFixtures.FakeAgentDriver driver = new TestFixtures.FakeAgentDriver();
        CompletableFuture<ApprovalId> pending = new CompletableFuture<>();
        driver.setDriveAction((channel, resume) -> channel.reserveModel("agent", defaultModelRef(), SAMPLE_SHA256_A)
                .thenCompose(model -> channel.prepare(new ToolCall<>(new ToolCallId("write"), channel.id(), model,
                        Optional.of("provider"), key, "{}", EMPTY_OBJECT_SHA256, Optional.empty(), Optional.empty(),
                        WINNING_KEY, channel.request().deadline())))
                .thenCompose(gate -> {
                    ApprovalId id = gate.approval().orElseThrow().request().id();
                    pending.complete(id);
                    return channel.decision(id);
                })
                .thenCompose(receipt -> channel.finish(Optional.empty(), Optional.empty())));
        EnginePorts ports = new EnginePorts(
                "app", Harnesses.memoryStore(clock, worker), new TestFixtures.FakeModelCatalog(clock),
                usageLedger.service(), registry, Optional.empty(), Optional.empty(), Optional.empty(),
                Optional.empty(), Optional.empty(), Optional.empty(), clock, worker);
        try (Harness harness = Harnesses.open(ports, driver)) {
            await(harness.start());
            CallContext caller = defaultCaller("pending", clock);
            Session session = await(harness.sessions().create(
                    new SessionSpec("app", "Pending", Duration.ofHours(1)), caller));
            Head initial = await(harness.branches().head(session.defaultBranch(), caller));
            Message user = await(harness.messages().append(new MessageDraft(session.defaultBranch(), Role.USER,
                    List.of(new Part.Text("prompt", "write")), "user"), initial, caller));
            Head head = await(harness.branches().head(session.defaultBranch(), caller));
            RunHandle handle = await(harness.runs().submit(new RunRequest(
                    session.id(), session.defaultBranch(), head, user.id(), "agent", defaultModelSelection(),
                    defaultContextPolicy(), Set.of(key), Optional.empty(), Optional.empty(), defaultRunLimits(),
                    clock.instant().plusSeconds(120), Optional.empty()), caller));
            ApprovalId id = await(pending);
            if (cancel) {
                RunSnapshot waiting = await(handle.snapshot());
                assertEquals(List.of(id), waiting.activeApprovalIds());
                await(harness.runs().cancel(handle.id(), new CancelRequest("stop", waiting.revision()), caller));
            }
            RunSnapshot done = await(handle.completion());
            assertEquals(cancel ? RunState.CANCELLED : RunState.COMPLETED, done.state());
            assertTrue(done.activeApprovalIds().isEmpty());
            assertEquals(cancel ? ApprovalState.REVOKED : ApprovalState.EXPIRED,
                    await(harness.approvals().get(id, caller)).state());
            assertEquals(0, calls.get());
        }
    }

    /**
     * HA-D08, HA-T04 & HA-R06: verifies winning proposal key {@code AAECAwQFBgcICQoLDA0ODw} vs
     * retry key {@code EBESExQVFhcYGRobHB0eHw}, {@code TOOL_CONFLICT} on changed {@link ModelCallId},
     * concurrent {@code ALLOW_ONCE} decision race yielding exactly 1 winner, and single handler
     * invocation with receipt idempotency.
     *
     * @throws Exception if synchronization fails
     */
    @Test
    void enforcesWinningProposalKeyToolConflictApprovalRaceAndSingleConsumption() throws Exception {
        ToolRegistry registry = Harnesses.registry();
        ToolCodec<String> codec = new TestFixtures.SimpleJsonCodec();
        ToolKey writeKey = new ToolKey("local", "write_file", "1");
        ToolTarget target = new ToolTarget("dev-1", "app-1", "inst-1");
        WorkspaceBinding ws = new WorkspaceBinding(target, "ws-1", 1L);

        List<String> plannerSeenKeys = new ArrayList<>();
        List<String> handlerSeenKeys = new ArrayList<>();
        AtomicInteger handlerCalls = new AtomicInteger();

        ToolDefinition<String, String> writeDef = new ToolDefinition<>(
                writeKey, "write", codec, codec, Effect.WRITE, Set.of(target), ApprovalMode.ONCE,
                Duration.ofSeconds(10), 4096, true);
        ToolPreparation<String> preparation = (call, ctx) -> {
            synchronized (plannerSeenKeys) {
                plannerSeenKeys.add(call.idempotencyKey());
            }
            return CompletableFuture.completedFuture(new ToolProposal(
                    "prop_" + call.toolCallId().value(),
                    SAMPLE_SHA256_A,
                    SAMPLE_SHA256_B,
                    Set.of(SAMPLE_SHA256_A),
                    Map.of("bytes", 512L),
                    clock.instant().plusSeconds(60),
                    "write safe diff"));
        };
        ToolHandler<String, String> writeHandler = (call, ctx) -> {
            synchronized (handlerSeenKeys) {
                handlerSeenKeys.add(call.idempotencyKey());
            }
            handlerCalls.incrementAndGet();
            return CompletableFuture.completedFuture(new ToolResult<>(
                    ToolStatus.SUCCESS, Optional.of("{}"), "written", List.of(), List.of(),
                    Map.of(), Optional.of("rcpt_write_1"), false, RetryClass.RECONCILE_FIRST));
        };
        registry.register(new RegisteredTool<>(writeDef, Optional.of(preparation), writeHandler));

        CountDownLatch approvalReady = new CountDownLatch(1);
        AtomicReference<ApprovalView> pendingViewRef = new AtomicReference<>();
        AtomicReference<Throwable> driveErr = new AtomicReference<>();

        TestFixtures.FakeAgentDriver driver = new TestFixtures.FakeAgentDriver();
        driver.setDriveAction((channel, resume) -> CompletableFuture.runAsync(() -> {
            try {
                ModelCallId mcid1 = await(channel.reserveModel("agent-1", defaultModelRef(), SAMPLE_SHA256_A));
                ModelCallId mcid2 = await(channel.reserveModel("agent-1", defaultModelRef(), SAMPLE_SHA256_B));
                ToolCallId tcid = new ToolCallId("tc_write_1");

                ToolCall<String> changedWorkspace = new ToolCall<>(
                        tcid, channel.id(), mcid1, Optional.of("p_call_1"), writeKey, "{}",
                        EMPTY_OBJECT_SHA256, Optional.of(target),
                        Optional.of(new WorkspaceBinding(target, "ws-1", 2L)),
                        WINNING_KEY, clock.instant().plusSeconds(90));
                assertHarnessProblem(channel.prepare(changedWorkspace), "DENIED");
                assertTrue(plannerSeenKeys.isEmpty());

                // Initial prepare commits winning proposal key AAECAwQFBgcICQoLDA0ODw
                ToolCall<String> firstCall = new ToolCall<>(
                        tcid, channel.id(), mcid1, Optional.of("p_call_1"), writeKey, "{}",
                        EMPTY_OBJECT_SHA256, Optional.of(target), Optional.of(ws),
                        WINNING_KEY, clock.instant().plusSeconds(90));
                ToolGate gate1 = await(channel.prepare(firstCall));
                assertTrue(gate1.approval().isPresent(), "WRITE/ONCE tool must produce pending approval");
                ApprovalView pending = gate1.approval().orElseThrow();
                assertEquals(ApprovalState.PENDING, pending.state());

                // Retry for identical logical call proposing EBESExQVFhcYGRobHB0eHw keeps winning key
                ToolCall<String> retryCall = new ToolCall<>(
                        tcid, channel.id(), mcid1, Optional.of("p_call_1"), writeKey, "{}",
                        EMPTY_OBJECT_SHA256, Optional.of(target), Optional.of(ws),
                        LOSING_RETRY_KEY, clock.instant().plusSeconds(90));
                ToolGate gateRetry = await(channel.prepare(retryCall));
                assertEquals(pending.request().id(), gateRetry.approval().orElseThrow().request().id());

                // Changed modelCallId on same toolCallId must fail TOOL_CONFLICT before planner
                int plannerBefore = plannerSeenKeys.size();
                ToolCall<String> conflictingCall = new ToolCall<>(
                        tcid, channel.id(), mcid2, Optional.of("p_call_1"), writeKey, "{}",
                        EMPTY_OBJECT_SHA256, Optional.of(target), Optional.of(ws),
                        LOSING_RETRY_KEY, clock.instant().plusSeconds(90));
                assertHarnessProblem(channel.prepare(conflictingCall), "TOOL_CONFLICT");
                assertEquals(plannerBefore, plannerSeenKeys.size(), "TOOL_CONFLICT must fail before planner");

                // Expose approval to external race test and wait for decision
                pendingViewRef.set(pending);
                approvalReady.countDown();

                DecisionReceipt receipt = await(channel.decision(pending.request().id()));
                assertEquals(ApprovalState.ALLOWED, receipt.state());

                // Invoke consumes the single grant and executes handler once with WINNING_KEY
                ToolResult<?> res = await(channel.invoke(tcid));
                assertEquals(ToolStatus.SUCCESS, res.status());

                // Re-invoking the same completed toolCallId returns the stored receipt without invoking handler again
                ToolResult<?> replayed = await(channel.invoke(tcid));
                assertEquals(res.receiptId(), replayed.receiptId());
            } catch (Throwable t) {
                approvalReady.countDown();
                driveErr.set(t);
            }
        }, worker).thenCompose(v -> channel.finish(Optional.empty(), Optional.empty())));

        EnginePorts ports = new EnginePorts(
                "app", Harnesses.memoryStore(clock, worker), new TestFixtures.FakeModelCatalog(clock),
                usageLedger.service(), registry, Optional.empty(), Optional.empty(), Optional.empty(),
                Optional.empty(), Optional.empty(), Optional.empty(), clock, worker);
        try (Harness harness = Harnesses.open(ports, driver)) {
            await(harness.start());
            CallContext caller = defaultCaller("approval_race_1", clock);
            Session session = await(harness.sessions().create(
                    new SessionSpec("app", "ApprovalTest", Duration.ofHours(1)), caller));
            Head h0 = await(harness.branches().head(session.defaultBranch(), caller));
            Message u1 = await(harness.messages().append(
                    new MessageDraft(session.defaultBranch(), Role.USER, List.of(new Part.Text("p1", "write")), "user"),
                    h0, caller));
            Head h1 = await(harness.branches().head(session.defaultBranch(), caller));
            RunRequest req = new RunRequest(
                    session.id(), session.defaultBranch(), h1, u1.id(),
                    "agent-v1", defaultModelSelection(), defaultContextPolicy(), Set.of(writeKey),
                    Optional.of(target), Optional.of(ws), defaultRunLimits(),
                    clock.instant().plusSeconds(120), Optional.empty());

            RunHandle handle = await(harness.runs().submit(req, caller));
            assertTrue(approvalReady.await(5, TimeUnit.SECONDS));
            if (driveErr.get() != null) {
                throw new AssertionError("Drive failed before approval", driveErr.get());
            }

            ApprovalView view = pendingViewRef.get();
            ApprovalId appId = view.request().id();
            RunSnapshot waiting = await(handle.snapshot());
            assertEquals(RunState.WAITING_APPROVAL, waiting.state());
            assertEquals(List.of(appId), waiting.activeApprovalIds());

            // Changed requestDigest must be rejected before consuming the approval
            for (String digest : List.of(view.request().planDigest(), view.request().argumentsDigest())) {
                ApprovalDecision wrongDigest = new ApprovalDecision(
                        appId, view.revision(), DecisionKind.ALLOW_ONCE, digest, 1,
                        clock.instant().plusSeconds(60));
                assertHarnessProblem(harness.approvals().decide(wrongDigest, caller), "APPROVAL_CONFLICT");
            }

            // Race two ALLOW_ONCE decisions at the same revision behind a barrier -> 1 winner, 1 conflict
            ApprovalView liveView = await(harness.approvals().get(appId, caller));
            String expectedReqDigest = StoreCodec.computeApprovalRequestDigest(liveView.request());
            assertHarnessProblem(harness.approvals().decide(new ApprovalDecision(
                    appId, liveView.revision(), DecisionKind.ALLOW_BOUNDED, expectedReqDigest, 2,
                    clock.instant().plusSeconds(60)), caller), "APPROVAL_CONFLICT");
            assertHarnessProblem(harness.approvals().decide(new ApprovalDecision(
                    appId, liveView.revision(), DecisionKind.ALLOW_ONCE, expectedReqDigest, 1,
                    clock.instant().plusSeconds(60)), TestFixtures.caller("alice", "ns", 2L, "stale", clock)),
                    "APPROVAL_CONFLICT");
            ExecutorService deciders = TestFixtures.newWorker(2, "approval-decider");
            try {
                CyclicBarrier barrier = new CyclicBarrier(2);
                AtomicInteger won = new AtomicInteger();
                AtomicInteger conflicted = new AtomicInteger();
                List<Future<Void>> futs = new ArrayList<>();
                for (int i = 0; i < 2; i++) {
                    final CallContext c = defaultCaller("decider_" + i, clock);
                    futs.add(deciders.submit(() -> {
                        barrier.await();
                        ApprovalDecision decision = new ApprovalDecision(
                                appId, liveView.revision(), DecisionKind.ALLOW_ONCE,
                                expectedReqDigest, 1, clock.instant().plusSeconds(60));
                        try {
                            DecisionReceipt r = await(harness.approvals().decide(decision, c));
                            assertEquals(ApprovalState.ALLOWED, r.state());
                            won.incrementAndGet();
                        } catch (HarnessException he) {
                            assertEquals("APPROVAL_CONFLICT", he.problem().code());
                            conflicted.incrementAndGet();
                        }
                        return null;
                    }));
                }
                for (Future<Void> f : futs) {
                    f.get();
                }
                assertEquals(1, won.get(), "Exactly one ALLOW_ONCE decision must win at the same revision");
                assertEquals(1, conflicted.get(), "Losing concurrent ALLOW_ONCE must conflict");
                RunSnapshot done = await(handle.completion());
                if (driveErr.get() != null) {
                    throw new AssertionError("Drive failed after approval", driveErr.get());
                }
                assertEquals(RunState.COMPLETED, done.state());
                assertTrue(done.activeApprovalIds().isEmpty());
                assertTrue(done.pendingExecutions().isEmpty());
                assertEquals(waiting.lastSeq() + 4L, done.lastSeq());
                assertEquals(1, handlerCalls.get(), "Handler must execute exactly once");
                assertEquals(List.of(WINNING_KEY), handlerSeenKeys, "Handler must receive only winning key");
                assertEquals(List.of(WINNING_KEY), plannerSeenKeys, "Planner must receive only winning key");
            } finally {
                TestFixtures.shutdown(deciders);
            }
        }
    }
}
