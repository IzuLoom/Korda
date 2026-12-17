package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.usage.AttemptStatus;
import io.github.izuloom.korda.harness.usage.AttemptUsage;
import io.github.izuloom.korda.harness.usage.BudgetCalculator;
import io.github.izuloom.korda.harness.usage.BudgetInput;
import io.github.izuloom.korda.harness.usage.CallTimings;
import io.github.izuloom.korda.harness.usage.ContextBudget;
import io.github.izuloom.korda.harness.usage.Count;
import io.github.izuloom.korda.harness.usage.CountState;
import io.github.izuloom.korda.harness.usage.Coverage;
import io.github.izuloom.korda.harness.usage.Operation;
import io.github.izuloom.korda.harness.usage.Purpose;
import io.github.izuloom.korda.harness.usage.RawUsageRef;
import io.github.izuloom.korda.harness.usage.RollupOptions;
import io.github.izuloom.korda.harness.usage.StoreCommit;
import io.github.izuloom.korda.harness.usage.StoreEntry;
import io.github.izuloom.korda.harness.usage.StoreHead;
import io.github.izuloom.korda.harness.usage.StreamMode;
import io.github.izuloom.korda.harness.usage.TokenVector;
import io.github.izuloom.korda.harness.usage.UsageAccess;
import io.github.izuloom.korda.harness.usage.UsageObservation;
import io.github.izuloom.korda.harness.usage.UsageScope;
import io.github.izuloom.korda.harness.usage.UsageStore;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Deterministic public-API fixtures, controllable clocks, fake ports, and assertion helpers shared
 * across {@code harness-api} and {@code harness-api.usage} contract test suites.
 */
public final class TestFixtures {
    private static final HexFormat HEX = HexFormat.of();

    /** Canonical UTC baseline timestamp used across deterministic contract fixtures. */
    public static final Instant BASE_TIME = Instant.parse("2030-01-01T00:00:00Z");

    /** Reusable 64-character lowercase SHA-256 digest of {@code "{}"} for contract fixtures. */
    public static final String EMPTY_OBJECT_SHA256 =
            "44136fa355b3678a1146ad16f7e8649e94fb4fc21fe77e8310c060f61caaff8a";

    /** Reusable 64-character lowercase SHA-256 digest of {@code "seed-a"} for contract fixtures. */
    public static final String SAMPLE_SHA256_A = sha256Hex("seed-a");

    /** Reusable 64-character lowercase SHA-256 digest of {@code "seed-b"} for contract fixtures. */
    public static final String SAMPLE_SHA256_B = sha256Hex("seed-b");

    /** Prevents instantiation of this static test utility class. */
    private TestFixtures() {
        throw new UnsupportedOperationException("Static utility class");
    }

    /**
     * Computes lowercase hexadecimal SHA-256 of UTF-8 encoded {@code text}.
     *
     * @param text the input text
     * @return 64-character lowercase hexadecimal digest
     */
    public static String sha256Hex(String text) {
        return sha256Hex(text.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Computes lowercase hexadecimal SHA-256 of raw {@code bytes}.
     *
     * @param bytes the input bytes
     * @return 64-character lowercase hexadecimal digest
     */
    public static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HEX.formatHex(md.digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /**
     * Reads a UTF-8 classpath test resource in full.
     *
     * @param resourcePath absolute classpath resource path (for example {@code "/usage/budget-vectors.json"})
     * @return decoded UTF-8 resource text
     */
    public static String readResource(String resourcePath) {
        try (InputStream in = TestFixtures.class.getResourceAsStream(resourcePath)) {
            if (in == null) {
                throw new IllegalStateException("Missing test resource: " + resourcePath);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read resource " + resourcePath, e);
        }
    }

    /**
     * Creates a bounded daemon thread pool for test execution; callers must shut it down cleanly.
     *
     * @param threads thread count
     * @param prefix thread name prefix
     * @return a configured {@link ExecutorService}
     */
    public static ExecutorService newWorker(int threads, String prefix) {
        AtomicInteger counter = new AtomicInteger(1);
        return Executors.newFixedThreadPool(threads, r -> {
            Thread t = new Thread(r, prefix + "-" + counter.getAndIncrement());
            t.setDaemon(true);
            return t;
        });
    }

    /**
     * Shuts down an {@link ExecutorService} cleanly within a bounded timeout.
     *
     * @param executor the executor to stop, ignored if null
     */
    public static void shutdown(ExecutorService executor) {
        if (executor == null) {
            return;
        }
        executor.shutdown();
        try {
            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                executor.shutdownNow();
                executor.awaitTermination(5, TimeUnit.SECONDS);
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Awaits a {@link CompletionStage} within 10 seconds, unwrapping {@link ExecutionException} and
     * {@link CompletionException} to rethrow runtime causes directly.
     *
     * @param <T> stage result type
     * @param stage the stage to await
     * @return the completed value
     */
    public static <T> T await(CompletionStage<T> stage) {
        try {
            return stage.toCompletableFuture().get(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted while awaiting CompletionStage", e);
        } catch (TimeoutException e) {
            throw new AssertionError("Timed out awaiting CompletionStage", e);
        } catch (ExecutionException e) {
            Throwable cause = unwrap(e.getCause());
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            if (cause instanceof Error err) {
                throw err;
            }
            throw new AssertionError("Unexpected checked exception from stage", cause);
        }
    }

    /**
     * Asserts that {@code stage} fails with a {@link HarnessException} whose {@link Problem#code()}
     * equals {@code expectedCode}.
     *
     * @param stage the stage expected to fail
     * @param expectedCode the required uppercase problem code
     * @return the observed {@link HarnessException}
     */
    public static HarnessException assertHarnessProblem(CompletionStage<?> stage, String expectedCode) {
        try {
            Object value = await(stage);
            fail("Expected HarnessException(" + expectedCode + ") but completed with: " + value);
            return null;
        } catch (HarnessException he) {
            assertNotNull(he.problem(), "HarnessException.problem() must not be null");
            assertEquals(expectedCode, he.problem().code(),
                    "Unexpected problem code: " + he.problem());
            return he;
        }
    }

    /**
     * Unwraps nested {@link CompletionException} and {@link ExecutionException} wrappers.
     *
     * @param throwable the throwable to unwrap
     * @return the underlying root throwable
     */
    public static Throwable unwrap(Throwable throwable) {
        Throwable current = throwable;
        while ((current instanceof CompletionException || current instanceof ExecutionException)
                && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    /**
     * Builds a standard authorized {@link CallContext} anchored at {@code clock}.
     *
     * @param subject caller subject
     * @param namespace caller namespace
     * @param grantRevision authorization grant revision
     * @param idempotencyKey request idempotency key
     * @param clock source clock for deadline computation
     * @return a validated {@link CallContext}
     */
    public static CallContext caller(
            String subject,
            String namespace,
            long grantRevision,
            String idempotencyKey,
            Clock clock) {
        return new CallContext(
                subject,
                namespace,
                Set.of("harness:read", "harness:write", "usage:read"),
                grantRevision,
                "req_" + idempotencyKey,
                "trc_" + idempotencyKey,
                clock.instant().plusSeconds(300),
                idempotencyKey);
    }

    /**
     * Builds a default {@link CallContext} for subject {@code alice} in namespace {@code ns}.
     *
     * @param idempotencyKey idempotency key
     * @param clock source clock
     * @return a validated {@link CallContext}
     */
    public static CallContext defaultCaller(String idempotencyKey, Clock clock) {
        return caller("alice", "ns", 1L, idempotencyKey, clock);
    }

    /**
     * Builds a standard {@link ModelRef} for testing.
     *
     * @return a valid model reference
     */
    public static ModelRef defaultModelRef() {
        return new ModelRef("google", "gemini-test", "v1");
    }

    /**
     * Builds valid {@link GenerationOptions} for testing.
     *
     * @return default generation options
     */
    public static GenerationOptions defaultGenerationOptions() {
        return new GenerationOptions(
                OptionalDouble.of(0.2),
                OptionalDouble.of(0.9),
                1024,
                Optional.empty(),
                Optional.empty(),
                Optional.empty(),
                "AUTO",
                Map.of());
    }

    /**
     * Builds a default {@link ModelSelection} requiring {@link ModelFeature#GENERATE}.
     *
     * @return a valid model selection
     */
    public static ModelSelection defaultModelSelection() {
        return new ModelSelection(
                defaultModelRef(),
                defaultGenerationOptions(),
                Set.of(ModelFeature.GENERATE));
    }

    /**
     * Builds a default {@link ContextPolicy} matching the 1024 reserve / 192 margin defaults.
     *
     * @return a valid context policy
     */
    public static ContextPolicy defaultContextPolicy() {
        return new ContextPolicy("v1", 1024L, 192L, true, true, 10);
    }

    /**
     * Builds the HNS-01 default {@link RunLimits} (16 models, 32 tools, 4 parallel, 1 MiB, 300 s).
     *
     * @return default run limits
     */
    public static RunLimits defaultRunLimits() {
        return new RunLimits(16, 32, 4, 1_048_576L, Duration.ofSeconds(300));
    }

    /**
     * Builds a default {@link Problem} with safe details.
     *
     * @param code uppercase error code
     * @param message safe diagnostic message
     * @return a valid problem record
     */
    public static Problem problem(String code, String message) {
        return new Problem(code, message, false, Optional.empty(), "trace_1", Map.of());
    }

    /**
     * Builds a confirmed {@link Count} at {@code asOf}.
     *
     * @param value nonnegative token count
     * @param asOf observation timestamp
     * @return a confirmed {@link Count}
     */
    public static Count confirmed(long value, Instant asOf) {
        return new Count(OptionalLong.of(value), CountState.CONFIRMED, "provider", asOf, Optional.empty());
    }

    /**
     * Builds a counted {@link Count} at {@code asOf}.
     *
     * @param value nonnegative token count
     * @param asOf measurement timestamp
     * @return a counted {@link Count}
     */
    public static Count counted(long value, Instant asOf) {
        return new Count(OptionalLong.of(value), CountState.COUNTED, "counter", asOf, Optional.empty());
    }

    /**
     * Builds an estimated {@link Count} at {@code asOf}.
     *
     * @param value nonnegative token estimate
     * @param asOf estimate timestamp
     * @return an estimated {@link Count}
     */
    public static Count estimated(long value, Instant asOf) {
        return new Count(OptionalLong.of(value), CountState.ESTIMATED, "estimator", asOf, Optional.empty());
    }

    /**
     * Builds a derived {@link Count} at {@code asOf}.
     *
     * @param value nonnegative derived token count
     * @param asOf derivation timestamp
     * @return a derived {@link Count}
     */
    public static Count derived(long value, Instant asOf) {
        return new Count(OptionalLong.of(value), CountState.DERIVED, "derived", asOf, Optional.empty());
    }

    /**
     * Builds an unknown {@link Count} with an explicit reason at {@code asOf}.
     *
     * @param reason non-blank diagnostic reason
     * @param asOf observation timestamp
     * @return an unknown {@link Count}
     */
    public static Count unknown(String reason, Instant asOf) {
        return new Count(OptionalLong.empty(), CountState.UNKNOWN, "provider", asOf, Optional.of(reason));
    }

    /**
     * Builds a not-applicable {@link Count} with an explicit reason at {@code asOf}.
     *
     * @param reason non-blank applicability reason
     * @param asOf observation timestamp
     * @return a not-applicable {@link Count}
     */
    public static Count notApplicable(String reason, Instant asOf) {
        return new Count(OptionalLong.empty(), CountState.NOT_APPLICABLE, "provider", asOf, Optional.of(reason));
    }

    /**
     * Builds a {@link TokenVector} matching fixture A (1200/300/900/80/20/0/1300).
     *
     * @param asOf observation timestamp
     * @return fixture A token vector
     */
    public static TokenVector vectorA(Instant asOf) {
        return new TokenVector(
                confirmed(1200, asOf),
                confirmed(300, asOf),
                derived(900, asOf),
                confirmed(80, asOf),
                confirmed(20, asOf),
                confirmed(0, asOf),
                confirmed(1300, asOf),
                notApplicable("provider_total_present", asOf),
                Map.of(),
                Optional.empty(),
                OptionalLong.empty(),
                List.of());
    }

    /**
     * Builds a {@link TokenVector} matching fixture B (1600/300/1300/100/40/10/1750).
     *
     * @param asOf observation timestamp
     * @return fixture B token vector
     */
    public static TokenVector vectorB(Instant asOf) {
        return new TokenVector(
                confirmed(1600, asOf),
                confirmed(300, asOf),
                derived(1300, asOf),
                confirmed(100, asOf),
                confirmed(40, asOf),
                confirmed(10, asOf),
                confirmed(1750, asOf),
                notApplicable("provider_total_present", asOf),
                Map.of(),
                Optional.empty(),
                OptionalLong.empty(),
                List.of());
    }

    /**
     * Builds a {@link TokenVector} matching fixture B revision 2 (1600/300/1300/110/40/10/1760).
     *
     * @param asOf observation timestamp
     * @return fixture B revision 2 token vector
     */
    public static TokenVector vectorBRev2(Instant asOf) {
        return new TokenVector(
                confirmed(1600, asOf),
                confirmed(300, asOf),
                derived(1300, asOf),
                confirmed(110, asOf),
                confirmed(40, asOf),
                confirmed(10, asOf),
                confirmed(1760, asOf),
                notApplicable("provider_total_present", asOf),
                Map.of(),
                Optional.empty(),
                OptionalLong.empty(),
                List.of());
    }

    /**
     * Builds a simple confirmed generation {@link TokenVector} with {@code total} tokens as input and providerTotal.
     *
     * @param total total token amount
     * @param asOf observation timestamp
     * @return a valid generation token vector
     */
    public static TokenVector simpleTotalVector(long total, Instant asOf) {
        return new TokenVector(
                confirmed(total, asOf),
                confirmed(0, asOf),
                derived(total, asOf),
                confirmed(0, asOf),
                confirmed(0, asOf),
                confirmed(0, asOf),
                confirmed(total, asOf),
                notApplicable("provider_total_present", asOf),
                Map.of(),
                Optional.empty(),
                OptionalLong.empty(),
                List.of());
    }

    /**
     * Builds an estimated preview {@link TokenVector} with {@code total} tokens.
     *
     * @param total estimated total tokens
     * @param asOf observation timestamp
     * @return an estimated token vector
     */
    public static TokenVector estimatedTotalVector(long total, Instant asOf) {
        return new TokenVector(
                estimated(total, asOf),
                estimated(0, asOf),
                estimated(total, asOf),
                estimated(0, asOf),
                estimated(0, asOf),
                estimated(0, asOf),
                estimated(total, asOf),
                notApplicable("provider_total_present", asOf),
                Map.of(),
                Optional.empty(),
                OptionalLong.empty(),
                List.of());
    }

    /**
     * Builds a {@link CallTimings} record starting at {@code submittedAt}.
     *
     * @param submittedAt submission instant
     * @return default call timings
     */
    public static CallTimings defaultTimings(Instant submittedAt) {
        return new CallTimings(
                submittedAt,
                Optional.of(submittedAt.plusMillis(1)),
                Optional.of(submittedAt.plusMillis(2)),
                Optional.of(submittedAt.plusMillis(3)),
                Optional.of(submittedAt.plusMillis(4)),
                Optional.of(submittedAt.plusMillis(5)),
                Optional.of(Duration.ofMillis(4)),
                Duration.ofMillis(1),
                Duration.ZERO,
                Duration.ZERO,
                Set.of());
    }

    /**
     * Builds a default {@link RollupOptions} with {@code includeChildren=true} and unbounded time/watermark.
     *
     * @return default rollup options
     */
    public static RollupOptions defaultRollup() {
        return new RollupOptions(true, OptionalLong.empty(), Optional.empty(), Optional.empty());
    }

    /**
     * Builds a valid {@link AttemptUsage} for a physical attempt.
     *
     * @param scope call-level usage scope
     * @param attemptId physical attempt identifier
     * @param operation metered operation
     * @param purpose logical purpose
     * @param status attempt status
     * @param vector token vector
     * @param submittedAt submission instant
     * @param rawRef optional raw usage reference
     * @return an {@link AttemptUsage} record
     */
    public static AttemptUsage attemptUsage(
            UsageScope scope,
            AttemptId attemptId,
            Operation operation,
            Purpose purpose,
            AttemptStatus status,
            TokenVector vector,
            Instant submittedAt,
            Optional<RawUsageRef> rawRef) {
        return new AttemptUsage(
                scope,
                scope.modelCallId().orElseThrow(),
                attemptId,
                Optional.of("resp_" + attemptId.value()),
                operation,
                purpose,
                defaultModelRef(),
                Optional.of(defaultModelRef()),
                "proj-unit",
                "us-central1",
                status,
                vector,
                defaultTimings(submittedAt),
                rawRef,
                0L,
                Coverage.COMPLETE,
                List.of());
    }

    /**
     * Builds a {@link UsageObservation} wrapping a physical {@link AttemptUsage}.
     *
     * @param observationId unique observation identifier
     * @param scope call-level usage scope
     * @param ancestors root-first ancestor run IDs excluding originating run
     * @param providerScope provider scope key (for example {@code "cloud"})
     * @param attempt physical attempt usage
     * @param source measurement source identifier
     * @param sourceSeq source sequence index
     * @param mode stream mode
     * @param observedAt observation instant
     * @param authoritativeFinal whether this observation is an authoritative terminal report
     * @param selectedResult whether this attempt is adopted as the logical call result
     * @return a validated {@link UsageObservation}
     */
    public static UsageObservation observation(
            String observationId,
            UsageScope scope,
            List<RunId> ancestors,
            String providerScope,
            AttemptUsage attempt,
            String source,
            long sourceSeq,
            StreamMode mode,
            Instant observedAt,
            boolean authoritativeFinal,
            boolean selectedResult) {
        return new UsageObservation(
                observationId,
                scope,
                ancestors,
                providerScope,
                scope.modelCallId().orElseThrow(),
                "agent-main",
                attempt.operation(),
                attempt.purpose(),
                Optional.of(attempt),
                source,
                sourceSeq,
                mode,
                observedAt,
                authoritativeFinal,
                selectedResult,
                Optional.empty(),
                Optional.empty());
    }

    /**
     * Builds a valid {@link EventHeader} for event tests.
     *
     * @param runId stream run ID
     * @param seq positive event sequence
     * @param eventId unique event identifier
     * @param occurredAt event timestamp
     * @return a valid event header
     */
    public static EventHeader eventHeader(RunId runId, long seq, String eventId, Instant occurredAt) {
        return new EventHeader(1, runId, seq, eventId, occurredAt, "corr_1", Optional.empty(), new Cursor(""));
    }

    /**
     * Builds an immutable {@link ModelCard} with explicit limits and full feature support.
     *
     * @param ref model reference
     * @param inputLimit optional input token limit
     * @param outputLimit optional output token limit
     * @param combinedLimit optional combined window limit
     * @param verifiedAt check timestamp
     * @return a valid {@link ModelCard}
     */
    public static ModelCard supportedModelCard(
            ModelRef ref,
            OptionalLong inputLimit,
            OptionalLong outputLimit,
            OptionalLong combinedLimit,
            Instant verifiedAt) {
        Map<ModelFeature, Support> features = new EnumMap<>(ModelFeature.class);
        for (ModelFeature f : ModelFeature.values()) {
            features.put(f, Support.SUPPORTED);
        }
        ModelCheck check = new ModelCheck(
                ref,
                features,
                ModelReason.AVAILABLE,
                "fixture-catalog",
                "us-central1",
                verifiedAt,
                List.of());
        return new ModelCard(ref, inputLimit, outputLimit, combinedLimit, check);
    }

    /** Thread-safe controllable UTC {@link Clock} for deterministic time and lease tests. */
    public static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;
        private final ZoneId zone;

        /**
         * Creates a UTC mutable clock initialized to {@link #BASE_TIME}.
         */
        public MutableClock() {
            this(BASE_TIME, ZoneOffset.UTC);
        }

        /**
         * Creates a mutable clock at {@code initial} in {@code zone}.
         *
         * @param initial starting instant
         * @param zone time zone
         */
        public MutableClock(Instant initial, ZoneId zone) {
            this.current = new AtomicReference<>(Objects.requireNonNull(initial, "initial"));
            this.zone = Objects.requireNonNull(zone, "zone");
        }

        /**
         * Advances the clock by {@code delta}.
         *
         * @param delta duration to add
         * @return the updated instant
         */
        public Instant advance(Duration delta) {
            return current.updateAndGet(t -> t.plus(delta));
        }

        /**
         * Sets the clock to an exact {@code instant}.
         *
         * @param instant new instant
         */
        public void set(Instant instant) {
            current.set(Objects.requireNonNull(instant, "instant"));
        }

        /** {@inheritDoc} */
        @Override
        public ZoneId getZone() {
            return zone;
        }

        /** {@inheritDoc} */
        @Override
        public Clock withZone(ZoneId zone) {
            return new MutableClock(current.get(), zone);
        }

        /** {@inheritDoc} */
        @Override
        public Instant instant() {
            return current.get();
        }
    }

    /**
     * Controllable in-memory {@link ModelCatalog} fixture supporting custom cards, checks, and
     * unsupported-feature simulations.
     */
    public static final class FakeModelCatalog implements ModelCatalog {
        private final Map<ModelRef, ModelCard> cards = new ConcurrentHashMap<>();
        private final Clock clock;

        /**
         * Creates a fake model catalog preloaded with {@link #defaultModelRef()}.
         *
         * @param clock clock used for verification timestamps
         */
        public FakeModelCatalog(Clock clock) {
            this.clock = Objects.requireNonNull(clock, "clock");
            putCard(supportedModelCard(
                    defaultModelRef(),
                    OptionalLong.of(8192),
                    OptionalLong.of(2048),
                    OptionalLong.of(8192),
                    clock.instant()));
        }

        /**
         * Registers or replaces a {@link ModelCard} in this fixture catalog.
         *
         * @param card model card to store
         */
        public void putCard(ModelCard card) {
            cards.put(card.model(), card);
        }

        /** {@inheritDoc} */
        @Override
        public CompletionStage<Page<ModelCard>> list(ModelFilter filter, Cursor cursor, CallContext caller) {
            List<ModelCard> matched = new ArrayList<>();
            for (ModelCard card : cards.values()) {
                if (matched.size() >= filter.limit()) {
                    break;
                }
                matched.add(card);
            }
            return CompletableFuture.completedFuture(new Page<>(matched, Optional.empty(), 1L));
        }

        /** {@inheritDoc} */
        @Override
        public CompletionStage<ModelCard> describe(ModelRef model, CallContext caller) {
            ModelCard card = cards.get(model);
            if (card == null) {
                return CompletableFuture.failedFuture(
                        new HarnessException(problem("MODEL_UNKNOWN", "Unknown model")));
            }
            return CompletableFuture.completedFuture(card);
        }

        /** {@inheritDoc} */
        @Override
        public CompletionStage<ModelCard> refresh(ModelRef model, CallContext caller) {
            return describe(model, caller).thenApply(c -> {
                ModelCheck refreshed = new ModelCheck(
                        c.check().model(),
                        c.check().features(),
                        c.check().reason(),
                        c.check().provenance(),
                        c.check().location(),
                        clock.instant(),
                        c.check().limitations());
                ModelCard updated = new ModelCard(
                        c.model(), c.inputLimit(), c.outputLimit(), c.combinedLimit(), refreshed);
                cards.put(model, updated);
                return updated;
            });
        }

        /** {@inheritDoc} */
        @Override
        public CompletionStage<ModelCheck> check(ModelSelection selection, CallContext caller) {
            ModelCard card = cards.get(selection.model());
            if (card == null) {
                return CompletableFuture.completedFuture(new ModelCheck(
                        selection.model(),
                        Map.of(),
                        ModelReason.MODEL_UNKNOWN,
                        "fixture-catalog",
                        "us-central1",
                        clock.instant(),
                        List.of("unknown")));
            }
            return CompletableFuture.completedFuture(card.check());
        }

        /** {@inheritDoc} */
        @Override
        public CompletionStage<Head> select(
                BranchId branch, ModelSelection selection, Head expectedHead, CallContext caller) {
            return CompletableFuture.failedFuture(
                    new HarnessException(problem("UNSUPPORTED", "Host catalog does not mutate branches")));
        }
    }

    /**
     * Controllable {@link AgentDriver} fixture with call counters, custom authorization predicate,
     * custom measurement/compaction handlers, and custom drive behavior.
     */
    public static final class FakeAgentDriver implements AgentDriver {
        private final AtomicInteger startCalls = new AtomicInteger();
        private final AtomicInteger stopCalls = new AtomicInteger();
        private final AtomicInteger driveCalls = new AtomicInteger();
        private final AtomicInteger measureCalls = new AtomicInteger();
        private final AtomicInteger compactCalls = new AtomicInteger();
        private final AtomicReference<Throwable> startFailure = new AtomicReference<>();
        private final AtomicReference<Predicate<CallContext>> authPredicate =
                new AtomicReference<>(c -> true);
        private final AtomicReference<BiFunction<RunChannel, Optional<Checkpoint>, CompletionStage<Void>>> driveAction;

        /**
         * Creates a fake agent driver that finishes runs with a single assistant text message.
         */
        public FakeAgentDriver() {
            this.driveAction = new AtomicReference<>((channel, resume) -> {
                MessageDraft draft = new MessageDraft(
                        channel.request().branchId(),
                        Role.ASSISTANT,
                        List.of(new Part.Text("p1", "assistant-ok")),
                        "driver");
                return channel.finish(Optional.of(draft), Optional.empty());
            });
        }

        /**
         * Configures a failure to be returned from {@link #start()}.
         *
         * @param failure throwable to fail start with, or null for normal start
         */
        public void failStartWith(Throwable failure) {
            startFailure.set(failure);
        }

        /**
         * Configures the authorization predicate evaluated by {@link #permits}.
         *
         * @param predicate predicate returning {@code true} when permitted
         */
        public void setAuthPredicate(Predicate<CallContext> predicate) {
            authPredicate.set(Objects.requireNonNull(predicate, "predicate"));
        }

        /**
         * Replaces the behavior executed by {@link #drive(RunChannel, Optional)}.
         *
         * @param action drive callback
         */
        public void setDriveAction(BiFunction<RunChannel, Optional<Checkpoint>, CompletionStage<Void>> action) {
            driveAction.set(Objects.requireNonNull(action, "action"));
        }

        /**
         * Returns the number of times {@link #start()} was invoked.
         *
         * @return start call count
         */
        public int startCalls() {
            return startCalls.get();
        }

        /**
         * Returns the number of times {@link #stop()} was invoked.
         *
         * @return stop call count
         */
        public int stopCalls() {
            return stopCalls.get();
        }

        /**
         * Returns the number of times {@link #drive(RunChannel, Optional)} was invoked.
         *
         * @return drive call count
         */
        public int driveCalls() {
            return driveCalls.get();
        }

        /**
         * Returns the number of times {@link #measure(ContextSnapshot, CallContext)} was invoked.
         *
         * @return measure call count
         */
        public int measureCalls() {
            return measureCalls.get();
        }

        /**
         * Returns the number of times {@link #compact(ContextSnapshot, ContextPolicy, CallContext)} was invoked.
         *
         * @return compact call count
         */
        public int compactCalls() {
            return compactCalls.get();
        }

        /** {@inheritDoc} */
        @Override
        public CompletionStage<Void> start() {
            startCalls.incrementAndGet();
            Throwable failure = startFailure.get();
            if (failure != null) {
                return CompletableFuture.failedFuture(failure);
            }
            return CompletableFuture.completedFuture(null);
        }

        /** {@inheritDoc} */
        @Override
        public CompletionStage<Boolean> permits(String operation, String resourceDigest, CallContext caller) {
            return CompletableFuture.completedFuture(authPredicate.get().test(caller));
        }

        /** {@inheritDoc} */
        @Override
        public CompletionStage<ContextBudget> measure(ContextSnapshot snapshot, CallContext caller) {
            measureCalls.incrementAndGet();
            Instant now = snapshot.preparedAt();
            BudgetInput input = new BudgetInput(
                    snapshot.query().model().model(),
                    snapshot.query().head(),
                    counted(8192, now),
                    counted(2048, now),
                    counted(8192, now),
                    true,
                    snapshot.query().policy().reservedOutput(),
                    snapshot.query().policy().safetyMargin(),
                    counted(1900, now),
                    Optional.empty(),
                    snapshot.components(),
                    snapshot.requestDigest(),
                    snapshot.requestDigest(),
                    now,
                    snapshot.query().policy().hardLimit());
            return CompletableFuture.completedFuture(BudgetCalculator.calculate(input));
        }

        /** {@inheritDoc} */
        @Override
        public CompletionStage<ContextSnapshot> compact(
                ContextSnapshot snapshot, ContextPolicy policy, CallContext caller) {
            compactCalls.incrementAndGet();
            return CompletableFuture.completedFuture(new ContextSnapshot(
                    new SnapshotId("snap_cmp_" + compactCalls.get()),
                    snapshot.query(),
                    sha256Hex(snapshot.requestDigest() + ":compacted"),
                    snapshot.components(),
                    snapshot.exclusionReasons(),
                    snapshot.grantRevision(),
                    snapshot.catalogDigest(),
                    snapshot.preparedAt(),
                    snapshot.budget()));
        }

        /** {@inheritDoc} */
        @Override
        public CompletionStage<Void> drive(RunChannel channel, Optional<Checkpoint> resume) {
            driveCalls.incrementAndGet();
            return driveAction.get().apply(channel, resume);
        }

        /** {@inheritDoc} */
        @Override
        public CompletionStage<Void> stop() {
            stopCalls.incrementAndGet();
            return CompletableFuture.completedFuture(null);
        }
    }

    /**
     * Thread-safe in-memory {@link UsageStore} test fixture enforcing USG-01 duplicate-before-CAS,
     * contiguous sequence allocation, acknowledgment invariants, and fault injection hooks.
     */
    public static final class InMemoryUsageStore implements UsageStore {
        private final int schemaVersion;
        private final boolean durable;
        private final Map<String, PartitionState> partitions = new ConcurrentHashMap<>();
        private final AtomicBoolean failFlush = new AtomicBoolean();
        private final AtomicReference<Runnable> afterCommitHook = new AtomicReference<>();

        /**
         * Creates an ephemeral schema-1 in-memory usage store.
         */
        public InMemoryUsageStore() {
            this(1, false);
        }

        /**
         * Creates an in-memory usage store with explicit {@code schemaVersion} and {@code durable} flags.
         *
         * @param schemaVersion store schema version
         * @param durable whether the store advertises durable persistence
         */
        public InMemoryUsageStore(int schemaVersion, boolean durable) {
            this.schemaVersion = schemaVersion;
            this.durable = durable;
        }

        /**
         * Configures whether subsequent {@link #flush(String, long)} calls fail with {@code STORE_UNAVAILABLE}.
         *
         * @param fail {@code true} to inject flush failure
         */
        public void setFailFlush(boolean fail) {
            failFlush.set(fail);
        }

        /**
         * Installs an optional callback invoked right after a new entry commits (before returning the future).
         *
         * @param hook runnable invoked after commit, or null to clear
         */
        public void setAfterCommitHook(Runnable hook) {
            afterCommitHook.set(hook);
        }

        /**
         * Deletes an entry at {@code seq} from {@code partition} to simulate a durable {@code STORE_GAP}.
         *
         * @param partition partition identifier
         * @param seq committed sequence to remove
         */
        public void deleteSequenceForGapTest(String partition, long seq) {
            PartitionState ps = partitionState(partition);
            synchronized (ps) {
                ps.entries.remove(seq);
            }
        }

        /**
         * Returns a snapshot of all currently persisted entries for {@code partition}.
         *
         * @param partition partition identifier
         * @return immutable list of persisted entries in sequence order
         */
        public List<StoreEntry> allEntries(String partition) {
            PartitionState ps = partitionState(partition);
            synchronized (ps) {
                return List.copyOf(ps.entries.values());
            }
        }

        /**
         * Creates a deep copy of this store's committed state to simulate reopening after a crash.
         *
         * @return a fresh {@link InMemoryUsageStore} containing the same committed rows and watermarks
         */
        public InMemoryUsageStore copyState() {
            InMemoryUsageStore copy = new InMemoryUsageStore(schemaVersion, durable);
            for (Map.Entry<String, PartitionState> e : partitions.entrySet()) {
                PartitionState src = e.getValue();
                PartitionState dst = copy.partitionState(e.getKey());
                synchronized (src) {
                    dst.committed = src.committed;
                    dst.acknowledged = src.acknowledged;
                    dst.entries.putAll(src.entries);
                    dst.sources.putAll(src.sources);
                }
            }
            return copy;
        }

        /**
         * Looks up or creates the synchronized state container for {@code partition}.
         *
         * @param partition partition key
         * @return partition state container
         */
        private PartitionState partitionState(String partition) {
            if (partition == null || partition.isBlank()) {
                throw new IllegalArgumentException("partition must not be blank");
            }
            return partitions.computeIfAbsent(partition, k -> new PartitionState());
        }

        /** {@inheritDoc} */
        @Override
        public CompletionStage<StoreHead> head(String partition) {
            PartitionState ps = partitionState(partition);
            synchronized (ps) {
                return CompletableFuture.completedFuture(
                        new StoreHead(schemaVersion, durable, ps.committed, ps.acknowledged));
            }
        }

        /** {@inheritDoc} */
        @Override
        public CompletionStage<StoreCommit> append(String partition, long expectedSeq, StoreEntry entry) {
            Objects.requireNonNull(entry, "entry");
            PartitionState ps = partitionState(partition);
            StoreCommit result;
            boolean newlyCommitted = false;
            synchronized (ps) {
                SourceRecord existing = ps.sources.get(entry.sourceId());
                if (existing != null) {
                    if (existing.digest.equals(entry.sourceDigest())) {
                        StoreCommit dup = new StoreCommit(
                                true, existing.commit.seq(), existing.commit.factId(), existing.commit.revision());
                        return CompletableFuture.completedFuture(dup);
                    }
                    String code = entry.correction().isPresent()
                            ? "REVISION_CONFLICT"
                            : "OBSERVATION_CONFLICT";
                    return CompletableFuture.failedFuture(
                            new HarnessException(problem(code, "Conflicting source digest")));
                }
                if (expectedSeq != ps.committed) {
                    return CompletableFuture.failedFuture(
                            new HarnessException(problem("STORE_CONFLICT", "Expected sequence mismatch")));
                }
                long nextSeq = Math.addExact(expectedSeq, 1L);
                if (entry.seq() != nextSeq) {
                    return CompletableFuture.failedFuture(
                            new HarnessException(problem("STORE_CONFLICT", "Entry sequence must be expectedSeq+1")));
                }
                ps.entries.put(nextSeq, entry);
                ps.committed = nextSeq;
                StoreCommit committed = new StoreCommit(false, nextSeq, entry.factId(), entry.revision());
                ps.sources.put(entry.sourceId(), new SourceRecord(entry.sourceDigest(), committed));
                result = committed;
                newlyCommitted = true;
            }
            if (newlyCommitted) {
                Runnable hook = afterCommitHook.get();
                if (hook != null) {
                    hook.run();
                }
            }
            return CompletableFuture.completedFuture(result);
        }

        /** {@inheritDoc} */
        @Override
        public CompletionStage<List<StoreEntry>> read(String partition, long after, long through, int limit) {
            if (after < 0 || through < after || limit < 1 || limit > 200) {
                return CompletableFuture.failedFuture(new IllegalArgumentException("Invalid read bounds"));
            }
            PartitionState ps = partitionState(partition);
            synchronized (ps) {
                if (through > ps.committed) {
                    return CompletableFuture.failedFuture(
                            new HarnessException(problem("STORE_GAP", "Read through exceeds committed")));
                }
                List<StoreEntry> out = new ArrayList<>();
                for (long seq = after + 1; seq <= through && out.size() < limit; seq++) {
                    StoreEntry entry = ps.entries.get(seq);
                    if (entry == null) {
                        return CompletableFuture.failedFuture(
                                new HarnessException(problem("STORE_GAP", "Missing committed sequence " + seq)));
                    }
                    out.add(entry);
                }
                return CompletableFuture.completedFuture(List.copyOf(out));
            }
        }

        /** {@inheritDoc} */
        @Override
        public CompletionStage<Long> acknowledge(String partition, long expectedAck, long through) {
            PartitionState ps = partitionState(partition);
            synchronized (ps) {
                if (expectedAck != ps.acknowledged || through < expectedAck || through > ps.committed) {
                    return CompletableFuture.failedFuture(
                            new HarnessException(problem("STORE_CONFLICT", "Invalid acknowledgment watermark")));
                }
                ps.acknowledged = through;
                return CompletableFuture.completedFuture(through);
            }
        }

        /** {@inheritDoc} */
        @Override
        public CompletionStage<Void> flush(String partition, long through) {
            if (failFlush.get()) {
                return CompletableFuture.failedFuture(
                        new HarnessException(problem("STORE_UNAVAILABLE", "Injected flush failure")));
            }
            PartitionState ps = partitionState(partition);
            synchronized (ps) {
                if (through < 0 || through > ps.committed) {
                    return CompletableFuture.failedFuture(
                            new HarnessException(problem("STORE_CONFLICT", "Flush watermark out of bounds")));
                }
            }
            return CompletableFuture.completedFuture(null);
        }

        /** Mutable per-partition storage state guarded by its monitor. */
        private static final class PartitionState {
            private long committed;
            private long acknowledged;
            private final TreeMap<Long, StoreEntry> entries = new TreeMap<>();
            private final Map<String, SourceRecord> sources = new LinkedHashMap<>();

            /** Initializes an empty partition at sequence 0. */
            private PartitionState() {}
        }

        /** Immutable deduplication record mapping source ID to digest and original commit. */
        private record SourceRecord(String digest, StoreCommit commit) {}
    }

    /**
     * Controllable {@link UsageAccess} fixture supporting per-subject summary and raw auditor grants.
     */
    public static final class FakeUsageAccess implements UsageAccess {
        private final AtomicReference<TriPredicate> predicate =
                new AtomicReference<>((scope, raw, caller) ->
                        scope.namespace().equals(caller.namespace())
                                && (!raw || caller.scopes().contains("usage:raw")));
        private final Clock clock;

        /**
         * Creates a fake usage access controller bound to {@code clock}.
         *
         * @param clock clock used for preview budgets
         */
        public FakeUsageAccess(Clock clock) {
            this.clock = Objects.requireNonNull(clock, "clock");
        }

        /**
         * Replaces the authorization policy evaluated on each usage read or watch batch.
         *
         * @param customPredicate authorization predicate
         */
        public void setPolicy(TriPredicate customPredicate) {
            predicate.set(Objects.requireNonNull(customPredicate, "customPredicate"));
        }

        /** {@inheritDoc} */
        @Override
        public CompletionStage<Boolean> permits(UsageScope scope, boolean raw, CallContext caller) {
            return CompletableFuture.completedFuture(predicate.get().test(scope, raw, caller));
        }

        /** {@inheritDoc} */
        @Override
        public CompletionStage<ContextBudget> context(ContextQuery query, CallContext caller) {
            Instant now = clock.instant();
            String digest = sha256Hex(query.sessionId().value() + ":" + query.head().revision());
            BudgetInput input = new BudgetInput(
                    query.model().model(),
                    query.head(),
                    counted(8192, now),
                    counted(2048, now),
                    counted(8192, now),
                    true,
                    query.policy().reservedOutput(),
                    query.policy().safetyMargin(),
                    counted(1900, now),
                    Optional.empty(),
                    List.of(),
                    digest,
                    digest,
                    now,
                    query.policy().hardLimit());
            return CompletableFuture.completedFuture(BudgetCalculator.calculate(input));
        }

        /** Functional predicate over usage scope, raw-audit flag, and caller context. */
        @FunctionalInterface
        public interface TriPredicate {
            /**
             * Evaluates whether {@code caller} may access {@code scope} with {@code raw} privileges.
             *
             * @param scope target usage scope
             * @param raw {@code true} for raw audit lookup, {@code false} for summary access
             * @param caller authenticated caller context
             * @return {@code true} if authorized
             */
            boolean test(UsageScope scope, boolean raw, CallContext caller);
        }
    }

    /**
     * Minimal valid closed-object {@link ToolCodec} over JSON string payloads for tool tests.
     */
    public static final class SimpleJsonCodec implements ToolCodec<String> {
        private final String schema;
        private final String digest;

        /**
         * Creates a codec with a default valid closed-object JSON schema.
         */
        public SimpleJsonCodec() {
            this("{\"type\":\"object\",\"properties\":{\"x\":{\"type\":\"string\"}},\"additionalProperties\":false}");
        }

        /**
         * Creates a codec with an explicit {@code schema} and computed SHA-256 digest.
         *
         * @param schema raw UTF-8 schema declaration
         */
        public SimpleJsonCodec(String schema) {
            this(schema, sha256Hex(schema));
        }

        /**
         * Creates a codec with an explicit {@code schema} and explicit {@code digest} (for mismatch tests).
         *
         * @param schema raw UTF-8 schema declaration
         * @param digest declared schema SHA-256 digest
         */
        public SimpleJsonCodec(String schema, String digest) {
            this.schema = schema;
            this.digest = digest;
        }

        /** {@inheritDoc} */
        @Override
        public String schemaJson() {
            return schema;
        }

        /** {@inheritDoc} */
        @Override
        public String schemaDigest() {
            return digest;
        }

        /** {@inheritDoc} */
        @Override
        public String decode(String json) {
            Objects.requireNonNull(json, "json");
            return json;
        }

        /** {@inheritDoc} */
        @Override
        public String encode(String value) {
            Objects.requireNonNull(value, "value");
            return value;
        }
    }
}
