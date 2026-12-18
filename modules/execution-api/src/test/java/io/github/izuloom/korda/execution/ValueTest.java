package io.github.izuloom.korda.execution;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.execution.internal.SampleAccumulator;
import io.github.izuloom.korda.execution.internal.Validation;
import io.github.izuloom.korda.execution.journal.TestFixtures;
import io.github.izuloom.korda.workspace.Area;
import io.github.izuloom.korda.workspace.BlobRef;
import io.github.izuloom.korda.workspace.FileRef;
import io.github.izuloom.korda.workspace.TargetRef;
import io.github.izuloom.korda.workspace.WorkspaceRef;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Exhaustive contract tests for all public enums, records, validation bounds, defensive copies,
 * content-based binary equality, and redacted string rendering (XA-A, XA-L, XA-P).
 */
class ValueTest {
    private static final Instant NOW = Instant.ofEpochMilli(1_700_000_000_000L);

    /** Verifies every enum constant and {@code valueOf} across all ten public enums. */
    @Test
    void allEnumsExposeExactConstants() {
        assertEquals(2, ExecutionMode.values().length);
        assertEquals(ExecutionMode.SANDBOX_REQUIRED, ExecutionMode.valueOf("SANDBOX_REQUIRED"));
        assertEquals(2, Channel.values().length);
        assertEquals(Channel.STDERR, Channel.valueOf("STDERR"));
        assertEquals(2, InputMode.values().length);
        assertEquals(InputMode.STREAM, InputMode.valueOf("STREAM"));
        assertEquals(2, Overflow.values().length);
        assertEquals(Overflow.TERMINATE, Overflow.valueOf("TERMINATE"));
        assertEquals(8, Phase.values().length);
        assertEquals(Phase.RECORDED, Phase.valueOf("RECORDED"));
        assertEquals(4, Observation.values().length);
        assertEquals(Observation.UNKNOWN, Observation.valueOf("UNKNOWN"));
        assertEquals(4, Outcome.values().length);
        assertEquals(Outcome.TIMED_OUT, Outcome.valueOf("TIMED_OUT"));
        assertEquals(2, Cleanup.values().length);
        assertEquals(Cleanup.CLEANUP_PENDING, Cleanup.valueOf("CLEANUP_PENDING"));
        assertEquals(5, Cancellation.values().length);
        assertEquals(Cancellation.ALREADY_FINISHED, Cancellation.valueOf("ALREADY_FINISHED"));
        assertEquals(2, Direction.values().length);
        assertEquals(Direction.DOWNLOAD, Direction.valueOf("DOWNLOAD"));
    }

    /** Verifies CallContext, ExecutionId, Cursor, ToolRef, Bound, and Problem invariants and redaction. */
    @Test
    void identityContextAndProblemValidation() {
        Set<String> mutableScopes = new HashSet<>(Set.of("s1"));
        CallContext ctx = new CallContext("alice", mutableScopes, "tr-1", "rq-1", NOW, "k-1");
        mutableScopes.add("s2");
        assertEquals(Set.of("s1"), ctx.scopes());
        assertEquals("CallContext[redacted]", ctx.toString());
        assertThrows(IllegalArgumentException.class, () -> new CallContext("a\nb", Set.of(), "tr", "rq", NOW, "k"));
        assertThrows(IllegalArgumentException.class, () -> new CallContext("a", Set.of(), "tr", "rq", NOW.plusNanos(1), "k"));

        ExecutionId id = new ExecutionId("e9");
        assertEquals("ExecutionId[redacted]", id.toString());
        assertThrows(IllegalArgumentException.class, () -> new ExecutionId("bad/id"));

        Cursor empty = new Cursor("");
        assertEquals("Cursor[redacted]", empty.toString());
        assertThrows(IllegalArgumentException.class, () -> new Cursor("padded=="));
        assertThrows(IllegalArgumentException.class, () -> new Cursor("a".repeat(513)));

        ToolRef tool = new ToolRef("echo", "2".repeat(64));
        assertEquals("ToolRef[redacted]", tool.toString());
        assertThrows(IllegalArgumentException.class, () -> new ToolRef("/bin/echo", "2".repeat(64)));
        assertThrows(IllegalArgumentException.class, () -> new ToolRef("echo", "2".repeat(63)));

        Bound bound = new Bound("deny", true);
        assertEquals("Bound[redacted]", bound.toString());
        assertThrows(IllegalArgumentException.class, () -> new Bound("", true));

        Problem prob = new Problem("BUSY", "try later", true, Optional.of(Duration.ofSeconds(1)), "tr-1", Map.of("k", "v"));
        assertEquals("Problem[redacted]", prob.toString());
    }

    /** Verifies ResourceRequest, OutputPolicy, ArtifactSpec, Command, and ExecutionSpec negative bounds (XA-A). */
    @Test
    void commandResourcesArtifactsAndSpecValidation() {
        ResourceRequest validReq = new ResourceRequest(
                Optional.of(new Bound("50000/100000", true)),
                Optional.of(new Bound("67108864", true)),
                Optional.of(new Bound("gpu0", false)),
                Optional.of(new Bound("16", true)),
                Optional.of(new Bound("4194304", false)),
                Optional.of(new Bound("profile/" + "a".repeat(64), true)),
                Optional.of(new Bound("1048576", false)));
        assertEquals("ResourceRequest[redacted]", validReq.toString());

        // Reject invalid CPU period, zero/leading-zero quota, and mutable network alias.
        assertThrows(IllegalArgumentException.class, () -> new ResourceRequest(
                Optional.of(new Bound("500/999", true)), Optional.empty(), Optional.empty(),
                Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()));
        assertThrows(IllegalArgumentException.class, () -> new ResourceRequest(
                Optional.empty(), Optional.of(new Bound("0", true)), Optional.empty(),
                Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()));
        assertThrows(IllegalArgumentException.class, () -> new ResourceRequest(
                Optional.empty(), Optional.empty(), Optional.empty(),
                Optional.empty(), Optional.empty(), Optional.of(new Bound("profile/default", true)), Optional.empty()));

        // Reject embedded NUL, 1025 arguments, environment alias, and duplicate destination.
        FileRef cwd = new FileRef(TestFixtures.WORKSPACE, Area.WORKSPACE, List.of());
        ToolRef tool = new ToolRef("echo", TestFixtures.TOOL_DIGEST);
        assertThrows(IllegalArgumentException.class, () -> new Command(
                tool, List.of("a\u0000b"), cwd, Map.of(), InputMode.CLOSED, Optional.empty()));

        List<String> tooManyArgs = new ArrayList<>();
        for (int i = 0; i < 1025; i++) {
            tooManyArgs.add("x");
        }
        assertThrows(IllegalArgumentException.class, () -> new Command(
                tool, tooManyArgs, cwd, Map.of(), InputMode.CLOSED, Optional.empty()));

        Map<String, String> aliasEnv = new HashMap<>();
        aliasEnv.put("FOO", "v1");
        aliasEnv.put("foo", "v2");
        assertThrows(IllegalArgumentException.class, () -> new Command(
                tool, List.of(), cwd, aliasEnv, InputMode.CLOSED, Optional.empty()));

        // Reject second binding to the same logical destination (case-folded collision & duplicate artifact source).
        Map<FileRef, BlobRef> collidingInputs = new HashMap<>();
        BlobRef blob = new BlobRef("sha256", TestFixtures.ABC_SHA256, 3L);
        collidingInputs.put(new FileRef(TestFixtures.WORKSPACE, Area.WORKSPACE, List.of("a.txt")), blob);
        collidingInputs.put(new FileRef(TestFixtures.WORKSPACE, Area.WORKSPACE, List.of("A.txt")), blob);
        Command validCmd = new Command(tool, List.of("ok"), cwd, Map.of(), InputMode.CLOSED, Optional.empty());
        assertThrows(IllegalArgumentException.class, () -> new ExecutionSpec(
                TestFixtures.EXEC_E9,
                TestFixtures.WORKSPACE,
                validCmd,
                collidingInputs,
                TestFixtures.EMPTY_RESOURCES,
                new OutputPolicy(1024L, Overflow.GAP),
                List.of(),
                ExecutionMode.SANDBOX_REQUIRED,
                Duration.ofSeconds(30),
                Duration.ofMinutes(5)));

        // Reject artifact outside ARTIFACTS, invalid media type, zero maxBytes, and mismatched workspace generation.
        assertThrows(IllegalArgumentException.class, () -> new ArtifactSpec(
                "r", new FileRef(TestFixtures.WORKSPACE, Area.WORKSPACE, List.of("a.xml")), "application/xml", 10L, true));
        assertThrows(IllegalArgumentException.class, () -> new ArtifactSpec(
                "r", new FileRef(TestFixtures.WORKSPACE, Area.ARTIFACTS, List.of("a.xml")), "text/plain; charset=utf-8", 10L, true));
        assertThrows(IllegalArgumentException.class, () -> new ArtifactSpec(
                "r", new FileRef(TestFixtures.WORKSPACE, Area.ARTIFACTS, List.of("a.xml")), "application/xml", 0L, true));
        assertThrows(IllegalArgumentException.class, () -> new OutputPolicy(0L, Overflow.GAP));

        WorkspaceRef otherGen = new WorkspaceRef(TestFixtures.TARGET, "w-8", 13L);
        assertThrows(IllegalArgumentException.class, () -> new ExecutionSpec(
                TestFixtures.EXEC_E9,
                otherGen,
                validCmd,
                Map.of(),
                TestFixtures.EMPTY_RESOURCES,
                new OutputPolicy(1024L, Overflow.GAP),
                List.of(),
                ExecutionMode.SANDBOX_REQUIRED,
                Duration.ofSeconds(30),
                Duration.ofMinutes(5)));
    }

    /** Verifies defensive byte-array copying and content-based equals/hashCode on InputChunk and OutputChunk. */
    @Test
    void binaryChunksCopyDefensivelyAndCompareByContent() {
        byte[] src = new byte[] {1, 2, 3};
        InputChunk c1 = new InputChunk(1L, src);
        src[0] = 9;
        assertArrayEquals(new byte[] {1, 2, 3}, c1.bytes());
        byte[] returned = c1.bytes();
        returned[1] = 8;
        assertArrayEquals(new byte[] {1, 2, 3}, c1.bytes());

        InputChunk c2 = new InputChunk(1L, new byte[] {1, 2, 3});
        assertEquals(c1, c2);
        assertEquals(c1.hashCode(), c2.hashCode());
        assertEquals("InputChunk[redacted]", c1.toString());
        assertThrows(IllegalArgumentException.class, () -> new InputChunk(0L, new byte[] {1}));
        assertThrows(IllegalArgumentException.class, () -> new InputChunk(1L, new byte[0]));
        assertThrows(IllegalArgumentException.class, () -> new InputChunk(1L, new byte[65_537]));

        byte[] outSrc = new byte[] {4, 5};
        OutputChunk o1 = new OutputChunk(Channel.STDOUT, 0L, outSrc, false, false);
        outSrc[0] = 7;
        assertArrayEquals(new byte[] {4, 5}, o1.bytes());
        OutputChunk o2 = new OutputChunk(Channel.STDOUT, 0L, new byte[] {4, 5}, false, false);
        assertEquals(o1, o2);
        assertEquals(o1.hashCode(), o2.hashCode());
        assertEquals("OutputChunk[redacted]", o1.toString());
        assertNotEquals(o1, new OutputChunk(Channel.STDERR, 0L, new byte[] {4, 5}, false, false));
    }

    /** Verifies lifecycle, event, paging, recovery, and transfer record invariants and redaction. */
    @Test
    void lifecycleEventRecoveryAndTransferRecordsValidateInvariants() {
        PlanDecision pd = new PlanDecision(
                "pl-1", "a".repeat(64), TestFixtures.WORKSPACE, TestFixtures.POLICY_DIGEST,
                TestFixtures.EVIDENCE_DIGEST, NOW, Optional.empty());
        assertEquals("PlanDecision[redacted]", pd.toString());

        ApprovedPlan ap = new ApprovedPlan(
                "pl-1", "a".repeat(64), TestFixtures.WORKSPACE, TestFixtures.POLICY_DIGEST,
                TestFixtures.EVIDENCE_DIGEST, "auth-1", NOW);
        assertEquals("ApprovedPlan[redacted]", ap.toString());

        CancelRequest cr = new CancelRequest("USER_STOP", Duration.ZERO);
        assertEquals("CancelRequest[redacted]", cr.toString());
        assertThrows(IllegalArgumentException.class, () -> new CancelRequest("USER_STOP", Duration.ofMillis(30_001)));

        CancelAck ack = new CancelAck(Cancellation.REGISTERED, 1L);
        assertEquals("CancelAck[redacted]", ack.toString());
        assertThrows(IllegalArgumentException.class, () -> new CancelAck(Cancellation.REGISTERED, 0L));

        ProcessView runningPv = new ProcessView(
                "p1", Optional.empty(), NOW, OptionalLong.of(10L), true, OptionalInt.empty(), OptionalInt.empty());
        assertEquals("ProcessView[redacted]", runningPv.toString());
        assertThrows(IllegalArgumentException.class, () -> new ProcessView(
                "p1", Optional.empty(), NOW, OptionalLong.of(10L), true, OptionalInt.of(0), OptionalInt.empty()));
        assertThrows(IllegalArgumentException.class, () -> new ProcessView(
                "p1", Optional.empty(), NOW, OptionalLong.of(10L), false, OptionalInt.of(0), OptionalInt.of(9)));

        ResourceSample sample = SampleAccumulator.ofObserved(
                "process", NOW, Duration.ofSeconds(1), Map.of("cpuTimeNanos", 0L), "monitor");
        assertEquals("ResourceSample[redacted]", sample.toString());
        assertThrows(IllegalArgumentException.class, () -> new ResourceSample(
                "process", NOW, Duration.ofSeconds(1), Map.of("cpuTimeNanos", 0L), "monitor", Set.of("cpuTimeNanos")));

        ArtifactManifest manifest = new ArtifactManifest(
                "art-1", 1L, TestFixtures.EXEC_E9, "res", "application/xml",
                new BlobRef("sha256", TestFixtures.ABC_SHA256, 3L), "orig", "auth", NOW, true);
        assertEquals("ArtifactManifest[redacted]", manifest.toString());

        ChannelEnd end = new ChannelEnd(10L, 4L, true, true, "a".repeat(64), "b".repeat(64));
        assertEquals("ChannelEnd[redacted]", end.toString());
        assertThrows(IllegalArgumentException.class, () -> new ChannelEnd(10L, 4L, false, true, "a".repeat(64), "b".repeat(64)));

        ExecutionReceipt receipt = new ExecutionReceipt(
                "rcpt-1", 1L, TestFixtures.EXEC_E9, "a".repeat(64), TestFixtures.WORKSPACE,
                TestFixtures.POLICY_DIGEST, Optional.of(NOW), NOW, Outcome.SUCCEEDED,
                OptionalInt.of(0), OptionalInt.empty(), TestFixtures.emptyChannels(),
                List.of(sample), List.of(manifest), Cleanup.CLEAN, Optional.empty(), TestFixtures.EVIDENCE_DIGEST);
        assertEquals("ExecutionReceipt[redacted]", receipt.toString());
        assertThrows(IllegalArgumentException.class, () -> new ExecutionReceipt(
                "rcpt-1", 1L, TestFixtures.EXEC_E9, "a".repeat(64), TestFixtures.WORKSPACE,
                TestFixtures.POLICY_DIGEST, Optional.empty(), NOW, Outcome.FAILED,
                OptionalInt.of(1), OptionalInt.empty(), TestFixtures.emptyChannels(),
                List.of(), List.of(), Cleanup.CLEAN, Optional.empty(), TestFixtures.EVIDENCE_DIGEST));

        ExecutionSnapshot recordedSnap = new ExecutionSnapshot(
                TestFixtures.EXEC_E9, 2L, Phase.RECORDED, Observation.OBSERVED,
                Optional.empty(), new Cursor(""), Optional.of(receipt));
        assertEquals("ExecutionSnapshot[redacted]", recordedSnap.toString());
        assertThrows(IllegalArgumentException.class, () -> new ExecutionSnapshot(
                TestFixtures.EXEC_E9, 2L, Phase.RECORDED, Observation.OBSERVED,
                Optional.empty(), new Cursor(""), Optional.empty()));

        Reconciliation rec = new Reconciliation(recordedSnap, List.of("CLEANUP_PENDING"));
        assertEquals("Reconciliation[redacted]", rec.toString());

        WriteAck wa = new WriteAck(1L, 3L);
        assertEquals("WriteAck[redacted]", wa.toString());

        // Detail sealed variants and ExecutionEvent.
        List<Detail> details = List.of(
                new Changed(Phase.QUEUED),
                new OutputAvailable(Channel.STDOUT, 0L, 4L),
                new OutputGap(Channel.STDERR, 4L, 10L),
                new Sampled(sample),
                new Published(manifest),
                new Fault(new Problem("UNKNOWN", "UNKNOWN", false, Optional.empty(), "tr", Map.of())),
                new Recorded(receipt));
        long seq = 1L;
        List<ExecutionEvent> events = new ArrayList<>();
        for (Detail d : details) {
            assertTrue(d.toString().endsWith("[redacted]"));
            events.add(new ExecutionEvent(
                    1, TestFixtures.EXEC_E9, seq++, "ev-" + seq, NOW, "corr-1", Optional.empty(), new Cursor(""), d));
        }
        assertEquals("ExecutionEvent[redacted]", events.get(0).toString());

        EventPage page = new EventPage(0L, events, new Cursor(""), false, true);
        assertEquals("EventPage[redacted]", page.toString());
        assertThrows(IllegalArgumentException.class, () -> new EventPage(0L, List.of(), new Cursor(""), true, false));
        assertThrows(IllegalArgumentException.class, () -> new EventPage(0L, events, new Cursor(""), true, true));

        ExitFact ef = new ExitFact(OptionalInt.of(0), OptionalInt.empty(), false, false, NOW);
        assertEquals("ExitFact[redacted]", ef.toString());
        Recovery recovery = new Recovery(Observation.OBSERVED, Optional.empty(), Optional.of(ef), Cleanup.CLEAN);
        assertEquals("Recovery[redacted]", recovery.toString());
        assertThrows(IllegalArgumentException.class, () -> new Recovery(
                Observation.UNKNOWN, Optional.empty(), Optional.of(ef), Cleanup.CLEANUP_PENDING));

        Reservation res = new Reservation(recordedSnap, true);
        assertEquals("Reservation[redacted]", res.toString());

        RuntimeRow row = new RuntimeRow(
                recordedSnap, TestFixtures.xaASpec(List.of("one", "\u4e8c")), ap,
                "owner-1", 1L, NOW.plusSeconds(30), NOW, Optional.of(NOW),
                NOW.plusSeconds(300), Optional.empty(), Optional.empty(), Optional.of("fp-1"));
        assertEquals("RuntimeRow[redacted]", row.toString());

        JournalPage<ExecutionSnapshot> jp = new JournalPage<>(List.of(recordedSnap), Optional.of("tok1"));
        assertEquals("JournalPage[redacted]", jp.toString());
        assertThrows(IllegalArgumentException.class, () -> new JournalPage<>(List.of(), Optional.of("tok1")));

        ReceiptAttempt ra = new ReceiptAttempt(receipt, 0L, NOW);
        assertEquals("ReceiptAttempt[redacted]", ra.toString());

        TransferSpec ts = new TransferSpec(
                TestFixtures.WORKSPACE,
                Direction.UPLOAD,
                new FileRef(TestFixtures.WORKSPACE, Area.WORKSPACE, List.of("f.bin")),
                new BlobRef("sha256", Validation.EMPTY_SHA256, 0L),
                NOW.plusSeconds(60));
        assertEquals("TransferSpec[redacted]", ts.toString());
        TransferState tst = new TransferState("tx-1", Validation.TRANSFER_PART_SIZE, Set.of(), false, NOW.plusSeconds(60));
        assertEquals("TransferState[redacted]", tst.toString());
        TransferRow trow = new TransferRow(ts, tst, 1L, false);
        assertEquals("TransferRow[redacted]", trow.toString());
        assertThrows(IllegalArgumentException.class, () -> new TransferRow(
                ts, new TransferState("tx-1", Validation.TRANSFER_PART_SIZE, Set.of(), true, NOW.plusSeconds(60)), 1L, true));

        // Verify different target is rejected by TransferSpec if workspace mismatches file workspace.
        WorkspaceRef otherWs = new WorkspaceRef(new TargetRef("pc-9", "worker", "i-4"), "w-8", 12L);
        assertThrows(IllegalArgumentException.class, () -> new TransferSpec(
                otherWs, Direction.UPLOAD,
                new FileRef(TestFixtures.WORKSPACE, Area.WORKSPACE, List.of("f.bin")),
                new BlobRef("sha256", Validation.EMPTY_SHA256, 0L),
                NOW.plusSeconds(60)));
    }
}
