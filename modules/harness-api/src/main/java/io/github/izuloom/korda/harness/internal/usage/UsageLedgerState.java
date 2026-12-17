package io.github.izuloom.korda.harness.internal.usage;

import io.github.izuloom.korda.harness.AttemptId;
import io.github.izuloom.korda.harness.ModelCallId;
import io.github.izuloom.korda.harness.RunId;
import io.github.izuloom.korda.harness.SessionId;
import io.github.izuloom.korda.harness.usage.AttemptUsage;
import io.github.izuloom.korda.harness.usage.Coverage;
import io.github.izuloom.korda.harness.usage.Operation;
import io.github.izuloom.korda.harness.usage.Purpose;
import io.github.izuloom.korda.harness.usage.RawUsageRef;
import io.github.izuloom.korda.harness.usage.StoreEntry;
import io.github.izuloom.korda.harness.usage.StreamMode;
import io.github.izuloom.korda.harness.usage.TokenVector;
import io.github.izuloom.korda.harness.usage.UsageFactId;
import io.github.izuloom.korda.harness.usage.UsageObservation;
import io.github.izuloom.korda.harness.usage.UsageScope;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * In-memory materialized state and disposable indexes for one {@code UsageLedger} partition,
 * rebuilt deterministically from the authoritative {@link StoreEntry} log.
 *
 * <p>All access must be guarded by the owning ledger's state monitor.</p>
 */
public final class UsageLedgerState {
    /** Maximum number of buffered out-of-order DELTA chunks per {@code (factId, source)}. */
    public static final int MAX_DELTA_BUFFER_ITEMS = 256;

    /** Maximum UTF-8 byte footprint of buffered out-of-order DELTA chunks per {@code (factId, source)}. */
    public static final long MAX_DELTA_BUFFER_BYTES = 1_048_576L;

    private long committedSeq;
    private final List<StoreEntry> entries = new ArrayList<>();
    private final Map<String, SourceRecord> sourceIndex = new HashMap<>();
    private final Map<UsageFactId, FactRecord> facts = new LinkedHashMap<>();
    private final Map<UsageFactId, GapRecord> gaps = new LinkedHashMap<>();
    private final Map<ModelCallId, CallMetadata> calls = new HashMap<>();
    private final Map<ModelCallId, AdoptionRecord> adoptions = new HashMap<>();
    private final Map<RunId, RunLineage> runLineages = new HashMap<>();
    private final Map<SessionId, Set<UsageFactId>> sessionFacts = new HashMap<>();
    private final Map<SessionId, Set<UsageFactId>> sessionGaps = new HashMap<>();
    private final Map<RunId, Set<UsageFactId>> runInclusiveFacts = new HashMap<>();
    private final Map<RunId, Set<UsageFactId>> runDirectFacts = new HashMap<>();
    private final Map<RunId, Set<UsageFactId>> runInclusiveGaps = new HashMap<>();
    private final Map<RunId, Set<UsageFactId>> runDirectGaps = new HashMap<>();
    private final Map<ModelCallId, Set<UsageFactId>> callFacts = new HashMap<>();
    private final Map<ModelCallId, Set<UsageFactId>> callGaps = new HashMap<>();
    private final Map<UsageFactId, RawRecord> rawRefs = new HashMap<>();

    /** Creates an empty initial state at watermark {@code 0}. */
    public UsageLedgerState() {
        this.committedSeq = 0L;
    }

    /** Clears all disposable in-memory projections before a full recovery replay. */
    public void reset() {
        committedSeq = 0L;
        entries.clear();
        sourceIndex.clear();
        facts.clear();
        gaps.clear();
        calls.clear();
        adoptions.clear();
        runLineages.clear();
        sessionFacts.clear();
        sessionGaps.clear();
        runInclusiveFacts.clear();
        runDirectFacts.clear();
        runInclusiveGaps.clear();
        runDirectGaps.clear();
        callFacts.clear();
        callGaps.clear();
        rawRefs.clear();
    }

    /**
     * Returns the highest committed sequence currently applied to this projection.
     *
     * @return committed sequence watermark
     */
    public long committedSeq() {
        return committedSeq;
    }

    /**
     * Advances the committed watermark after applying a contiguous entry.
     *
     * @param seq committed entry sequence
     * @param entry committed store entry
     */
    public void recordEntry(long seq, StoreEntry entry) {
        this.committedSeq = seq;
        this.entries.add(entry);
    }

    /**
     * Returns an unmodifiable view of committed entries strictly after {@code afterSeq} up to {@code limit}.
     *
     * @param afterSeq exclusive lower sequence bound
     * @param limit maximum number of entries to return
     * @return slice of committed entries
     */
    public List<StoreEntry> entriesAfter(long afterSeq, int limit) {
        if (afterSeq >= committedSeq || limit <= 0) {
            return List.of();
        }
        int startIdx = (int) Math.min(afterSeq, entries.size());
        int endIdx = Math.min(entries.size(), startIdx + limit);
        if (startIdx >= endIdx) {
            return List.of();
        }
        return List.copyOf(entries.subList(startIdx, endIdx));
    }

    /**
     * Returns the source deduplication index keyed by {@code sourceId}.
     *
     * @return source index map
     */
    public Map<String, SourceRecord> sourceIndex() {
        return sourceIndex;
    }

    /**
     * Returns the physical fact index keyed by {@link UsageFactId}.
     *
     * @return facts map
     */
    public Map<UsageFactId, FactRecord> facts() {
        return facts;
    }

    /**
     * Returns the blind-spot gap index keyed by {@link UsageFactId}.
     *
     * @return gaps map
     */
    public Map<UsageFactId, GapRecord> gaps() {
        return gaps;
    }

    /**
     * Returns immutable logical call metadata keyed by {@link ModelCallId}.
     *
     * @return call metadata map
     */
    public Map<ModelCallId, CallMetadata> calls() {
        return calls;
    }

    /**
     * Returns selected result adoptions keyed by {@link ModelCallId}.
     *
     * @return adoptions map
     */
    public Map<ModelCallId, AdoptionRecord> adoptions() {
        return adoptions;
    }

    /**
     * Returns immutable run lineage metadata keyed by {@link RunId}.
     *
     * @return run lineage map
     */
    public Map<RunId, RunLineage> runLineages() {
        return runLineages;
    }

    /**
     * Returns the raw usage reference index keyed by {@link UsageFactId}.
     *
     * @return raw reference map
     */
    public Map<UsageFactId, RawRecord> rawRefs() {
        return rawRefs;
    }

    /**
     * Returns all physical fact IDs associated with {@code sessionId}.
     *
     * @param sessionId session identifier
     * @return unmodifiable set of fact IDs
     */
    public Set<UsageFactId> factsForSession(SessionId sessionId) {
        Set<UsageFactId> set = sessionFacts.get(sessionId);
        return set == null ? Set.of() : Collections.unmodifiableSet(set);
    }

    /**
     * Returns all gap fact IDs associated with {@code sessionId}.
     *
     * @param sessionId session identifier
     * @return unmodifiable set of gap fact IDs
     */
    public Set<UsageFactId> gapsForSession(SessionId sessionId) {
        Set<UsageFactId> set = sessionGaps.get(sessionId);
        return set == null ? Set.of() : Collections.unmodifiableSet(set);
    }

    /**
     * Returns physical fact IDs associated with {@code runId}.
     *
     * @param runId run identifier
     * @param includeChildren {@code true} for set union with descendants, {@code false} for direct-only
     * @return unmodifiable set of fact IDs
     */
    public Set<UsageFactId> factsForRun(RunId runId, boolean includeChildren) {
        Set<UsageFactId> set = includeChildren ? runInclusiveFacts.get(runId) : runDirectFacts.get(runId);
        return set == null ? Set.of() : Collections.unmodifiableSet(set);
    }

    /**
     * Returns gap fact IDs associated with {@code runId}.
     *
     * @param runId run identifier
     * @param includeChildren {@code true} for set union with descendants, {@code false} for direct-only
     * @return unmodifiable set of gap fact IDs
     */
    public Set<UsageFactId> gapsForRun(RunId runId, boolean includeChildren) {
        Set<UsageFactId> set = includeChildren ? runInclusiveGaps.get(runId) : runDirectGaps.get(runId);
        return set == null ? Set.of() : Collections.unmodifiableSet(set);
    }

    /**
     * Returns physical fact IDs associated with {@code modelCallId}.
     *
     * @param modelCallId logical model call identifier
     * @return unmodifiable set of fact IDs
     */
    public Set<UsageFactId> factsForCall(ModelCallId modelCallId) {
        Set<UsageFactId> set = callFacts.get(modelCallId);
        return set == null ? Set.of() : Collections.unmodifiableSet(set);
    }

    /**
     * Returns gap fact IDs associated with {@code modelCallId}.
     *
     * @param modelCallId logical model call identifier
     * @return unmodifiable set of gap fact IDs
     */
    public Set<UsageFactId> gapsForCall(ModelCallId modelCallId) {
        Set<UsageFactId> set = callGaps.get(modelCallId);
        return set == null ? Set.of() : Collections.unmodifiableSet(set);
    }

    /**
     * Indexes a physical fact across session, direct run, ancestor runs, and model call.
     *
     * @param factId fact identifier
     * @param scope originating scope
     * @param ancestors validated root-first ancestor runs
     * @param modelCallId logical model call identifier
     */
    public void indexPhysicalFact(
            UsageFactId factId,
            UsageScope scope,
            List<RunId> ancestors,
            ModelCallId modelCallId) {
        sessionFacts.computeIfAbsent(scope.sessionId(), k -> new LinkedHashSet<>()).add(factId);
        RunId originRun = scope.runId().orElseThrow();
        runDirectFacts.computeIfAbsent(originRun, k -> new LinkedHashSet<>()).add(factId);
        runInclusiveFacts.computeIfAbsent(originRun, k -> new LinkedHashSet<>()).add(factId);
        for (RunId anc : ancestors) {
            runInclusiveFacts.computeIfAbsent(anc, k -> new LinkedHashSet<>()).add(factId);
        }
        callFacts.computeIfAbsent(modelCallId, k -> new LinkedHashSet<>()).add(factId);
    }

    /**
     * Indexes a blind-spot gap across session, direct run, ancestor runs, and model call.
     *
     * @param factId gap fact identifier
     * @param scope originating scope
     * @param ancestors validated root-first ancestor runs
     * @param modelCallId logical model call identifier
     */
    public void indexGap(
            UsageFactId factId,
            UsageScope scope,
            List<RunId> ancestors,
            ModelCallId modelCallId) {
        sessionGaps.computeIfAbsent(scope.sessionId(), k -> new LinkedHashSet<>()).add(factId);
        RunId originRun = scope.runId().orElseThrow();
        runDirectGaps.computeIfAbsent(originRun, k -> new LinkedHashSet<>()).add(factId);
        runInclusiveGaps.computeIfAbsent(originRun, k -> new LinkedHashSet<>()).add(factId);
        for (RunId anc : ancestors) {
            runInclusiveGaps.computeIfAbsent(anc, k -> new LinkedHashSet<>()).add(factId);
        }
        callGaps.computeIfAbsent(modelCallId, k -> new LinkedHashSet<>()).add(factId);
    }

    /**
     * Checks whether a given {@code factId} falls inside a watched {@link UsageScope}.
     *
     * @param factId fact or gap identifier
     * @param scope watched scope
     * @return {@code true} if the fact belongs to {@code scope} (including descendant runs for run scope)
     */
    public boolean factMatchesScope(UsageFactId factId, UsageScope scope) {
        FactRecord fact = facts.get(factId);
        UsageScope originScope;
        List<RunId> ancestors;
        if (fact != null) {
            originScope = fact.scope();
            ancestors = fact.ancestorRunIds();
        } else {
            GapRecord gap = gaps.get(factId);
            if (gap == null) {
                return false;
            }
            originScope = gap.scope();
            ancestors = gap.ancestorRunIds();
        }
        if (!originScope.namespace().equals(scope.namespace())
                || !originScope.sessionId().equals(scope.sessionId())) {
            return false;
        }
        if (scope.modelCallId().isPresent()) {
            return originScope.modelCallId().equals(scope.modelCallId());
        }
        if (scope.runId().isPresent()) {
            RunId targetRun = scope.runId().get();
            return originScope.runId().map(targetRun::equals).orElse(false)
                    || ancestors.contains(targetRun);
        }
        return true;
    }

    /**
     * Source deduplication entry bound to a committed sequence and canonical digest.
     *
     * @param seq committed ledger sequence
     * @param sourceDigest canonical SHA-256 digest
     * @param factId affected fact identifier
     * @param revision committed revision
     */
    public record SourceRecord(long seq, String sourceDigest, UsageFactId factId, long revision) {}

    /**
     * Immutable logical call attribution fixed at first observation.
     *
     * @param scope originating call scope
     * @param agentId originating agent identifier
     * @param purpose attributed purpose
     * @param operation attributed operation
     */
    public record CallMetadata(UsageScope scope, String agentId, Purpose purpose, Operation operation) {}

    /**
     * Adopted result attempt for a logical model call.
     *
     * @param attemptId selected physical attempt identifier
     * @param adoptionSeq sequence at which selection was recorded
     */
    public record AdoptionRecord(AttemptId attemptId, long adoptionSeq) {}

    /**
     * Immutable lineage record for one run identifier.
     *
     * @param namespace originating namespace
     * @param sessionId originating session identifier
     * @param ancestorRunIds immutable root-first ancestor list
     */
    public record RunLineage(String namespace, SessionId sessionId, List<RunId> ancestorRunIds) {}

    /**
     * Stored raw usage reference paired with its originating scope for independent authorization.
     *
     * @param scope originating scope
     * @param ref raw usage artifact pointer
     */
    public record RawRecord(UsageScope scope, RawUsageRef ref) {}

    /**
     * Snapshot of a definitive fact revision at its committing sequence.
     *
     * @param revision positive authoritative revision number
     * @param effectiveSeq committing ledger sequence
     * @param attempt immutable normalized attempt at this revision
     */
    public record RevisionSnapshot(long revision, long effectiveSeq, AttemptUsage attempt) {}

    /**
     * Snapshot of a provisional (revision 0) preview at its committing sequence.
     *
     * @param effectiveSeq committing ledger sequence
     * @param attempt immutable normalized preview attempt
     */
    public record PreviewSnapshot(long effectiveSeq, AttemptUsage attempt) {}

    /**
     * Record of a quarantined conflict event affecting coverage at or after {@code effectiveSeq}.
     *
     * @param effectiveSeq committing ledger sequence
     * @param reason diagnostic conflict reason
     */
    public record ConflictMarker(long effectiveSeq, String reason) {}

    /**
     * Immutable record of an opaque blind-spot gap observation.
     *
     * @param factId deterministic gap fact identifier
     * @param effectiveSeq committing ledger sequence
     * @param scope originating scope
     * @param ancestorRunIds root-first ancestor run identifiers
     * @param modelCallId logical model call identifier
     * @param agentId originating agent identifier
     * @param operation operation category
     * @param purpose attributed purpose
     * @param observedAt observation timestamp
     * @param gapReason non-blank explanation for the blind spot
     * @param unresolvedVector optional unattributed aggregate vector kept outside physical sums
     */
    public record GapRecord(
            UsageFactId factId,
            long effectiveSeq,
            UsageScope scope,
            List<RunId> ancestorRunIds,
            ModelCallId modelCallId,
            String agentId,
            Operation operation,
            Purpose purpose,
            Instant observedAt,
            String gapReason,
            Optional<TokenVector> unresolvedVector) {}

    /**
     * Immutable record of one seen DELTA chunk for duplicate vs conflict checking.
     *
     * @param sourceSeq positive chunk index
     * @param authoritativeFinal whether this chunk carried the terminal flag
     * @param providerResponseId optional provider response ID
     * @param normalizedVector normalized chunk vector
     * @param attempt full attempt metadata from this chunk
     * @param byteSize estimated canonical UTF-8 byte footprint
     */
    public record DeltaChunk(
            long sourceSeq,
            boolean authoritativeFinal,
            Optional<String> providerResponseId,
            TokenVector normalizedVector,
            AttemptUsage attempt,
            long byteSize) {
        /**
         * Compares semantic chunk identity per USG-01 rehearsal rules (excluding observation ID and arrival time).
         *
         * @param other chunk to compare
         * @return {@code true} if both chunks match semantically
         */
        public boolean matches(DeltaChunk other) {
            return this.sourceSeq == other.sourceSeq
                    && this.authoritativeFinal == other.authoritativeFinal
                    && this.providerResponseId.equals(other.providerResponseId)
                    && AttemptProjection.equivalentCounts(this.normalizedVector, other.normalizedVector);
        }
    }

    /**
     * Per-{@code (factId, source)} stream reduction state supporting SINGLE, CUMULATIVE, DELTA, and UNKNOWN.
     */
    public static final class StreamTracker {
        private final StreamMode mode;
        private long highestCumulativeSeq = -1L;
        private final Map<Long, TokenVector> cumulativeSeen = new HashMap<>();
        private long nextDeltaIndex = 1L;
        private long terminalDeltaIndex = -1L;
        private final Map<Long, DeltaChunk> deltaSeen = new HashMap<>();
        private final TreeMap<Long, DeltaChunk> deltaBuffer = new TreeMap<>();
        private long bufferedBytes = 0L;
        private TokenVector accumulatedDelta;
        private AttemptUsage terminalDeltaAttempt;
        private boolean deltaFinalized = false;
        private boolean deltaOverflowed = false;

        /**
         * Creates a stream tracker pinned to {@code mode}.
         *
         * @param mode initial stream mode
         */
        public StreamTracker(StreamMode mode) {
            this.mode = mode;
        }

        /**
         * Returns the pinned stream mode for this source.
         *
         * @return stream mode
         */
        public StreamMode mode() {
            return mode;
        }

        /**
         * Returns the highest cumulative sequence seen so far.
         *
         * @return highest cumulative sourceSeq, or {@code -1} if none
         */
        public long highestCumulativeSeq() {
            return highestCumulativeSeq;
        }

        /**
         * Updates the highest cumulative sequence.
         *
         * @param seq new highest sequence
         */
        public void setHighestCumulativeSeq(long seq) {
            this.highestCumulativeSeq = seq;
        }

        /**
         * Returns cumulative vectors keyed by {@code sourceSeq}.
         *
         * @return map of cumulative snapshots
         */
        public Map<Long, TokenVector> cumulativeSeen() {
            return cumulativeSeen;
        }

        /**
         * Returns the next expected contiguous DELTA index (starts at 1).
         *
         * @return next delta index
         */
        public long nextDeltaIndex() {
            return nextDeltaIndex;
        }

        /**
         * Updates the next contiguous DELTA index.
         *
         * @param nextDeltaIndex updated next index
         */
        public void setNextDeltaIndex(long nextDeltaIndex) {
            this.nextDeltaIndex = nextDeltaIndex;
        }

        /**
         * Returns the sealed terminal DELTA index, or {@code -1} if not yet known.
         *
         * @return terminal index or {@code -1}
         */
        public long terminalDeltaIndex() {
            return terminalDeltaIndex;
        }

        /**
         * Seals the terminal DELTA index.
         *
         * @param terminalDeltaIndex positive terminal index
         */
        public void setTerminalDeltaIndex(long terminalDeltaIndex) {
            this.terminalDeltaIndex = terminalDeltaIndex;
        }

        /**
         * Returns all DELTA chunks seen for duplicate and conflict detection.
         *
         * @return map of seen chunks by {@code sourceSeq}
         */
        public Map<Long, DeltaChunk> deltaSeen() {
            return deltaSeen;
        }

        /**
         * Returns the out-of-order DELTA buffer keyed by {@code sourceSeq}.
         *
         * @return ordered buffer map
         */
        public TreeMap<Long, DeltaChunk> deltaBuffer() {
            return deltaBuffer;
        }

        /**
         * Returns current UTF-8 bytes held in {@link #deltaBuffer()}.
         *
         * @return buffered bytes
         */
        public long bufferedBytes() {
            return bufferedBytes;
        }

        /**
         * Updates buffered bytes counter.
         *
         * @param bufferedBytes new byte count
         */
        public void setBufferedBytes(long bufferedBytes) {
            this.bufferedBytes = bufferedBytes;
        }

        /**
         * Returns the accumulated contiguous DELTA vector, or {@code null} if index 1 has not drained.
         *
         * @return accumulated vector or {@code null}
         */
        public TokenVector accumulatedDelta() {
            return accumulatedDelta;
        }

        /**
         * Updates the accumulated contiguous DELTA vector.
         *
         * @param accumulatedDelta updated vector
         */
        public void setAccumulatedDelta(TokenVector accumulatedDelta) {
            this.accumulatedDelta = accumulatedDelta;
        }

        /**
         * Returns the attempt metadata carried by the terminal DELTA chunk.
         *
         * @return terminal chunk attempt or {@code null}
         */
        public AttemptUsage terminalDeltaAttempt() {
            return terminalDeltaAttempt;
        }

        /**
         * Records the attempt metadata from the terminal DELTA chunk.
         *
         * @param terminalDeltaAttempt terminal chunk attempt
         */
        public void setTerminalDeltaAttempt(AttemptUsage terminalDeltaAttempt) {
            this.terminalDeltaAttempt = terminalDeltaAttempt;
        }

        /**
         * Returns whether this DELTA source has already finalized its contiguous range {@code 1..N}.
         *
         * @return {@code true} if finalized
         */
        public boolean deltaFinalized() {
            return deltaFinalized;
        }

        /**
         * Marks this DELTA source as finalized.
         *
         * @param deltaFinalized finalized flag
         */
        public void setDeltaFinalized(boolean deltaFinalized) {
            this.deltaFinalized = deltaFinalized;
        }

        /**
         * Returns whether the DELTA buffer cap was exceeded.
         *
         * @return {@code true} if overflowed
         */
        public boolean deltaOverflowed() {
            return deltaOverflowed;
        }

        /**
         * Marks whether the DELTA buffer cap was exceeded.
         *
         * @param deltaOverflowed overflow flag
         */
        public void setDeltaOverflowed(boolean deltaOverflowed) {
            this.deltaOverflowed = deltaOverflowed;
        }
    }

    /**
     * Mutable per-fact projection storing immutable revision history, previews, conflict markers,
     * and per-source stream trackers.
     */
    public static final class FactRecord {
        private final UsageFactId factId;
        private final long firstSeenSeq;
        private final UsageScope scope;
        private final List<RunId> ancestorRunIds;
        private final ModelCallId modelCallId;
        private final AttemptId attemptId;
        private final String agentId;
        private final Operation operation;
        private final Purpose purpose;
        private final Instant initialSubmittedAt;
        private final List<RevisionSnapshot> revisions = new ArrayList<>();
        private final List<PreviewSnapshot> previews = new ArrayList<>();
        private final List<ConflictMarker> conflicts = new ArrayList<>();
        private final Map<String, StreamTracker> sources = new HashMap<>();

        /**
         * Creates a new physical fact record bound to its immutable initial attribution.
         *
         * @param factId deterministic fact identifier
         * @param firstSeenSeq first ledger sequence where this fact appeared
         * @param scope originating scope
         * @param ancestorRunIds validated root-first ancestor runs
         * @param modelCallId logical model call identifier
         * @param attemptId physical attempt identifier
         * @param agentId originating agent identifier
         * @param operation attributed operation
         * @param purpose attributed purpose
         * @param initialSubmittedAt initial submission timestamp bound at first observation
         */
        public FactRecord(
                UsageFactId factId,
                long firstSeenSeq,
                UsageScope scope,
                List<RunId> ancestorRunIds,
                ModelCallId modelCallId,
                AttemptId attemptId,
                String agentId,
                Operation operation,
                Purpose purpose,
                Instant initialSubmittedAt) {
            this.factId = factId;
            this.firstSeenSeq = firstSeenSeq;
            this.scope = scope;
            this.ancestorRunIds = List.copyOf(ancestorRunIds);
            this.modelCallId = modelCallId;
            this.attemptId = attemptId;
            this.agentId = agentId;
            this.operation = operation;
            this.purpose = purpose;
            this.initialSubmittedAt = initialSubmittedAt;
        }

        /**
         * Returns the deterministic fact identifier.
         *
         * @return deterministic fact identifier
         */
        public UsageFactId factId() {
            return factId;
        }

        /**
         * Returns the sequence where this fact first appeared.
         *
         * @return sequence where this fact first appeared
         */
        public long firstSeenSeq() {
            return firstSeenSeq;
        }

        /**
         * Returns the originating scope.
         *
         * @return originating scope
         */
        public UsageScope scope() {
            return scope;
        }

        /**
         * Returns the immutable root-first ancestor run list.
         *
         * @return immutable root-first ancestor run list
         */
        public List<RunId> ancestorRunIds() {
            return ancestorRunIds;
        }

        /**
         * Returns the logical model call identifier.
         *
         * @return logical model call identifier
         */
        public ModelCallId modelCallId() {
            return modelCallId;
        }

        /**
         * Returns the physical attempt identifier.
         *
         * @return physical attempt identifier
         */
        public AttemptId attemptId() {
            return attemptId;
        }

        /**
         * Returns the originating agent identifier.
         *
         * @return originating agent identifier
         */
        public String agentId() {
            return agentId;
        }

        /**
         * Returns the operation category.
         *
         * @return operation category
         */
        public Operation operation() {
            return operation;
        }

        /**
         * Returns the functional purpose.
         *
         * @return functional purpose
         */
        public Purpose purpose() {
            return purpose;
        }

        /**
         * Returns the initial attempt submission timestamp.
         *
         * @return initial attempt submission timestamp
         */
        public Instant initialSubmittedAt() {
            return initialSubmittedAt;
        }

        /**
         * Returns the definitive revision history in ascending revision order.
         *
         * @return definitive revision history in ascending revision order
         */
        public List<RevisionSnapshot> revisions() {
            return revisions;
        }

        /**
         * Returns the provisional preview snapshots in ascending sequence order.
         *
         * @return provisional preview snapshots in ascending sequence order
         */
        public List<PreviewSnapshot> previews() {
            return previews;
        }

        /**
         * Returns the conflict markers in ascending sequence order.
         *
         * @return conflict markers in ascending sequence order
         */
        public List<ConflictMarker> conflicts() {
            return conflicts;
        }

        /**
         * Returns the per-source stream trackers.
         *
         * @return per-source stream trackers
         */
        public Map<String, StreamTracker> sources() {
            return sources;
        }

        /**
         * Returns the current highest authoritative revision number, or {@code 0} if provisional.
         *
         * @return current revision
         */
        public long currentRevision() {
            return revisions.isEmpty() ? 0L : revisions.get(revisions.size() - 1).revision();
        }

        /**
         * Returns the latest authoritative {@link AttemptUsage}, or {@code null} if provisional.
         *
         * @return latest definitive attempt or {@code null}
         */
        public AttemptUsage latestAuthoritative() {
            return revisions.isEmpty() ? null : revisions.get(revisions.size() - 1).attempt();
        }

        /**
         * Resolves the highest authoritative revision with {@code effectiveSeq <= asOfSeq}.
         *
         * @param asOfSeq query watermark
         * @return optional matching revision snapshot
         */
        public Optional<RevisionSnapshot> authoritativeAt(long asOfSeq) {
            RevisionSnapshot best = null;
            for (RevisionSnapshot snap : revisions) {
                if (snap.effectiveSeq() <= asOfSeq) {
                    best = snap;
                } else {
                    break;
                }
            }
            return Optional.ofNullable(best);
        }

        /**
         * Resolves the latest provisional preview with {@code effectiveSeq <= asOfSeq}.
         *
         * @param asOfSeq query watermark
         * @return optional matching preview snapshot
         */
        public Optional<PreviewSnapshot> previewAt(long asOfSeq) {
            PreviewSnapshot best = null;
            for (PreviewSnapshot snap : previews) {
                if (snap.effectiveSeq() <= asOfSeq) {
                    best = snap;
                } else {
                    break;
                }
            }
            return Optional.ofNullable(best);
        }

        /**
         * Checks whether a quarantined conflict occurred after the selected revision and at or before {@code asOfSeq}.
         *
         * @param selectedRevSeq effective sequence of the selected authoritative revision (or {@code 0})
         * @param asOfSeq query watermark
         * @return {@code true} if an unresolved conflict applies at {@code asOfSeq}
         */
        public boolean hasUnresolvedConflictAt(long selectedRevSeq, long asOfSeq) {
            for (ConflictMarker marker : conflicts) {
                if (marker.effectiveSeq() <= asOfSeq && marker.effectiveSeq() > selectedRevSeq) {
                    return true;
                }
            }
            return false;
        }
    }
}
