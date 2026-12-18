package io.github.izuloom.korda.sandbox;

import java.time.Clock;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;

/**
 * Asynchronous recovery coordinator for expired or abandoned sandbox leases.
 *
 * <p>Borrows caller-owned {@link LeaseJournal}, {@link HostControls}, UTC {@link Clock}, and
 * {@link Executor} without starting any implicit background threads. Startup and periodic sweeps
 * are scheduled externally by the host.
 */
public final class Reaper {

    private static final int MIN_SWEEP_LIMIT = 1;
    private static final int MAX_SWEEP_LIMIT = 256;

    private final LeaseRecovery recovery;
    private final Executor io;

    /**
     * Constructs a {@code Reaper} borrowing the durable journal, host controls, UTC clock, and
     * I/O executor.
     *
     * @param journal durable lease journal
     * @param controls trusted host controls SPI
     * @param clock UTC clock
     * @param io caller-owned executor on which synchronous journal and host control work runs
     * @throws NullPointerException if any argument is null
     */
    public Reaper(LeaseJournal journal, HostControls controls, Clock clock, Executor io) {
        Objects.requireNonNull(journal, "journal");
        Objects.requireNonNull(controls, "controls");
        Objects.requireNonNull(clock, "clock");
        this.io = Objects.requireNonNull(io, "io");
        this.recovery = new LeaseRecovery(journal, controls, clock);
    }

    /**
     * Reconciles a single sandbox reservation by {@code id}, claiming it if due and fenced,
     * verifying termination, emptiness, and revocation, and returning its durable
     * {@link CleanupReceipt}.
     *
     * @param id opaque sandbox lease identifier
     * @return stage completing with the durable {@link CleanupReceipt} or failing with {@link SandboxException}
     * @throws NullPointerException if {@code id} is null
     * @throws IllegalArgumentException if {@code id} is malformed
     */
    public CompletionStage<CleanupReceipt> reconcile(String id) {
        SandboxValidation.requireId(id, "id");
        return CompletableFuture.supplyAsync(() -> recovery.reconcileOne(id), io);
    }

    /**
     * Sweeps up to {@code limit} due reservations in journal order and returns an immutable ordered
     * list of committed {@link CleanupReceipt} records.
     *
     * @param limit maximum due entries to process ({@code 1..256})
     * @return stage completing with immutable ordered receipts or failing with {@link SandboxException}
     * @throws IllegalArgumentException if {@code limit} is outside {@code 1..256}
     */
    public CompletionStage<List<CleanupReceipt>> sweep(int limit) {
        if (limit < MIN_SWEEP_LIMIT || limit > MAX_SWEEP_LIMIT) {
            throw new IllegalArgumentException("sweep limit must be within 1..256");
        }
        return CompletableFuture.supplyAsync(() -> recovery.sweepPage(limit), io);
    }
}
