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

    public ClientLifetime(int capacity) {
        if (capacity < 1 || capacity > 4096) throw new IllegalArgumentException("Invalid admission limit");
        this.capacity = capacity;
    }

    public void checkOpen() {
        synchronized (lock) { ensureOpen(); }
    }

    private void ensureOpen() {
        if (closing) throw failure(ErrorCode.CLOSED, "The MXC client is closing");
    }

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

    private void publishIfQuiescent() {
        if (signalsComplete && !published && children.isEmpty() && queryOwners.isEmpty()) {
            Notifications.succeed(cleanup, new CleanupReport(true, List.copyOf(failures)));
            published = true;
        }
    }

    public int activeAdmissions() { synchronized (lock) { return children.size(); } }
    public int activeQueries() { synchronized (lock) { return queryOwners.size(); } }
    public boolean isClosing() { synchronized (lock) { return closing; } }

    public final class Admission {
        private final Runnable closeRequest;
        private boolean released;
        private Admission(Runnable closeRequest) { this.closeRequest = closeRequest; }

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

    public final class QueryLease implements AutoCloseable {
        private boolean released;
        private Object retained;
        private QueryLease() {}
        public void retainUnreleased(Object resource) {
            synchronized (lock) {
                if (released) throw new IllegalStateException("Query lease is already released");
                retained = Objects.requireNonNull(resource);
            }
        }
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

    private static MxcException failure(ErrorCode code, String message) {
        return new MxcException(code, message, Optional.empty(), Optional.empty(), Optional.empty());
    }
}
