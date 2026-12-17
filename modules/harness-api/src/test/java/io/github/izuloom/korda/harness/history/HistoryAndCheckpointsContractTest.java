package io.github.izuloom.korda.harness.history;

import io.github.izuloom.korda.harness.Branch;
import io.github.izuloom.korda.harness.BranchDiff;
import io.github.izuloom.korda.harness.BranchId;
import io.github.izuloom.korda.harness.CallContext;
import io.github.izuloom.korda.harness.Checkpoint;
import io.github.izuloom.korda.harness.CheckpointId;
import io.github.izuloom.korda.harness.Checkpoints;
import io.github.izuloom.korda.harness.Cursor;
import io.github.izuloom.korda.harness.EnginePorts;
import io.github.izuloom.korda.harness.Harness;
import io.github.izuloom.korda.harness.HarnessException;
import io.github.izuloom.korda.harness.Harnesses;
import io.github.izuloom.korda.harness.Head;
import io.github.izuloom.korda.harness.Message;
import io.github.izuloom.korda.harness.MessageDraft;
import io.github.izuloom.korda.harness.MessageEdit;
import io.github.izuloom.korda.harness.Page;
import io.github.izuloom.korda.harness.Part;
import io.github.izuloom.korda.harness.Role;
import io.github.izuloom.korda.harness.RunId;
import io.github.izuloom.korda.harness.RunStore;
import io.github.izuloom.korda.harness.Session;
import io.github.izuloom.korda.harness.SessionChange;
import io.github.izuloom.korda.harness.SessionFilter;
import io.github.izuloom.korda.harness.SessionSpec;
import io.github.izuloom.korda.harness.SessionState;
import io.github.izuloom.korda.harness.TestFixtures;
import io.github.izuloom.korda.harness.ToolRegistry;
import io.github.izuloom.korda.harness.Verification;
import io.github.izuloom.korda.harness.usage.UsageLedger;
import io.github.izuloom.korda.harness.usage.UsageLedgers;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static io.github.izuloom.korda.harness.TestFixtures.SAMPLE_SHA256_A;
import static io.github.izuloom.korda.harness.TestFixtures.SAMPLE_SHA256_B;
import static io.github.izuloom.korda.harness.TestFixtures.assertHarnessProblem;
import static io.github.izuloom.korda.harness.TestFixtures.await;
import static io.github.izuloom.korda.harness.TestFixtures.defaultCaller;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contract tests for session trees, branching, message revisions, regeneration, session lifecycle
 * transitions, and checkpoints covering HA-D03, HA-D05, and HA-T02.
 */
class HistoryAndCheckpointsContractTest {
    private TestFixtures.MutableClock clock;
    private ExecutorService worker;
    private TestFixtures.FakeAgentDriver driver;
    private UsageLedger usageLedger;
    private FakeCheckpoints checkpointsFixture;
    private Harness harness;

    /** Creates the history and checkpoints contract test suite. */
    HistoryAndCheckpointsContractTest() {}

    /** Opens and starts a fresh ephemeral {@link Harness} wired with a checkpoint fixture. */
    @BeforeEach
    void setUp() {
        clock = new TestFixtures.MutableClock();
        worker = TestFixtures.newWorker(4, "history-test");
        driver = new TestFixtures.FakeAgentDriver();
        RunStore store = Harnesses.memoryStore(clock, worker);
        ToolRegistry registry = Harnesses.registry();
        usageLedger = UsageLedgers.open(
                "hist-part",
                new TestFixtures.InMemoryUsageStore(),
                new TestFixtures.FakeUsageAccess(clock),
                clock,
                worker);
        checkpointsFixture = new FakeCheckpoints(clock);
        EnginePorts ports = new EnginePorts(
                "app",
                store,
                new TestFixtures.FakeModelCatalog(clock),
                usageLedger.service(),
                registry,
                Optional.empty(),
                Optional.empty(),
                Optional.empty(),
                Optional.empty(),
                Optional.empty(),
                Optional.of(checkpointsFixture),
                clock,
                worker);
        harness = Harnesses.open(ports, driver);
        checkpointsFixture.bindHarness(harness);
        await(harness.start());
    }

    /** Closes the harness, usage ledger, and worker pool after each test. */
    @AfterEach
    void tearDown() {
        if (harness != null) {
            harness.close();
        }
        if (usageLedger != null) {
            usageLedger.close();
        }
        TestFixtures.shutdown(worker);
    }

    /**
     * HA-D03 & HA-T02: creates a session with an empty default branch, appends u1/a1/u2, forks at
     * a1, revises u2 to sibling u3, verifies {@link io.github.izuloom.korda.harness.Branches#compare}
     * shared ancestor and suffixes, regenerates a1 back to u1 with zero driver/model calls, and
     * verifies branch preference selection.
     */
    @Test
    void appendsForksRevisesRegeneratesAndComparesBranchesWithZeroModelCalls() {
        CallContext caller = defaultCaller("hist_1", clock);
        Session session = await(harness.sessions().create(
                new SessionSpec("app", "Alpha", Duration.ofHours(24)), caller));
        assertEquals(SessionState.ACTIVE, session.state());
        assertEquals(session.defaultBranch(), session.selectedBranch());

        BranchId defBranch = session.defaultBranch();
        Head head0 = await(harness.branches().head(defBranch, caller));
        assertTrue(head0.messageId().isEmpty());
        assertEquals(0L, head0.revision());

        // Append u1 -> a1 -> u2
        Message u1 = await(harness.messages().append(
                new MessageDraft(defBranch, Role.USER, List.of(new Part.Text("p1", "u1")), "user"),
                head0, caller));
        Head head1 = await(harness.branches().head(defBranch, caller));
        assertEquals(Optional.of(u1.id()), head1.messageId());

        Message a1 = await(harness.messages().append(
                new MessageDraft(defBranch, Role.ASSISTANT, List.of(new Part.Text("p1", "a1")), "assistant"),
                head1, caller));
        Head head2 = await(harness.branches().head(defBranch, caller));
        assertEquals(Optional.of(a1.id()), head2.messageId());

        Message u2 = await(harness.messages().append(
                new MessageDraft(defBranch, Role.USER, List.of(new Part.Text("p1", "u2")), "user"),
                head2, caller));
        Head head3 = await(harness.branches().head(defBranch, caller));
        assertEquals(Optional.of(u2.id()), head3.messageId());

        // Fork at a1
        Branch forked = await(harness.branches().fork(a1.id(), head3, caller));
        assertNotEquals(defBranch, forked.id());
        assertEquals(Optional.of(a1.id()), forked.forkPoint());
        assertEquals(Optional.of(a1.id()), forked.head().messageId());

        // Revise u2 -> sibling u3 on a new branch; original branch remains untouched
        Message u3 = await(harness.messages().revise(
                new MessageEdit(u2.id(), List.of(new Part.Text("p1", "u3")), "clarify"),
                head3, caller));
        assertNotEquals(defBranch, u3.branchId());
        assertEquals(Optional.of(a1.id()), u3.parentId());
        assertEquals(Optional.of(u2.id()), await(harness.branches().head(defBranch, caller)).messageId());

        // Compare default branch vs revised branch: shared ancestor a1, suffixes [u2] and [u3]
        BranchDiff diff = await(harness.branches().compare(defBranch, u3.branchId(), caller));
        assertEquals(Optional.of(a1.id()), diff.ancestor());
        assertEquals(List.of(u2.id()), diff.left());
        assertEquals(List.of(u3.id()), diff.right());

        // Regenerate a1 -> returns new branch positioned at preceding user input u1, zero model calls
        Branch regen = await(harness.messages().regenerate(a1.id(), head3, caller));
        assertEquals(Optional.of(u1.id()), regen.head().messageId());
        assertEquals(0, driver.driveCalls(), "Regenerate must never invoke a model/driver call");

        // Select branch updates preference only without altering messages
        Branch selected = await(harness.branches().select(u3.branchId(), session.revision(), caller));
        assertEquals(u3.branchId(), selected.id());
        Session reloaded = await(harness.sessions().get(session.id(), caller));
        assertEquals(u3.branchId(), reloaded.selectedBranch());

        // Page messages on default branch returns committed order u1, a1, u2
        Page<Message> page = await(harness.messages().page(defBranch, new Cursor(""), caller));
        assertEquals(List.of(u1.id(), a1.id(), u2.id()), page.items().stream().map(Message::id).toList());
    }

    /**
     * HA-D03: verifies rename, archive fencing (blocking appends), soft delete hiding content,
     * restore before retention expiry, and irreversible purge returning {@code GONE}.
     */
    @Test
    void enforcesSessionRenameArchiveDeleteRestoreAndIrreversiblePurge() {
        CallContext caller = defaultCaller("sess_life", clock);
        Duration retention = Duration.ofMinutes(5);
        Session created = await(harness.sessions().create(
                new SessionSpec("app", "Initial", retention), caller));

        // Rename requires non-blank title and matching expectedRevision
        Session renamed = await(harness.sessions().rename(
                new SessionChange(created.id(), created.revision(), Optional.of("Updated")), caller));
        assertEquals("Updated", renamed.title());
        assertTrue(renamed.revision() > created.revision());

        // Archive blocks subsequent message appends
        Session archived = await(harness.sessions().archive(
                new SessionChange(renamed.id(), renamed.revision(), Optional.empty()), caller));
        assertEquals(SessionState.ARCHIVED, archived.state());
        Head emptyHead = await(harness.branches().head(archived.defaultBranch(), caller));
        try {
            await(harness.messages().append(
                    new MessageDraft(archived.defaultBranch(), Role.USER, List.of(new Part.Text("p1", "blocked")), "user"),
                    emptyHead, caller));
            throw new AssertionError("Expected append on archived session to fail");
        } catch (HarnessException he) {
            assertFalse(he.problem().code().isBlank());
        }

        // Delete hides content; restore before purge succeeds
        Session deleted = await(harness.sessions().delete(
                new SessionChange(archived.id(), archived.revision(), Optional.empty()), caller));
        assertEquals(SessionState.DELETED, deleted.state());

        Session restored = await(harness.sessions().restore(
                new SessionChange(deleted.id(), deleted.revision(), Optional.empty()), caller));
        assertEquals(SessionState.ACTIVE, restored.state());

        // List active sessions includes restored session
        Page<Session> listed = await(harness.sessions().list(
                new SessionFilter(Optional.of("app"), Set.of(SessionState.ACTIVE), 50), new Cursor(""), caller));
        assertTrue(listed.items().stream().anyMatch(s -> s.id().equals(restored.id())));

        // Delete again and advance clock past retention -> irreversible purge -> restore returns GONE
        Session deletedAgain = await(harness.sessions().delete(
                new SessionChange(restored.id(), restored.revision(), Optional.empty()), caller));
        clock.advance(retention.plusSeconds(1));
        CallContext afterPurge = defaultCaller("sess_life_purge", clock);
        assertHarnessProblem(
                harness.sessions().restore(
                        new SessionChange(deletedAgain.id(), deletedAgain.revision(), Optional.empty()), afterPurge),
                "GONE");
    }

    /**
     * HA-D05 & HA-T02: verifies checkpoint create, list, inspect, verify, and restore-as-branch
     * without triggering any model or tool invocations.
     */
    @Test
    void createsListsInspectsVerifiesAndRestoresCheckpointAsBranch() {
        CallContext caller = defaultCaller("cp_1", clock);
        Session session = await(harness.sessions().create(
                new SessionSpec("app", "CheckpointTest", Duration.ofHours(1)), caller));
        Head head0 = await(harness.branches().head(session.defaultBranch(), caller));
        Message u1 = await(harness.messages().append(
                new MessageDraft(session.defaultBranch(), Role.USER, List.of(new Part.Text("p1", "hello")), "user"),
                head0, caller));
        Head head1 = await(harness.branches().head(session.defaultBranch(), caller));

        RunId runId = new RunId("run_cp_1");
        checkpointsFixture.registerRunHead(runId, session.defaultBranch(), head1);

        Checkpoint created = await(harness.checkpoints().create(runId, caller));
        assertEquals(runId, created.runId());
        assertEquals(head1, created.head());

        Page<Checkpoint> listed = await(harness.checkpoints().list(runId, new Cursor(""), caller));
        assertEquals(1, listed.items().size());
        assertEquals(created.id(), listed.items().getFirst().id());

        Checkpoint inspected = await(harness.checkpoints().inspect(created.id(), caller));
        assertEquals(created.stateDigest(), inspected.stateDigest());

        Verification verified = await(harness.checkpoints().verify(created.id(), caller));
        assertTrue(verified.valid());
        assertTrue(verified.failures().isEmpty());

        Branch restoredBranch = await(harness.checkpoints().restoreAsBranch(created.id(), head1, caller));
        assertNotEquals(session.defaultBranch(), restoredBranch.id());
        assertEquals(Optional.of(u1.id()), restoredBranch.head().messageId());
        assertEquals(0, driver.driveCalls(), "Restoring a checkpoint must perform zero model sends");
    }

    /** In-memory {@link Checkpoints} fixture delegating branch restoration to {@link Harness#branches()}. */
    private static final class FakeCheckpoints implements Checkpoints {
        private final TestFixtures.MutableClock clock;
        private final AtomicInteger seq = new AtomicInteger(1);
        private final Map<RunId, BranchHeadRef> runHeads = new ConcurrentHashMap<>();
        private final Map<CheckpointId, Checkpoint> stored = new ConcurrentHashMap<>();
        private final AtomicReference<Harness> harnessRef = new AtomicReference<>();

        /**
         * Creates a fake checkpoint service anchored to {@code clock}.
         *
         * @param clock deterministic clock
         */
        private FakeCheckpoints(TestFixtures.MutableClock clock) {
            this.clock = clock;
        }

        /**
         * Binds the owning {@link Harness} so {@link #restoreAsBranch} can fork real branches.
         *
         * @param harness owning harness
         */
        private void bindHarness(Harness harness) {
            this.harnessRef.set(harness);
        }

        /**
         * Associates a test {@link RunId} with its branch and committed {@link Head}.
         *
         * @param runId run identifier
         * @param branchId branch identifier
         * @param head branch head
         */
        private void registerRunHead(RunId runId, BranchId branchId, Head head) {
            runHeads.put(runId, new BranchHeadRef(branchId, head));
        }

        /** {@inheritDoc} */
        @Override
        public CompletionStage<Checkpoint> create(RunId run, CallContext caller) {
            BranchHeadRef ref = runHeads.get(run);
            if (ref == null) {
                return CompletableFuture.failedFuture(
                        new HarnessException(TestFixtures.problem("NOT_FOUND", "Unknown run")));
            }
            CheckpointId id = new CheckpointId("cp_" + seq.getAndIncrement());
            Checkpoint cp = new Checkpoint(
                    id, run, ref.branchId(), ref.head(), new Cursor(""), 1L, "agent-v1",
                    TestFixtures.defaultModelRef(), "inv_1", "sref_1", Set.of(), Optional.empty(),
                    SAMPLE_SHA256_A, Set.of(SAMPLE_SHA256_B), 1, clock.instant());
            stored.put(id, cp);
            return CompletableFuture.completedFuture(cp);
        }

        /** {@inheritDoc} */
        @Override
        public CompletionStage<Page<Checkpoint>> list(RunId run, Cursor cursor, CallContext caller) {
            List<Checkpoint> matched = new ArrayList<>();
            for (Checkpoint cp : stored.values()) {
                if (cp.runId().equals(run)) {
                    matched.add(cp);
                }
            }
            return CompletableFuture.completedFuture(new Page<>(matched, Optional.empty(), 1L));
        }

        /** {@inheritDoc} */
        @Override
        public CompletionStage<Checkpoint> inspect(CheckpointId id, CallContext caller) {
            Checkpoint cp = stored.get(id);
            if (cp == null) {
                return CompletableFuture.failedFuture(
                        new HarnessException(TestFixtures.problem("NOT_FOUND", "Unknown checkpoint")));
            }
            return CompletableFuture.completedFuture(cp);
        }

        /** {@inheritDoc} */
        @Override
        public CompletionStage<Verification> verify(CheckpointId id, CallContext caller) {
            Checkpoint cp = stored.get(id);
            if (cp == null) {
                return CompletableFuture.completedFuture(new Verification(
                        id, false, List.of(TestFixtures.problem("NOT_FOUND", "Missing checkpoint"))));
            }
            return CompletableFuture.completedFuture(new Verification(id, true, List.of()));
        }

        /** {@inheritDoc} */
        @Override
        public CompletionStage<Branch> restoreAsBranch(CheckpointId id, Head head, CallContext caller) {
            Checkpoint cp = stored.get(id);
            if (cp == null || cp.head().messageId().isEmpty()) {
                return CompletableFuture.failedFuture(
                        new HarnessException(TestFixtures.problem("NOT_FOUND", "Missing checkpoint head")));
            }
            return harnessRef.get().branches().fork(cp.head().messageId().orElseThrow(), head, caller);
        }

        /** Immutable pair binding a run's branch and head for checkpoint creation. */
        private record BranchHeadRef(BranchId branchId, Head head) {}
    }
}
