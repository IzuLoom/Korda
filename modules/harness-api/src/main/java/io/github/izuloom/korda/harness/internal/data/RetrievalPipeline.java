package io.github.izuloom.korda.harness.internal.data;

import io.github.izuloom.korda.harness.AgentDriver;
import io.github.izuloom.korda.harness.CallContext;
import io.github.izuloom.korda.harness.Citation;
import io.github.izuloom.korda.harness.Cursor;
import io.github.izuloom.korda.harness.Direction;
import io.github.izuloom.korda.harness.Hit;
import io.github.izuloom.korda.harness.Problem;
import io.github.izuloom.korda.harness.QuerySpec;
import io.github.izuloom.korda.harness.RankingPolicy;
import io.github.izuloom.korda.harness.Retrieval;
import io.github.izuloom.korda.harness.RetrievalPage;
import io.github.izuloom.korda.harness.RetrievalPlan;
import io.github.izuloom.korda.harness.SourceRef;
import io.github.izuloom.korda.harness.internal.Validation;
import io.github.izuloom.korda.harness.internal.store.ScopeChecks;
import java.math.BigInteger;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletionStage;

/**
 * Pure exact-rational RRF60 retrieval fusion ({@link #fuse(RetrievalPlan, Map)}) and policy-enforcing
 * wrapper around an optional host-supplied {@link Retrieval} port.
 */
public final class RetrievalPipeline implements Retrieval {
    /** Maximum number of independent ranked streams accepted by fusion. */
    public static final int MAX_STREAMS = 16;

    /** Maximum number of hits accepted per ranked stream. */
    public static final int MAX_HITS_PER_STREAM = 1_000;

    /** RRF denominator constant k=60. */
    private static final long RRF_K = 60L;

    private final Optional<Retrieval> delegate;
    private final AgentDriver driver;
    private final Clock clock;
    private final String app;

    /**
     * Creates a policy-enforcing {@link Retrieval} facade.
     *
     * @param delegate optional host-provided retrieval port
     * @param driver trusted agent driver for authorization
     * @param clock borrowed UTC clock
     * @param app configured application identifier
     */
    public RetrievalPipeline(
            Optional<Retrieval> delegate,
            AgentDriver driver,
            Clock clock,
            String app) {
        this.delegate = Validation.requireOptional(delegate, "delegate");
        this.driver = Validation.requireNonNull(driver, "driver");
        this.clock = Validation.requireNonNull(clock, "clock");
        this.app = Validation.requireNonBlank(app, "app");
    }

    /**
     * Deterministically fuses terminal ranked stream pages using exact {@link BigInteger} RRF60
     * reciprocal-rank rational sums, unsigned UTF-8 tuple tie-breaking, and round-to-nearest-even
     * IEEE-754 binary64 projection.
     *
     * @param plan authorized retrieval plan binding allowed sources and {@code topK}
     * @param streams map of host stream names to terminal {@link RetrievalPage} instances
     * @return fused {@link RetrievalPage} with {@code scoreKind="RRF60"}, {@link Direction#HIGHER_FIRST},
     *         trimmed to {@code plan.query().topK()}, and sorted unavailable source problems
     * @throws NullPointerException if {@code plan}, {@code streams}, or any stream key/page is null
     * @throws IllegalArgumentException if stream names, scores, directions, or non-terminal pages are invalid
     * @throws io.github.izuloom.korda.harness.HarnessException with {@code SOURCE_CONFLICT}, {@code DENIED}, or {@code LIMIT}
     */
    public static RetrievalPage fuse(RetrievalPlan plan, Map<String, RetrievalPage> streams) {
        Validation.requireNonNull(plan, "plan");
        Validation.requireNonNull(streams, "streams");
        if (streams.size() > MAX_STREAMS) {
            throw ScopeChecks.exception("LIMIT", "Retrieval fusion exceeds maximum 16 streams", false, "fuse");
        }

        // Sort stream names in unsigned UTF-8 byte order for insertion-order independence.
        TreeMap<String, RetrievalPage> orderedStreams = new TreeMap<>(ScopeChecks::compareUtf8Unsigned);
        for (Map.Entry<String, RetrievalPage> e : streams.entrySet()) {
            String streamName = Validation.requireNonNull(e.getKey(), "stream key");
            RetrievalPage page = Validation.requireNonNull(e.getValue(), "stream page");
            validateStreamName(streamName);
            if (page.next().isPresent()) {
                throw new IllegalArgumentException("fuse accepts only terminal stream pages (next must be empty)");
            }
            if (page.hits().size() > MAX_HITS_PER_STREAM) {
                throw ScopeChecks.exception("LIMIT", "Stream exceeds maximum 1000 hits", false, "fuse");
            }
            orderedStreams.put(streamName, page);
        }

        // Index authorized sources by (origin, sourceId, version) -> digest.
        Map<SourceIdentity, String> authorizedByIdentity = new HashMap<>();
        for (SourceRef sr : plan.authorizedSources()) {
            SourceIdentity sid = new SourceIdentity(sr.origin(), sr.sourceId(), sr.version());
            String prior = authorizedByIdentity.putIfAbsent(sid, sr.digest());
            if (prior != null && !prior.equals(sr.digest())) {
                throw ScopeChecks.exception(
                        "SOURCE_CONFLICT", "Conflicting digests in authorizedSources for same source version", false, "fuse");
            }
        }

        Map<String, Direction> metricDirections = new HashMap<>();
        Map<ChunkIdentity, Candidate> candidates = new HashMap<>();
        TreeMap<SourceRef, Problem> unavailable = new TreeMap<>(RetrievalPipeline::compareSourceRef);

        for (Map.Entry<String, RetrievalPage> streamEntry : orderedStreams.entrySet()) {
            RetrievalPage page = streamEntry.getValue();

            // Merge unavailable sources keeping first stream's problem in sorted stream order.
            for (Map.Entry<SourceRef, Problem> u : page.unavailable().entrySet()) {
                unavailable.putIfAbsent(u.getKey(), u.getValue());
            }

            Set<ChunkIdentity> seenInStream = new HashSet<>();
            int rank = 0;
            for (Hit hit : page.hits()) {
                Validation.requireNonNull(hit, "hit");
                Validation.requireFinite(hit.score(), "hit.score");
                Direction existingDir = metricDirections.putIfAbsent(hit.scoreKind(), hit.direction());
                if (existingDir != null && existingDir != hit.direction()) {
                    throw new IllegalArgumentException(
                            "Inconsistent score direction for metric " + hit.scoreKind());
                }

                ChunkIdentity cid = new ChunkIdentity(
                        hit.source().origin(),
                        hit.source().sourceId(),
                        hit.source().version(),
                        hit.chunkId());

                // Check cross-occurrence consistency BEFORE authorization so digest substitution yields SOURCE_CONFLICT.
                Candidate existing = candidates.get(cid);
                if (existing != null) {
                    if (!sameIdentityPayload(existing.representative, hit)) {
                        throw ScopeChecks.exception(
                                "SOURCE_CONFLICT",
                                "Conflicting payload, locator, or source digest for chunk " + hit.chunkId(),
                                false,
                                "fuse");
                    }
                }

                SourceIdentity sid = new SourceIdentity(
                        hit.source().origin(), hit.source().sourceId(), hit.source().version());
                String authDigest = authorizedByIdentity.get(sid);
                if (authDigest == null) {
                    throw ScopeChecks.exception(
                            "DENIED", "Hit source is not present in RetrievalPlan.authorizedSources", false, "fuse");
                }
                if (!authDigest.equals(hit.source().digest())) {
                    throw ScopeChecks.exception(
                            "SOURCE_CONFLICT",
                            "Hit source digest differs from authorized source digest",
                            false,
                            "fuse");
                }

                // Deduplicate within each ranked stream keeping first occurrence.
                if (!seenInStream.add(cid)) {
                    continue;
                }
                rank++;
                if (existing == null) {
                    existing = new Candidate(cid, hit);
                    candidates.put(cid, existing);
                }
                existing.addReciprocalRank(rank);
            }
        }

        List<Candidate> ranked = new ArrayList<>(candidates.values());
        ranked.sort((a, b) -> {
            // Descending exact rational comparison: b.num/b.den vs a.num/a.den
            int scoreCmp = b.num.multiply(a.den).compareTo(a.num.multiply(b.den));
            if (scoreCmp != 0) {
                return scoreCmp;
            }
            return compareChunkIdentity(a.id, b.id);
        });

        int topK = Math.min(plan.query().topK(), ranked.size());
        List<Hit> outHits = new ArrayList<>(topK);
        for (int i = 0; i < topK; i++) {
            Candidate c = ranked.get(i);
            Hit rep = c.representative;
            double score = rationalToBinary64NearestEven(c.num, c.den);
            outHits.add(new Hit(
                    rep.chunkId(),
                    rep.source(),
                    rep.locator(),
                    rep.text(),
                    rep.blob(),
                    "RRF60",
                    Direction.HIGHER_FIRST,
                    score,
                    rep.digest()));
        }

        Map<SourceRef, Problem> orderedUnavailable = new LinkedHashMap<>(unavailable);
        return new RetrievalPage(outHits, Collections.unmodifiableMap(orderedUnavailable), Optional.empty());
    }

    /**
     * Converts a positive reduced rational {@code n / d} to the exact round-to-nearest-even
     * IEEE-754 binary64 {@code double}.
     *
     * @param num positive numerator
     * @param den positive denominator
     * @return nearest-even binary64 double
     */
    public static double rationalToBinary64NearestEven(BigInteger num, BigInteger den) {
        if (num.signum() <= 0 || den.signum() <= 0) {
            throw new IllegalArgumentException("Rational must be strictly positive");
        }
        int e = num.bitLength() - den.bitLength();
        while (compareAgainstPowerOfTwo(num, den, e) < 0) {
            e--;
        }
        while (compareAgainstPowerOfTwo(num, den, e + 1) >= 0) {
            e++;
        }
        int shift = 52 - e;
        BigInteger scaledNum;
        BigInteger scaledDen;
        if (shift >= 0) {
            scaledNum = num.shiftLeft(shift);
            scaledDen = den;
        } else {
            scaledNum = num;
            scaledDen = den.shiftLeft(-shift);
        }
        BigInteger[] qr = scaledNum.divideAndRemainder(scaledDen);
        BigInteger q = qr[0];
        BigInteger rem = qr[1];
        int cmp = rem.shiftLeft(1).compareTo(scaledDen);
        if (cmp > 0 || (cmp == 0 && q.testBit(0))) {
            q = q.add(BigInteger.ONE);
        }
        return Math.scalb(q.doubleValue(), e - 52);
    }

    /**
     * Compares {@code num / den} against {@code 2^exp} using exact integer shifting.
     *
     * @param num positive numerator
     * @param den positive denominator
     * @param exp binary exponent
     * @return negative, zero, or positive as {@code num/den <, =, > 2^exp}
     */
    private static int compareAgainstPowerOfTwo(BigInteger num, BigInteger den, int exp) {
        if (exp >= 0) {
            return num.compareTo(den.shiftLeft(exp));
        }
        return num.shiftLeft(-exp).compareTo(den);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<RetrievalPlan> plan(QuerySpec query, CallContext caller) {
        Validation.requireNonNull(query, "query");
        Validation.requireNonNull(caller, "caller");
        if (delegate.isEmpty()) {
            return ScopeChecks.failedStage("UNSUPPORTED", "Retrieval port is not configured", false, caller.traceId());
        }
        return ScopeChecks.authorize(
                        driver, clock, "Retrieval.plan", app, Map.of("topK", query.topK()), caller)
                .thenCompose(scope -> delegate.get().plan(query, caller));
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<RetrievalPage> retrieve(RetrievalPlan plan, CallContext caller) {
        Validation.requireNonNull(plan, "plan");
        Validation.requireNonNull(caller, "caller");
        if (delegate.isEmpty()) {
            return ScopeChecks.failedStage("UNSUPPORTED", "Retrieval port is not configured", false, caller.traceId());
        }
        return ScopeChecks.authorize(
                        driver, clock, "Retrieval.retrieve", app, Map.of("policyDigest", plan.policyDigest()), caller)
                .thenCompose(scope -> {
                    if (plan.grantRevision() != caller.grantRevision()) {
                        return ScopeChecks.failedStage("DENIED", "Retrieval plan grant revision is stale", false, caller.traceId());
                    }
                    if (!clock.instant().isBefore(plan.query().deadline())) {
                        return ScopeChecks.failedStage("DEADLINE_EXCEEDED", "Retrieval query deadline expired", false, caller.traceId());
                    }
                    return delegate.get().retrieve(plan, caller);
                });
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<RetrievalPage> next(RetrievalPlan plan, Cursor after, CallContext caller) {
        Validation.requireNonNull(plan, "plan");
        Validation.requireNonNull(after, "after");
        Validation.requireNonNull(caller, "caller");
        if (delegate.isEmpty()) {
            return ScopeChecks.failedStage("UNSUPPORTED", "Retrieval port is not configured", false, caller.traceId());
        }
        return ScopeChecks.authorize(
                        driver, clock, "Retrieval.next", app,
                        Map.of("policyDigest", plan.policyDigest(), "cursor", after.value()), caller)
                .thenCompose(scope -> {
                    if (plan.grantRevision() != caller.grantRevision()) {
                        return ScopeChecks.failedStage("DENIED", "Retrieval plan grant revision is stale", false, caller.traceId());
                    }
                    return delegate.get().next(plan, after, caller);
                });
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<RetrievalPage> merge(
            RetrievalPlan plan,
            Map<String, RetrievalPage> streams,
            CallContext caller) {
        Validation.requireNonNull(plan, "plan");
        Validation.requireNonNull(streams, "streams");
        Validation.requireNonNull(caller, "caller");
        return ScopeChecks.authorize(
                        driver, clock, "Retrieval.merge", app, Map.of("policyDigest", plan.policyDigest()), caller)
                .thenApply(scope -> {
                    if (plan.grantRevision() != caller.grantRevision()) {
                        throw ScopeChecks.exception("DENIED", "Retrieval plan grant revision is stale", false, caller.traceId());
                    }
                    if (!clock.instant().isBefore(plan.query().deadline())) {
                        throw ScopeChecks.exception("DEADLINE_EXCEEDED", "Retrieval plan deadline expired", false, caller.traceId());
                    }
                    return fuse(plan, streams);
                });
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<RetrievalPage> rerank(RetrievalPage page, RankingPolicy policy, CallContext caller) {
        Validation.requireNonNull(page, "page");
        Validation.requireNonNull(policy, "policy");
        Validation.requireNonNull(caller, "caller");
        if (delegate.isEmpty()) {
            return ScopeChecks.failedStage("UNSUPPORTED", "Retrieval port is not configured", false, caller.traceId());
        }
        return ScopeChecks.authorize(
                        driver, clock, "Retrieval.rerank", app, Map.of("policyVersion", policy.version()), caller)
                .thenCompose(scope -> delegate.get().rerank(page, policy, caller));
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<Citation> cite(Hit hit, CallContext caller) {
        Validation.requireNonNull(hit, "hit");
        Validation.requireNonNull(caller, "caller");
        if (delegate.isEmpty()) {
            return ScopeChecks.failedStage("UNSUPPORTED", "Retrieval port is not configured", false, caller.traceId());
        }
        if (hit.text().isPresent()) {
            int scalars = Validation.scalarCount(hit.text().get());
            if (hit.locator().end() > scalars) {
                return ScopeChecks.failedStage(
                        "INVALID_ARGUMENT", "Citation locator scalar end exceeds hit text length", false, caller.traceId());
            }
        }
        return ScopeChecks.authorize(
                        driver, clock, "Retrieval.cite", app, Map.of("chunkId", hit.chunkId(), "digest", hit.digest()), caller)
                .thenCompose(scope -> delegate.get().cite(hit, caller));
    }

    /**
     * Returns whether an external {@link Retrieval} provider is configured.
     *
     * @return {@code true} if configured
     */
    public boolean isEnabled() {
        return delegate.isPresent();
    }

    /**
     * Validates a ranked stream name is 1..128 printable ASCII characters.
     *
     * @param name stream name
     */
    private static void validateStreamName(String name) {
        if (name.isEmpty() || name.length() > 128) {
            throw new IllegalArgumentException("Stream name must be 1..128 ASCII characters");
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c < 0x21 || c > 0x7E) {
                throw new IllegalArgumentException("Stream name must contain printable non-whitespace ASCII only");
            }
        }
    }

    /**
     * Checks that two occurrences of the same {@link ChunkIdentity} have identical source digest,
     * locator, payload, and hit digest.
     *
     * @param a first hit
     * @param b subsequent hit
     * @return {@code true} if consistent
     */
    private static boolean sameIdentityPayload(Hit a, Hit b) {
        return a.source().digest().equals(b.source().digest())
                && a.locator().equals(b.locator())
                && Objects.equals(a.text(), b.text())
                && Objects.equals(a.blob(), b.blob())
                && a.digest().equals(b.digest());
    }

    /**
     * Compares two {@link ChunkIdentity} tuples in unsigned UTF-8 byte order.
     *
     * @param a first tuple
     * @param b second tuple
     * @return negative, zero, or positive
     */
    private static int compareChunkIdentity(ChunkIdentity a, ChunkIdentity b) {
        int c = ScopeChecks.compareUtf8Unsigned(a.origin(), b.origin());
        if (c != 0) {
            return c;
        }
        c = ScopeChecks.compareUtf8Unsigned(a.sourceId(), b.sourceId());
        if (c != 0) {
            return c;
        }
        c = ScopeChecks.compareUtf8Unsigned(a.version(), b.version());
        if (c != 0) {
            return c;
        }
        return ScopeChecks.compareUtf8Unsigned(a.chunkId(), b.chunkId());
    }

    /**
     * Compares two {@link SourceRef} values in unsigned UTF-8 binary key order.
     *
     * @param a first source ref
     * @param b second source ref
     * @return negative, zero, or positive
     */
    private static int compareSourceRef(SourceRef a, SourceRef b) {
        return Comparator.comparing(SourceRef::origin, ScopeChecks::compareUtf8Unsigned)
                .thenComparing(SourceRef::sourceId, ScopeChecks::compareUtf8Unsigned)
                .thenComparing(SourceRef::version, ScopeChecks::compareUtf8Unsigned)
                .thenComparing(SourceRef::digest, ScopeChecks::compareUtf8Unsigned)
                .compare(a, b);
    }

    /** Source version identity key excluding digest. */
    private record SourceIdentity(String origin, String sourceId, String version) {}

    /** Canonical chunk identity tuple for deduplication and tie-breaking. */
    private record ChunkIdentity(String origin, String sourceId, String version, String chunkId) {}

    /** Mutable RRF60 accumulator for one deduplicated chunk across ranked streams. */
    private static final class Candidate {
        private final ChunkIdentity id;
        private final Hit representative;
        private BigInteger num = BigInteger.ZERO;
        private BigInteger den = BigInteger.ONE;

        /**
         * Creates a candidate initialized with the lexically first contributing stream's representative hit.
         *
         * @param id chunk identity tuple
         * @param representative representative hit
         */
        private Candidate(ChunkIdentity id, Hit representative) {
            this.id = id;
            this.representative = representative;
        }

        /**
         * Adds {@code 1 / (60 + rank)} using exact reduced {@link BigInteger} rational arithmetic.
         *
         * @param rank 1-based rank within the contributing stream
         */
        private void addReciprocalRank(int rank) {
            BigInteger d = BigInteger.valueOf(RRF_K + rank);
            BigInteger nextNum = num.multiply(d).add(den);
            BigInteger nextDen = den.multiply(d);
            BigInteger g = nextNum.gcd(nextDen);
            this.num = nextNum.divide(g);
            this.den = nextDen.divide(g);
        }
    }
}
