package host.signalr.boot;

import io.github.izuloom.korda.signalr.CancellationToken;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Thread-safe observation, policy, and non-blocking barrier state matching {@code ReferenceHost/LabState.cs}.
 * Keeps handler entry counters, active connection tracking, bounded event snapshots, and private control barriers.
 */
public final class LabState {
    /** Maximum number of retained diagnostic events in the bounded ring. */
    private static final int MAX_EVENTS = 4096;

    /** Mutable refresh authorization policy controlled via {@code POST /__lab/policy}. */
    public static final class LabPolicy {
        /** Whether refresh attempts are unconditionally vetoed. */
        private volatile boolean vetoRefresh;
        /** Whether same-owner scope changes are permitted during refresh. */
        private volatile boolean allowScopeChange = true;
        /** Diagnostic veto reason label. */
        private volatile String vetoReason = "permission_change_rejected";
        /** Optional bounded delay in milliseconds before evaluating refresh policy. */
        private volatile int refreshBarrierDelayMs;

        /** Creates default lab refresh policy allowing same-owner scope changes. */
        public LabPolicy() {}

        /**
         * Returns whether refresh is vetoed.
         *
         * @return true when refresh is vetoed
         */
        public boolean vetoRefresh() {
            return vetoRefresh;
        }

        /**
         * Updates whether refresh is vetoed.
         *
         * @param vetoRefresh veto flag
         */
        public void vetoRefresh(boolean vetoRefresh) {
            this.vetoRefresh = vetoRefresh;
        }

        /**
         * Returns whether scope changes are allowed on refresh.
         *
         * @return true when scope changes are permitted
         */
        public boolean allowScopeChange() {
            return allowScopeChange;
        }

        /**
         * Updates whether scope changes are allowed on refresh.
         *
         * @param allowScopeChange scope change flag
         */
        public void allowScopeChange(boolean allowScopeChange) {
            this.allowScopeChange = allowScopeChange;
        }

        /**
         * Returns the configured veto reason string.
         *
         * @return veto reason
         */
        public String vetoReason() {
            return vetoReason;
        }

        /**
         * Updates the configured veto reason string.
         *
         * @param vetoReason veto reason
         */
        public void vetoReason(String vetoReason) {
            if (vetoReason != null) {
                this.vetoReason = vetoReason;
            }
        }

        /**
         * Returns the optional refresh delay in milliseconds.
         *
         * @return delay milliseconds
         */
        public int refreshBarrierDelayMs() {
            return refreshBarrierDelayMs;
        }

        /**
         * Updates the optional refresh delay in milliseconds.
         *
         * @param refreshBarrierDelayMs delay milliseconds
         */
        public void refreshBarrierDelayMs(int refreshBarrierDelayMs) {
            this.refreshBarrierDelayMs = Math.max(0, refreshBarrierDelayMs);
        }
    }

    /**
     * Asynchronous barrier matching {@code ReferenceHost/LabState.cs} arrival, release, and retirement semantics
     * without blocking SignalR application worker threads.
     */
    public static final class LabBarrier {
        /** Total handler arrivals observed by this barrier. */
        private final AtomicInteger hitCount = new AtomicInteger();
        /** Available arrival permits for control {@code wait} calls. */
        private int arrivalPermits;
        /** Pending control {@code wait} futures awaiting arrival. */
        private final Deque<CompletableFuture<Boolean>> arrivalWaiters = new ArrayDeque<>();
        /** Available release permits for arriving handlers. */
        private int releasePermits;
        /** Pending handler futures awaiting release. */
        private final Deque<CompletableFuture<Void>> releaseWaiters = new ArrayDeque<>();
        /** Whether this barrier has been retired by reset or disarm. */
        private boolean retired;

        /** Creates a freshly armed barrier with zero arrivals and zero release permits. */
        public LabBarrier() {}

        /**
         * Returns total handler arrivals observed on this barrier.
         *
         * @return arrival count
         */
        public int hitCount() {
            return hitCount.get();
        }

        /**
         * Records one handler arrival and returns a stage completing when released, retired, or cancelled.
         *
         * @param cancellation optional cooperative cancellation token
         * @return stage completing when the handler may proceed
         */
        public CompletableFuture<Void> hitAndWaitAsync(CancellationToken cancellation) {
            CompletableFuture<Boolean> notifiedArrival = null;
            CompletableFuture<Void> waiter = null;
            synchronized (this) {
                hitCount.incrementAndGet();
                if (!arrivalWaiters.isEmpty()) {
                    notifiedArrival = arrivalWaiters.pollFirst();
                } else {
                    arrivalPermits++;
                }
                if (retired) {
                    waiter = CompletableFuture.completedFuture(null);
                } else if (releasePermits > 0) {
                    releasePermits--;
                    waiter = CompletableFuture.completedFuture(null);
                } else if (cancellation != null && cancellation.isCancelled()) {
                    waiter = CompletableFuture.failedFuture(new CancellationException("Barrier wait cancelled"));
                } else {
                    waiter = new CompletableFuture<>();
                    releaseWaiters.addLast(waiter);
                }
            }
            if (notifiedArrival != null) {
                notifiedArrival.complete(Boolean.TRUE);
            }
            if (!waiter.isDone() && cancellation != null) {
                CompletableFuture<Void> target = waiter;
                CancellationToken.Registration reg = cancellation.onCancel(() -> {
                    boolean removed;
                    synchronized (LabBarrier.this) {
                        removed = releaseWaiters.remove(target);
                    }
                    if (removed) {
                        target.completeExceptionally(new CancellationException("Barrier wait cancelled"));
                    }
                });
                target.whenComplete((ignored, err) -> reg.close());
            }
            return waiter;
        }

        /**
         * Waits up to {@code timeoutMs} for one handler arrival. Retirement returns {@code false}.
         *
         * @param timeoutMs timeout in milliseconds
         * @return true if an arrival occurred, false on timeout or retirement
         * @throws InterruptedException if interrupted while waiting
         */
        public boolean waitForArrival(int timeoutMs) throws InterruptedException {
            CompletableFuture<Boolean> future;
            synchronized (this) {
                if (arrivalPermits > 0) {
                    arrivalPermits--;
                    return true;
                }
                if (retired) {
                    return false;
                }
                future = new CompletableFuture<>();
                arrivalWaiters.addLast(future);
            }
            try {
                Boolean arrived = future.get(Math.max(1, timeoutMs), TimeUnit.MILLISECONDS);
                return Boolean.TRUE.equals(arrived);
            } catch (TimeoutException timeout) {
                synchronized (this) {
                    arrivalWaiters.remove(future);
                }
                return false;
            } catch (ExecutionException ex) {
                return false;
            }
        }

        /**
         * Releases up to {@code count} waiting handlers or stores remaining permits for subsequent arrivals.
         *
         * @param count positive number of releases
         */
        public void release(int count) {
            List<CompletableFuture<Void>> toComplete = new ArrayList<>();
            synchronized (this) {
                int remaining = count;
                while (remaining > 0 && !releaseWaiters.isEmpty()) {
                    toComplete.add(releaseWaiters.pollFirst());
                    remaining--;
                }
                if (remaining > 0) {
                    releasePermits += remaining;
                }
            }
            for (CompletableFuture<Void> f : toComplete) {
                f.complete(null);
            }
        }

        /**
         * Retires this barrier, unblocking all held handlers normally while returning {@code false} to arrival waiters.
         */
        public void retire() {
            List<CompletableFuture<Void>> handlers;
            List<CompletableFuture<Boolean>> arrivals;
            synchronized (this) {
                retired = true;
                handlers = new ArrayList<>(releaseWaiters);
                releaseWaiters.clear();
                arrivals = new ArrayList<>(arrivalWaiters);
                arrivalWaiters.clear();
            }
            for (CompletableFuture<Void> f : handlers) {
                f.complete(null);
            }
            for (CompletableFuture<Boolean> a : arrivals) {
                a.complete(Boolean.FALSE);
            }
        }
    }

    /** Policy instance shared across endpoints and control API. */
    private final LabPolicy policy = new LabPolicy();
    /** Counted handler invocation totals keyed by test key. */
    private final ConcurrentHashMap<String, AtomicInteger> counted = new ConcurrentHashMap<>();
    /** Armed barriers keyed by barrier name. */
    private final ConcurrentHashMap<String, LabBarrier> barriers = new ConcurrentHashMap<>();
    /** Active connections keyed by logical connection ID. */
    private final ConcurrentHashMap<String, String> activeConnections = new ConcurrentHashMap<>();
    /** Bounded event deque for diagnostics and observation snapshots. */
    private final ConcurrentLinkedDeque<Map<String, Object>> events = new ConcurrentLinkedDeque<>();
    /** Total auth refresh decisions recorded. */
    private final AtomicInteger authRefreshCount = new AtomicInteger();

    /** Creates a fresh empty lab observation and barrier store. */
    public LabState() {}

    /**
     * Returns the mutable lab refresh policy.
     *
     * @return lab policy
     */
    public LabPolicy policy() {
        return policy;
    }

    /**
     * Atomically increments and returns the invocation entry counter for {@code key}.
     *
     * @param key counted key
     * @return updated count
     */
    public int incrementCounted(String key) {
        return counted.computeIfAbsent(key, ignored -> new AtomicInteger()).incrementAndGet();
    }

    /**
     * Records a logical connection activation on the given route.
     *
     * @param route hub route
     * @param connectionId logical connection ID
     * @param user routed user identifier or {@code anonymous}
     */
    public void recordConnectionOpened(String route, String connectionId, String user) {
        activeConnections.put(connectionId, route + ":" + (user == null ? "anonymous" : user));
        recordEvent("connection_opened", route, connectionId, user, null);
    }

    /**
     * Records a logical connection termination on the given route.
     *
     * @param route hub route
     * @param connectionId logical connection ID
     * @param user routed user identifier
     * @param error optional error code name
     */
    public void recordConnectionClosed(String route, String connectionId, String user, String error) {
        activeConnections.remove(connectionId);
        recordEvent("connection_closed", route, connectionId, user, error);
    }

    /**
     * Records an authentication refresh policy decision.
     *
     * @param connectionId optional connection ID
     * @param oldUser previous subject
     * @param newUser proposed subject
     * @param accepted whether the refresh was accepted
     */
    public void recordAuthRefresh(String connectionId, String oldUser, String newUser, boolean accepted) {
        authRefreshCount.incrementAndGet();
        recordEvent("auth_refresh", "/authRefreshHub", connectionId,
            newUser != null ? newUser : oldUser, accepted ? "accepted" : "rejected");
    }

    /**
     * Appends one structured event into the bounded observation queue.
     *
     * @param kind event kind
     * @param route hub route
     * @param connectionId optional logical connection ID
     * @param user optional user identifier
     * @param detail optional event detail
     */
    public void recordEvent(String kind, String route, String connectionId, String user, String detail) {
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("timestampUtc", Instant.now().toString());
        ev.put("kind", kind);
        ev.put("route", route);
        ev.put("connectionId", connectionId);
        ev.put("user", user);
        ev.put("detail", detail);
        events.addLast(ev);
        while (events.size() > MAX_EVENTS) {
            events.pollFirst();
        }
    }

    /**
     * Arms a named barrier if not already present.
     *
     * @param name barrier name
     * @return active barrier instance
     */
    public LabBarrier armBarrier(String name) {
        return barriers.computeIfAbsent(name, ignored -> new LabBarrier());
    }

    /**
     * Awaits a named barrier asynchronously if currently armed; otherwise completes immediately.
     *
     * @param name barrier name
     * @param cancellation optional cancellation token
     * @return completion stage resolving when the barrier is released or absent
     */
    public CompletableFuture<Void> waitIfArmedAsync(String name, CancellationToken cancellation) {
        LabBarrier barrier = barriers.get(name);
        if (barrier == null) {
            return CompletableFuture.completedFuture(null);
        }
        recordEvent("barrier_hit", "/lab", null, null, name);
        return barrier.hitAndWaitAsync(cancellation).thenRun(() ->
            recordEvent("barrier_released", "/lab", null, null, name));
    }

    /**
     * Synchronously waits for an armed barrier hit up to {@code timeoutMs} milliseconds.
     *
     * @param name barrier name
     * @param timeoutMs timeout in milliseconds
     * @return true if hit arrived before timeout, false otherwise
     * @throws InterruptedException if interrupted while waiting
     */
    public boolean waitForBarrierHit(String name, int timeoutMs) throws InterruptedException {
        LabBarrier barrier = barriers.get(name);
        return barrier != null && barrier.waitForArrival(timeoutMs);
    }

    /**
     * Releases a named barrier by {@code count}, optionally disarming and retiring it.
     *
     * @param name barrier name
     * @param count number of handlers to release
     * @param disarm whether to remove and retire the barrier
     * @return true if the barrier existed and was released
     */
    public boolean releaseBarrier(String name, int count, boolean disarm) {
        if (count <= 0) {
            return false;
        }
        LabBarrier barrier = barriers.get(name);
        if (barrier == null) {
            return false;
        }
        if (disarm) {
            if (!barriers.remove(name, barrier)) {
                return false;
            }
            barrier.retire();
        } else {
            barrier.release(count);
        }
        return true;
    }

    /** Removes and retires all currently armed barriers. */
    public void resetBarriers() {
        for (Map.Entry<String, LabBarrier> entry : new ArrayList<>(barriers.entrySet())) {
            if (barriers.remove(entry.getKey(), entry.getValue())) {
                entry.getValue().retire();
            }
        }
    }

    /** Clears counted totals, events, and refresh counters while preserving active connection tracking. */
    public void resetObservations() {
        counted.clear();
        events.clear();
        authRefreshCount.set(0);
    }

    /**
     * Captures a deterministic snapshot map matching {@code ReferenceHost/LabState.cs}.
     *
     * @return ordered map containing {@code counted}, {@code activeConnections}, {@code barriers},
     *         {@code authRefreshes}, and {@code events}
     */
    public Map<String, Object> snapshot() {
        Map<String, Object> countedMap = new LinkedHashMap<>();
        counted.entrySet().stream()
            .sorted(Map.Entry.comparingByKey(Comparator.naturalOrder()))
            .forEach(e -> countedMap.put(e.getKey(), e.getValue().get()));

        Map<String, Object> activeMap = new LinkedHashMap<>();
        activeConnections.entrySet().stream()
            .sorted(Map.Entry.comparingByKey(Comparator.naturalOrder()))
            .forEach(e -> activeMap.put(e.getKey(), e.getValue()));

        Map<String, Object> barriersMap = new LinkedHashMap<>();
        barriers.entrySet().stream()
            .sorted(Map.Entry.comparingByKey(Comparator.naturalOrder()))
            .forEach(e -> barriersMap.put(e.getKey(), e.getValue().hitCount()));

        List<Map<String, Object>> eventList = new ArrayList<>();
        for (Map<String, Object> ev : events) {
            eventList.add(new LinkedHashMap<>(ev));
        }

        Map<String, Object> root = new LinkedHashMap<>();
        root.put("counted", countedMap);
        root.put("activeConnections", activeMap);
        root.put("barriers", barriersMap);
        root.put("authRefreshes", authRefreshCount.get());
        root.put("events", eventList);
        return root;
    }
}
