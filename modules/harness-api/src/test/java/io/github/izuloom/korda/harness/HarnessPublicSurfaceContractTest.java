package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.usage.ContextBudget;
import io.github.izuloom.korda.harness.usage.ContextComponent;
import io.github.izuloom.korda.harness.usage.Coverage;
import io.github.izuloom.korda.harness.usage.UsageEvent;
import io.github.izuloom.korda.harness.usage.UsageFactId;
import io.github.izuloom.korda.harness.usage.UsageKind;
import io.github.izuloom.korda.harness.usage.UsageScope;
import io.github.izuloom.korda.harness.usage.UsageService;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

import static io.github.izuloom.korda.harness.TestFixtures.BASE_TIME;
import static io.github.izuloom.korda.harness.TestFixtures.EMPTY_OBJECT_SHA256;
import static io.github.izuloom.korda.harness.TestFixtures.SAMPLE_SHA256_A;
import static io.github.izuloom.korda.harness.TestFixtures.SAMPLE_SHA256_B;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contract tests exercising all 141 top-level {@code io.github.izuloom.korda.harness} public types,
 * all enum constants, all 6 {@link Part} subtypes, all 27 {@link RunEvent} subtypes, synchronous
 * null and shape validation, defensive collection copies, redaction in {@code toString()}, and
 * {@link HarnessException}.
 */
class HarnessPublicSurfaceContractTest {

    /** Creates the public-surface contract test suite. */
    HarnessPublicSurfaceContractTest() {}

    /**
     * Exercises all 141 top-level public types in {@code io.github.izuloom.korda.harness} to confirm
     * exact catalog presence, enum constants, record accessors, and interface bindings.
     */
    @Test
    void exercisesAll141TopLevelTypesAndEnums() {
        List<Class<?>> all141 = List.of(
                AgentDriver.class, ApprovalDecision.class, ApprovalId.class, ApprovalMode.class,
                ApprovalRequest.class, Approvals.class, ApprovalState.class, ApprovalView.class,
                ArtifactDraft.class, ArtifactId.class, ArtifactReceipt.class, Artifacts.class,
                ArtifactVersion.class, AttemptId.class, Blob.class, Branch.class,
                BranchDiff.class, BranchId.class, Branches.class, CallContext.class,
                CancelAck.class, CancelRequest.class, Checkpoint.class, CheckpointId.class,
                Checkpoints.class, Citation.class, Commit.class, ContextPolicy.class,
                ContextQuery.class, ContextService.class, ContextSnapshot.class, Cursor.class,
                DecisionKind.class, DecisionReceipt.class, Direction.class, DrainReport.class,
                Durability.class, Effect.class, EnginePorts.class, EventHeader.class,
                GenerationOptions.class, Harness.class, HarnessException.class, HarnessState.class,
                Harnesses.class, Head.class, Hit.class, Lease.class,
                Locator.class, Memories.class, Memory.class, MemoryDraft.class,
                MemoryEdit.class, MemoryId.class, MemoryQuery.class, MemoryScope.class,
                Message.class, MessageDraft.class, MessageEdit.class, MessageId.class,
                Messages.class, MessageStatus.class, ModelCallId.class, ModelCard.class,
                ModelCatalog.class, ModelCheck.class, ModelFeature.class, ModelFilter.class,
                ModelReason.class, ModelRef.class, ModelSelection.class, Mutation.class,
                Page.class, Part.class, Problem.class, PurgeReceipt.class,
                QuerySpec.class, RankingPolicy.class, ReadyReport.class, RegisteredTool.class,
                ResumeDecision.class, ResumeRequest.class, ResumeStatus.class, Retrieval.class,
                RetrievalPage.class, RetrievalPlan.class, Retriever.class, RetryClass.class,
                Role.class, Row.class, RowKey.class, RunChannel.class,
                RunEvent.class, RunHandle.class, RunId.class, RunLimits.class,
                RunRequest.class, Runs.class, RunSnapshot.class, RunState.class,
                RunStore.class, Selector.class, Session.class, SessionChange.class,
                SessionFilter.class, SessionId.class, Sessions.class, SessionSpec.class,
                SessionState.class, SkillBinding.class, Skills.class, SkillSelection.class,
                SkillSummary.class, Snapshot.class, SnapshotId.class, SourceRef.class,
                SpanView.class, StoreScope.class, Support.class, Table.class,
                ToolCall.class, ToolCallId.class, ToolCodec.class, ToolContext.class,
                ToolDefinition.class, ToolGate.class, ToolHandler.class, ToolKey.class,
                ToolPreparation.class, ToolProposal.class, ToolRegistry.class, ToolResult.class,
                ToolStatus.class, ToolSummary.class, ToolTarget.class, TraceLink.class,
                TraceQuery.class, Traces.class, TraceSink.class, Verification.class,
                WorkspaceBinding.class);
        assertEquals(141, Set.copyOf(all141).size(), "Must cover all 141 distinct root public types");

        assertEquals(6, HarnessState.values().length);
        assertEquals(2, Durability.values().length);
        assertEquals(10, RunState.values().length);
        assertEquals(4, ResumeStatus.values().length);
        assertEquals(4, SessionState.values().length);
        assertEquals(5, Role.values().length);
        assertEquals(3, MessageStatus.values().length);
        assertEquals(9, ModelFeature.values().length);
        assertEquals(3, Support.values().length);
        assertEquals(8, ModelReason.values().length);
        assertEquals(2, Direction.values().length);
        assertEquals(3, Effect.values().length);
        assertEquals(3, ApprovalMode.values().length);
        assertEquals(5, ToolStatus.values().length);
        assertEquals(3, RetryClass.values().length);
        assertEquals(3, DecisionKind.values().length);
        assertEquals(6, ApprovalState.values().length);
        assertEquals(11, Table.values().length);

        for (HarnessState v : HarnessState.values()) {
            assertEquals(v, HarnessState.valueOf(v.name()));
        }
        for (RunState v : RunState.values()) {
            assertEquals(v, RunState.valueOf(v.name()));
        }
        for (Table v : Table.values()) {
            assertEquals(v, Table.valueOf(v.name()));
        }
    }

    /**
     * Instantiates all domain identifiers, value records, all 6 {@link Part} subtypes, and all 27
     * {@link RunEvent} subtypes and verifies their accessors.
     */
    @Test
    void constructsAllValueRecordsPartsAndRunEvents() {
        SessionId sid = new SessionId("sess_1");
        BranchId bid = new BranchId("br_1");
        MessageId mid = new MessageId("msg_1");
        RunId rid = new RunId("run_1");
        ApprovalId aid = new ApprovalId("app_1");
        ToolCallId tcid = new ToolCallId("tc_1");
        ModelCallId mcid = new ModelCallId("mc_1");
        AttemptId attId = new AttemptId("att_1");
        SnapshotId snapId = new SnapshotId("snap_1");
        CheckpointId cpId = new CheckpointId("cp_1");
        ArtifactId artId = new ArtifactId("art_1");
        MemoryId memId = new MemoryId("mem_1");
        Cursor emptyCursor = new Cursor("");
        Cursor opaqueCursor = new Cursor("abcDEF0123_-");

        assertEquals("sess_1", sid.value());
        assertEquals("att_1", attId.value());
        assertEquals("", emptyCursor.value());
        assertEquals("abcDEF0123_-", opaqueCursor.value());

        Head head = new Head(Optional.of(mid), 1L);
        ToolTarget target = new ToolTarget("dev-1", "app-1", "inst-1");
        WorkspaceBinding binding = new WorkspaceBinding(target, "ws-1", 2L);
        ToolKey toolKey = new ToolKey("local", "echo", "1");
        ModelRef modelRef = TestFixtures.defaultModelRef();
        GenerationOptions options = TestFixtures.defaultGenerationOptions();
        ModelSelection selection = new ModelSelection(modelRef, options, Set.of(ModelFeature.GENERATE));
        ContextPolicy policy = TestFixtures.defaultContextPolicy();
        RunLimits limits = TestFixtures.defaultRunLimits();
        Blob blob = new Blob("SHA-256", SAMPLE_SHA256_A, 42L);
        SourceRef src = new SourceRef("kb", "doc-1", "v1", SAMPLE_SHA256_A);
        Locator loc = new Locator(OptionalInt.of(1), OptionalInt.of(0), 0L, 5L, SAMPLE_SHA256_B);
        Citation citation = new Citation(src, "chunk-1", loc, SAMPLE_SHA256_A);

        List<Part> parts = List.of(
                new Part.Text("p1", "hello"),
                new Part.Attachment("p2", blob, "text/plain"),
                new Part.Invocation("p3", tcid, toolKey, EMPTY_OBJECT_SHA256),
                new Part.Result("p4", tcid, ToolStatus.SUCCESS, "ok"),
                new Part.Reference("p5", citation),
                new Part.Artifact("p6", artId, 1L));
        assertEquals(6, parts.size());
        for (Part p : parts) {
            assertNotNull(p.id());
        }

        Message msg = new Message(mid, Optional.empty(), bid, Role.USER, parts, MessageStatus.COMMITTED, "user", BASE_TIME, 1L);
        MessageDraft draft = new MessageDraft(bid, Role.USER, parts, "user");
        MessageEdit edit = new MessageEdit(mid, List.of(new Part.Text("p1", "edited")), "typo");
        assertEquals(Role.USER, msg.role());
        assertEquals("user", draft.source());
        assertEquals("typo", edit.reason());

        Problem prob = TestFixtures.problem("CONFLICT", "Version mismatch");
        HarnessException ex = new HarnessException(prob);
        assertSame(prob, ex.problem());
        assertTrue(ex.getMessage().contains("CONFLICT"));

        ReadyReport ready = new ReadyReport(Durability.EPHEMERAL, Set.of("runs"), Map.of(), 1);
        DrainReport drain = new DrainReport(List.of(rid), List.of(), List.of(), List.of(), List.of());
        assertEquals(1, ready.schemaVersion());
        assertEquals(1, drain.closed().size());

        RunRequest runReq = new RunRequest(
                sid, bid, head, mid, "agent-v1", selection, policy, Set.of(toolKey),
                Optional.of(target), Optional.of(binding), limits, BASE_TIME.plusSeconds(60), Optional.of(snapId));
        RunSnapshot snap = new RunSnapshot(
                rid, sid, bid, RunState.COMPLETED, 2L, head, 1L, emptyCursor,
                List.of(), List.of(), 0L, Coverage.COMPLETE, Optional.empty(), Optional.of(mid));
        CancelRequest cancelReq = new CancelRequest("stop", 1L);
        CancelAck cancelAck = new CancelAck(RunState.CANCEL_REQUESTED, 2L, List.of("exec-1"));
        ResumeRequest resumeReq = new ResumeRequest(rid, cpId, 1L);
        ResumeDecision resumeDec = new ResumeDecision(ResumeStatus.RESUME_UNSUPPORTED, 1L, Optional.of("ephemeral"));
        assertEquals("agent-v1", runReq.agentVersion());
        assertEquals("stop", cancelReq.reason());
        assertEquals(RunState.CANCEL_REQUESTED, cancelAck.state());
        assertEquals(cpId, resumeReq.checkpointId());
        assertEquals(ResumeStatus.RESUME_UNSUPPORTED, resumeDec.status());

        SessionSpec sessSpec = new SessionSpec("app", "Title", Duration.ofHours(24));
        Session sess = new Session(sid, "app", "alice", "ns", "Title", 1L, bid, bid, Duration.ofHours(24), SessionState.ACTIVE, BASE_TIME);
        SessionFilter sessFilter = new SessionFilter(Optional.of("app"), Set.of(SessionState.ACTIVE), 50);
        SessionChange sessChange = new SessionChange(sid, 1L, Optional.of("Renamed"));
        Branch branch = new Branch(bid, sid, Optional.empty(), Optional.empty(), head, Optional.of(selection));
        BranchDiff diff = new BranchDiff(Optional.of(mid), List.of(), List.of());
        assertEquals("app", sessSpec.app());
        assertEquals(SessionState.ACTIVE, sess.state());
        assertEquals(50, sessFilter.limit());
        assertEquals("Renamed", sessChange.title().orElseThrow());
        assertEquals(bid, branch.id());
        assertTrue(diff.ancestor().isPresent());

        ModelFilter mFilter = new ModelFilter("us-central1", Set.of(ModelFeature.GENERATE), 10);
        ModelCard mCard = TestFixtures.supportedModelCard(modelRef, OptionalLong.of(8192), OptionalLong.of(2048), OptionalLong.empty(), BASE_TIME);
        assertEquals(10, mFilter.limit());
        assertEquals(ModelReason.AVAILABLE, mCard.check().reason());

        SkillSelection skillSel = new SkillSelection("origin", "math-a", "1", SAMPLE_SHA256_A, 0L);
        SkillSummary skillSum = new SkillSummary(skillSel, "desc", true);
        SkillBinding skillBind = new SkillBinding(skillSel, 1L, 1L);
        assertTrue(skillSum.active());
        assertEquals(1L, skillBind.revision());

        MemoryScope memScope = new MemoryScope("ns", "alice", "default");
        MemoryDraft memDraft = new MemoryDraft(memScope, "secret memory text", "user", "consent-1", BASE_TIME.plusSeconds(3600));
        Memory memory = new Memory(memId, memDraft, 1L, BASE_TIME);
        MemoryQuery memQuery = new MemoryQuery(memScope, "find", emptyCursor, 20);
        MemoryEdit memEdit = new MemoryEdit(memId, 1L, memDraft);
        PurgeReceipt purge = new PurgeReceipt(List.of(memId), List.of(), 2L);
        assertEquals(1L, memory.version());
        assertEquals(20, memQuery.limit());
        assertEquals(memId, memEdit.id());
        assertEquals(2L, purge.revision());

        Hit hit = new Hit("c1", src, loc, Optional.of("hit text"), Optional.empty(), "RRF60", Direction.HIGHER_FIRST, 0.5, SAMPLE_SHA256_A);
        QuerySpec qSpec = new QuerySpec("search query", Set.of(src), Set.of("read"), Map.of("k", "v"), 10, BASE_TIME.plusSeconds(30), true);
        RetrievalPlan rPlan = new RetrievalPlan(qSpec, List.of(src), SAMPLE_SHA256_A, 1L);
        RetrievalPage rPage = new RetrievalPage(List.of(hit), Map.of(), Optional.empty());
        RankingPolicy rPolicy = new RankingPolicy("v1", Optional.empty(), 10);
        assertEquals("c1", hit.chunkId());
        assertEquals(10, rPolicy.topK());
        assertEquals(1, rPage.hits().size());

        ContextQuery ctxQuery = new ContextQuery(
                sid, bid, head, selection, policy, Set.of(toolKey), List.of(skillSel),
                List.of(memId), List.of(hit), List.of(artId), Optional.empty());
        ContextComponent comp = new ContextComponent(
                "history", "m1", TestFixtures.counted(10, BASE_TIME), "text", true, Optional.empty(), "v1", "exact", Optional.empty());
        ContextSnapshot ctxSnap = new ContextSnapshot(
                snapId, ctxQuery, SAMPLE_SHA256_A, List.of(comp), List.of(), 1L, SAMPLE_SHA256_B, BASE_TIME, Optional.<ContextBudget>empty());
        assertEquals(snapId, ctxSnap.id());

        ArtifactDraft artDraft = new ArtifactDraft("log-1", 0L, rid, Optional.of(tcid), "tool", "text/plain", blob, "pol-1", BASE_TIME.plusSeconds(600));
        ArtifactVersion artVer = new ArtifactVersion(artId, 1L, artDraft, BASE_TIME);
        ArtifactReceipt artRec = new ArtifactReceipt(artId, 1L, true, false);
        assertEquals(1L, artVer.version());
        assertTrue(artRec.available());

        ToolCodec<String> codec = new TestFixtures.SimpleJsonCodec();
        ToolDefinition<String, String> toolDef = new ToolDefinition<>(
                toolKey, "echo", codec, codec, Effect.READ, Set.of(target), ApprovalMode.NEVER, Duration.ofSeconds(10), 4096, true);
        ToolSummary toolSum = new ToolSummary(toolKey, "echo", codec.schemaJson(), codec.schemaJson(), Effect.READ, ApprovalMode.NEVER);
        ToolCall<String> toolCall = new ToolCall<>(
                tcid, rid, mcid, Optional.of("pc_1"), toolKey, "{}", EMPTY_OBJECT_SHA256,
                Optional.of(target), Optional.of(binding), "AAECAwQFBgcICQoLDA0ODw", BASE_TIME.plusSeconds(60));
        ToolResult<String> toolRes = new ToolResult<>(
                ToolStatus.SUCCESS, Optional.of("{}"), "safe result", List.of(artId), List.of(citation),
                Map.of("ms", 12L), Optional.of("rcpt_1"), false, RetryClass.SAFE_READ);
        ToolProposal proposal = new ToolProposal(
                "prop_1", SAMPLE_SHA256_A, SAMPLE_SHA256_B, Set.of(SAMPLE_SHA256_A),
                Map.of("bytes", 1024L), BASE_TIME.plusSeconds(60), "safe diff");
        ToolHandler<String, String> handler = (call, ctx) -> CompletableFuture.completedFuture(toolRes);
        RegisteredTool<String, String> regTool = new RegisteredTool<>(toolDef, Optional.empty(), handler);
        ApprovalRequest appReq = new ApprovalRequest(
                aid, rid, tcid, toolKey, Effect.WRITE, EMPTY_OBJECT_SHA256, Set.of(SAMPLE_SHA256_A),
                SAMPLE_SHA256_A, SAMPLE_SHA256_B, Optional.of(target), Optional.of(binding),
                Set.of("write"), Map.of("bytes", 1024L), BASE_TIME.plusSeconds(60), "diff");
        ApprovalDecision appDec = new ApprovalDecision(aid, 0L, DecisionKind.ALLOW_ONCE, SAMPLE_SHA256_A, 1, BASE_TIME.plusSeconds(60));
        ApprovalView appView = new ApprovalView(appReq, ApprovalState.PENDING, 0L, 1);
        DecisionReceipt decRec = new DecisionReceipt(aid, 1L, ApprovalState.ALLOWED, SAMPLE_SHA256_B, BASE_TIME);
        ToolGate gate = new ToolGate(tcid, Optional.of(appView), Optional.empty());
        assertEquals(toolKey, toolSum.key());
        assertEquals(toolKey, regTool.definition().key());
        assertEquals("prop_1", proposal.ref());
        assertEquals(DecisionKind.ALLOW_ONCE, appDec.decision());
        assertEquals(tcid, gate.id());

        StoreScope storeScope = new StoreScope("ns", "alice", "app");
        RowKey rowKey = new RowKey(Table.RUN, "run_1");
        Row row = new Row(rowKey, 1L, 1, Optional.of("{}"));
        Lease lease = new Lease(rid, "owner-1", 1L, BASE_TIME.plusSeconds(30));
        Mutation mutation = new Mutation("mut_1", SAMPLE_SHA256_A, Map.of(rowKey, 0L), Optional.of(lease), List.of(row), List.of());
        Commit commit = new Commit(1L, Map.of(rowKey, 1L), BASE_TIME);
        Selector selector = new Selector(Table.RUN, "run_", Optional.empty(), 0L, 50);
        Snapshot snapshot = new Snapshot(1L, List.of(row), Optional.empty(), BASE_TIME);
        Checkpoint checkpoint = new Checkpoint(
                cpId, rid, bid, head, emptyCursor, 1L, "agent-v1", modelRef, "inv_1", "sref_1",
                Set.of(tcid), Optional.of(binding), SAMPLE_SHA256_A, Set.of(SAMPLE_SHA256_B), 1, BASE_TIME);
        Verification verification = new Verification(cpId, true, List.of());
        TraceQuery traceQuery = new TraceQuery(sid, Optional.of(rid), BASE_TIME, BASE_TIME.plusSeconds(60));
        TraceLink traceLink = new TraceLink(sid, rid, Optional.of(mcid), Optional.of(tcid), Optional.of("exec_1"));
        SpanView spanView = new SpanView("span_1", "run", traceLink, BASE_TIME, Optional.of(BASE_TIME.plusMillis(5)), Optional.of("OK"), Map.of("ms", 5L));
        assertEquals("app", storeScope.app());
        assertEquals("mut_1", mutation.mutationId());
        assertEquals(1L, commit.watermark());
        assertEquals(50, selector.limit());
        assertEquals(1, snapshot.rows().size());
        assertTrue(verification.valid());
        assertEquals("span_1", spanView.spanId());
        assertEquals(sid, traceQuery.sessionId());
        assertEquals(cpId, checkpoint.id());

        EventHeader hdr = TestFixtures.eventHeader(rid, 1L, "ev_1", BASE_TIME);
        UsageEvent usageEv = new UsageEvent(
                UsageKind.CONFIRMED, "ue_1", new UsageScope(sid, Optional.of(rid), Optional.of(mcid), "ns"),
                1L, emptyCursor, new UsageFactId(SAMPLE_SHA256_A), 1L, Map.of("providerTotal", 10L), Coverage.COMPLETE, BASE_TIME);

        List<RunEvent> all27Events = List.of(
                new RunEvent.RunAccepted(hdr, sid, bid, 1L),
                new RunEvent.RunStateChanged(hdr, RunState.ACCEPTED, RunState.RUNNING, 2L),
                new RunEvent.RunSuspended(hdr, cpId, "paused"),
                new RunEvent.RunFinished(hdr, snap),
                new RunEvent.MessageStarted(hdr, mid, 1L),
                new RunEvent.TextDelta(hdr, mid, "p1", 0L, 1L, "A"),
                new RunEvent.PartReplaced(hdr, mid, parts.getFirst(), 2L),
                new RunEvent.MessageCommitted(hdr, msg),
                new RunEvent.ContextPrepared(hdr, snapId, SAMPLE_SHA256_A),
                new RunEvent.ContextCompacted(hdr, snapId, snapId, mcid),
                new RunEvent.RetrievalCompleted(hdr, List.of(citation), Map.of()),
                new RunEvent.ModelCallStarted(hdr, mcid, "agent-1", modelRef),
                new RunEvent.UsageEstimated(hdr, usageEv),
                new RunEvent.UsageConfirmed(hdr, usageEv),
                new RunEvent.UsageCorrected(hdr, usageEv),
                new RunEvent.ToolRequested(hdr, tcid, toolKey, EMPTY_OBJECT_SHA256),
                new RunEvent.ApprovalPending(hdr, appView),
                new RunEvent.ApprovalDecided(hdr, decRec),
                new RunEvent.ToolStarted(hdr, tcid, "eff_1"),
                new RunEvent.ToolFinished(hdr, tcid, ToolStatus.SUCCESS, Optional.of("rcpt_1")),
                new RunEvent.ExecutionChanged(hdr, "exec_1", 1L, "RUNNING"),
                new RunEvent.OutputAvailable(hdr, "exec_1", "stdout", 0L, 10L),
                new RunEvent.ArtifactPublished(hdr, artId, 1L),
                new RunEvent.CheckpointSaved(hdr, cpId),
                new RunEvent.RetryScheduled(hdr, "count", 1, BASE_TIME.plusSeconds(5)),
                new RunEvent.StreamGap(hdr, 10L, 20L),
                new RunEvent.FailureReported(hdr, prob));
        assertEquals(27, all27Events.size());
        for (RunEvent ev : all27Events) {
            assertEquals(hdr, ev.header());
        }

        // Verify EnginePorts binds all required and optional service interfaces cleanly.
        TestFixtures.MutableClock clock = new TestFixtures.MutableClock();
        EnginePorts ports = new EnginePorts(
                "app",
                Harnesses.memoryStore(clock, Runnable::run),
                new TestFixtures.FakeModelCatalog(clock),
                nullProxyUsageService(clock),
                Harnesses.registry(),
                Optional.empty(), Optional.empty(), Optional.empty(),
                Optional.empty(), Optional.empty(), Optional.empty(),
                clock,
                Runnable::run);
        assertEquals("app", ports.app());
    }

    /**
     * Validates synchronous null rejection ({@link NullPointerException}), invalid identifier/bound
     * rejection ({@link IllegalArgumentException}), defensive collection copies, and secret redaction
     * in {@code toString()}.
     */
    @Test
    void enforcesNullBoundsDefensiveCopiesAndRedaction() {
        // Null rejection -> NullPointerException
        assertThrows(NullPointerException.class, () -> new SessionId(null));
        assertThrows(NullPointerException.class, () -> new RunId(null));
        assertThrows(NullPointerException.class, () -> new Cursor(null));
        assertThrows(NullPointerException.class, () -> new HarnessException(null));
        assertThrows(NullPointerException.class, () -> Harnesses.memoryStore(null, Runnable::run));
        assertThrows(NullPointerException.class, () -> Harnesses.open(null, new TestFixtures.FakeAgentDriver()));

        // Invalid shapes & bounds -> IllegalArgumentException
        assertThrows(IllegalArgumentException.class, () -> new SessionId(""));
        assertThrows(IllegalArgumentException.class, () -> new SessionId("bad id with spaces!"));
        assertThrows(IllegalArgumentException.class, () -> new SessionId("a".repeat(129)));
        assertThrows(IllegalArgumentException.class, () -> new Cursor("not+valid/base64="));
        assertThrows(IllegalArgumentException.class, () -> new Cursor("a".repeat(513)));
        assertThrows(IllegalArgumentException.class, () -> new Blob("SHA-256", "not-a-sha256", 1L));
        assertThrows(IllegalArgumentException.class, () -> new Blob("SHA-256", SAMPLE_SHA256_A, -1L));
        assertThrows(IllegalArgumentException.class, () -> new RunLimits(0, 1, 1, 1L, Duration.ofSeconds(1)));
        assertThrows(IllegalArgumentException.class, () -> new RunLimits(1, 1, 1, 1L, Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> new SessionFilter(Optional.empty(), Set.of(), 0));
        assertThrows(IllegalArgumentException.class, () -> new SessionFilter(Optional.empty(), Set.of(), 201));
        assertThrows(IllegalArgumentException.class, () -> new QuerySpec("q", Set.of(), Set.of(), Map.of(), 0, BASE_TIME, false));
        assertThrows(IllegalArgumentException.class, () -> new QuerySpec("q", Set.of(), Set.of(), Map.of(), 101, BASE_TIME, false));
        assertThrows(IllegalArgumentException.class, () -> new TraceQuery(new SessionId("s1"), Optional.empty(), BASE_TIME.plusSeconds(10), BASE_TIME));

        // Hit XOR text vs blob
        SourceRef src = new SourceRef("kb", "d1", "v1", SAMPLE_SHA256_A);
        Locator loc = new Locator(OptionalInt.of(1), OptionalInt.of(0), 0L, 4L, SAMPLE_SHA256_B);
        Blob blob = new Blob("SHA-256", SAMPLE_SHA256_A, 10L);
        assertThrows(IllegalArgumentException.class, () -> new Hit("c1", src, loc, Optional.empty(), Optional.empty(), "RRF60", Direction.HIGHER_FIRST, 1.0, SAMPLE_SHA256_A));
        assertThrows(IllegalArgumentException.class, () -> new Hit("c1", src, loc, Optional.of("t"), Optional.of(blob), "RRF60", Direction.HIGHER_FIRST, 1.0, SAMPLE_SHA256_A));
        assertThrows(IllegalArgumentException.class, () -> new Hit("c1", src, loc, Optional.of("t"), Optional.empty(), "RRF60", Direction.HIGHER_FIRST, Double.NaN, SAMPLE_SHA256_A));

        // ToolGate cannot have both approval and completed present
        ToolCallId tcid = new ToolCallId("tc_1");
        ToolKey toolKey = new ToolKey("ns", "t", "1");
        ApprovalRequest appReq = new ApprovalRequest(
                new ApprovalId("a1"), new RunId("r1"), tcid, toolKey, Effect.WRITE, EMPTY_OBJECT_SHA256,
                Set.of(), SAMPLE_SHA256_A, SAMPLE_SHA256_B, Optional.empty(), Optional.empty(),
                Set.of("w"), Map.of(), BASE_TIME.plusSeconds(30), "diff");
        ApprovalView appView = new ApprovalView(appReq, ApprovalState.PENDING, 0L, 1);
        ToolResult<String> toolRes = new ToolResult<>(
                ToolStatus.SUCCESS, Optional.of("{}"), "ok", List.of(), List.of(), Map.of(), Optional.empty(), false, RetryClass.NEVER);
        assertThrows(IllegalArgumentException.class, () -> new ToolGate(tcid, Optional.of(appView), Optional.of(toolRes)));

        // ApprovalDecision uses constraints
        assertThrows(IllegalArgumentException.class, () -> new ApprovalDecision(new ApprovalId("a1"), 0L, DecisionKind.DENY, SAMPLE_SHA256_A, 1, BASE_TIME));
        assertThrows(IllegalArgumentException.class, () -> new ApprovalDecision(new ApprovalId("a1"), 0L, DecisionKind.ALLOW_ONCE, SAMPLE_SHA256_A, 2, BASE_TIME));
        assertThrows(IllegalArgumentException.class, () -> new ApprovalDecision(new ApprovalId("a1"), 0L, DecisionKind.ALLOW_BOUNDED, SAMPLE_SHA256_A, 0, BASE_TIME));

        // ToolDefinition rejects WRITE/EXECUTE with NEVER
        ToolCodec<String> codec = new TestFixtures.SimpleJsonCodec();
        assertThrows(IllegalArgumentException.class, () -> new ToolDefinition<>(
                toolKey, "d", codec, codec, Effect.WRITE, Set.of(), ApprovalMode.NEVER, Duration.ofSeconds(5), 1024, false));
        assertThrows(IllegalArgumentException.class, () -> new ToolDefinition<>(
                toolKey, "d", codec, codec, Effect.EXECUTE, Set.of(), ApprovalMode.NEVER, Duration.ofSeconds(5), 1024, false));

        // Defensive copies prevent external mutation
        Set<String> mutableScopes = new HashSet<>(Set.of("read"));
        CallContext ctx = new CallContext("alice", "ns", mutableScopes, 1L, "req1", "trc1", BASE_TIME.plusSeconds(60), "idem1");
        mutableScopes.add("admin");
        assertEquals(Set.of("read"), ctx.scopes());
        assertThrows(UnsupportedOperationException.class, () -> ctx.scopes().add("admin"));

        List<Part> mutableParts = new ArrayList<>(List.of(new Part.Text("p1", "hi")));
        MessageDraft draft = new MessageDraft(new BranchId("b1"), Role.USER, mutableParts, "user");
        mutableParts.clear();
        assertEquals(1, draft.parts().size());

        Map<String, String> mutableDetails = new HashMap<>(Map.of("k", "v"));
        Problem prob = new Problem("ERR", "safe", false, Optional.empty(), "trc1", mutableDetails);
        mutableDetails.put("k2", "v2");
        assertEquals(Map.of("k", "v"), prob.details());

        // Redaction in toString(): raw user content / secret canaries must never appear
        String canary = "SECRET_CANARY_TOKEN_987654321";
        assertFalse(new Part.Text("p1", canary).toString().contains(canary));
        assertFalse(new Part.Result("p2", tcid, ToolStatus.SUCCESS, canary).toString().contains(canary));
        assertFalse(new RunEvent.TextDelta(
                TestFixtures.eventHeader(new RunId("r1"), 1L, "e1", BASE_TIME),
                new MessageId("m1"), "p1", 0L, 1L, canary).toString().contains(canary));
        assertFalse(new Hit("c1", src, loc, Optional.of(canary), Optional.empty(), "RRF60", Direction.HIGHER_FIRST, 1.0, SAMPLE_SHA256_A)
                .toString().contains(canary));
        assertFalse(new MemoryDraft(new MemoryScope("ns", "alice", "c"), canary, "s", "consent", BASE_TIME.plusSeconds(60))
                .toString().contains(canary));
        assertFalse(new QuerySpec(canary, Set.of(), Set.of(), Map.of(), 5, BASE_TIME.plusSeconds(60), false)
                .toString().contains(canary));
        assertFalse(new ToolResult<>(ToolStatus.SUCCESS, Optional.of("{}"), canary, List.of(), List.of(), Map.of(), Optional.empty(), false, RetryClass.NEVER)
                .toString().contains(canary));
    }

    /**
     * Opens a lightweight ephemeral {@link UsageService} backed by {@link TestFixtures.InMemoryUsageStore}
     * solely to satisfy {@link EnginePorts} construction in surface checks.
     *
     * @param clock test clock
     * @return a live {@link UsageService}
     */
    private static UsageService nullProxyUsageService(TestFixtures.MutableClock clock) {
        return io.github.izuloom.korda.harness.usage.UsageLedgers.open(
                "unit-surface",
                new TestFixtures.InMemoryUsageStore(),
                new TestFixtures.FakeUsageAccess(clock),
                clock,
                Runnable::run).service();
    }
}
