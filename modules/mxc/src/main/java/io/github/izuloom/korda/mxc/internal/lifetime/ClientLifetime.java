package io.github.izuloom.korda.mxc.internal.lifetime;

import io.github.izuloom.korda.mxc.CleanupFailure;
import io.github.izuloom.korda.mxc.CleanupReport;
import io.github.izuloom.korda.mxc.ErrorCode;
import io.github.izuloom.korda.mxc.MxcException;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/** The single client admission, query and close linearization gate. */
public final class ClientLifetime {
    private final Object lock = new Object();
    private final int capacity;
    private final IdentityHashMap<Admission, Boolean> children = new IdentityHashMap<>();
    private final IdentityHashMap<QueryLease, Boolean> queryOwners = new IdentityHashMap<>();
    private final List<CleanupFailure> failures = new ArrayList<>();
    private final CompletableFuture<CleanupReport> cleanup = new CompletableFuture<>();
    private final CompletionStage<CleanupReport> cleanupView = cleanup.minimalCompletionStage();
    private boolean closing;
    private boolean published;
    private boolean signalsComplete;

    /** Initializes the admission limit, which must fall between one and 4096. */
    public ClientLifetime(int capacity) {
        if (capacity < 1 || capacity > 4096) throw new IllegalArgumentException("Invalid admission limit");
        this.capacity = capacity;
    }

    /** Checks whether the client can accept operations under the lifetime lock. */
    public void checkOpen() {
        synchronized (lock) { ensureOpen(); }
    }

    /** Rejects new work once close begins. The caller holds the lifetime lock. */
    private void ensureOpen() {
        if (closing) throw failure(ErrorCode.CLOSED, "The MXC client is closing");
    }

    /** Registers a child close callback while the client is open and within its admission limit. */
    public Admission admit(Runnable closeRequest) {
        Objects.requireNonNull(closeRequest);
        synchronized (lock) {
            ensureOpen();
            if (children.size() >= capacity) throw failure(ErrorCode.RESOURCE_LIMIT, "The MXC admission limit is reached");
            Admission admission = new Admission(closeRequest);
            children.put(admission, Boolean.TRUE);
            return admission;
        }
    }

    /** Acquires a query lease that keeps client cleanup pending while native data is in use. */
    public QueryLease query() {
        synchronized (lock) {
            ensureOpen();
            if (queryOwners.size() == Integer.MAX_VALUE) throw failure(ErrorCode.RESOURCE_LIMIT, "The MXC query limit is reached");
            QueryLease lease = new QueryLease();
            queryOwners.put(lease, Boolean.TRUE);
            ResourceCounters.queryAcquired();
            return lease;
        }
    }

    /** Stops admissions, signals children outside the lock and returns the shared cleanup observation. */
    public CompletionStage<CleanupReport> closeAsync() {
        List<Admission> snapshot;
        synchronized (lock) {
            if (closing) {
                publishIfQuiescent();
                return cleanupView;
            }
            snapshot = new ArrayList<>(children.keySet());
            closing = true;
        }
        // Signal every retained owner before waiting for any of them.
        for (Admission admission : snapshot) admission.requestClose();
        synchronized (lock) {
            signalsComplete = true;
            publishIfQuiescent();
        }
        return cleanupView;
    }

    /**
     * Publishes the aggregated cleanup report after all close signals, children and query leases finish.
     */
    private void publishIfQuiescent() {
        if (signalsComplete && !published && children.isEmpty() && queryOwners.isEmpty()) {
            Notifications.succeed(cleanup, new CleanupReport(true, List.copyOf(failures)));
            published = true;
        }
    }

    /** Counts the child admissions that still hold a lifetime slot. */
    public int activeAdmissions() { synchronized (lock) { return children.size(); } }
    /** Counts query leases that have not been released. */
    public int activeQueries() { synchronized (lock) { return queryOwners.size(); } }
    /** Reports whether close has blocked new admissions. */
    public boolean isClosing() { synchronized (lock) { return closing; } }

    /** Lifetime slot for a child that must confirm native cleanup before release. */
    public final class Admission {
        private final Runnable closeRequest;
        private boolean released;
        /** Stores the child owner's close callback for use during client shutdown. */
        private Admission(Runnable closeRequest) { this.closeRequest = closeRequest; }

        /** Requests child close and records a failure if its callback rejects the signal. */
        private void requestClose() {
            // This callback only sets internal owner flags. It never calls native code.
            try { closeRequest.run(); }
            catch (Throwable failure) {
                synchronized (lock) {
                    failures.add(new CleanupFailure(ErrorCode.INTERNAL_ERROR,
                            "An internal owner rejected its close signal", Optional.empty()));
                }
            }
        }

        /**
         * Releases the registered child after its native cleanup is confirmed, merging its reported
         * failures.
         */
        public void release(CleanupReport report) {
            Objects.requireNonNull(report);
            if (!report.nativeResourcesReleased()) throw new IllegalStateException("Admission cannot release live native resources");
            synchronized (lock) {
                if (released) throw new IllegalStateException("Admission already released");
                failures.addAll(report.failures());
                if (children.remove(this) == null) throw new IllegalStateException("Unregistered admission");
                released = true;
                publishIfQuiescent();
            }
        }
    }

    /** Tracks a native query that must finish before client cleanup can complete. */
    public final class QueryLease implements AutoCloseable {
        private boolean released;
        private Object retained;
        /** Creates the token for a query that is registered by its caller. */
        private QueryLease() {}
        /** Retains native query state whose release could not be confirmed, keeping this lease active. */
        public void retainUnreleased(Object resource) {
            synchronized (lock) {
                if (released) throw new IllegalStateException("Query lease is already released");
                retained = Objects.requireNonNull(resource);
            }
        }
        /** Releases the query slot once unless it still retains unreleased native state. */
        @Override public void close() {
            synchronized (lock) {
                if (released || retained != null) return;
                if (queryOwners.remove(this) == null) throw new IllegalStateException("Unregistered query lease");
                released = true;
                ResourceCounters.queryReleased();
                publishIfQuiescent();
            }
        }
    }

    /** Constructs a client lifetime error without native detail or a partial result. */
    private static MxcException failure(ErrorCode code, String message) {
        return new MxcException(code, message, Optional.empty(), Optional.empty(), Optional.empty());
    }
}
