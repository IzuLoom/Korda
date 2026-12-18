package io.github.izuloom.korda.execution.journal;

import io.github.izuloom.korda.execution.ApprovedPlan;
import io.github.izuloom.korda.execution.CallContext;
import io.github.izuloom.korda.execution.Changed;
import io.github.izuloom.korda.execution.Channel;
import io.github.izuloom.korda.execution.ChannelEnd;
import io.github.izuloom.korda.execution.Cleanup;
import io.github.izuloom.korda.execution.Command;
import io.github.izuloom.korda.execution.Cursor;
import io.github.izuloom.korda.execution.ExecutionDigests;
import io.github.izuloom.korda.execution.ExecutionEvent;
import io.github.izuloom.korda.execution.ExecutionId;
import io.github.izuloom.korda.execution.ExecutionMode;
import io.github.izuloom.korda.execution.ExecutionReceipt;
import io.github.izuloom.korda.execution.ExecutionSnapshot;
import io.github.izuloom.korda.execution.ExecutionSpec;
import io.github.izuloom.korda.execution.InputMode;
import io.github.izuloom.korda.execution.Observation;
import io.github.izuloom.korda.execution.Outcome;
import io.github.izuloom.korda.execution.OutputPolicy;
import io.github.izuloom.korda.execution.Overflow;
import io.github.izuloom.korda.execution.Phase;
import io.github.izuloom.korda.execution.PlanDecision;
import io.github.izuloom.korda.execution.ProcessView;
import io.github.izuloom.korda.execution.Recorded;
import io.github.izuloom.korda.execution.ResourceRequest;
import io.github.izuloom.korda.execution.RuntimeRow;
import io.github.izuloom.korda.execution.ToolRef;
import io.github.izuloom.korda.execution.internal.Validation;
import io.github.izuloom.korda.workspace.Area;
import io.github.izuloom.korda.workspace.FileRef;
import io.github.izuloom.korda.workspace.TargetRef;
import io.github.izuloom.korda.workspace.WorkspaceRef;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;

/**
 * Child-process crash-cut helper launched by {@code RecoveryTest} and {@code ReceiptTest} to
 * terminate abruptly via {@link Runtime#halt(int)} immediately after specified durability
 * boundaries (XA-E and XA-M).
 */
public final class CrashCutHelper {
    private static final String POLICY_DIGEST = "1".repeat(64);
    private static final String EVIDENCE_DIGEST = "3".repeat(64);

    /** Prevents instantiation. */
    private CrashCutHelper() {}

    /**
     * Executes up to the named crash boundary against the durable journal directory in
     * {@code args[0]} and exits abruptly with {@link Runtime#halt(int)} (code 99).
     *
     * @param args {@code [storeDir, cutPoint, epochMillis]}
     * @throws Exception if setup fails before the intended halt
     */
    public static void main(String[] args) throws Exception {
        Path storeDir = Path.of(args[0]);
        String cut = args[1];
        long epochMs = Long.parseLong(args[2]);
        Instant now = Instant.ofEpochMilli(epochMs);
        TestClock clock = new TestClock(now);
        TargetRef target = new TargetRef("pc-2", "worker", "i-4");
        WorkspaceRef ws = new WorkspaceRef(target, "w-8", 12L);

        DurableFileJournal journal = new DurableFileJournal(
                storeDir, target, clock, 8, POLICY_DIGEST, EVIDENCE_DIGEST);

        ExecutionId id = new ExecutionId("e9");
        ExecutionSpec spec = new ExecutionSpec(
                id,
                ws,
                new Command(
                        new ToolRef("echo", "2".repeat(64)),
                        List.of("hi"),
                        new FileRef(ws, Area.WORKSPACE, List.of()),
                        Map.of(),
                        InputMode.CLOSED,
                        Optional.empty()),
                Map.of(),
                new ResourceRequest(
                        Optional.empty(), Optional.empty(), Optional.empty(),
                        Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()),
                new OutputPolicy(1024L, Overflow.GAP),
                List.of(),
                ExecutionMode.SANDBOX_REQUIRED,
                Duration.ofSeconds(60),
                Duration.ofMinutes(5));
        CallContext ctx = new CallContext(
                "alice",
                Set.of("exec:plan", "exec:submit", "exec:read", "exec:raw"),
                "tr-crash",
                "rq-crash",
                now.plusSeconds(300),
                "idem-crash");

        if ("defer".equals(cut)) {
            journal.defer(args[3], Long.parseLong(args[4]), Long.parseLong(args[5]), Duration.ofMillis(Long.parseLong(args[6])));
            Runtime.getRuntime().halt(99);
        }

        PlanDecision decision = journal.evaluate(spec, ctx);
        ApprovedPlan approved = journal.approve(decision.planId(), ctx).toCompletableFuture().join();
        journal.reserve(spec, approved, ctx);
        if ("after-reserve".equals(cut) || "tx-before-commit".equals(cut)) {
            Runtime.getRuntime().halt(99);
        }

        RuntimeRow claimed = journal.claim(id, 1L, "child-owner", now.plusSeconds(30)).orElseThrow();
        RuntimeRow starting = new RuntimeRow(
                new ExecutionSnapshot(id, 2L, Phase.STARTING, Observation.OBSERVED, Optional.empty(), new Cursor(""), Optional.empty()),
                claimed.spec(),
                claimed.grant(),
                claimed.owner(),
                claimed.epoch(),
                claimed.leaseUntil(),
                claimed.queuedAt(),
                Optional.empty(),
                claimed.jobDeadline(),
                Optional.empty(),
                Optional.empty(),
                Optional.empty());
        journal.commit(1L, starting, List.of(new ExecutionEvent(
                1, id, 2L, "ev-start", now, "tr-crash", Optional.empty(), new Cursor(""), new Changed(Phase.STARTING))));
        if ("after-intent".equals(cut) || "after-os-before-identity".equals(cut)) {
            Runtime.getRuntime().halt(99);
        }

        ProcessView pv = new ProcessView(
                "proc-e9", Optional.empty(), now, OptionalLong.of(1234L), true, OptionalInt.empty(), OptionalInt.empty());
        RuntimeRow running = new RuntimeRow(
                new ExecutionSnapshot(id, 3L, Phase.RUNNING, Observation.OBSERVED, Optional.of(pv), new Cursor(""), Optional.empty()),
                starting.spec(),
                starting.grant(),
                starting.owner(),
                starting.epoch(),
                starting.leaseUntil(),
                starting.queuedAt(),
                Optional.of(now),
                starting.jobDeadline(),
                Optional.empty(),
                Optional.empty(),
                Optional.of("proc-e9"));
        if ("after-identity-before-publish".equals(cut)) {
            // Crash after identity exists in memory, before RUNNING is committed.
            Runtime.getRuntime().halt(99);
        }
        journal.commit(2L, running, List.of(new ExecutionEvent(
                1, id, 3L, "ev-run", now, "tr-crash", Optional.empty(), new Cursor(""), new Changed(Phase.RUNNING))));
        if ("after-exit-before-terminal".equals(cut)) {
            Runtime.getRuntime().halt(99);
        }

        ChannelEnd empty = new ChannelEnd(0L, 0L, false, true, Validation.EMPTY_SHA256, Validation.EMPTY_SHA256);
        ExecutionReceipt receipt = new ExecutionReceipt(
                "rcpt-e9",
                1L,
                id,
                ExecutionDigests.spec(spec),
                ws,
                POLICY_DIGEST,
                Optional.of(now),
                now.plusSeconds(1),
                Outcome.SUCCEEDED,
                OptionalInt.of(0),
                OptionalInt.empty(),
                Map.of(Channel.STDOUT, empty, Channel.STDERR, empty),
                List.of(),
                List.of(),
                Cleanup.CLEAN,
                Optional.empty(),
                EVIDENCE_DIGEST);
        RuntimeRow recorded = new RuntimeRow(
                new ExecutionSnapshot(id, 4L, Phase.RECORDED, Observation.OBSERVED, Optional.of(pv), new Cursor(""), Optional.of(receipt)),
                running.spec(),
                running.grant(),
                running.owner(),
                running.epoch(),
                running.leaseUntil(),
                running.queuedAt(),
                running.startedAt(),
                running.jobDeadline(),
                Optional.empty(),
                Optional.empty(),
                running.creationFingerprint());
        journal.commit(3L, recorded, List.of(
                new ExecutionEvent(1, id, 4L, "ev-rec-p", now.plusSeconds(1), "tr-crash", Optional.empty(), new Cursor(""), new Changed(Phase.RECORDED)),
                new ExecutionEvent(1, id, 5L, "ev-rec", now.plusSeconds(1), "tr-crash", Optional.empty(), new Cursor(""), new Recorded(receipt))));
        if ("after-outbox-before-ack".equals(cut) || "tx-after-commit".equals(cut)) {
            Runtime.getRuntime().halt(99);
        }
    }
}
