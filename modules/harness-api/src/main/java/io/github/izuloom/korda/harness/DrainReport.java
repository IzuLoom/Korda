package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import java.util.List;

/**
 * Summary returned by {@link Harness#drain(java.time.Duration)} reporting settled runs, remaining
 * in-flight work, and any flush failures encountered within the drain grace period.
 *
 * @param closed immutable list of run identifiers that reached a closed state during drain
 * @param pendingRuns immutable list of run identifiers still active after the grace period
 * @param pendingAttempts immutable list of attempt identifiers still in flight
 * @param pendingExecutions immutable list of non-blank external execution identifiers still settling
 * @param flushErrors immutable list of safe problem reports from flushing events, usage, or receipts
 */
public record DrainReport(
        List<RunId> closed,
        List<RunId> pendingRuns,
        List<AttemptId> pendingAttempts,
        List<String> pendingExecutions,
        List<Problem> flushErrors) {

    /** Defensively copies all report lists and validates execution identifier elements. */
    public DrainReport {
        closed = Validation.copyList(closed, "closed");
        pendingRuns = Validation.copyList(pendingRuns, "pendingRuns");
        pendingAttempts = Validation.copyList(pendingAttempts, "pendingAttempts");
        pendingExecutions = Validation.copyList(pendingExecutions, "pendingExecutions");
        for (String executionId : pendingExecutions) {
            Validation.requireNonBlank(executionId, "pendingExecutions element");
        }
        flushErrors = Validation.copyList(flushErrors, "flushErrors");
    }
}
