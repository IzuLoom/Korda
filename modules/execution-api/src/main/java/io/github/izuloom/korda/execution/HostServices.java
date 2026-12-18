package io.github.izuloom.korda.execution;

import io.github.izuloom.korda.execution.internal.Validation;
import java.time.Clock;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.LongSupplier;

/**
 * Borrowed host collaborators, clocks, bounded executors, and capacity limits supplied to
 * {@link ExecutionRuntime#open(ExecutionBackend, HostServices)}.
 *
 * <p>The runtime borrows and never closes injected ports, clocks, or executors.
 *
 * @param policy trusted host admission and authorization policy port
 * @param journal durable transactional execution journal
 * @param workspaces workspace lease and writer-slot access port
 * @param artifacts durable artifact collection and export store
 * @param evidence bounded fenced output evidence spool
 * @param resources fenced process/job resource observer
 * @param utc UTC wall clock for durable timestamps
 * @param tickerNanos monotonic nanosecond supplier for deadlines and intervals
 * @param io bounded blocking I/O executor capable of independent pump and control progress
 * @param timers scheduler posting lightweight wakeup tasks only
 * @param queueLimit maximum queued executions ({@code 1..4096})
 * @param slots maximum concurrent active execution slots ({@code 1..256})
 */
public record HostServices(
        AdmissionPolicy policy,
        ExecutionJournal journal,
        WorkspaceAccess workspaces,
        ArtifactStore artifacts,
        EvidenceStore evidence,
        ResourceObserver resources,
        Clock utc,
        LongSupplier tickerNanos,
        Executor io,
        ScheduledExecutorService timers,
        int queueLimit,
        int slots) {
    /**
     * Validates all non-null collaborators and capacity bounds ({@code queueLimit} 1..4096,
     * {@code slots} 1..256).
     *
     * @throws NullPointerException if any collaborator is null
     * @throws IllegalArgumentException if {@code queueLimit} or {@code slots} is out of bounds
     */
    public HostServices {
        Objects.requireNonNull(policy, "policy");
        Objects.requireNonNull(journal, "journal");
        Objects.requireNonNull(workspaces, "workspaces");
        Objects.requireNonNull(artifacts, "artifacts");
        Objects.requireNonNull(evidence, "evidence");
        Objects.requireNonNull(resources, "resources");
        Objects.requireNonNull(utc, "utc");
        Objects.requireNonNull(tickerNanos, "tickerNanos");
        Objects.requireNonNull(io, "io");
        Objects.requireNonNull(timers, "timers");
        if (queueLimit < 1 || queueLimit > Validation.MAX_QUEUE_LIMIT) {
            throw new IllegalArgumentException("queueLimit must be 1..4096");
        }
        if (slots < 1 || slots > Validation.MAX_SLOTS) {
            throw new IllegalArgumentException("slots must be 1..256");
        }
    }

    /**
     * Renders this host services bundle in redacted form.
     *
     * @return {@code "HostServices[redacted]"}
     */
    @Override
    public final String toString() {
        return "HostServices[redacted]";
    }
}
