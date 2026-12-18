package io.github.izuloom.korda.execution.internal;

import io.github.izuloom.korda.execution.ExecutionId;
import io.github.izuloom.korda.execution.ExecutionJournal;
import io.github.izuloom.korda.execution.ExecutionSnapshot;
import io.github.izuloom.korda.execution.JournalPage;
import io.github.izuloom.korda.execution.Phase;
import io.github.izuloom.korda.execution.RuntimeRow;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/**
 * Finite-pass paginated recovery loop over {@link ExecutionJournal#pending(Optional, int)} that
 * claims expired or owned rows, dispatches pre-intent {@link Phase#QUEUED} work, reconciles
 * post-intent executions without re-launching, and preserves its sweep continuation across ticks
 * (XA-E / XA-M / XA-R).
 */
public final class RecoveryLoop {
    /** Default page size for pending-job recovery sweeps. */
    public static final int DEFAULT_PAGE_LIMIT = 256;

    /** Periodic recovery sweep interval in milliseconds (100 ms). */
    public static final long SWEEP_INTERVAL_MS = 100L;

    private final ExecutionJournal journal;
    private final String ownerId;
    private final Clock utc;
    private final Executor io;
    private final ScheduledExecutorService timers;
    private final Function<ExecutionId, JobState> actorLookup;
    private final BooleanSupplier isDraining;
    private final AtomicBoolean passRunning = new AtomicBoolean();
    private final AtomicBoolean stopped = new AtomicBoolean();

    private Optional<String> continuation = Optional.empty();
    private volatile ScheduledFuture<?> periodicTask;

    /**
     * Constructs a finite-pass recovery loop for one coordinator instance.
     *
     * @param journal durable execution journal
     * @param ownerId unique host owner identifier
     * @param utc UTC wall clock
     * @param io bounded worker executor
     * @param timers lightweight timer scheduler
     * @param actorLookup resolves or creates the per-execution {@link JobState} actor
     * @param isDraining returns {@code true} once admission is sealed
     */
    public RecoveryLoop(
            ExecutionJournal journal,
            String ownerId,
            Clock utc,
            Executor io,
            ScheduledExecutorService timers,
            Function<ExecutionId, JobState> actorLookup,
            BooleanSupplier isDraining) {
        this.journal = Objects.requireNonNull(journal, "journal");
        this.ownerId = Objects.requireNonNull(ownerId, "ownerId");
        this.utc = Objects.requireNonNull(utc, "utc");
        this.io = Objects.requireNonNull(io, "io");
        this.timers = Objects.requireNonNull(timers, "timers");
        this.actorLookup = Objects.requireNonNull(actorLookup, "actorLookup");
        this.isDraining = Objects.requireNonNull(isDraining, "isDraining");
    }

    /**
     * Runs one complete finite startup pass across all pending rows up to the journal's captured
     * ordinal ceiling, then starts the 100 ms periodic sweep scheduler.
     */
    public void start() {
        runFinitePass(DEFAULT_PAGE_LIMIT);
        periodicTask = timers.scheduleAtFixedRate(
                this::triggerTick,
                SWEEP_INTERVAL_MS,
                SWEEP_INTERVAL_MS,
                TimeUnit.MILLISECONDS);
    }

    /**
     * Stops periodic scheduling without closing borrowed executors.
     */
    public void stop() {
        stopped.set(true);
        ScheduledFuture<?> task = periodicTask;
        if (task != null) {
            task.cancel(false);
            periodicTask = null;
        }
    }

    /**
     * Executes one complete finite recovery pass using pages of size {@code pageLimit} (1..256),
     * visiting every eligible row up to the pass ceiling even if early rows are locked.
     *
     * @param pageLimit page size ({@code 1..256})
     * @return total number of pending snapshots visited across all pages in this pass
     */
    public int runFinitePass(int pageLimit) {
        Validation.requirePageLimit(pageLimit, "pageLimit");
        int visited = 0;
        Optional<String> token = Optional.empty();
        do {
            JournalPage<ExecutionSnapshot> page = journal.pending(token, pageLimit);
            Objects.requireNonNull(page, "journal.pending returned null");
            for (ExecutionSnapshot snap : page.values()) {
                visited++;
                scheduleItemRecovery(snap);
            }
            token = page.next();
        } while (token.isPresent() && !stopped.get());
        return visited;
    }

    /**
     * Advances the active periodic sweep by a single page of size {@code pageLimit}, preserving
     * continuation across invocations so a new pass never starts while the previous pass still has
     * remaining pages.
     *
     * @param pageLimit page size ({@code 1..256})
     * @return number of pending snapshots visited on this page
     */
    public synchronized int pumpPage(int pageLimit) {
        Validation.requirePageLimit(pageLimit, "pageLimit");
        JournalPage<ExecutionSnapshot> page = journal.pending(continuation, pageLimit);
        Objects.requireNonNull(page, "journal.pending returned null");
        continuation = page.next();
        int visited = 0;
        for (ExecutionSnapshot snap : page.values()) {
            visited++;
            scheduleItemRecovery(snap);
        }
        return visited;
    }

    /**
     * Returns whether the active sweep still holds a continuation token.
     *
     * @return {@code true} if more pages remain in the active pass
     */
    public synchronized boolean hasContinuation() {
        return continuation.isPresent();
    }

    /** Triggers one non-overlapping background recovery page on {@code io}. */
    public void triggerTick() {
        if (stopped.get() || !passRunning.compareAndSet(false, true)) {
            return;
        }
        try {
            io.execute(() -> {
                try {
                    pumpPage(DEFAULT_PAGE_LIMIT);
                } catch (Throwable ignored) {
                    // Retry on next 100 ms tick without losing pending obligations
                } finally {
                    passRunning.set(false);
                }
            });
        } catch (Throwable ex) {
            passRunning.set(false);
        }
    }

    /**
     * Posts one pending execution for fenced recheck on {@code io} without blocking the sweep on
     * locked rows or slow cleanup.
     */
    private void scheduleItemRecovery(ExecutionSnapshot snap) {
        ExecutionId id = snap.id();
        io.execute(() -> {
            if (stopped.get()) {
                return;
            }
            try {
                RuntimeRow row = journal.row(id);
                if (row == null) {
                    return;
                }
                JobState actor = actorLookup.apply(id);
                if (row.snapshot().phase() == Phase.QUEUED) {
                    actor.tryDispatchQueued(isDraining.getAsBoolean());
                    return;
                }
                if (actor.isLocallyActive()) {
                    return;
                }
                Instant now = Instant.ofEpochMilli(utc.millis());
                Optional<RuntimeRow> claimed = journal.claim(
                        id,
                        row.snapshot().revision(),
                        ownerId,
                        now.plusMillis(JobState.LEASE_DURATION_MS));
                if (claimed.isEmpty()) {
                    return;
                }
                actor.recoverPostIntent(claimed.get());
            } catch (Throwable ignored) {
                // Individual item failure never stalls remaining pending items
            }
        });
    }
}
