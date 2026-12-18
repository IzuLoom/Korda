package io.github.izuloom.korda.harness.adk.internal.usage;

import io.github.izuloom.korda.harness.AttemptId;
import io.github.izuloom.korda.harness.ModelCallId;
import io.github.izuloom.korda.harness.adk.internal.AdkChecks;
import io.github.izuloom.korda.harness.usage.Coverage;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * Three-ledger reconciliation audit comparing transport-observed sends, adapter-collected attempts,
 * and ledger-projected facts keyed by {@link ModelCallId} and {@link AttemptId} (UA-2 / UA-3).
 *
 * <p>Whenever transport sends exceed observed attempts (e.g. hidden retries) or observed attempts
 * lack terminal confirmation, {@link #effectiveCoverage()} refuses {@link Coverage#COMPLETE}.</p>
 */
public final class CoverageAudit {
    private final Set<AttemptId> transportSends = new LinkedHashSet<>();
    private final Set<AttemptId> observedAttempts = new LinkedHashSet<>();
    private final Set<AttemptId> confirmedAttempts = new LinkedHashSet<>();
    private final Map<ModelCallId, String> blindSpotReasons = new LinkedHashMap<>();

    /** Constructs an empty coverage audit tracker. */
    public CoverageAudit() {}

    /** Records an independently observed physical transport send. */
    public synchronized void noteTransportSend(AttemptId attemptId) {
        transportSends.add(AdkChecks.requireNonNull(attemptId, "attemptId"));
    }

    /** Records an adapter-observed attempt lifecycle entry. */
    public synchronized void noteObservedAttempt(AttemptId attemptId) {
        observedAttempts.add(AdkChecks.requireNonNull(attemptId, "attemptId"));
    }

    /** Records a durably confirmed terminal attempt fact. */
    public synchronized void noteConfirmedAttempt(AttemptId attemptId) {
        confirmedAttempts.add(AdkChecks.requireNonNull(attemptId, "attemptId"));
    }

    /** Records an unattributable blind spot on {@code modelCallId}. */
    public synchronized void noteBlindSpot(ModelCallId modelCallId, String reason) {
        blindSpotReasons.put(
                AdkChecks.requireNonNull(modelCallId, "modelCallId"),
                AdkChecks.requireNonBlank(reason, "reason"));
    }

    /** Returns an immutable snapshot of unconfirmed or unobserved attempt IDs. */
    public synchronized Set<AttemptId> unresolvedAttempts() {
        Set<AttemptId> all = new LinkedHashSet<>(transportSends);
        all.addAll(observedAttempts);
        all.removeAll(confirmedAttempts);
        return Collections.unmodifiableSet(all);
    }

    /** Returns an immutable snapshot of recorded blind spot reasons. */
    public synchronized Map<ModelCallId, String> blindSpots() {
        return Collections.unmodifiableMap(new LinkedHashMap<>(blindSpotReasons));
    }

    /**
     * Evaluates conservative coverage: {@link Coverage#COMPLETE} only when zero blind spots exist
     * and every transport send and observed attempt has a confirmed terminal fact.
     */
    public synchronized Coverage effectiveCoverage() {
        if (transportSends.isEmpty() && observedAttempts.isEmpty()) {
            return blindSpotReasons.isEmpty() ? Coverage.COMPLETE : Coverage.UNKNOWN;
        }
        if (!blindSpotReasons.isEmpty()) {
            return Coverage.PARTIAL;
        }
        if (!unresolvedAttempts().isEmpty()) {
            return Coverage.PARTIAL;
        }
        if (!observedAttempts.containsAll(transportSends)) {
            return Coverage.PARTIAL;
        }
        return Coverage.COMPLETE;
    }
}
