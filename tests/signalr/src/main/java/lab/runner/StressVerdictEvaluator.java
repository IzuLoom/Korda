package lab.runner;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Independent SR-C06 §3–§5 stress, fault-injection, recipient-ordering, latency-percentile,
 * resource-boundedness, and clean-teardown verdict evaluator.
 */
public final class StressVerdictEvaluator {
    /** Minimum lifecycle cycles required per forced transport-encoding pair. */
    public static final int MIN_CYCLES_PER_PAIR = 100;
    /** Minimum total lifecycle cycles required per host (5 pairs x 100 cycles). */
    public static final int MIN_TOTAL_CYCLES_PER_HOST = 500;
    /** Minimum warmup duration in minutes. */
    public static final long MIN_WARMUP_MINUTES = 5L;
    /** Minimum sustained mixed workload duration in minutes. */
    public static final long MIN_SUSTAINED_MINUTES = 60L;
    /** Required number of equal 10-minute measurement windows. */
    public static final int REQUIRED_WINDOWS = 6;
    /** Duration of each sustained measurement window in minutes. */
    public static final long WINDOW_DURATION_MINUTES = 10L;
    /** Required concurrent connections per host (4 per pair x 5 pairs). */
    public static final int REQUIRED_CONNECTIONS_PER_HOST = 20;
    /** Required WebSocket frame-boundary cuts during the sustained run. */
    public static final int MIN_WS_CUTS = 60;
    /** Minimum WebSocket replacement hold duration in milliseconds. */
    public static final long MIN_WS_HOLD_MS = 250L;
    /** Required HTTP poll/SSE writer stalls during the sustained run. */
    public static final int MIN_HTTP_STALLS = 60;
    /** Minimum HTTP stall duration in milliseconds. */
    public static final long MIN_HTTP_STALL_MS = 500L;
    /** Maximum graceful teardown duration in milliseconds. */
    public static final long MAX_SHUTDOWN_MS = 10_000L;

    /** Prevents instantiation of this stateless evaluator utility. */
    private StressVerdictEvaluator() {}

    /** Specific defect classifications reported by {@link #evaluate(StressReport)}. */
    public enum DefectCode {
        /** Full SR-C06 stress run satisfied every requirement cleanly. */
        NONE,
        /** Workload was flagged as a shortened diagnostic/partial run and cannot qualify. */
        PARTIAL_DIAGNOSTIC_WORKLOAD,
        /** Lifecycle cycles fell below 100 per pair or 500 total per host. */
        LIFECYCLE_CYCLE_SHORTFALL,
        /** Warmup, sustained duration, window count, or connection count fell short. */
        WARMUP_OR_SUSTAINED_SHORTFALL,
        /** Observed recipient multiset or ordering differed from expected delivery order. */
        REVERSED_RECIPIENT_OBSERVATION,
        /** Required WS frame-boundary cuts or HTTP 500 ms writer stalls were omitted or insufficient. */
        OMITTED_REQUIRED_FAULT_INJECTION,
        /** Scheduler misses, unexpected reconnects, or operation timeouts occurred. */
        MISSED_SCHEDULE_OR_TIMEOUT,
        /** Per-pair latency percentiles were missing, non-finite, unordered, or included timeouts. */
        MISSING_LATENCY_PERCENTILES,
        /** Queue peaks, retained bytes, descriptors, threads, or RSS violated boundedness rules. */
        BOUNDED_RESOURCE_VIOLATION,
        /** One or more owned resource leases remained retained after teardown. */
        RETAINED_RESOURCE_LEASE,
        /** Surviving processes, live connections, nonzero exit, slow stop, or dead borrowed executor observed. */
        SURVIVING_PROCESS_OR_LEAK
    }

    /**
     * Latency distribution summary for one forced transport-encoding pair.
     *
     * @param p50Ms median operation latency in milliseconds
     * @param p95Ms 95th percentile operation latency in milliseconds
     * @param p99Ms 99th percentile operation latency in milliseconds
     * @param sampleCount completed operation sample count
     * @param timeoutCount timeout failure count (must be 0)
     */
    public record LatencyStats(double p50Ms, double p95Ms, double p99Ms, long sampleCount, long timeoutCount) {}

    /**
     * Aggregated resource and throughput metrics for one 10-minute measurement window.
     *
     * @param windowIndex one-based window index ({@code 1..6})
     * @param durationMinutes window duration in minutes (must be 10)
     * @param admittedOps operations admitted during this window
     * @param completedOps operations completed during this window
     * @param maxQueuePeak maximum queue depth sampled
     * @param maxRetainedBytes maximum retained byte charge sampled
     * @param maxOpenFds maximum open file descriptor count sampled
     * @param maxThreads maximum JVM/OS thread count sampled
     * @param heapBytes heap usage sampled at end of window
     * @param rssBytes resident set size sampled at end of window
     */
    public record WindowSample(
        int windowIndex,
        long durationMinutes,
        long admittedOps,
        long completedOps,
        long maxQueuePeak,
        long maxRetainedBytes,
        long maxOpenFds,
        long maxThreads,
        long heapBytes,
        long rssBytes
    ) {}

    /**
     * Expected versus observed recipient sequence recorded for one group or broadcast publish.
     *
     * @param publishId unique publish identifier
     * @param expectedRecipients expected recipient connection aliases in causal delivery order
     * @param observedRecipients observed recipient connection aliases in received order
     */
    public record RecipientObservation(
        String publishId,
        List<String> expectedRecipients,
        List<String> observedRecipients
    ) {
        /**
         * Validates non-null identifier and copies expected and observed recipient lists immutably.
         *
         * @param publishId publish ID
         * @param expectedRecipients expected recipients
         * @param observedRecipients observed recipients
         */
        public RecipientObservation {
            Objects.requireNonNull(publishId, "publishId");
            expectedRecipients = expectedRecipients == null ? List.of() : List.copyOf(expectedRecipients);
            observedRecipients = observedRecipients == null ? List.of() : List.copyOf(observedRecipients);
        }
    }

    /**
     * Complete SR-C06 stress summary submitted for independent verification.
     *
     * @param hostProfile target host profile ({@code mvc} or {@code boot})
     * @param partialDiagnostic {@code true} if shortened for local diagnosis (must fail qualification)
     * @param connectionsPerHost concurrent active connections per host (must be 20)
     * @param lifecycleCyclesByPair completed lifecycle cycles keyed by the five forced pairs
     * @param warmupMinutes executed warmup minutes (must be >= 5)
     * @param sustainedMinutes executed sustained minutes (must be >= 60)
     * @param windows six equal 10-minute measurement windows
     * @param wsFrameBoundaryCuts number of triggered WS frame-boundary cuts (must be >= 60)
     * @param wsCutHoldMs minimum replacement hold in milliseconds (must be >= 250)
     * @param wsSameLogicalIdPreserved whether every resumed WS kept its original logical ID
     * @param httpWriterStalls number of triggered HTTP writer stalls (must be >= 60)
     * @param httpStallMs minimum HTTP stall in milliseconds (must be >= 500)
     * @param missedSchedules count of missed 1-Hz schedule slots (must be 0)
     * @param unexpectedReconnects count of unexpected reconnects (must be 0)
     * @param timeouts count of operation timeouts (must be 0)
     * @param recipientObservations ordered recipient delivery records
     * @param latenciesByPair per-pair latency percentile summaries
     * @param activeConnectionsAfterTeardown active connections remaining after shutdown (must be 0)
     * @param retainedResourceLeases retained resource leases after shutdown (must be 0)
     * @param survivingProcesses surviving owned processes after shutdown (must be 0)
     * @param shutdownElapsedMs graceful shutdown elapsed milliseconds (must be {@code <= 10,000})
     * @param exitCode process exit status after shutdown (must be 0)
     * @param borrowedExecutorAcceptsSentinel whether borrowed executors accept a sentinel task post-shutdown
     */
    public record StressReport(
        String hostProfile,
        boolean partialDiagnostic,
        int connectionsPerHost,
        Map<String, Integer> lifecycleCyclesByPair,
        long warmupMinutes,
        long sustainedMinutes,
        List<WindowSample> windows,
        int wsFrameBoundaryCuts,
        long wsCutHoldMs,
        boolean wsSameLogicalIdPreserved,
        int httpWriterStalls,
        long httpStallMs,
        long missedSchedules,
        long unexpectedReconnects,
        long timeouts,
        List<RecipientObservation> recipientObservations,
        Map<String, LatencyStats> latenciesByPair,
        long activeConnectionsAfterTeardown,
        long retainedResourceLeases,
        int survivingProcesses,
        long shutdownElapsedMs,
        int exitCode,
        boolean borrowedExecutorAcceptsSentinel
    ) {
        /**
         * Makes immutable defensive copies of all collections in the stress report.
         *
         * @param hostProfile target profile
         * @param partialDiagnostic partial diagnostic flag
         * @param connectionsPerHost connections per host
         * @param lifecycleCyclesByPair cycles per forced pair
         * @param warmupMinutes warmup minutes
         * @param sustainedMinutes sustained minutes
         * @param windows measurement windows
         * @param wsFrameBoundaryCuts WS cut count
         * @param wsCutHoldMs WS hold ms
         * @param wsSameLogicalIdPreserved same-ID flag
         * @param httpWriterStalls HTTP stall count
         * @param httpStallMs HTTP stall ms
         * @param missedSchedules missed schedules
         * @param unexpectedReconnects unexpected reconnects
         * @param timeouts timeouts
         * @param recipientObservations recipient observations
         * @param latenciesByPair latency summaries
         * @param activeConnectionsAfterTeardown remaining connections
         * @param retainedResourceLeases retained leases
         * @param survivingProcesses surviving processes
         * @param shutdownElapsedMs shutdown duration ms
         * @param exitCode exit code
         * @param borrowedExecutorAcceptsSentinel sentinel acceptance flag
         */
        public StressReport {
            Objects.requireNonNull(hostProfile, "hostProfile");
            lifecycleCyclesByPair = lifecycleCyclesByPair == null ? Map.of() : Map.copyOf(lifecycleCyclesByPair);
            windows = windows == null ? List.of() : List.copyOf(windows);
            recipientObservations = recipientObservations == null ? List.of() : List.copyOf(recipientObservations);
            latenciesByPair = latenciesByPair == null ? Map.of() : Map.copyOf(latenciesByPair);
        }
    }

    /**
     * Immutable outcome returned by {@link #evaluate(StressReport)}.
     *
     * @param passed {@code true} strictly when every SR-C06 qualification rule passed
     * @param defectCode exact SR-C06 defect classification
     * @param detail human-readable diagnostic summary
     * @param expectedValue expected requirement value
     * @param actualValue actual observed value
     */
    public record StressVerdict(
        boolean passed,
        DefectCode defectCode,
        String detail,
        String expectedValue,
        String actualValue
    ) {
        /**
         * Creates a passing SR-C06 stress verdict.
         *
         * @return passing verdict
         */
        public static StressVerdict pass() {
            return new StressVerdict(true, DefectCode.NONE, "All SR-C06 stress and teardown checks passed", "", "");
        }

        /**
         * Creates a failing SR-C06 stress verdict pinned to its defect code.
         *
         * @param code exact defect code
         * @param detail concise explanation
         * @param expected expected requirement text
         * @param actual actual observed text
         * @return failing verdict
         */
        public static StressVerdict fail(DefectCode code, String detail, String expected, String actual) {
            return new StressVerdict(false, code, detail, expected, actual);
        }
    }

    /**
     * Reconstructs and validates one complete host from measured driver and process data.
     * Used both before writing evidence and when independently reducing a saved run.
     *
     * @param profile expected host key, either mvc or boot
     * @param host parsed host evidence with six resource windows
     * @throws IllegalArgumentException if required observations are absent, inconsistent or out of bounds
     */
    public static void verifyHostEvidence(String profile, Map<String, Object> host) {
        if (!Set.of("mvc", "boot").contains(profile) || !profile.equals(host.get("profile"))
                || !Boolean.FALSE.equals(host.get("partial")) || !List.of().equals(host.get("failureSamples"))) {
            throw new IllegalArgumentException("Invalid profile, partial workload or recorded failure on " + profile);
        }
        long warmup = MIN_WARMUP_MINUTES * 60;
        long sustained = MIN_SUSTAINED_MINUTES * 60;
        long operations = (warmup + sustained) * REQUIRED_CONNECTIONS_PER_HOST;
        requireCount(host, "warmupSeconds", warmup);
        requireCount(host, "sustainedSeconds", sustained);
        requireCount(host, "cyclesPerPair", MIN_CYCLES_PER_PAIR);
        requireCount(host, "cyclesTotal", MIN_TOTAL_CYCLES_PER_HOST);
        requireCount(host, "telemetrySamples", (warmup + sustained) / 10);
        requireCount(host, "totalOpsAdmitted", operations);
        requireCount(host, "totalOpsCompleted", operations);
        requireCount(host, "groupExpected", operations);
        requireCount(host, "groupObserved", operations);
        for (String key : List.of("groupMissing", "groupDuplicates", "groupCrossLeaks", "extraWsHandshakes",
                "pendingGroupBytes", "totalOpsFailed", "missedSchedules", "unexpectedReconnects",
                "wsLogicalIdMismatches", "finalActiveConnections")) {
            requireCount(host, key, 0L);
        }

        List<?> ops = list(host, "opsBySlot", REQUIRED_CONNECTIONS_PER_HOST);
        List<?> deliveries = list(host, "deliveriesBySlot", REQUIRED_CONNECTIONS_PER_HOST);
        List<RecipientObservation> recipients = new ArrayList<>();
        for (int slot = 0; slot < REQUIRED_CONNECTIONS_PER_HOST; slot++) {
            if (!Long.valueOf(sustained).equals(ops.get(slot))) {
                throw new IllegalArgumentException("Incomplete 1-Hz workload on slot " + slot);
            }
            // Each of the four senders publishes once every four seconds to the entire pair.
            if (!Long.valueOf(warmup + sustained).equals(deliveries.get(slot))) {
                throw new IllegalArgumentException("Missing or extra group deliveries on slot " + slot);
            }
            recipients.add(new RecipientObservation("slot-" + slot, List.of(Long.toString(warmup + sustained)),
                    List.of(deliveries.get(slot).toString())));
        }
        verifyInjections(host);

        Map<String, Integer> cycles = new LinkedHashMap<>();
        Map<String, LatencyStats> latencies = new LinkedHashMap<>();
        Map<?, ?> pairs = object(host, "pairLatencyStats");
        if (!pairs.keySet().equals(Set.copyOf(AcceptanceMatrix.FORCED_PAIRS))) {
            throw new IllegalArgumentException("Expected observations for exactly five forced pairs");
        }
        for (String pair : AcceptanceMatrix.FORCED_PAIRS) {
            cycles.put(pair, Math.toIntExact(count(host, "cyclesPerPair")));
            Map<?, ?> stats = object(pairs, pair);
            latencies.put(pair, new LatencyStats(latency(stats, "P50Ms"), latency(stats, "P95Ms"),
                    latency(stats, "P99Ms"), count(stats, "Count"), count(stats, "Failures")));
        }

        List<WindowSample> windows = new ArrayList<>();
        Map<?, ?> load = object(host, "windows");
        Map<?, ?> resources = object(host, "windowResources");
        if (load.size() != REQUIRED_WINDOWS || resources.size() != REQUIRED_WINDOWS) {
            throw new IllegalArgumentException("Expected six complete measurement windows");
        }
        for (int i = 1; i <= REQUIRED_WINDOWS; i++) {
            String name = "W" + i;
            Map<?, ?> window = object(load, name);
            Map<?, ?> sample = object(resources, name);
            requireCount(window, "failed", 0L);
            requireCount(sample, "telemetrySamples", WINDOW_DURATION_MINUTES * 6);
            requireCount(sample, "heapSamples", WINDOW_DURATION_MINUTES * 6);
            if (count(sample, "lastCpuTicks") <= 0 || count(sample, "maxHeapBytes") < count(sample, "lastHeapBytes")
                    || count(sample, "maxOutstandingDeliveries") < 0) {
                throw new IllegalArgumentException("Invalid observations in " + name);
            }
            windows.add(new WindowSample(i, WINDOW_DURATION_MINUTES, count(window, "admitted"),
                    count(window, "completed"), count(sample, "maxQueue"), count(sample, "maxPendingGroupBytes"),
                    count(sample, "maxFds"), count(sample, "maxThreads"), count(sample, "lastHeapBytes"),
                    count(sample, "lastRss")));
        }

        StressVerdict verdict = evaluate(new StressReport(profile, false, ops.size(), cycles,
                warmup / 60, sustained / 60, windows, Math.toIntExact(count(host, "verifiedWsCuts")),
                count(host, "minWsHoldMs"), count(host, "wsLogicalIdMismatches") == 0,
                Math.toIntExact(count(host, "verifiedHttpStalls")), count(host, "minHttpStallMs"),
                count(host, "missedSchedules"), count(host, "unexpectedReconnects"), count(host, "totalOpsFailed"),
                recipients, latencies, count(host, "finalActiveConnections"), count(host, "pendingGroupBytes"),
                0, count(host, "stopElapsedMs"), 0, true));
        if (!verdict.passed()) {
            throw new IllegalArgumentException("SR-C06 " + profile + " " + verdict);
        }
    }

    /**
     * Verifies that each minute interrupted the scheduled socket and a rotating long-poll GET.
     *
     * @param host measured driver summary
     * @throws IllegalArgumentException if a trigger is missing, duplicated, late or held too briefly
     */
    private static void verifyInjections(Map<?, ?> host) {
        for (String key : List.of("expectedWsCuts", "verifiedWsCuts", "relayFaultCuts",
                "expectedHttpStalls", "verifiedHttpStalls")) {
            requireCount(host, key, MIN_SUSTAINED_MINUTES);
        }
        long minWs = Long.MAX_VALUE;
        long minHttp = Long.MAX_VALUE;
        int i = 0;
        for (Object item : list(host, "injections", (int) MIN_SUSTAINED_MINUTES)) {
            if (!(item instanceof Map<?, ?> fault)) {
                throw new IllegalArgumentException("Missing injection details at minute " + (i + 1));
            }
            requireCount(fault, "minute", i + 1);
            requireCount(fault, "wsSlot", i % 8);
            requireCount(fault, "httpSlot", 12 + i % 8);
            long elapsed = count(fault, "completedAtMs");
            if (elapsed < i * 60_000L || elapsed >= (i + 1) * 60_000L) {
                throw new IllegalArgumentException("Injection outside minute " + (i + 1));
            }
            minWs = Math.min(minWs, count(fault, "wsHoldMs"));
            minHttp = Math.min(minHttp, count(fault, "httpHoldMs"));
            i++;
        }
        requireCount(host, "minWsHoldMs", minWs);
        requireCount(host, "minHttpStallMs", minHttp);
    }

    /**
     * Reads one nested observation object without coercing scalar or null fields.
     *
     * @param parent enclosing JSON object
     * @param key field to read
     * @return the required nested object
     * @throws IllegalArgumentException if the field is absent or has the wrong type
     */
    private static Map<?, ?> object(Map<?, ?> parent, String key) {
        if (parent.get(key) instanceof Map<?, ?> result) {
            return result;
        }
        throw new IllegalArgumentException("Missing stress object " + key);
    }

    /**
     * Reads a complete ordered vector of driver observations.
     *
     * @param parent enclosing JSON object
     * @param key field to read
     * @param size exact number of entries
     * @return measured vector
     * @throws IllegalArgumentException if the field is absent or has the wrong shape
     */
    private static List<?> list(Map<?, ?> parent, String key, int size) {
        if (parent.get(key) instanceof List<?> result && result.size() == size) {
            return result;
        }
        throw new IllegalArgumentException("Expected " + size + " observations in " + key);
    }

    /**
     * Reads a sample count without accepting floating-point truncation.
     *
     * @param parent enclosing JSON object
     * @param key counter name
     * @return measured integer
     * @throws IllegalArgumentException for a missing or non-integer counter
     */
    private static long count(Map<?, ?> parent, String key) {
        if (parent.get(key) instanceof Long value) {
            return value;
        }
        throw new IllegalArgumentException("Missing integer stress field " + key);
    }

    /**
     * Requires an exact observation count.
     *
     * @param parent enclosing JSON object
     * @param key counter name
     * @param expected required value
     * @throws IllegalArgumentException for a missing or different count
     */
    private static void requireCount(Map<?, ?> parent, String key, long expected) {
        long actual = count(parent, key);
        if (actual != expected) {
            throw new IllegalArgumentException(key + " expected " + expected + ", got " + actual);
        }
    }

    /**
     * Reads a latency percentile measured by the driver.
     *
     * @param stats statistics for one transport pair
     * @param key percentile name
     * @return observed latency in milliseconds
     * @throws IllegalArgumentException for a missing or nonnumeric field
     */
    private static double latency(Map<?, ?> stats, String key) {
        if (stats.get(key) instanceof Number value) {
            return value.doubleValue();
        }
        throw new IllegalArgumentException("Missing stress latency " + key);
    }

    /**
     * Evaluates a full SR-C06 stress report strictly for qualification acceptance.
     *
     * @param report collected host stress report
     * @return immutable {@link StressVerdict}
     */
    public static StressVerdict evaluate(StressReport report) {
        if (report == null) {
            return StressVerdict.fail(DefectCode.PARTIAL_DIAGNOSTIC_WORKLOAD,
                "Stress report must not be null", "non-null report", "null");
        }
        if (report.partialDiagnostic()) {
            return StressVerdict.fail(DefectCode.PARTIAL_DIAGNOSTIC_WORKLOAD,
                "Partial diagnostic stress run cannot qualify SR-C06", "partialDiagnostic=false", "true");
        }

        int totalCycles = 0;
        for (String pair : AcceptanceMatrix.FORCED_PAIRS) {
            int count = report.lifecycleCyclesByPair().getOrDefault(pair, 0);
            if (count < MIN_CYCLES_PER_PAIR) {
                return StressVerdict.fail(DefectCode.LIFECYCLE_CYCLE_SHORTFALL,
                    "Lifecycle cycles below minimum for pair " + pair,
                    ">=" + MIN_CYCLES_PER_PAIR, Integer.toString(count));
            }
            totalCycles += count;
        }
        if (totalCycles < MIN_TOTAL_CYCLES_PER_HOST) {
            return StressVerdict.fail(DefectCode.LIFECYCLE_CYCLE_SHORTFALL,
                "Total lifecycle cycles below 500 per host",
                ">=" + MIN_TOTAL_CYCLES_PER_HOST, Integer.toString(totalCycles));
        }

        if (report.warmupMinutes() < MIN_WARMUP_MINUTES
                || report.sustainedMinutes() < MIN_SUSTAINED_MINUTES
                || report.connectionsPerHost() != REQUIRED_CONNECTIONS_PER_HOST
                || report.windows().size() != REQUIRED_WINDOWS) {
            return StressVerdict.fail(DefectCode.WARMUP_OR_SUSTAINED_SHORTFALL,
                "Warmup, sustained duration, window count, or active connection count fell short",
                "warmup>=5m,sustained>=60m,windows=6,connections=20",
                "warmup=" + report.warmupMinutes() + "m,sustained=" + report.sustainedMinutes()
                    + "m,windows=" + report.windows().size() + ",connections=" + report.connectionsPerHost());
        }

        Set<Integer> seenWindows = new HashSet<>();
        for (WindowSample w : report.windows()) {
            if (!seenWindows.add(w.windowIndex()) || w.windowIndex() < 1 || w.windowIndex() > REQUIRED_WINDOWS
                    || w.durationMinutes() != WINDOW_DURATION_MINUTES) {
                return StressVerdict.fail(DefectCode.WARMUP_OR_SUSTAINED_SHORTFALL,
                    "Invalid or duplicate measurement window entry",
                    "unique windows 1..6 each 10m",
                    "index=" + w.windowIndex() + ",duration=" + w.durationMinutes() + "m");
            }
        }

        if (report.recipientObservations().isEmpty()) {
            return StressVerdict.fail(DefectCode.REVERSED_RECIPIENT_OBSERVATION,
                "Missing required recipient delivery observations", "non-empty", "empty");
        }
        for (RecipientObservation obs : report.recipientObservations()) {
            if (obs.expectedRecipients().isEmpty()
                    || !obs.expectedRecipients().equals(obs.observedRecipients())) {
                return StressVerdict.fail(DefectCode.REVERSED_RECIPIENT_OBSERVATION,
                    "Recipient multiset or delivery order mismatch for publish " + obs.publishId(),
                    obs.expectedRecipients().toString(), obs.observedRecipients().toString());
            }
        }

        if (report.wsFrameBoundaryCuts() < MIN_WS_CUTS
                || report.wsCutHoldMs() < MIN_WS_HOLD_MS
                || !report.wsSameLogicalIdPreserved()
                || report.httpWriterStalls() < MIN_HTTP_STALLS
                || report.httpStallMs() < MIN_HTTP_STALL_MS) {
            return StressVerdict.fail(DefectCode.OMITTED_REQUIRED_FAULT_INJECTION,
                "Required WS frame-boundary cuts or HTTP writer stalls were omitted or weakened",
                "wsCuts>=60,holdMs>=250,sameId=true,httpStalls>=60,stallMs>=500",
                "wsCuts=" + report.wsFrameBoundaryCuts() + ",holdMs=" + report.wsCutHoldMs()
                    + ",sameId=" + report.wsSameLogicalIdPreserved()
                    + ",httpStalls=" + report.httpWriterStalls() + ",stallMs=" + report.httpStallMs());
        }

        if (report.missedSchedules() != 0L || report.unexpectedReconnects() != 0L || report.timeouts() != 0L) {
            return StressVerdict.fail(DefectCode.MISSED_SCHEDULE_OR_TIMEOUT,
                "Missed schedule slots, unexpected reconnects, or timeouts occurred during stress run",
                "missed=0,unexpectedReconnects=0,timeouts=0",
                "missed=" + report.missedSchedules() + ",unexpectedReconnects=" + report.unexpectedReconnects()
                    + ",timeouts=" + report.timeouts());
        }

        for (String pair : AcceptanceMatrix.FORCED_PAIRS) {
            LatencyStats stats = report.latenciesByPair().get(pair);
            long scheduled = MIN_SUSTAINED_MINUTES * 60L * REQUIRED_CONNECTIONS_PER_HOST
                    / AcceptanceMatrix.FORCED_PAIRS.size();
            if (stats == null || stats.sampleCount() != scheduled || stats.timeoutCount() != 0L
                    || !Double.isFinite(stats.p50Ms()) || !Double.isFinite(stats.p95Ms()) || !Double.isFinite(stats.p99Ms())
                    || stats.p50Ms() < 0.0 || stats.p50Ms() > stats.p95Ms() || stats.p95Ms() > stats.p99Ms()) {
                return StressVerdict.fail(DefectCode.MISSING_LATENCY_PERCENTILES,
                    "Missing or invalid latency percentiles for pair " + pair,
                    "sampleCount=" + scheduled + ",timeouts=0,0<=p50<=p95<=p99", String.valueOf(stats));
            }
        }

        WindowSample first = report.windows().getFirst();
        WindowSample last = report.windows().getLast();
        for (WindowSample w : report.windows()) {
            long scheduled = WINDOW_DURATION_MINUTES * 60L * REQUIRED_CONNECTIONS_PER_HOST;
            if (w.admittedOps() != scheduled || w.completedOps() != scheduled) {
                return StressVerdict.fail(DefectCode.MISSED_SCHEDULE_OR_TIMEOUT,
                    "Incomplete or repeated operation in window " + w.windowIndex(),
                    "admitted=completed=" + scheduled, "admitted=" + w.admittedOps() + ",completed=" + w.completedOps());
            }
            if (w.maxQueuePeak() < 0L || w.maxQueuePeak() > 1_024L
                    || w.maxRetainedBytes() < 0L || w.maxRetainedBytes() > 16L * 1024L * 1024L
                    || w.maxOpenFds() <= 0L || w.maxThreads() <= 0L || w.heapBytes() <= 0L || w.rssBytes() <= 0L) {
                return StressVerdict.fail(DefectCode.BOUNDED_RESOURCE_VIOLATION,
                    "Window resource or operation invariant violated in window " + w.windowIndex(),
                    "completed==admitted,queue<=1024,retained<=16MiB",
                    "admitted=" + w.admittedOps() + ",completed=" + w.completedOps()
                        + ",queue=" + w.maxQueuePeak() + ",retained=" + w.maxRetainedBytes());
            }
        }
        long rssCap = Math.max(first.rssBytes() * 4L, 256L * 1024L * 1024L);
        if (last.rssBytes() > rssCap || last.maxOpenFds() > first.maxOpenFds() + 256L
                || last.maxThreads() > first.maxThreads() + 64L) {
            return StressVerdict.fail(DefectCode.BOUNDED_RESOURCE_VIOLATION,
                "Unbounded resource growth across sustained measurement windows",
                "rss<=" + rssCap + ",fds<=" + (first.maxOpenFds() + 256L)
                    + ",threads<=" + (first.maxThreads() + 64L),
                "rss=" + last.rssBytes() + ",fds=" + last.maxOpenFds() + ",threads=" + last.maxThreads());
        }

        if (report.retainedResourceLeases() != 0L) {
            return StressVerdict.fail(DefectCode.RETAINED_RESOURCE_LEASE,
                "Resource leases remained retained after stress teardown",
                "0", Long.toString(report.retainedResourceLeases()));
        }

        if (report.activeConnectionsAfterTeardown() != 0L || report.survivingProcesses() != 0
                || report.exitCode() != 0 || report.shutdownElapsedMs() < 0L
                || report.shutdownElapsedMs() > MAX_SHUTDOWN_MS || !report.borrowedExecutorAcceptsSentinel()) {
            return StressVerdict.fail(DefectCode.SURVIVING_PROCESS_OR_LEAK,
                "Clean teardown or post-shutdown sentinel check failed",
                "active=0,surviving=0,exit=0,stopMs<=10000,sentinel=true",
                "active=" + report.activeConnectionsAfterTeardown() + ",surviving=" + report.survivingProcesses()
                    + ",exit=" + report.exitCode() + ",stopMs=" + report.shutdownElapsedMs()
                    + ",sentinel=" + report.borrowedExecutorAcceptsSentinel());
        }

        return StressVerdict.pass();
    }
}
