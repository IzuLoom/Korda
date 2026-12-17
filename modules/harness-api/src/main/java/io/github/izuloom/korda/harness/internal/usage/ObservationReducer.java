package io.github.izuloom.korda.harness.internal.usage;

import io.github.izuloom.korda.harness.AttemptId;
import io.github.izuloom.korda.harness.Cursor;
import io.github.izuloom.korda.harness.ModelCallId;
import io.github.izuloom.korda.harness.RunId;
import io.github.izuloom.korda.harness.SessionId;
import io.github.izuloom.korda.harness.usage.AttemptUsage;
import io.github.izuloom.korda.harness.usage.CallTimings;
import io.github.izuloom.korda.harness.usage.Count;
import io.github.izuloom.korda.harness.usage.CountState;
import io.github.izuloom.korda.harness.usage.Coverage;
import io.github.izuloom.korda.harness.usage.IngestResult;
import io.github.izuloom.korda.harness.usage.IngestStatus;
import io.github.izuloom.korda.harness.usage.StoreEntry;
import io.github.izuloom.korda.harness.usage.StreamMode;
import io.github.izuloom.korda.harness.usage.TokenVector;
import io.github.izuloom.korda.harness.usage.UsageCorrection;
import io.github.izuloom.korda.harness.usage.UsageEvent;
import io.github.izuloom.korda.harness.usage.UsageFactId;
import io.github.izuloom.korda.harness.usage.UsageKind;
import io.github.izuloom.korda.harness.usage.UsageObservation;
import io.github.izuloom.korda.harness.usage.UsageScope;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * Deterministic reducer for {@link UsageObservation} and {@link UsageCorrection} inputs.
 *
 * <p>Evaluates preflight candidates without mutating state (for optimistic store append) and
 * applies committed {@link StoreEntry} items identically during live writes and recovery replay.</p>
 */
public final class ObservationReducer {
    private static final Cursor EMPTY_CURSOR = new Cursor("");

    /** Prevents instantiation of this static utility class. */
    private ObservationReducer() {
        throw new UnsupportedOperationException("Static utility class");
    }

    /**
     * Preflight outcome for an incoming {@link UsageObservation}.
     *
     * @param duplicateResult non-empty when the observation already exists with matching digest
     * @param entry candidate {@link StoreEntry} to append when not a pre-existing source duplicate
     * @param ingestStatus expected {@link IngestStatus} upon commit
     */
    public record PreparedObservation(
            Optional<IngestResult> duplicateResult,
            Optional<StoreEntry> entry,
            IngestStatus ingestStatus) {}

    /**
     * Preflight outcome for an incoming {@link UsageCorrection}.
     *
     * @param duplicateReceipt non-empty when the correction ID already exists with matching digest
     * @param entry candidate {@link StoreEntry} to append when not a duplicate
     */
    public record PreparedCorrection(
            Optional<io.github.izuloom.korda.harness.usage.CorrectionReceipt> duplicateReceipt,
            Optional<StoreEntry> entry) {}

    /**
     * Validates and prepares a candidate {@link StoreEntry} for {@code obs} against {@code state}
     * without mutating {@code state}.
     *
     * @param partition ledger partition identifier
     * @param state current caught-up ledger state
     * @param obs trusted observation input
     * @return prepared outcome (either immediate duplicate or candidate entry to append)
     */
    public static PreparedObservation prepareObservation(
            String partition,
            UsageLedgerState state,
            UsageObservation obs) {
        String sourceId = UsageCodec.sourceIdFor(obs);
        String sourceDigest = UsageCodec.sourceDigest(obs);

        UsageLedgerState.SourceRecord existingSource = state.sourceIndex().get(sourceId);
        if (existingSource != null) {
            if (existingSource.sourceDigest().equals(sourceDigest)) {
                return new PreparedObservation(
                        Optional.of(new IngestResult(
                                IngestStatus.DUPLICATE,
                                existingSource.factId(),
                                existingSource.revision())),
                        Optional.empty(),
                        IngestStatus.DUPLICATE);
            }
            throw UsageProblems.exception(
                    "OBSERVATION_CONFLICT",
                    "Observation ID reused with a different canonical digest");
        }

        validateScopeAndLineage(partition, state, obs);
        validateSelection(state, obs);

        UsageFactId factId = UsageCodec.factIdFor(partition, obs);
        long nextSeq = nextSeqChecked(state.committedSeq());

        if (obs.attempt().isEmpty()) {
            UsageEvent event = new UsageEvent(
                    UsageKind.COVERAGE_CHANGED,
                    UsageCodec.eventId(partition, factId, nextSeq, UsageKind.COVERAGE_CHANGED),
                    obs.scope(),
                    nextSeq,
                    EMPTY_CURSOR,
                    factId,
                    0L,
                    Map.of(),
                    Coverage.UNKNOWN,
                    obs.observedAt());
            StoreEntry entry = new StoreEntry(
                    nextSeq,
                    sourceId,
                    sourceDigest,
                    factId,
                    0L,
                    Optional.of(obs),
                    Optional.empty(),
                    Optional.of(event));
            return new PreparedObservation(Optional.empty(), Optional.of(entry), IngestStatus.RECORDED);
        }

        AttemptUsage rawAttempt = obs.attempt().get();
        UsageLedgerState.FactRecord existingFact = state.facts().get(factId);
        long currentRev = (existingFact != null) ? existingFact.currentRevision() : 0L;

        if (obs.mode() == StreamMode.DELTA && obs.sourceSeq() < 1L) {
            throw new IllegalArgumentException("DELTA observation requires positive sourceSeq >= 1");
        }

        UsageLedgerState.StreamTracker tracker = (existingFact != null)
                ? existingFact.sources().get(obs.source())
                : null;
        if (tracker != null && tracker.mode() != obs.mode()) {
            UsageEvent event = new UsageEvent(
                    UsageKind.COVERAGE_CHANGED,
                    UsageCodec.eventId(partition, factId, nextSeq, UsageKind.COVERAGE_CHANGED),
                    obs.scope(),
                    nextSeq,
                    EMPTY_CURSOR,
                    factId,
                    currentRev,
                    Map.of(),
                    Coverage.PARTIAL,
                    obs.observedAt());
            StoreEntry entry = new StoreEntry(
                    nextSeq,
                    sourceId,
                    sourceDigest,
                    factId,
                    currentRev,
                    Optional.of(obs),
                    Optional.empty(),
                    Optional.of(event));
            return new PreparedObservation(Optional.empty(), Optional.of(entry), IngestStatus.QUARANTINED);
        }

        ReductionOutcome outcome = evaluatePhysicalObservation(
                partition, factId, nextSeq, existingFact, tracker, obs, rawAttempt);
        StoreEntry entry = new StoreEntry(
                nextSeq,
                sourceId,
                sourceDigest,
                factId,
                outcome.revision(),
                Optional.of(obs),
                Optional.empty(),
                outcome.event());
        return new PreparedObservation(Optional.empty(), Optional.of(entry), outcome.status());
    }

    /**
     * Validates and prepares a candidate {@link StoreEntry} for {@code corr} against {@code state}
     * without mutating {@code state}.
     *
     * @param partition ledger partition identifier
     * @param state current caught-up ledger state
     * @param corr trusted correction input
     * @return prepared outcome (either immediate duplicate receipt or candidate entry to append)
     */
    public static PreparedCorrection prepareCorrection(
            String partition,
            UsageLedgerState state,
            UsageCorrection corr) {
        String sourceId = UsageCodec.sourceIdFor(corr);
        String sourceDigest = UsageCodec.sourceDigest(corr);

        UsageLedgerState.SourceRecord existingSource = state.sourceIndex().get(sourceId);
        if (existingSource != null) {
            if (existingSource.sourceDigest().equals(sourceDigest)) {
                return new PreparedCorrection(
                        Optional.of(new io.github.izuloom.korda.harness.usage.CorrectionReceipt(
                                existingSource.factId(),
                                existingSource.revision(),
                                existingSource.seq())),
                        Optional.empty());
            }
            throw UsageProblems.exception(
                    "REVISION_CONFLICT",
                    "Correction ID reused with a different canonical digest");
        }

        UsageLedgerState.FactRecord fact = state.facts().get(corr.factId());
        if (fact == null || fact.currentRevision() < 1L) {
            throw UsageProblems.exception(
                    "REVISION_CONFLICT",
                    "Correction requires an existing authoritative usage fact");
        }
        long currentRev = fact.currentRevision();
        if (corr.expectedRevision() != currentRev) {
            throw UsageProblems.exception(
                    "REVISION_CONFLICT",
                    "Expected revision does not match current authoritative revision");
        }

        long newRev = nextSeqChecked(currentRev);
        long nextSeq = nextSeqChecked(state.committedSeq());

        AttemptUsage oldAttempt = fact.latestAuthoritative();
        TokenVector newVector = AttemptProjection.normalize(
                corr.replacement(), fact.operation(), corr.correctedAt());
        Coverage newCoverage = AttemptProjection.computeAttemptCoverage(
                fact.operation(), newVector, Coverage.COMPLETE, newRev, true, newVector.discrepancies());

        AttemptProjection.DeltaResult deltaResult = AttemptProjection.computeRevisionDelta(
                oldAttempt.tokenVector(), newVector);
        UsageKind kind = deltaResult.coverageChanged() ? UsageKind.COVERAGE_CHANGED : UsageKind.CORRECTED;
        UsageEvent event = new UsageEvent(
                kind,
                UsageCodec.eventId(partition, corr.factId(), nextSeq, kind),
                fact.scope(),
                nextSeq,
                EMPTY_CURSOR,
                corr.factId(),
                newRev,
                deltaResult.delta(),
                newCoverage,
                corr.correctedAt());

        StoreEntry entry = new StoreEntry(
                nextSeq,
                sourceId,
                sourceDigest,
                corr.factId(),
                newRev,
                Optional.empty(),
                Optional.of(corr),
                Optional.of(event));
        return new PreparedCorrection(Optional.empty(), Optional.of(entry));
    }

    /**
     * Applies one committed {@link StoreEntry} to {@code state} after verifying sequence continuity
     * and canonical source digest integrity.
     *
     * @param partition ledger partition identifier
     * @param state mutable partition state
     * @param entry committed store entry to apply
     */
    public static void applyCommittedEntry(String partition, UsageLedgerState state, StoreEntry entry) {
        long expectedNext = nextSeqChecked(state.committedSeq());
        if (entry.seq() != expectedNext) {
            throw UsageProblems.exception(
                    "STORE_GAP",
                    "Expected committed sequence " + expectedNext + " but observed " + entry.seq());
        }

        if (entry.observation().isPresent()) {
            UsageObservation obs = entry.observation().get();
            String expectedSourceId = UsageCodec.sourceIdFor(obs);
            String computedDigest = UsageCodec.sourceDigest(obs);
            if (!expectedSourceId.equals(entry.sourceId()) || !computedDigest.equals(entry.sourceDigest())) {
                throw UsageProblems.exception(
                        "CORRUPT_STORE",
                        "Stored observation digest or source ID failed verification during replay");
            }
            applyObservationEntry(partition, state, entry, obs);
        } else {
            UsageCorrection corr = entry.correction().orElseThrow();
            String expectedSourceId = UsageCodec.sourceIdFor(corr);
            String computedDigest = UsageCodec.sourceDigest(corr);
            if (!expectedSourceId.equals(entry.sourceId()) || !computedDigest.equals(entry.sourceDigest())) {
                throw UsageProblems.exception(
                        "CORRUPT_STORE",
                        "Stored correction digest or source ID failed verification during replay");
            }
            applyCorrectionEntry(state, entry, corr);
        }

        state.sourceIndex().put(
                entry.sourceId(),
                new UsageLedgerState.SourceRecord(
                        entry.seq(), entry.sourceDigest(), entry.factId(), entry.revision()));
        state.recordEntry(entry.seq(), entry);
    }

    /**
     * Applies a committed observation entry to {@code state}.
     *
     * @param partition partition identifier
     * @param state ledger state
     * @param entry committed entry
     * @param obs observation payload
     */
    private static void applyObservationEntry(
            String partition,
            UsageLedgerState state,
            StoreEntry entry,
            UsageObservation obs) {
        validateScopeAndLineage(partition, state, obs);
        recordLineageAndCall(state, obs);

        UsageFactId factId = entry.factId();
        if (obs.attempt().isEmpty()) {
            UsageLedgerState.GapRecord gap = new UsageLedgerState.GapRecord(
                    factId,
                    entry.seq(),
                    obs.scope(),
                    obs.ancestorRunIds(),
                    obs.modelCallId(),
                    obs.agentId(),
                    obs.operation(),
                    obs.purpose(),
                    obs.observedAt(),
                    obs.gapReason().orElseThrow(),
                    obs.unresolvedVector());
            state.gaps().put(factId, gap);
            state.indexGap(factId, obs.scope(), obs.ancestorRunIds(), obs.modelCallId());
            return;
        }

        AttemptUsage rawAttempt = obs.attempt().get();
        UsageLedgerState.FactRecord fact = state.facts().get(factId);
        if (fact == null) {
            fact = new UsageLedgerState.FactRecord(
                    factId,
                    entry.seq(),
                    obs.scope(),
                    obs.ancestorRunIds(),
                    obs.modelCallId(),
                    rawAttempt.attemptId(),
                    obs.agentId(),
                    obs.operation(),
                    obs.purpose(),
                    rawAttempt.timings().submittedAt());
            state.facts().put(factId, fact);
            state.indexPhysicalFact(factId, obs.scope(), obs.ancestorRunIds(), obs.modelCallId());
        }

        if (obs.selectedResult()) {
            UsageLedgerState.AdoptionRecord existingAdoption = state.adoptions().get(obs.modelCallId());
            if (existingAdoption == null) {
                state.adoptions().put(
                        obs.modelCallId(),
                        new UsageLedgerState.AdoptionRecord(rawAttempt.attemptId(), entry.seq()));
            }
        }

        if (rawAttempt.rawRef().isPresent()) {
            state.rawRefs().put(
                    factId,
                    new UsageLedgerState.RawRecord(obs.scope(), rawAttempt.rawRef().get()));
        }

        UsageLedgerState.StreamTracker tracker = fact.sources().computeIfAbsent(
                obs.source(), k -> new UsageLedgerState.StreamTracker(obs.mode()));
        if (tracker.mode() != obs.mode()) {
            fact.conflicts().add(new UsageLedgerState.ConflictMarker(entry.seq(), "MODE_SWITCH"));
            return;
        }

        switch (obs.mode()) {
            case SINGLE -> applySingle(fact, entry, obs, rawAttempt);
            case CUMULATIVE -> applyCumulative(fact, tracker, entry, obs, rawAttempt);
            case DELTA -> applyDelta(fact, tracker, entry, obs, rawAttempt);
            case UNKNOWN -> applyUnknown(fact, entry, obs, rawAttempt);
        }
    }

    /**
     * Applies a committed correction entry to {@code state}.
     *
     * @param state ledger state
     * @param entry committed entry
     * @param corr correction payload
     */
    private static void applyCorrectionEntry(
            UsageLedgerState state,
            StoreEntry entry,
            UsageCorrection corr) {
        UsageLedgerState.FactRecord fact = state.facts().get(corr.factId());
        if (fact == null || fact.currentRevision() < 1L) {
            throw UsageProblems.exception(
                    "CORRUPT_STORE",
                    "Correction entry references unknown or unconfirmed fact during replay");
        }
        AttemptUsage prev = fact.latestAuthoritative();
        TokenVector normalized = AttemptProjection.normalize(
                corr.replacement(), fact.operation(), corr.correctedAt());
        Coverage coverage = AttemptProjection.computeAttemptCoverage(
                fact.operation(), normalized, Coverage.COMPLETE, entry.revision(), true, normalized.discrepancies());
        AttemptUsage updated = new AttemptUsage(
                prev.scope(),
                prev.modelCallId(),
                prev.attemptId(),
                prev.providerResponseId(),
                prev.operation(),
                prev.purpose(),
                prev.requestedModel(),
                prev.resolvedModel(),
                prev.projectRef(),
                prev.location(),
                prev.status(),
                normalized,
                prev.timings(),
                prev.rawRef(),
                entry.revision(),
                coverage,
                normalized.discrepancies());
        fact.revisions().add(new UsageLedgerState.RevisionSnapshot(entry.revision(), entry.seq(), updated));
    }

    /**
     * Evaluates a physical attempt observation without mutating {@code existingFact} or {@code tracker}.
     *
     * @param partition partition identifier
     * @param factId fact identifier
     * @param nextSeq candidate sequence number
     * @param existingFact existing fact record or {@code null}
     * @param tracker existing stream tracker or {@code null}
     * @param obs observation input
     * @param rawAttempt attempt payload
     * @return predicted revision, ingest status, and optional outbox event
     */
    private static ReductionOutcome evaluatePhysicalObservation(
            String partition,
            UsageFactId factId,
            long nextSeq,
            UsageLedgerState.FactRecord existingFact,
            UsageLedgerState.StreamTracker tracker,
            UsageObservation obs,
            AttemptUsage rawAttempt) {
        long currentRev = (existingFact != null) ? existingFact.currentRevision() : 0L;
        TokenVector normalized = AttemptProjection.normalize(
                rawAttempt.tokenVector(), obs.operation(), obs.observedAt());

        return switch (obs.mode()) {
            case SINGLE -> evaluateSingle(partition, factId, nextSeq, existingFact, obs, rawAttempt, normalized, currentRev);
            case CUMULATIVE -> evaluateCumulative(partition, factId, nextSeq, existingFact, tracker, obs, rawAttempt, normalized, currentRev);
            case DELTA -> evaluateDelta(partition, factId, nextSeq, existingFact, tracker, obs, rawAttempt, normalized, currentRev);
            case UNKNOWN -> evaluateUnknown(partition, factId, nextSeq, obs, rawAttempt, normalized, currentRev);
        };
    }

    /** Evaluates SINGLE mode without mutation. */
    private static ReductionOutcome evaluateSingle(
            String partition,
            UsageFactId factId,
            long nextSeq,
            UsageLedgerState.FactRecord existingFact,
            UsageObservation obs,
            AttemptUsage rawAttempt,
            TokenVector normalized,
            long currentRev) {
        if (obs.authoritativeFinal()) {
            if (currentRev == 0L) {
                return confirmOutcome(partition, factId, nextSeq, obs, rawAttempt, normalized);
            }
            AttemptUsage current = existingFact.latestAuthoritative();
            if (AttemptProjection.equivalentCounts(current.tokenVector(), normalized)) {
                return new ReductionOutcome(IngestStatus.DUPLICATE, currentRev, Optional.empty());
            }
            return quarantineOutcome(partition, factId, nextSeq, obs, currentRev);
        }
        if (currentRev >= 1L) {
            return new ReductionOutcome(IngestStatus.DUPLICATE, currentRev, Optional.empty());
        }
        return provisionalOutcome(partition, factId, nextSeq, obs, rawAttempt, normalized);
    }

    /** Evaluates CUMULATIVE mode without mutation. */
    private static ReductionOutcome evaluateCumulative(
            String partition,
            UsageFactId factId,
            long nextSeq,
            UsageLedgerState.FactRecord existingFact,
            UsageLedgerState.StreamTracker tracker,
            UsageObservation obs,
            AttemptUsage rawAttempt,
            TokenVector normalized,
            long currentRev) {
        if (tracker != null) {
            TokenVector seenAtSeq = tracker.cumulativeSeen().get(obs.sourceSeq());
            if (seenAtSeq != null) {
                if (AttemptProjection.equivalentCounts(seenAtSeq, normalized)) {
                    if (obs.authoritativeFinal() && currentRev == 0L) {
                        return confirmOutcome(partition, factId, nextSeq, obs, rawAttempt, normalized);
                    }
                    return new ReductionOutcome(IngestStatus.DUPLICATE, currentRev, Optional.empty());
                }
                return quarantineOutcome(partition, factId, nextSeq, obs, currentRev);
            }
        }
        if (currentRev >= 1L) {
            if (!obs.authoritativeFinal()) {
                return new ReductionOutcome(IngestStatus.DUPLICATE, currentRev, Optional.empty());
            }
            AttemptUsage current = existingFact.latestAuthoritative();
            if (AttemptProjection.equivalentCounts(current.tokenVector(), normalized)) {
                return new ReductionOutcome(IngestStatus.DUPLICATE, currentRev, Optional.empty());
            }
            return quarantineOutcome(partition, factId, nextSeq, obs, currentRev);
        }
        if (obs.authoritativeFinal()) {
            return confirmOutcome(partition, factId, nextSeq, obs, rawAttempt, normalized);
        }
        if (tracker != null && obs.sourceSeq() < tracker.highestCumulativeSeq()) {
            return new ReductionOutcome(IngestStatus.PROVISIONAL, 0L, Optional.empty());
        }
        return provisionalOutcome(partition, factId, nextSeq, obs, rawAttempt, normalized);
    }

    /** Evaluates DELTA mode without mutation. */
    private static ReductionOutcome evaluateDelta(
            String partition,
            UsageFactId factId,
            long nextSeq,
            UsageLedgerState.FactRecord existingFact,
            UsageLedgerState.StreamTracker tracker,
            UsageObservation obs,
            AttemptUsage rawAttempt,
            TokenVector normalized,
            long currentRev) {
        long idx = obs.sourceSeq();
        long chunkBytes = UsageCodec.observationByteSize(obs);
        UsageLedgerState.DeltaChunk incoming = new UsageLedgerState.DeltaChunk(
                idx,
                obs.authoritativeFinal(),
                rawAttempt.providerResponseId(),
                rawAttempt.tokenVector(),
                rawAttempt,
                chunkBytes);

        if (tracker != null) {
            UsageLedgerState.DeltaChunk seen = tracker.deltaSeen().get(idx);
            if (seen != null) {
                if (seen.matches(incoming)) {
                    return new ReductionOutcome(IngestStatus.DUPLICATE, currentRev, Optional.empty());
                }
                return quarantineOutcome(partition, factId, nextSeq, obs, currentRev);
            }
            if (tracker.terminalDeltaIndex() != -1L) {
                if ((obs.authoritativeFinal() && idx != tracker.terminalDeltaIndex())
                        || idx > tracker.terminalDeltaIndex()) {
                    return quarantineOutcome(partition, factId, nextSeq, obs, currentRev);
                }
            } else if (obs.authoritativeFinal()) {
                for (Long seenIdx : tracker.deltaSeen().keySet()) {
                    if (seenIdx > idx) {
                        return quarantineOutcome(partition, factId, nextSeq, obs, currentRev);
                    }
                }
            }
        }

        // Simulate buffer insertion + contiguous drain before checking 256 / 1 MiB caps.
        long simNext = (tracker != null) ? tracker.nextDeltaIndex() : 1L;
        long simTerminal = (tracker != null) ? tracker.terminalDeltaIndex() : -1L;
        if (obs.authoritativeFinal()) {
            simTerminal = idx;
        }
        java.util.TreeMap<Long, UsageLedgerState.DeltaChunk> simBuf = new java.util.TreeMap<>();
        if (tracker != null) {
            simBuf.putAll(tracker.deltaBuffer());
        }
        long simBytes = (tracker != null) ? tracker.bufferedBytes() : 0L;
        TokenVector simAccum = (tracker != null) ? tracker.accumulatedDelta() : null;
        AttemptUsage simTerminalMeta = (tracker != null) ? tracker.terminalDeltaAttempt() : null;
        if (obs.authoritativeFinal()) {
            simTerminalMeta = rawAttempt;
        }

        simBuf.put(idx, incoming);
        simBytes = addChecked(simBytes, chunkBytes);

        while (simBuf.containsKey(simNext)) {
            UsageLedgerState.DeltaChunk drained = simBuf.remove(simNext);
            simBytes -= drained.byteSize();
            if (simAccum == null) {
                simAccum = drained.normalizedVector();
            } else {
                simAccum = AttemptProjection.addDeltaVectors(simAccum, drained.normalizedVector(), obs.observedAt());
            }
            simNext++;
        }

        if (simBuf.size() > UsageLedgerState.MAX_DELTA_BUFFER_ITEMS
                || simBytes > UsageLedgerState.MAX_DELTA_BUFFER_BYTES) {
            return quarantineOutcome(partition, factId, nextSeq, obs, currentRev);
        }

        boolean complete = (simTerminal != -1L && simNext == simTerminal + 1L
                && (tracker == null || !tracker.deltaFinalized())
                && (tracker == null || !tracker.deltaOverflowed()));
        if (complete && simAccum != null && simTerminalMeta != null) {
            Instant finalTime = simTerminalMeta.timings().finishedAt().orElse(obs.observedAt());
            TokenVector finalized = AttemptProjection.finalizeDeltaVector(simAccum, obs.operation(), finalTime);
            if (currentRev == 0L) {
                return confirmOutcome(partition, factId, nextSeq, obs, simTerminalMeta, finalized);
            }
            AttemptUsage current = existingFact.latestAuthoritative();
            if (AttemptProjection.equivalentCounts(current.tokenVector(), finalized)) {
                return new ReductionOutcome(IngestStatus.DUPLICATE, currentRev, Optional.empty());
            }
            return quarantineOutcome(partition, factId, nextSeq, obs, currentRev);
        }

        if (currentRev >= 1L) {
            return new ReductionOutcome(IngestStatus.DUPLICATE, currentRev, Optional.empty());
        }
        TokenVector previewVec = (simAccum != null) ? simAccum : unknownPendingVector(obs.observedAt());
        return provisionalOutcome(partition, factId, nextSeq, obs, rawAttempt, previewVec);
    }

    /** Evaluates UNKNOWN stream mode without mutation. */
    private static ReductionOutcome evaluateUnknown(
            String partition,
            UsageFactId factId,
            long nextSeq,
            UsageObservation obs,
            AttemptUsage rawAttempt,
            TokenVector normalized,
            long currentRev) {
        if (currentRev >= 1L) {
            return new ReductionOutcome(IngestStatus.DUPLICATE, currentRev, Optional.empty());
        }
        return provisionalOutcome(partition, factId, nextSeq, obs, rawAttempt, normalized);
    }

    /** Applies SINGLE mode mutation to {@code fact}. */
    private static void applySingle(
            UsageLedgerState.FactRecord fact,
            StoreEntry entry,
            UsageObservation obs,
            AttemptUsage rawAttempt) {
        AttemptUsage withInitialTime = bindInitialSubmittedAt(fact, rawAttempt);
        TokenVector normalized = AttemptProjection.normalize(
                withInitialTime.tokenVector(), obs.operation(), obs.observedAt());
        if (obs.authoritativeFinal()) {
            if (fact.currentRevision() == 0L) {
                AttemptUsage finalized = AttemptProjection.normalizeAttempt(
                        withInitialTime, 1L, true, List.of(), obs.observedAt());
                fact.revisions().add(new UsageLedgerState.RevisionSnapshot(1L, entry.seq(), finalized));
            } else if (!AttemptProjection.equivalentCounts(fact.latestAuthoritative().tokenVector(), normalized)) {
                fact.conflicts().add(new UsageLedgerState.ConflictMarker(entry.seq(), AttemptProjection.TERMINAL_CONFLICT));
            }
        } else if (fact.currentRevision() == 0L) {
            AttemptUsage preview = AttemptProjection.normalizeAttempt(
                    withInitialTime, 0L, false, List.of(), obs.observedAt());
            fact.previews().add(new UsageLedgerState.PreviewSnapshot(entry.seq(), preview));
        }
    }

    /** Applies CUMULATIVE mode mutation to {@code fact} and {@code tracker}. */
    private static void applyCumulative(
            UsageLedgerState.FactRecord fact,
            UsageLedgerState.StreamTracker tracker,
            StoreEntry entry,
            UsageObservation obs,
            AttemptUsage rawAttempt) {
        AttemptUsage withInitialTime = bindInitialSubmittedAt(fact, rawAttempt);
        TokenVector normalized = AttemptProjection.normalize(
                withInitialTime.tokenVector(), obs.operation(), obs.observedAt());
        TokenVector seenAtSeq = tracker.cumulativeSeen().get(obs.sourceSeq());
        if (seenAtSeq != null) {
            if (!AttemptProjection.equivalentCounts(seenAtSeq, normalized)) {
                fact.conflicts().add(new UsageLedgerState.ConflictMarker(entry.seq(), "CUMULATIVE_SEQ_CONFLICT"));
                return;
            }
            if (obs.authoritativeFinal() && fact.currentRevision() == 0L) {
                AttemptUsage finalized = AttemptProjection.normalizeAttempt(
                        withInitialTime, 1L, true, List.of(), obs.observedAt());
                fact.revisions().add(new UsageLedgerState.RevisionSnapshot(1L, entry.seq(), finalized));
            }
            return;
        }

        tracker.cumulativeSeen().put(obs.sourceSeq(), normalized);
        if (fact.currentRevision() >= 1L) {
            if (obs.authoritativeFinal()
                    && !AttemptProjection.equivalentCounts(fact.latestAuthoritative().tokenVector(), normalized)) {
                fact.conflicts().add(new UsageLedgerState.ConflictMarker(entry.seq(), AttemptProjection.TERMINAL_CONFLICT));
            }
            return;
        }
        if (obs.authoritativeFinal()) {
            tracker.setHighestCumulativeSeq(Math.max(tracker.highestCumulativeSeq(), obs.sourceSeq()));
            AttemptUsage finalized = AttemptProjection.normalizeAttempt(
                    withInitialTime, 1L, true, List.of(), obs.observedAt());
            fact.revisions().add(new UsageLedgerState.RevisionSnapshot(1L, entry.seq(), finalized));
        } else if (obs.sourceSeq() >= tracker.highestCumulativeSeq()) {
            tracker.setHighestCumulativeSeq(obs.sourceSeq());
            AttemptUsage preview = AttemptProjection.normalizeAttempt(
                    withInitialTime, 0L, false, List.of(), obs.observedAt());
            fact.previews().add(new UsageLedgerState.PreviewSnapshot(entry.seq(), preview));
        }
    }

    /** Applies DELTA mode mutation to {@code fact} and {@code tracker}. */
    private static void applyDelta(
            UsageLedgerState.FactRecord fact,
            UsageLedgerState.StreamTracker tracker,
            StoreEntry entry,
            UsageObservation obs,
            AttemptUsage rawAttempt) {
        long idx = obs.sourceSeq();
        long chunkBytes = UsageCodec.observationByteSize(obs);
        UsageLedgerState.DeltaChunk incoming = new UsageLedgerState.DeltaChunk(
                idx,
                obs.authoritativeFinal(),
                rawAttempt.providerResponseId(),
                rawAttempt.tokenVector(),
                rawAttempt,
                chunkBytes);

        UsageLedgerState.DeltaChunk seen = tracker.deltaSeen().get(idx);
        if (seen != null) {
            if (!seen.matches(incoming)) {
                fact.conflicts().add(new UsageLedgerState.ConflictMarker(entry.seq(), "DELTA_CHUNK_CONFLICT"));
            }
            return;
        }

        if (tracker.terminalDeltaIndex() != -1L) {
            if ((obs.authoritativeFinal() && idx != tracker.terminalDeltaIndex())
                    || idx > tracker.terminalDeltaIndex()) {
                fact.conflicts().add(new UsageLedgerState.ConflictMarker(entry.seq(), "DELTA_TERMINAL_CONFLICT"));
                return;
            }
        } else if (obs.authoritativeFinal()) {
            for (Long seenIdx : tracker.deltaSeen().keySet()) {
                if (seenIdx > idx) {
                    fact.conflicts().add(new UsageLedgerState.ConflictMarker(entry.seq(), "DELTA_TERMINAL_CONFLICT"));
                    return;
                }
            }
        }

        long prevNext = tracker.nextDeltaIndex();
        long prevTerminal = tracker.terminalDeltaIndex();
        long prevBytes = tracker.bufferedBytes();
        TokenVector prevAccum = tracker.accumulatedDelta();
        AttemptUsage prevTermMeta = tracker.terminalDeltaAttempt();

        if (obs.authoritativeFinal()) {
            tracker.setTerminalDeltaIndex(idx);
            tracker.setTerminalDeltaAttempt(rawAttempt);
        }
        tracker.deltaBuffer().put(idx, incoming);
        tracker.setBufferedBytes(addChecked(tracker.bufferedBytes(), chunkBytes));

        List<UsageLedgerState.DeltaChunk> drainedList = new java.util.ArrayList<>();
        while (tracker.deltaBuffer().containsKey(tracker.nextDeltaIndex())) {
            UsageLedgerState.DeltaChunk drained = tracker.deltaBuffer().remove(tracker.nextDeltaIndex());
            drainedList.add(drained);
            tracker.setBufferedBytes(tracker.bufferedBytes() - drained.byteSize());
            if (tracker.accumulatedDelta() == null) {
                tracker.setAccumulatedDelta(drained.normalizedVector());
            } else {
                tracker.setAccumulatedDelta(AttemptProjection.addDeltaVectors(
                        tracker.accumulatedDelta(), drained.normalizedVector(), obs.observedAt()));
            }
            tracker.setNextDeltaIndex(tracker.nextDeltaIndex() + 1L);
        }

        if (tracker.deltaBuffer().size() > UsageLedgerState.MAX_DELTA_BUFFER_ITEMS
                || tracker.bufferedBytes() > UsageLedgerState.MAX_DELTA_BUFFER_BYTES) {
            // Roll back tentative insertion to bound memory strictly.
            for (UsageLedgerState.DeltaChunk d : drainedList) {
                if (d.sourceSeq() != idx) {
                    tracker.deltaBuffer().put(d.sourceSeq(), d);
                }
            }
            tracker.deltaBuffer().remove(idx);
            tracker.setNextDeltaIndex(prevNext);
            tracker.setTerminalDeltaIndex(prevTerminal);
            tracker.setBufferedBytes(prevBytes);
            tracker.setAccumulatedDelta(prevAccum);
            tracker.setTerminalDeltaAttempt(prevTermMeta);
            tracker.setDeltaOverflowed(true);
            fact.conflicts().add(new UsageLedgerState.ConflictMarker(entry.seq(), "DELTA_BUFFER_OVERFLOW"));
            return;
        }

        tracker.deltaSeen().put(idx, incoming);

        if (tracker.terminalDeltaIndex() != -1L
                && tracker.nextDeltaIndex() == tracker.terminalDeltaIndex() + 1L
                && !tracker.deltaFinalized()
                && !tracker.deltaOverflowed()
                && tracker.accumulatedDelta() != null
                && tracker.terminalDeltaAttempt() != null) {
            tracker.setDeltaFinalized(true);
            AttemptUsage termMeta = tracker.terminalDeltaAttempt();
            Instant finalTime = termMeta.timings().finishedAt().orElse(obs.observedAt());
            TokenVector finalizedVec = AttemptProjection.finalizeDeltaVector(
                    tracker.accumulatedDelta(), obs.operation(), finalTime);
            AttemptUsage combined = combineDeltaFinalAttempt(fact, termMeta, finalizedVec);
            if (fact.currentRevision() == 0L) {
                AttemptUsage rev1 = AttemptProjection.normalizeAttempt(
                        combined, 1L, true, List.of(), finalTime);
                fact.revisions().add(new UsageLedgerState.RevisionSnapshot(1L, entry.seq(), rev1));
            } else if (!AttemptProjection.equivalentCounts(fact.latestAuthoritative().tokenVector(), finalizedVec)) {
                fact.conflicts().add(new UsageLedgerState.ConflictMarker(entry.seq(), AttemptProjection.TERMINAL_CONFLICT));
            }
        } else if (fact.currentRevision() == 0L) {
            AttemptUsage previewBase = bindInitialSubmittedAt(fact, rawAttempt);
            TokenVector previewVec = (tracker.accumulatedDelta() != null)
                    ? tracker.accumulatedDelta()
                    : unknownPendingVector(obs.observedAt());
            Coverage previewCov = (tracker.accumulatedDelta() != null) ? Coverage.PARTIAL : Coverage.UNKNOWN;
            AttemptUsage withVec = new AttemptUsage(
                    previewBase.scope(),
                    previewBase.modelCallId(),
                    previewBase.attemptId(),
                    previewBase.providerResponseId(),
                    previewBase.operation(),
                    previewBase.purpose(),
                    previewBase.requestedModel(),
                    previewBase.resolvedModel(),
                    previewBase.projectRef(),
                    previewBase.location(),
                    previewBase.status(),
                    previewVec,
                    previewBase.timings(),
                    previewBase.rawRef(),
                    0L,
                    previewCov,
                    previewBase.reasons());
            fact.previews().add(new UsageLedgerState.PreviewSnapshot(entry.seq(), withVec));
        }
    }

    /** Applies UNKNOWN stream mode mutation (always stays provisional). */
    private static void applyUnknown(
            UsageLedgerState.FactRecord fact,
            StoreEntry entry,
            UsageObservation obs,
            AttemptUsage rawAttempt) {
        if (fact.currentRevision() >= 1L) {
            return;
        }
        AttemptUsage withInitialTime = bindInitialSubmittedAt(fact, rawAttempt);
        TokenVector estimatedVec = demoteToEstimated(
                AttemptProjection.normalize(withInitialTime.tokenVector(), obs.operation(), obs.observedAt()),
                obs.observedAt());
        AttemptUsage preview = new AttemptUsage(
                withInitialTime.scope(),
                withInitialTime.modelCallId(),
                withInitialTime.attemptId(),
                withInitialTime.providerResponseId(),
                withInitialTime.operation(),
                withInitialTime.purpose(),
                withInitialTime.requestedModel(),
                withInitialTime.resolvedModel(),
                withInitialTime.projectRef(),
                withInitialTime.location(),
                withInitialTime.status(),
                estimatedVec,
                withInitialTime.timings(),
                withInitialTime.rawRef(),
                0L,
                AttemptProjection.hasAnyScalarValue(estimatedVec) ? Coverage.PARTIAL : Coverage.UNKNOWN,
                withInitialTime.reasons());
        fact.previews().add(new UsageLedgerState.PreviewSnapshot(entry.seq(), preview));
    }

    /** Builds a confirmation outcome at revision 1. */
    private static ReductionOutcome confirmOutcome(
            String partition,
            UsageFactId factId,
            long nextSeq,
            UsageObservation obs,
            AttemptUsage attemptMeta,
            TokenVector normalized) {
        Coverage cov = AttemptProjection.computeAttemptCoverage(
                obs.operation(), normalized, attemptMeta.coverage(), 1L, true, normalized.discrepancies());
        boolean disputed = AttemptProjection.hasDisputedTotal(normalized);
        boolean hasPrimary = AttemptProjection.hasPrimaryConfirmedValue(obs.operation(), normalized);
        UsageKind kind = (!disputed && hasPrimary) ? UsageKind.CONFIRMED : UsageKind.COVERAGE_CHANGED;
        Map<String, Long> delta = (!disputed && hasPrimary)
                ? AttemptProjection.initialDelta(normalized)
                : Map.of();
        UsageEvent event = new UsageEvent(
                kind,
                UsageCodec.eventId(partition, factId, nextSeq, kind),
                obs.scope(),
                nextSeq,
                EMPTY_CURSOR,
                factId,
                1L,
                delta,
                cov,
                obs.observedAt());
        return new ReductionOutcome(IngestStatus.RECORDED, 1L, Optional.of(event));
    }

    /** Builds a provisional outcome at revision 0. */
    private static ReductionOutcome provisionalOutcome(
            String partition,
            UsageFactId factId,
            long nextSeq,
            UsageObservation obs,
            AttemptUsage attemptMeta,
            TokenVector normalized) {
        Coverage cov = AttemptProjection.hasAnyScalarValue(normalized) ? Coverage.PARTIAL : Coverage.UNKNOWN;
        UsageEvent event = new UsageEvent(
                UsageKind.ESTIMATED,
                UsageCodec.eventId(partition, factId, nextSeq, UsageKind.ESTIMATED),
                obs.scope(),
                nextSeq,
                EMPTY_CURSOR,
                factId,
                0L,
                AttemptProjection.initialDelta(normalized),
                cov,
                obs.observedAt());
        return new ReductionOutcome(IngestStatus.PROVISIONAL, 0L, Optional.of(event));
    }

    /** Builds a quarantined conflict outcome emitting COVERAGE_CHANGED without extra tokens. */
    private static ReductionOutcome quarantineOutcome(
            String partition,
            UsageFactId factId,
            long nextSeq,
            UsageObservation obs,
            long currentRev) {
        UsageEvent event = new UsageEvent(
                UsageKind.COVERAGE_CHANGED,
                UsageCodec.eventId(partition, factId, nextSeq, UsageKind.COVERAGE_CHANGED),
                obs.scope(),
                nextSeq,
                EMPTY_CURSOR,
                factId,
                currentRev,
                Map.of(),
                Coverage.PARTIAL,
                obs.observedAt());
        return new ReductionOutcome(IngestStatus.QUARANTINED, currentRev, Optional.of(event));
    }

    /**
     * Validates scope completeness, nested attempt consistency, immutable lineage, no cycles,
     * no cross-session parents, and immutable call attribution.
     *
     * @param partition ledger partition identifier
     * @param state current ledger state
     * @param obs observation to validate
     */
    private static void validateScopeAndLineage(String partition, UsageLedgerState state, UsageObservation obs) {
        UsageScope scope = obs.scope();
        if (scope.runId().isEmpty() || scope.modelCallId().isEmpty()) {
            throw UsageProblems.exception(
                    "SCOPE_CONFLICT",
                    "UsageObservation scope must specify both runId and modelCallId");
        }
        if (!scope.modelCallId().get().equals(obs.modelCallId())) {
            throw UsageProblems.exception(
                    "SCOPE_CONFLICT",
                    "Observation modelCallId does not match scope.modelCallId");
        }
        if (obs.attempt().isPresent()) {
            AttemptUsage a = obs.attempt().get();
            if (!a.scope().equals(scope)
                    || !a.modelCallId().equals(obs.modelCallId())
                    || a.operation() != obs.operation()
                    || a.purpose() != obs.purpose()) {
                throw UsageProblems.exception(
                        "SCOPE_CONFLICT",
                        "Nested AttemptUsage identifiers or attribution do not match outer observation");
            }
        }

        SessionId sessionId = scope.sessionId();
        String namespace = scope.namespace();
        RunId originRun = scope.runId().get();
        List<RunId> ancestors = obs.ancestorRunIds();

        // Validate every ancestor's session and prefix consistency, and check for cycles.
        for (int i = 0; i < ancestors.size(); i++) {
            RunId anc = ancestors.get(i);
            List<RunId> expectedPrefix = ancestors.subList(0, i);
            UsageLedgerState.RunLineage existingAnc = state.runLineages().get(anc);
            if (existingAnc != null) {
                if (!existingAnc.namespace().equals(namespace) || !existingAnc.sessionId().equals(sessionId)) {
                    throw UsageProblems.exception(
                            "SCOPE_CONFLICT",
                            "Cross-session or cross-namespace ancestor run is forbidden");
                }
                if (!existingAnc.ancestorRunIds().equals(expectedPrefix)) {
                    throw UsageProblems.exception(
                            "SCOPE_CONFLICT",
                            "Contradictory ancestor prefix for run " + anc.value());
                }
                if (existingAnc.ancestorRunIds().contains(originRun)) {
                    throw UsageProblems.exception(
                            "SCOPE_CONFLICT",
                            "Cyclic run ancestry detected");
                }
            }
        }

        // Validate originating run's session and immutable ancestor list.
        UsageLedgerState.RunLineage existingOrigin = state.runLineages().get(originRun);
        if (existingOrigin != null) {
            if (!existingOrigin.namespace().equals(namespace) || !existingOrigin.sessionId().equals(sessionId)) {
                throw UsageProblems.exception(
                        "SCOPE_CONFLICT",
                        "Run ID already belongs to another session or namespace");
            }
            if (!existingOrigin.ancestorRunIds().equals(ancestors)) {
                throw UsageProblems.exception(
                        "SCOPE_CONFLICT",
                        "Cannot change immutable ancestorRunIds for run " + originRun.value());
            }
        } else {
            // Check no existing run already has originRun as an ancestor with a different prefix that creates a cycle.
            for (Map.Entry<RunId, UsageLedgerState.RunLineage> e : state.runLineages().entrySet()) {
                List<RunId> otherAnc = e.getValue().ancestorRunIds();
                int pos = otherAnc.indexOf(originRun);
                if (pos >= 0) {
                    if (!e.getValue().namespace().equals(namespace) || !e.getValue().sessionId().equals(sessionId)) {
                        throw UsageProblems.exception(
                                "SCOPE_CONFLICT",
                                "Run ID already belongs to another session lineage");
                    }
                    if (!otherAnc.subList(0, pos).equals(ancestors)) {
                        throw UsageProblems.exception(
                                "SCOPE_CONFLICT",
                                "Contradictory lineage for run " + originRun.value());
                    }
                    if (ancestors.contains(e.getKey())) {
                        throw UsageProblems.exception(
                                "SCOPE_CONFLICT",
                                "Cyclic run ancestry detected");
                    }
                }
            }
        }

        // Validate immutable logical call attribution.
        UsageLedgerState.CallMetadata existingCall = state.calls().get(obs.modelCallId());
        if (existingCall != null) {
            if (!existingCall.scope().equals(scope)
                    || !existingCall.agentId().equals(obs.agentId())
                    || existingCall.purpose() != obs.purpose()
                    || existingCall.operation() != obs.operation()) {
                throw UsageProblems.exception(
                        "SCOPE_CONFLICT",
                        "Logical modelCallId attribution cannot change after first observation");
            }
        }

        // Validate immutable physical attempt binding to logical call and scope.
        if (obs.attempt().isPresent()) {
            UsageFactId factId = UsageCodec.factIdFor(partition, obs);
            UsageLedgerState.FactRecord existingFact = state.facts().get(factId);
            if (existingFact != null) {
                if (!existingFact.scope().equals(scope)
                        || !existingFact.modelCallId().equals(obs.modelCallId())
                        || !existingFact.agentId().equals(obs.agentId())
                        || existingFact.purpose() != obs.purpose()
                        || existingFact.operation() != obs.operation()) {
                    throw UsageProblems.exception(
                            "SCOPE_CONFLICT",
                            "Physical attempt factId is already bound to a different call or scope");
                }
            }
        }
    }

    /**
     * Validates that a {@code selectedResult=true} observation does not contradict an already adopted attempt.
     *
     * @param state current ledger state
     * @param obs observation to validate
     */
    private static void validateSelection(UsageLedgerState state, UsageObservation obs) {
        if (!obs.selectedResult() || obs.attempt().isEmpty()) {
            return;
        }
        AttemptId candidate = obs.attempt().get().attemptId();
        UsageLedgerState.AdoptionRecord existing = state.adoptions().get(obs.modelCallId());
        if (existing != null && !existing.attemptId().equals(candidate)) {
            throw UsageProblems.exception(
                    "OBSERVATION_CONFLICT",
                    "Logical model call already adopted a different physical attempt");
        }
    }

    /**
     * Records validated run lineage and call metadata into {@code state}.
     *
     * @param state mutable ledger state
     * @param obs validated observation
     */
    private static void recordLineageAndCall(UsageLedgerState state, UsageObservation obs) {
        UsageScope scope = obs.scope();
        String namespace = scope.namespace();
        SessionId sessionId = scope.sessionId();
        RunId originRun = scope.runId().orElseThrow();
        List<RunId> ancestors = obs.ancestorRunIds();

        for (int i = 0; i < ancestors.size(); i++) {
            RunId anc = ancestors.get(i);
            List<RunId> prefix = List.copyOf(ancestors.subList(0, i));
            state.runLineages().putIfAbsent(anc, new UsageLedgerState.RunLineage(namespace, sessionId, prefix));
        }
        state.runLineages().putIfAbsent(
                originRun,
                new UsageLedgerState.RunLineage(namespace, sessionId, List.copyOf(ancestors)));
        state.calls().putIfAbsent(
                obs.modelCallId(),
                new UsageLedgerState.CallMetadata(scope, obs.agentId(), obs.purpose(), obs.operation()));
    }

    /**
     * Preserves the attempt's initial {@code submittedAt} bound at first observation.
     *
     * @param fact existing fact record
     * @param incoming incoming attempt
     * @return attempt using {@code fact.initialSubmittedAt()}
     */
    private static AttemptUsage bindInitialSubmittedAt(UsageLedgerState.FactRecord fact, AttemptUsage incoming) {
        if (incoming.timings().submittedAt().equals(fact.initialSubmittedAt())) {
            return incoming;
        }
        CallTimings t = incoming.timings();
        CallTimings fixed = new CallTimings(
                fact.initialSubmittedAt(),
                t.requestStartedAt(),
                t.firstChunk(),
                t.firstVisibleText(),
                t.lastChunk(),
                t.finishedAt(),
                t.providerLatency(),
                t.queueTime(),
                t.approvalTime(),
                t.toolWall(),
                t.executionRefs());
        return new AttemptUsage(
                incoming.scope(),
                incoming.modelCallId(),
                incoming.attemptId(),
                incoming.providerResponseId(),
                incoming.operation(),
                incoming.purpose(),
                incoming.requestedModel(),
                incoming.resolvedModel(),
                incoming.projectRef(),
                incoming.location(),
                incoming.status(),
                incoming.tokenVector(),
                fixed,
                incoming.rawRef(),
                incoming.revision(),
                incoming.coverage(),
                incoming.reasons());
    }

    /**
     * Builds the finalized DELTA {@link AttemptUsage} preserving initial {@code submittedAt} while
     * taking cumulative status and completion timings from chunk N ({@code termMeta}).
     *
     * @param fact existing fact record
     * @param termMeta attempt metadata from terminal chunk N
     * @param finalizedVec finalized normalized vector
     * @return combined terminal attempt
     */
    private static AttemptUsage combineDeltaFinalAttempt(
            UsageLedgerState.FactRecord fact,
            AttemptUsage termMeta,
            TokenVector finalizedVec) {
        AttemptUsage bound = bindInitialSubmittedAt(fact, termMeta);
        return new AttemptUsage(
                bound.scope(),
                bound.modelCallId(),
                bound.attemptId(),
                bound.providerResponseId(),
                bound.operation(),
                bound.purpose(),
                bound.requestedModel(),
                bound.resolvedModel(),
                bound.projectRef(),
                bound.location(),
                bound.status(),
                finalizedVec,
                bound.timings(),
                bound.rawRef(),
                1L,
                bound.coverage(),
                bound.reasons());
    }

    /**
     * Demotes all known counts in {@code vector} to {@link CountState#ESTIMATED} for {@link StreamMode#UNKNOWN}.
     *
     * @param vector normalized vector
     * @param asOf timestamp
     * @return estimated vector
     */
    private static TokenVector demoteToEstimated(TokenVector vector, Instant asOf) {
        return new TokenVector(
                demoteCount(vector.input(), asOf),
                demoteCount(vector.cachedInput(), asOf),
                demoteCount(vector.uncachedInput(), asOf),
                demoteCount(vector.candidateOutput(), asOf),
                demoteCount(vector.reasoning(), asOf),
                demoteCount(vector.providerToolPrompt(), asOf),
                demoteCount(vector.providerTotal(), asOf),
                demoteCount(vector.derivedTotal(), asOf),
                vector.byModality(),
                vector.trafficType(),
                vector.firstHopPromptTokenCount(),
                vector.discrepancies());
    }

    /** Demotes a single present count to {@link CountState#ESTIMATED}. */
    private static Count demoteCount(Count c, Instant asOf) {
        if (c.value().isEmpty()) {
            return c;
        }
        return new Count(c.value(), CountState.ESTIMATED, c.source(), asOf, Optional.empty());
    }

    /** Builds an all-UNKNOWN pending vector for an out-of-order DELTA stream awaiting index 1. */
    private static TokenVector unknownPendingVector(Instant asOf) {
        Count unk = new Count(
                OptionalLong.empty(),
                CountState.UNKNOWN,
                "delta_reducer",
                asOf,
                Optional.of("delta_gap"));
        return new TokenVector(
                unk, unk, unk, unk, unk, unk, unk, unk,
                Map.of(), Optional.empty(), OptionalLong.empty(), List.of());
    }

    /** Checked increment by one. */
    private static long nextSeqChecked(long current) {
        try {
            return Math.addExact(current, 1L);
        } catch (ArithmeticException e) {
            throw UsageProblems.exception("ARITHMETIC_OVERFLOW", "Ledger sequence overflowed 64-bit integer");
        }
    }

    /** Checked addition for buffer size tracking. */
    private static long addChecked(long a, long b) {
        try {
            return Math.addExact(a, b);
        } catch (ArithmeticException e) {
            throw UsageProblems.exception("ARITHMETIC_OVERFLOW", "Buffer byte count overflowed 64-bit integer");
        }
    }

    /** Internal outcome tuple from non-mutating observation evaluation. */
    private record ReductionOutcome(IngestStatus status, long revision, Optional<UsageEvent> event) {}
}
