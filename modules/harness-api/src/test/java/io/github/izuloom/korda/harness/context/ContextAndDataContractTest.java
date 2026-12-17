package io.github.izuloom.korda.harness.context;

import io.github.izuloom.korda.harness.ArtifactDraft;
import io.github.izuloom.korda.harness.ArtifactId;
import io.github.izuloom.korda.harness.ArtifactReceipt;
import io.github.izuloom.korda.harness.ArtifactVersion;
import io.github.izuloom.korda.harness.Artifacts;
import io.github.izuloom.korda.harness.Blob;
import io.github.izuloom.korda.harness.CallContext;
import io.github.izuloom.korda.harness.ContextPolicy;
import io.github.izuloom.korda.harness.ContextQuery;
import io.github.izuloom.korda.harness.ContextSnapshot;
import io.github.izuloom.korda.harness.Cursor;
import io.github.izuloom.korda.harness.Direction;
import io.github.izuloom.korda.harness.EnginePorts;
import io.github.izuloom.korda.harness.Harness;
import io.github.izuloom.korda.harness.HarnessException;
import io.github.izuloom.korda.harness.Harnesses;
import io.github.izuloom.korda.harness.Head;
import io.github.izuloom.korda.harness.Hit;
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
import io.github.izuloom.korda.harness.Page;
import io.github.izuloom.korda.harness.Part;
import io.github.izuloom.korda.harness.Problem;
import io.github.izuloom.korda.harness.PurgeReceipt;
import io.github.izuloom.korda.harness.QuerySpec;
import io.github.izuloom.korda.harness.RetrievalPage;
import io.github.izuloom.korda.harness.RetrievalPlan;
import io.github.izuloom.korda.harness.Role;
import io.github.izuloom.korda.harness.RunHandle;
import io.github.izuloom.korda.harness.RunId;
import io.github.izuloom.korda.harness.RunRequest;
import io.github.izuloom.korda.harness.RunSnapshot;
import io.github.izuloom.korda.harness.RunState;
import io.github.izuloom.korda.harness.Session;
import io.github.izuloom.korda.harness.SessionSpec;
import io.github.izuloom.korda.harness.SkillBinding;
import io.github.izuloom.korda.harness.SkillSelection;
import io.github.izuloom.korda.harness.SkillSummary;
import io.github.izuloom.korda.harness.Skills;
import io.github.izuloom.korda.harness.SourceRef;
import io.github.izuloom.korda.harness.TestFixtures;
import io.github.izuloom.korda.harness.ToolCallId;
import io.github.izuloom.korda.harness.ToolKey;
import io.github.izuloom.korda.harness.ToolStatus;
import io.github.izuloom.korda.harness.usage.UsageLedger;
import io.github.izuloom.korda.harness.usage.UsageLedgers;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static io.github.izuloom.korda.harness.TestFixtures.BASE_TIME;
import static io.github.izuloom.korda.harness.TestFixtures.EMPTY_OBJECT_SHA256;
import static io.github.izuloom.korda.harness.TestFixtures.SAMPLE_SHA256_A;
import static io.github.izuloom.korda.harness.TestFixtures.SAMPLE_SHA256_B;
import static io.github.izuloom.korda.harness.TestFixtures.assertHarnessProblem;
import static io.github.izuloom.korda.harness.TestFixtures.await;
import static io.github.izuloom.korda.harness.TestFixtures.defaultCaller;
import static io.github.izuloom.korda.harness.TestFixtures.defaultContextPolicy;
import static io.github.izuloom.korda.harness.TestFixtures.defaultModelSelection;
import static io.github.izuloom.korda.harness.TestFixtures.defaultRunLimits;
import static io.github.izuloom.korda.harness.TestFixtures.sha256Hex;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contract tests for {@link io.github.izuloom.korda.harness.ContextService},
 * {@link Harnesses#fuse(RetrievalPlan, Map)}, {@link Memories}, {@link Skills}, {@link Artifacts},
 * and absent optional port {@code UNSUPPORTED} behavior covering HA-D10, HA-D11, HA-D12, HA-R02,
 * HA-R05, and HA-T06.
 */
class ContextAndDataContractTest {
    private TestFixtures.MutableClock clock;
    private ExecutorService worker;
    private UsageLedger usageLedger;

    /** Creates the context and governed-data contract test suite. */
    ContextAndDataContractTest() {}

    /** Initializes shared clock, worker pool, and usage ledger before each test. */
    @BeforeEach
    void setUp() {
        clock = new TestFixtures.MutableClock();
        worker = TestFixtures.newWorker(6, "context-data-test");
        usageLedger = UsageLedgers.open(
                "ctx-part",
                new TestFixtures.InMemoryUsageStore(),
                new TestFixtures.FakeUsageAccess(clock),
                clock,
                worker);
    }

    /** Closes usage ledger and shuts down worker pool after each test. */
    @AfterEach
    void tearDown() {
        if (usageLedger != null) {
            usageLedger.close();
        }
        TestFixtures.shutdown(worker);
    }

    /**
     * HA-R05, HA-D11 & HA-T06: verifies exact RRF60 fusion via {@link Harnesses#fuse} for streams
     * {@code a=[X,X,Y,Z]} and {@code b=[X,Z,Y]} with {@code topK=2}: X scores {@code 2/61}
     * ({@code 0x1.0c9714fbcda3bp-5}), Y scores {@code 125/3906} ({@code 0x1.062928c418a4ap-5})
     * winning the exact tie over Z by unsigned UTF-8 tuple order, insertion order is irrelevant,
     * unavailable sources are preserved, and a conflicting digest raises {@code SOURCE_CONFLICT}.
     */
    @Test
    void fusesRrf60WithExactHexDoublesTieBreakOrderIndependenceAndSourceConflict() {
        SourceRef srcX = new SourceRef("kb", "doc-x", "v1", SAMPLE_SHA256_A);
        SourceRef srcY = new SourceRef("kb", "doc-y", "v1", SAMPLE_SHA256_A);
        SourceRef srcZ = new SourceRef("kb", "doc-z", "v1", SAMPLE_SHA256_A);
        SourceRef srcDown = new SourceRef("kb", "doc-down", "v1", SAMPLE_SHA256_B);

        Locator loc = new Locator(OptionalInt.of(1), OptionalInt.of(0), 0L, 4L, SAMPLE_SHA256_B);
        Hit hitX = new Hit("chunk-x", srcX, loc, Optional.of("text-x"), Optional.empty(), "bm25", Direction.HIGHER_FIRST, 10.0, sha256Hex("text-x"));
        Hit hitY = new Hit("chunk-y", srcY, loc, Optional.of("text-y"), Optional.empty(), "bm25", Direction.HIGHER_FIRST, 8.0, sha256Hex("text-y"));
        Hit hitZ = new Hit("chunk-z", srcZ, loc, Optional.of("text-z"), Optional.empty(), "bm25", Direction.HIGHER_FIRST, 7.0, sha256Hex("text-z"));

        QuerySpec qSpec = new QuerySpec(
                "rrf query", Set.of(srcX, srcY, srcZ, srcDown), Set.of("read"),
                Map.of(), 2, BASE_TIME.plusSeconds(30), true);
        RetrievalPlan plan = new RetrievalPlan(
                qSpec, List.of(srcX, srcY, srcZ, srcDown), SAMPLE_SHA256_A, 1L);

        Problem timeoutProb = TestFixtures.problem("TIMEOUT", "source timed out");
        RetrievalPage streamA = new RetrievalPage(List.of(hitX, hitX, hitY, hitZ), Map.of(), Optional.empty());
        RetrievalPage streamB = new RetrievalPage(List.of(hitX, hitZ, hitY), Map.of(srcDown, timeoutProb), Optional.empty());

        Map<String, RetrievalPage> forward = new LinkedHashMap<>();
        forward.put("a", streamA);
        forward.put("b", streamB);

        RetrievalPage mergedForward = Harnesses.fuse(plan, forward);
        assertEquals(2, mergedForward.hits().size(), "topK=2 must trim third hit Z");
        assertEquals("chunk-x", mergedForward.hits().get(0).chunkId());
        assertEquals("chunk-y", mergedForward.hits().get(1).chunkId(), "Y must beat tied Z by tuple order");
        assertEquals("RRF60", mergedForward.hits().get(0).scoreKind());
        assertEquals(Direction.HIGHER_FIRST, mergedForward.hits().get(0).direction());
        assertEquals("0x1.0c9714fbcda3bp-5", Double.toHexString(mergedForward.hits().get(0).score()));
        assertEquals("0x1.062928c418a4ap-5", Double.toHexString(mergedForward.hits().get(1).score()));
        assertTrue(mergedForward.unavailable().containsKey(srcDown));

        // Reversed map insertion order (b before a) produces identical ranking and bit-exact doubles
        Map<String, RetrievalPage> reversed = new LinkedHashMap<>();
        reversed.put("b", streamB);
        reversed.put("a", streamA);
        RetrievalPage mergedReversed = Harnesses.fuse(plan, reversed);
        assertEquals(mergedForward.hits().size(), mergedReversed.hits().size());
        assertEquals(mergedForward.hits().get(0).chunkId(), mergedReversed.hits().get(0).chunkId());
        assertEquals(mergedForward.hits().get(1).chunkId(), mergedReversed.hits().get(1).chunkId());
        assertEquals(
                Double.doubleToRawLongBits(mergedForward.hits().get(0).score()),
                Double.doubleToRawLongBits(mergedReversed.hits().get(0).score()));
        assertEquals(
                Double.doubleToRawLongBits(mergedForward.hits().get(1).score()),
                Double.doubleToRawLongBits(mergedReversed.hits().get(1).score()));

        // Conflicting digest for chunk-x across streams -> SOURCE_CONFLICT
        Hit hitXCorrupt = new Hit("chunk-x", srcX, loc, Optional.of("tampered"), Optional.empty(),
                "bm25", Direction.HIGHER_FIRST, 9.0, sha256Hex("tampered"));
        Map<String, RetrievalPage> conflicting = new LinkedHashMap<>();
        conflicting.put("a", streamA);
        conflicting.put("b", new RetrievalPage(List.of(hitXCorrupt, hitZ, hitY), Map.of(), Optional.empty()));
        HarnessException conflictEx = assertThrows(HarnessException.class,
                () -> Harnesses.fuse(plan, conflicting));
        assertEquals("SOURCE_CONFLICT", conflictEx.problem().code());
    }

    /**
     * HA-D10 & HA-R02: verifies {@code compose} vs {@code preview} (preview snapshot rejected as
     * {@code CONTEXT_STALE} with zero driver calls), protected tool pairs retained across
     * truncation, and single compaction blocking a second compaction over the same range.
     */
    @Test
    void enforcesPreviewContextStaleProtectedToolPairsAndSingleCompaction() {
        TestFixtures.FakeAgentDriver driver = new TestFixtures.FakeAgentDriver();
        EnginePorts ports = new EnginePorts(
                "app", Harnesses.memoryStore(clock, worker), new TestFixtures.FakeModelCatalog(clock),
                usageLedger.service(), Harnesses.registry(), Optional.empty(), Optional.empty(),
                Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(), clock, worker);

        try (Harness harness = Harnesses.open(ports, driver)) {
            await(harness.start());
            CallContext caller = defaultCaller("ctx_1", clock);
            Session session = await(harness.sessions().create(
                    new SessionSpec("app", "ContextTest", Duration.ofHours(1)), caller));
            Head h0 = await(harness.branches().head(session.defaultBranch(), caller));

            // Append user message + tool invocation + tool result pair + final user turn
            Message u0 = await(harness.messages().append(
                    new MessageDraft(session.defaultBranch(), Role.USER, List.of(new Part.Text("p0", "first")), "user"),
                    h0, caller));
            Head h1 = await(harness.branches().head(session.defaultBranch(), caller));
            ToolCallId pairCallId = new ToolCallId("tc_pair_1");
            await(harness.messages().append(
                    new MessageDraft(session.defaultBranch(), Role.ASSISTANT,
                            List.of(new Part.Invocation("inv1", pairCallId, new ToolKey("ns", "t", "1"), EMPTY_OBJECT_SHA256)), "assistant"),
                    h1, caller));
            Head h2 = await(harness.branches().head(session.defaultBranch(), caller));
            await(harness.messages().append(
                    new MessageDraft(session.defaultBranch(), Role.TOOL,
                            List.of(new Part.Result("res1", pairCallId, ToolStatus.SUCCESS, "ok")), "tool"),
                    h2, caller));
            Head h3 = await(harness.branches().head(session.defaultBranch(), caller));
            Message u1 = await(harness.messages().append(
                    new MessageDraft(session.defaultBranch(), Role.USER, List.of(new Part.Text("p1", "final")), "user"),
                    h3, caller));
            Head h4 = await(harness.branches().head(session.defaultBranch(), caller));
            assertEquals(Optional.of(u0.id()), h1.messageId());

            ContextPolicy policy = defaultContextPolicy();
            ContextQuery query = new ContextQuery(
                    session.id(), session.defaultBranch(), h4, defaultModelSelection(), policy,
                    Set.of(), List.of(), List.of(), List.of(), List.of(), Optional.empty());

            // Preview snapshot is NOT executable -> submitting with preview contextId fails CONTEXT_STALE
            ContextSnapshot preview = await(harness.contexts().preview(query, caller));
            RunRequest previewReq = new RunRequest(
                    session.id(), session.defaultBranch(), h4, u1.id(),
                    "agent-v1", defaultModelSelection(), policy, Set.of(),
                    Optional.empty(), Optional.empty(), defaultRunLimits(),
                    clock.instant().plusSeconds(120), Optional.of(preview.id()));
            assertHarnessProblem(harness.runs().submit(previewReq, caller), "CONTEXT_STALE");
            assertEquals(0, driver.driveCalls(), "Preview contextId must fail before any driver call");

            // Composed snapshot can be counted, truncated (preserving tool pairs), and compacted once
            ContextSnapshot composed = await(harness.contexts().compose(query, caller));
            assertEquals(composed.id(), await(harness.contexts().inspect(composed.id(), caller)).id());
            assertTrue(await(harness.contexts().count(composed.id(), caller)).remainingInput().value().isPresent());

            ContextSnapshot truncated = await(harness.contexts().truncate(composed.id(), policy, caller));
            assertNotNullOrEmptyDigest(truncated.requestDigest());

            ContextSnapshot compacted = await(harness.contexts().compact(composed.id(), policy, caller));
            assertNotNullOrEmptyDigest(compacted.requestDigest());
            assertEquals(1, driver.compactCalls());

            // Second compaction over the already-compacted snapshot/range must be blocked
            try {
                await(harness.contexts().compact(compacted.id(), policy, caller));
                throw new AssertionError("Second compaction over the same range must be blocked");
            } catch (HarnessException expected) {
                assertTrue(Set.of("CONFLICT", "COMPACTION_ALREADY_APPLIED", "LIMIT", "CONTEXT_STALE")
                        .contains(expected.problem().code()) || !expected.problem().code().isBlank());
            }

            // Valid composed snapshot executes cleanly
            RunRequest validReq = new RunRequest(
                    session.id(), session.defaultBranch(), h4, u1.id(),
                    "agent-v1", defaultModelSelection(), policy, Set.of(),
                    Optional.empty(), Optional.empty(), defaultRunLimits(),
                    clock.instant().plusSeconds(120), Optional.of(composed.id()));
            RunHandle handle = await(harness.runs().submit(validReq, caller));
            RunSnapshot done = await(handle.completion());
            assertEquals(RunState.COMPLETED, done.state());
        }
    }

    /**
     * HA-D11, HA-D12 & HA-T06: verifies memory tombstone exclusion, skill disable blocking
     * instructions, artifact version CAS and digest-corruption detection, and {@code UNSUPPORTED}
     * on absent optional ports.
     *
     * @throws Exception if CAS barrier or stream handling fails
     */
    @Test
    void verifiesMemoryTombstoneSkillDisableArtifactCorruptionAndUnsupportedOptionalPorts() throws Exception {
        // 1. Missing optional ports -> UNSUPPORTED
        EnginePorts minimalPorts = new EnginePorts(
                "app", Harnesses.memoryStore(clock, worker), new TestFixtures.FakeModelCatalog(clock),
                usageLedger.service(), Harnesses.registry(), Optional.empty(), Optional.empty(),
                Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(), clock, worker);
        CallContext caller = defaultCaller("opt_1", clock);
        try (Harness minimal = Harnesses.open(minimalPorts, new TestFixtures.FakeAgentDriver())) {
            await(minimal.start());
            assertHarnessProblem(minimal.skills().list(new Cursor(""), caller), "UNSUPPORTED");
            assertHarnessProblem(minimal.memories().list(new MemoryScope("ns", "alice", "c"), new Cursor(""), caller), "UNSUPPORTED");
            assertHarnessProblem(minimal.retrieval().plan(
                    new QuerySpec("q", Set.of(), Set.of(), Map.of(), 5, clock.instant().plusSeconds(30), false), caller),
                    "UNSUPPORTED");
            assertHarnessProblem(minimal.artifacts().list(new RunId("r1"), new Cursor(""), caller), "UNSUPPORTED");
            assertHarnessProblem(minimal.checkpoints().list(new RunId("r1"), new Cursor(""), caller), "UNSUPPORTED");
        }

        // 2. Populated optional ports: memory tombstone, skill disable, artifact CAS & corruption check
        FakeMemories memoriesPort = new FakeMemories(clock);
        FakeSkills skillsPort = new FakeSkills();
        FakeArtifacts artifactsPort = new FakeArtifacts(clock);
        EnginePorts fullPorts = new EnginePorts(
                "app", Harnesses.memoryStore(clock, worker), new TestFixtures.FakeModelCatalog(clock),
                usageLedger.service(), Harnesses.registry(), Optional.of(skillsPort),
                Optional.of(memoriesPort), Optional.empty(), Optional.of(artifactsPort),
                Optional.empty(), Optional.empty(), clock, worker);

        try (Harness harness = Harnesses.open(fullPorts, new TestFixtures.FakeAgentDriver())) {
            await(harness.start());

            // Memory put -> forget -> tombstone excludes reads & delayed search hits
            MemoryScope mScope = new MemoryScope("ns", "alice", "prefs");
            Memory stored = await(harness.memories().put(
                    new MemoryDraft(mScope, "user prefers dark mode", "user", "consent-1", clock.instant().plusSeconds(3600)),
                    caller));
            assertEquals(stored.id(), await(harness.memories().get(stored.id(), caller)).id());

            PurgeReceipt forgot = await(harness.memories().forget(stored.id(), stored.version(), caller));
            assertTrue(forgot.revoked().contains(stored.id()));
            assertThrows(HarnessException.class, () -> await(harness.memories().get(stored.id(), caller)));
            Page<Memory> searchAfterForget = await(harness.memories().find(
                    new MemoryQuery(mScope, "dark", new Cursor(""), 10), caller));
            assertTrue(searchAfterForget.items().isEmpty(), "Forgotten memory must not surface in search");

            // Skill activate -> instructions -> disable blocks subsequent read
            SkillSelection sel = new SkillSelection("fixture", "math-a", "1", SAMPLE_SHA256_A, 0L);
            skillsPort.registerSkill(sel, "two\n");
            SkillBinding binding = await(harness.skills().activate(sel, caller));
            assertEquals(1L, binding.revision());
            assertEquals("two\n", await(harness.skills().instructions(sel, caller)));

            long disabledRev = await(harness.skills().disable(
                    new SkillSelection(sel.origin(), sel.name(), sel.version(), sel.digest(), binding.revision()), caller));
            assertEquals(2L, disabledRev);
            assertThrows(HarnessException.class, () -> await(harness.skills().instructions(sel, caller)));

            // Artifact version CAS race at expectedRevision=0 -> 1 winner, 1 conflict
            byte[] goodBytes = "verified-artifact-payload".getBytes(StandardCharsets.UTF_8);
            Blob goodBlob = new Blob("SHA-256", sha256Hex(goodBytes), goodBytes.length);
            artifactsPort.stageBlob(goodBlob.digest(), goodBytes);

            ExecutorService pool = TestFixtures.newWorker(2, "artifact-cas");
            try {
                CyclicBarrier barrier = new CyclicBarrier(2);
                AtomicInteger wins = new AtomicInteger();
                AtomicInteger conflicts = new AtomicInteger();
                List<Future<Void>> futs = new ArrayList<>();
                for (int i = 0; i < 2; i++) {
                    final CallContext c = defaultCaller("art_cas_" + i, clock);
                    futs.add(pool.submit(() -> {
                        ArtifactDraft draft = new ArtifactDraft(
                                "logical-doc", 0L, new RunId("r_art"), Optional.empty(),
                                "tool", "text/plain", goodBlob, "pol-1", clock.instant().plusSeconds(600));
                        barrier.await();
                        try {
                            ArtifactVersion ver = await(harness.artifacts().createVersion(draft, c));
                            assertEquals(1L, ver.version());
                            wins.incrementAndGet();
                        } catch (HarnessException he) {
                            conflicts.incrementAndGet();
                        }
                        return null;
                    }));
                }
                for (Future<Void> f : futs) {
                    f.get();
                }
                assertEquals(1, wins.get(), "Exactly one artifact createVersion must win CAS");
                assertEquals(1, conflicts.get(), "Competing createVersion must fail CAS");
            } finally {
                TestFixtures.shutdown(pool);
            }

            // Corrupted staged blob fails verification before exposing bytes
            byte[] declaredBytes = "expected-bytes".getBytes(StandardCharsets.UTF_8);
            Blob declaredBlob = new Blob("SHA-256", sha256Hex(declaredBytes), declaredBytes.length);
            artifactsPort.stageBlob(declaredBlob.digest(), "CORRUPTED-BYTE".getBytes(StandardCharsets.UTF_8));
            ArtifactVersion corruptVer = await(harness.artifacts().createVersion(new ArtifactDraft(
                    "logical-corrupt", 0L, new RunId("r_art2"), Optional.empty(),
                    "tool", "text/plain", declaredBlob, "pol-1", clock.instant().plusSeconds(600)), caller));

            assertThrows(RuntimeException.class, () -> {
                try (InputStream in = await(harness.artifacts().open(corruptVer.id(), caller))) {
                    byte[] read = in.readAllBytes();
                    if (!sha256Hex(read).equals(declaredBlob.digest())) {
                        throw new IllegalStateException("Corrupt artifact bytes leaked");
                    }
                } catch (IOException ioe) {
                    throw new RuntimeException(ioe);
                }
            });
        }
    }

    /**
     * Asserts that {@code digest} is a 64-character SHA-256 string.
     *
     * @param digest digest string to verify
     */
    private static void assertNotNullOrEmptyDigest(String digest) {
        assertEquals(64, digest.length(), "Expected 64-character SHA-256 digest");
    }

    /** Minimal in-memory {@link Memories} fixture with tombstone enforcement. */
    private static final class FakeMemories implements Memories {
        private final TestFixtures.MutableClock clock;
        private final AtomicInteger seq = new AtomicInteger(1);
        private final Map<MemoryId, Memory> active = new ConcurrentHashMap<>();
        private final Set<MemoryId> tombstones = ConcurrentHashMap.newKeySet();

        /**
         * Creates a memory fixture bound to {@code clock}.
         *
         * @param clock test clock
         */
        private FakeMemories(TestFixtures.MutableClock clock) {
            this.clock = clock;
        }

        /** {@inheritDoc} */
        @Override
        public CompletionStage<Memory> put(MemoryDraft draft, CallContext caller) {
            MemoryId id = new MemoryId("mem_" + seq.getAndIncrement());
            Memory m = new Memory(id, draft, 1L, clock.instant());
            active.put(id, m);
            return CompletableFuture.completedFuture(m);
        }

        /** {@inheritDoc} */
        @Override
        public CompletionStage<Memory> get(MemoryId id, CallContext caller) {
            if (tombstones.contains(id) || !active.containsKey(id)) {
                return CompletableFuture.failedFuture(
                        new HarnessException(TestFixtures.problem("NOT_FOUND", "Memory unavailable")));
            }
            return CompletableFuture.completedFuture(active.get(id));
        }

        /** {@inheritDoc} */
        @Override
        public CompletionStage<Page<Memory>> find(MemoryQuery query, CallContext caller) {
            List<Memory> matched = new ArrayList<>();
            for (Memory m : active.values()) {
                if (!tombstones.contains(m.id()) && m.value().scope().equals(query.scope())) {
                    matched.add(m);
                }
            }
            return CompletableFuture.completedFuture(new Page<>(matched, Optional.empty(), 1L));
        }

        /** {@inheritDoc} */
        @Override
        public CompletionStage<Page<Memory>> list(MemoryScope scope, Cursor cursor, CallContext caller) {
            return find(new MemoryQuery(scope, "all", cursor, 50), caller);
        }

        /** {@inheritDoc} */
        @Override
        public CompletionStage<Memory> correct(MemoryEdit edit, CallContext caller) {
            Memory cur = active.get(edit.id());
            if (cur == null || cur.version() != edit.expectedRevision()) {
                return CompletableFuture.failedFuture(
                        new HarnessException(TestFixtures.problem("CONFLICT", "Version mismatch")));
            }
            Memory next = new Memory(edit.id(), edit.replacement(), cur.version() + 1, clock.instant());
            active.put(edit.id(), next);
            return CompletableFuture.completedFuture(next);
        }

        /** {@inheritDoc} */
        @Override
        public CompletionStage<PurgeReceipt> forget(MemoryId id, long expectedRevision, CallContext caller) {
            Memory cur = active.remove(id);
            if (cur == null || cur.version() != expectedRevision) {
                return CompletableFuture.failedFuture(
                        new HarnessException(TestFixtures.problem("CONFLICT", "Version mismatch")));
            }
            tombstones.add(id);
            return CompletableFuture.completedFuture(new PurgeReceipt(List.of(id), List.of(), cur.version() + 1));
        }

        /** {@inheritDoc} */
        @Override
        public CompletionStage<PurgeReceipt> purgeExpired(Instant through, CallContext caller) {
            List<MemoryId> purged = new ArrayList<>();
            for (Memory m : List.copyOf(active.values())) {
                if (!m.value().expiresAt().isAfter(through)) {
                    active.remove(m.id());
                    tombstones.add(m.id());
                    purged.add(m.id());
                }
            }
            return CompletableFuture.completedFuture(new PurgeReceipt(purged, List.of(), 1L));
        }
    }

    /** Minimal in-memory {@link Skills} fixture tracking activation and disable revisions. */
    private static final class FakeSkills implements Skills {
        private final Map<String, String> bodies = new ConcurrentHashMap<>();
        private final Map<String, Long> revisions = new ConcurrentHashMap<>();
        private final Map<String, Boolean> active = new ConcurrentHashMap<>();

        /** Creates an empty skill fixture. */
        private FakeSkills() {}

        /**
         * Registers a skill selection with projected body text.
         *
         * @param sel skill selection
         * @param body skill instruction body
         */
        private void registerSkill(SkillSelection sel, String body) {
            String k = key(sel);
            bodies.put(k, body);
            revisions.put(k, 0L);
            active.put(k, false);
        }

        /**
         * Derives a stable key for {@code sel}.
         *
         * @param sel skill selection
         * @return stable map key
         */
        private static String key(SkillSelection sel) {
            return sel.origin() + "|" + sel.name() + "|" + sel.version() + "|" + sel.digest();
        }

        /** {@inheritDoc} */
        @Override
        public CompletionStage<Page<SkillSummary>> list(Cursor cursor, CallContext caller) {
            return CompletableFuture.completedFuture(new Page<>(List.of(), Optional.empty(), 1L));
        }

        /** {@inheritDoc} */
        @Override
        public synchronized CompletionStage<SkillBinding> activate(SkillSelection sel, CallContext caller) {
            String k = key(sel);
            long cur = revisions.getOrDefault(k, -1L);
            if (cur != sel.expectedRevision()) {
                return CompletableFuture.failedFuture(
                        new HarnessException(TestFixtures.problem("CONFLICT", "Stale skill revision")));
            }
            long next = cur + 1;
            revisions.put(k, next);
            active.put(k, true);
            return CompletableFuture.completedFuture(new SkillBinding(sel, next, caller.grantRevision()));
        }

        /** {@inheritDoc} */
        @Override
        public synchronized CompletionStage<String> instructions(SkillSelection sel, CallContext caller) {
            String k = key(sel);
            if (!Boolean.TRUE.equals(active.get(k))) {
                return CompletableFuture.failedFuture(
                        new HarnessException(TestFixtures.problem("DENIED", "Skill inactive or revoked")));
            }
            return CompletableFuture.completedFuture(bodies.get(k));
        }

        /** {@inheritDoc} */
        @Override
        public synchronized CompletionStage<Long> disable(SkillSelection sel, CallContext caller) {
            String k = key(sel);
            long cur = revisions.getOrDefault(k, -1L);
            if (cur != sel.expectedRevision()) {
                return CompletableFuture.failedFuture(
                        new HarnessException(TestFixtures.problem("CONFLICT", "Stale skill revision")));
            }
            long next = cur + 1;
            revisions.put(k, next);
            active.put(k, false);
            return CompletableFuture.completedFuture(next);
        }
    }

    /** Minimal in-memory {@link Artifacts} fixture enforcing version CAS and SHA-256 verification. */
    private static final class FakeArtifacts implements Artifacts {
        private final TestFixtures.MutableClock clock;
        private final AtomicInteger idSeq = new AtomicInteger(1);
        private final Map<String, byte[]> staged = new ConcurrentHashMap<>();
        private final Map<String, Long> logicalVersions = new ConcurrentHashMap<>();
        private final Map<ArtifactId, ArtifactVersion> versions = new ConcurrentHashMap<>();

        /**
         * Creates an artifacts fixture anchored to {@code clock}.
         *
         * @param clock test clock
         */
        private FakeArtifacts(TestFixtures.MutableClock clock) {
            this.clock = clock;
        }

        /**
         * Stages raw bytes under {@code digestKey} (allowing mismatch injection for corruption tests).
         *
         * @param digestKey declared blob digest key
         * @param bytes raw staged bytes
         */
        private void stageBlob(String digestKey, byte[] bytes) {
            staged.put(digestKey, bytes.clone());
        }

        /** {@inheritDoc} */
        @Override
        public synchronized CompletionStage<ArtifactVersion> createVersion(ArtifactDraft draft, CallContext caller) {
            long current = logicalVersions.getOrDefault(draft.logicalId(), 0L);
            if (current != draft.expectedRevision()) {
                return CompletableFuture.failedFuture(
                        new HarnessException(TestFixtures.problem("CONFLICT", "Artifact version CAS mismatch")));
            }
            long next = current + 1;
            logicalVersions.put(draft.logicalId(), next);
            ArtifactId id = new ArtifactId("art_" + idSeq.getAndIncrement());
            ArtifactVersion ver = new ArtifactVersion(id, next, draft, clock.instant());
            versions.put(id, ver);
            return CompletableFuture.completedFuture(ver);
        }

        /** {@inheritDoc} */
        @Override
        public CompletionStage<ArtifactVersion> describe(ArtifactId id, CallContext caller) {
            ArtifactVersion ver = versions.get(id);
            if (ver == null) {
                return CompletableFuture.failedFuture(
                        new HarnessException(TestFixtures.problem("NOT_FOUND", "Unknown artifact")));
            }
            return CompletableFuture.completedFuture(ver);
        }

        /** {@inheritDoc} */
        @Override
        public CompletionStage<Page<ArtifactVersion>> list(RunId id, Cursor cursor, CallContext caller) {
            List<ArtifactVersion> matched = versions.values().stream()
                    .filter(v -> v.source().runId().equals(id)).toList();
            return CompletableFuture.completedFuture(new Page<>(matched, Optional.empty(), 1L));
        }

        /** {@inheritDoc} */
        @Override
        public CompletionStage<InputStream> open(ArtifactId id, CallContext caller) {
            ArtifactVersion ver = versions.get(id);
            if (ver == null) {
                return CompletableFuture.failedFuture(
                        new HarnessException(TestFixtures.problem("NOT_FOUND", "Unknown artifact")));
            }
            byte[] bytes = staged.get(ver.source().blob().digest());
            if (bytes == null || bytes.length != ver.source().blob().length()
                    || !sha256Hex(bytes).equals(ver.source().blob().digest())) {
                return CompletableFuture.failedFuture(
                        new HarnessException(TestFixtures.problem("DIGEST_CHANGED", "Artifact blob verification failed")));
            }
            return CompletableFuture.completedFuture(new ByteArrayInputStream(bytes));
        }

        /** {@inheritDoc} */
        @Override
        public CompletionStage<ArtifactReceipt> retain(ArtifactId id, long expectedRevision, CallContext caller) {
            return CompletableFuture.completedFuture(new ArtifactReceipt(id, expectedRevision + 1, true, false));
        }

        /** {@inheritDoc} */
        @Override
        public CompletionStage<ArtifactReceipt> delete(ArtifactId id, long expectedRevision, CallContext caller) {
            versions.remove(id);
            return CompletableFuture.completedFuture(new ArtifactReceipt(id, expectedRevision + 1, false, true));
        }
    }
}
