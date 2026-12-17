package io.github.izuloom.korda.harness.internal.event;

import io.github.izuloom.korda.harness.AgentDriver;
import io.github.izuloom.korda.harness.CallContext;
import io.github.izuloom.korda.harness.Cursor;
import io.github.izuloom.korda.harness.Page;
import io.github.izuloom.korda.harness.SpanView;
import io.github.izuloom.korda.harness.StoreScope;
import io.github.izuloom.korda.harness.TraceLink;
import io.github.izuloom.korda.harness.TraceQuery;
import io.github.izuloom.korda.harness.TraceSink;
import io.github.izuloom.korda.harness.Traces;
import io.github.izuloom.korda.harness.internal.CanonicalJson;
import io.github.izuloom.korda.harness.internal.Validation;
import io.github.izuloom.korda.harness.internal.store.ScopeChecks;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Bounded metadata-only telemetry projection and {@link Traces} export facade.
 *
 * <p>Uses a non-blocking queue capped at 256 events, counts overflow drops, strips all raw
 * payloads/secrets via strict metric and outcome allowlists, and swallows sink errors so
 * telemetry faults never affect run execution or usage accounting.</p>
 */
public final class TraceProjection implements Traces {
    /** Maximum number of buffered metadata trace actions before dropping with a counter. */
    public static final int MAX_QUEUE_SIZE = 256;

    private static final Set<String> ALLOWED_METRICS = Set.of(
            "duration_ms", "model_calls", "tool_calls", "output_bytes",
            "event_seq", "retry_attempt", "dropped_traces", "revision");

    private static final Set<String> ALLOWED_OUTCOMES = Set.of(
            "OK", "COMPLETED", "FAILED", "CANCELLED", "SUSPENDED",
            "DENIED", "TIMEOUT", "CONFLICT", "ERROR", "UNKNOWN");

    private final Optional<TraceSink> sink;
    private final AgentDriver driver;
    private final Clock clock;
    private final Executor worker;
    private final String app;
    private final ScopeChecks.CursorRegistry cursors;
    private final ArrayBlockingQueue<Runnable> queue = new ArrayBlockingQueue<>(MAX_QUEUE_SIZE);
    private final AtomicInteger drainerWip = new AtomicInteger(0);
    private final AtomicLong droppedCount = new AtomicLong(0L);
    private final AtomicLong sinkErrorCount = new AtomicLong(0L);
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<SpanView>> recordedSpans =
            new ConcurrentHashMap<>();

    /**
     * Creates a {@link TraceProjection} wrapping an optional {@link TraceSink}.
     *
     * @param sink optional trusted trace sink
     * @param driver trusted agent driver for authorization
     * @param clock borrowed UTC clock
     * @param worker borrowed executor for asynchronous drain
     * @param app configured application identifier
     * @param cursors scoped cursor registry
     */
    public TraceProjection(
            Optional<TraceSink> sink,
            AgentDriver driver,
            Clock clock,
            Executor worker,
            String app,
            ScopeChecks.CursorRegistry cursors) {
        this.sink = Validation.requireOptional(sink, "sink");
        this.driver = Validation.requireNonNull(driver, "driver");
        this.clock = Validation.requireNonNull(clock, "clock");
        this.worker = Validation.requireNonNull(worker, "worker");
        this.app = Validation.requireNonBlank(app, "app");
        this.cursors = Validation.requireNonNull(cursors, "cursors");
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<Page<SpanView>> export(TraceQuery filter, Cursor cursor, CallContext caller) {
        Validation.requireNonNull(filter, "filter");
        Validation.requireNonNull(cursor, "cursor");
        Validation.requireNonNull(caller, "caller");
        if (sink.isEmpty()) {
            return ScopeChecks.failedStage("UNSUPPORTED", "TraceSink is not configured", false, caller.traceId());
        }
        String filterDigest = Validation.sha256Hex(CanonicalJson.encodeStringArray(
                "traces",
                filter.sessionId().value(),
                filter.runId().map(r -> r.value()).orElse(""),
                Validation.formatInstant9(filter.from()),
                Validation.formatInstant9(filter.to())));
        Map<String, Object> input = Map.of("filterDigest", filterDigest, "cursor", cursor.value());
        return ScopeChecks.authorize(driver, clock, "Traces.export", app, input, caller)
                .thenApply(scope -> {
                    String p = ScopeChecks.partitionDigest(scope);
                    ScopeChecks.CursorResolution res =
                            cursors.resolve(cursor, p, "traces", caller.grantRevision(), filterDigest);
                    if (res.status() == ScopeChecks.CursorStatus.DENIED) {
                        throw ScopeChecks.exception("DENIED", "Invalid or foreign trace cursor", false, caller.traceId());
                    }
                    if (res.status() == ScopeChecks.CursorStatus.EXPIRED) {
                        throw ScopeChecks.exception("INVALID_ARGUMENT", "Trace cursor has expired", false, caller.traceId());
                    }
                    int startIndex = res.entry().map(e -> (int) e.seq()).orElse(0);
                    List<SpanView> all = new ArrayList<>();
                    CopyOnWriteArrayList<SpanView> partSpans = recordedSpans.get(p);
                    if (partSpans != null) {
                        for (SpanView sv : partSpans) {
                            if (!sv.correlation().sessionId().equals(filter.sessionId())) {
                                continue;
                            }
                            if (filter.runId().isPresent() && !sv.correlation().runId().equals(filter.runId().get())) {
                                continue;
                            }
                            if (sv.startedAt().isBefore(filter.from()) || !sv.startedAt().isBefore(filter.to())) {
                                continue;
                            }
                            all.add(sv);
                        }
                    }
                    all.sort(Comparator.comparing(SpanView::startedAt)
                            .thenComparing(SpanView::spanId, ScopeChecks::compareUtf8Unsigned));
                    int from = Math.min(startIndex, all.size());
                    int to = Math.min(from + ScopeChecks.DEFAULT_PAGE_LIMIT, all.size());
                    List<SpanView> slice = new ArrayList<>(all.subList(from, to));
                    Optional<Cursor> next = to < all.size()
                            ? Optional.of(cursors.issue(
                                    p, "traces", caller.grantRevision(), filterDigest, all.size(), "", to, null))
                            : Optional.empty();
                    return new Page<>(slice, next, all.size());
                });
    }

    /**
     * Enqueues a metadata-only span record into the bounded 256-entry trace queue.
     *
     * <p>Any unallowlisted metric key is dropped, outcomes are normalized to the allowlist,
     * and queue overflow increments {@link #droppedCount()} without blocking the caller.</p>
     *
     * @param scope authenticated store scope
     * @param operation safe operation identifier
     * @param correlation trace link containing IDs only
     * @param startedAt span start instant
     * @param endedAt optional span end instant
     * @param outcome optional outcome string
     * @param metrics candidate numeric metrics (filtered by allowlist)
     */
    public void recordSpan(
            StoreScope scope,
            String operation,
            TraceLink correlation,
            Instant startedAt,
            Optional<Instant> endedAt,
            Optional<String> outcome,
            Map<String, Long> metrics) {
        if (sink.isEmpty()) {
            return;
        }
        String safeOp = sanitizeOperation(operation);
        Optional<String> safeOutcome = outcome.map(TraceProjection::sanitizeOutcome);
        Map<String, Long> safeMetrics = new LinkedHashMap<>();
        if (metrics != null) {
            for (Map.Entry<String, Long> e : metrics.entrySet()) {
                if (ALLOWED_METRICS.contains(e.getKey()) && e.getValue() != null && e.getValue() >= 0L) {
                    safeMetrics.put(e.getKey(), e.getValue());
                }
            }
        }
        String p = ScopeChecks.partitionDigest(scope);
        boolean offered = queue.offer(() -> dispatchSpan(p, safeOp, correlation, startedAt, endedAt, safeOutcome, safeMetrics));
        if (!offered) {
            droppedCount.incrementAndGet();
            return;
        }
        scheduleDrain();
    }

    /**
     * Returns the cumulative count of trace events dropped due to queue overflow.
     *
     * @return dropped trace count
     */
    public long droppedCount() {
        return droppedCount.get();
    }

    /**
     * Returns the cumulative count of swallowed exporter sink exceptions.
     *
     * @return sink error count
     */
    public long sinkErrorCount() {
        return sinkErrorCount.get();
    }

    /**
     * Returns whether an external {@link TraceSink} is configured.
     *
     * @return {@code true} if configured
     */
    public boolean isEnabled() {
        return sink.isPresent();
    }

    /** Schedules asynchronous draining of queued trace operations. */
    private void scheduleDrain() {
        if (drainerWip.getAndIncrement() == 0) {
            worker.execute(() -> {
                int missed = 1;
                do {
                    Runnable task;
                    while ((task = queue.poll()) != null) {
                        try {
                            task.run();
                        } catch (RuntimeException e) {
                            sinkErrorCount.incrementAndGet();
                        }
                    }
                    missed = drainerWip.addAndGet(-missed);
                } while (missed != 0);
            });
        }
    }

    /**
     * Emits one sanitized span to the injected {@link TraceSink} and records its view for export.
     *
     * @param partitionDigest partition digest
     * @param operation sanitized operation name
     * @param correlation trace link
     * @param startedAt start instant
     * @param endedAt optional end instant
     * @param outcome optional allowlisted outcome
     * @param metrics allowlisted metrics
     */
    private void dispatchSpan(
            String partitionDigest,
            String operation,
            TraceLink correlation,
            Instant startedAt,
            Optional<Instant> endedAt,
            Optional<String> outcome,
            Map<String, Long> metrics) {
        TraceSink ts = sink.orElse(null);
        String spanId = "sp_" + Validation.randomId128();
        if (ts != null) {
            try {
                String assigned = ts.startSpan(operation, correlation, startedAt);
                if (assigned != null && !assigned.isBlank()) {
                    spanId = assigned;
                }
                ts.link(spanId, correlation);
                for (Map.Entry<String, Long> e : metrics.entrySet()) {
                    ts.record(spanId, e.getKey(), e.getValue());
                }
                if (endedAt.isPresent()) {
                    ts.end(spanId, outcome.orElse("OK"), endedAt.get());
                }
            } catch (RuntimeException e) {
                sinkErrorCount.incrementAndGet();
            }
        }
        SpanView view = new SpanView(spanId, operation, correlation, startedAt, endedAt, outcome, metrics);
        recordedSpans.computeIfAbsent(partitionDigest, k -> new CopyOnWriteArrayList<>()).add(view);
    }

    /**
     * Sanitizes an operation name to a bounded safe ASCII identifier.
     *
     * @param operation raw operation name
     * @return safe operation label
     */
    private static String sanitizeOperation(String operation) {
        if (operation == null || operation.isBlank()) {
            return "unknown";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(operation.length(), 64); i++) {
            char c = operation.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '.' || c == '_' || c == '-') {
                sb.append(c);
            }
        }
        return sb.isEmpty() ? "unknown" : sb.toString();
    }

    /**
     * Maps any outcome label to the strict safe allowlist.
     *
     * @param outcome raw outcome
     * @return allowlisted outcome string
     */
    private static String sanitizeOutcome(String outcome) {
        if (outcome != null && ALLOWED_OUTCOMES.contains(outcome)) {
            return outcome;
        }
        return "UNKNOWN";
    }
}
