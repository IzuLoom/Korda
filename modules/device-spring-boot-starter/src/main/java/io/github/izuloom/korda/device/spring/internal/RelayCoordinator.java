package io.github.izuloom.korda.device.spring.internal;

import io.github.izuloom.korda.device.CallOptions;
import io.github.izuloom.korda.device.CancelAck;
import io.github.izuloom.korda.device.CancelState;
import io.github.izuloom.korda.device.Decision;
import io.github.izuloom.korda.device.DeviceException;
import io.github.izuloom.korda.device.Dispatch;
import io.github.izuloom.korda.device.DispatchResult;
import io.github.izuloom.korda.device.GatewayRelay;
import io.github.izuloom.korda.device.Lease;
import io.github.izuloom.korda.device.Principal;
import io.github.izuloom.korda.device.Problem;
import io.github.izuloom.korda.device.Progress;
import io.github.izuloom.korda.device.Reservation;
import io.github.izuloom.korda.device.Verdict;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Multi-node relay coordinator and ordered {@link GatewayRelay.Forward} mailbox for
 * {@code device-spring-boot-starter} (DEV-D16, DEV-D18).
 *
 * <p>Guarantees that {@code accepted()} completes strictly before {@code result()}, pre-reservation
 * refusals fail both stages with the same {@link DeviceException}, single-hop forwarding increments
 * {@code hops} from 0 to 1 once, {@code receiveRelay} accepts only {@code hops == 1} when
 * {@code multiNode} is enabled and this node owns the active lease, attempt-scoped worker progress
 * stream IDs translate from {@code W.requestId} to {@code U.requestId} while independent stream
 * IDs remain unchanged, and cancellations are authorized independently at every enforcement point.
 */
public final class RelayCoordinator {

    /** Duplicate observation poll backoff intervals in milliseconds per DEV-R03. */
    private static final long[] OBSERVE_BACKOFF_MS = {100L, 200L, 400L, 800L, 1_000L};

    private final GatewayBindings bindings;
    private final Supplier<String> workerAttemptGenerator;

    /**
     * Creates a relay coordinator using a 128-bit random lowercase hex worker attempt ID generator.
     *
     * @param bindings validated immutable gateway bindings
     */
    public RelayCoordinator(GatewayBindings bindings) {
        this(bindings, GatewayBindings::randomHex128);
    }

    /**
     * Creates a relay coordinator with an injectable worker attempt ID generator for deterministic
     * DEV-D18 trace tests.
     *
     * @param bindings validated immutable gateway bindings
     * @param workerAttemptGenerator supplier generating 32-character lowercase hex attempt IDs
     */
    public RelayCoordinator(GatewayBindings bindings, Supplier<String> workerAttemptGenerator) {
        this.bindings = Objects.requireNonNull(bindings, "bindings");
        this.workerAttemptGenerator = Objects.requireNonNull(workerAttemptGenerator, "workerAttemptGenerator");
    }

    /**
     * Forwards a validated {@code hops == 0} dispatch once to a remote owner node over the
     * host-supplied {@link GatewayRelay}, incrementing {@code hops} to 1 and refusing any further
     * hop with {@code STALE_ROUTE}.
     *
     * @param remoteOwner authoritative owner lease on another gateway node
     * @param original ingress dispatch carrying {@code hops == 0}
     * @return ordered forward handle
     */
    public GatewayRelay.Forward forwardOnce(Lease remoteOwner, Dispatch original) {
        Objects.requireNonNull(remoteOwner, "remoteOwner");
        Objects.requireNonNull(original, "original");
        if (!bindings.multiNode() || bindings.relay().isEmpty()) {
            return failedForward(original.options().requestId(), new DeviceException(
                    new Problem("STALE_ROUTE", "Multi-node relay is disabled", true, 1_000L, original.options().traceId())));
        }
        if (original.hops() >= 1) {
            return failedForward(original.options().requestId(), new DeviceException(
                    new Problem("STALE_ROUTE", "Relay hop limit exceeded", true, 1_000L, original.options().traceId())));
        }
        Dispatch relayed = new Dispatch(
                original.caller(),
                original.target(),
                original.method(),
                original.options(),
                original.digest(),
                original.input(),
                1);
        return bindings.relay().get().forward(remoteOwner, relayed);
    }

    /**
     * Allocates a fresh 32-character lowercase hex worker attempt ID guaranteed distinct from
     * {@code incomingRequestId}.
     *
     * @param incomingRequestId upstream attempt ID
     * @return distinct lowercase 32-hex worker attempt ID
     */
    public String nextWorkerAttemptId(String incomingRequestId) {
        for (int i = 0; i < 4; i++) {
            String candidate = workerAttemptGenerator.get();
            if (candidate != null && !candidate.equals(incomingRequestId)) {
                return candidate;
            }
        }
        return GatewayBindings.randomHex128();
    }

    /**
     * Validates {@code issueDownstream} postconditions before queueing a worker {@code Invoke}.
     *
     * @param original original ingress dispatch
     * @param owner current local owner lease
     * @param decision fresh allow decision
     * @param workerRequestId allocated worker attempt ID
     * @param issued call options returned by {@link io.github.izuloom.korda.device.DeviceAuthorizer#issueDownstream}
     * @throws DeviceException if any postcondition fails (widened deadline, altered key/trace/id)
     */
    public void verifyDownstreamOptions(
            Dispatch original, Lease owner, Decision decision, String workerRequestId, CallOptions issued) {
        if (issued == null
                || !workerRequestId.equals(issued.requestId())
                || !original.options().idempotencyKey().equals(issued.idempotencyKey())
                || !original.options().traceId().equals(issued.traceId())) {
            throw new DeviceException(new Problem(
                    "ACCESS_DENIED", "Downstream grant options violated correlation binding", false, 0L, original.options().traceId()));
        }
        long maxDeadline = Math.min(
                Math.min(original.options().deadlineMs(), original.caller().validUntilMs()),
                Math.min(decision.expiresMs(), owner.expiresMs()));
        if (issued.deadlineMs() > maxDeadline || issued.deadlineMs() <= bindings.clock().millis()) {
            throw new DeviceException(new Problem(
                    "ACCESS_DENIED", "Downstream grant deadline exceeded allowed bound", false, 0L, original.options().traceId()));
        }
    }

    /**
     * Translates an inbound worker {@link Progress} sample for {@code W -> U} correlation: if
     * {@code progress.streamId()} matches {@code workerRequestId}, it is mapped to
     * {@code originalRequestId}; any other independent stream identifier is preserved unchanged.
     *
     * @param progress raw worker progress sample
     * @param workerRequestId worker attempt ID ({@code W.requestId})
     * @param originalRequestId upstream request ID ({@code U.requestId})
     * @return translated progress sample
     */
    public static Progress translateProgress(Progress progress, String workerRequestId, String originalRequestId) {
        Objects.requireNonNull(progress, "progress");
        if (workerRequestId.equals(progress.streamId())) {
            return new Progress(originalRequestId, progress.seq(), progress.payload());
        }
        return progress;
    }

    /**
     * Polls {@link io.github.izuloom.korda.device.DispatchJournal#observe} using the DEV-R03
     * backoff sequence ({@code 0, 100, 200, 400, 800, 1000 ms...}) with one outstanding read at a
     * time until {@code COMPLETE} or deadline expiry.
     *
     * @param dispatch original dispatch being observed
     * @param forward target forward mailbox receiving the terminal result
     */
    public void observeUntilComplete(Dispatch dispatch, OrderedForward forward) {
        pollObserve(dispatch, forward, 0);
    }

    /** Recursive single-in-flight observe poller bounded by {@code dispatch.options().deadlineMs()}. */
    private void pollObserve(Dispatch dispatch, OrderedForward forward, int step) {
        if (forward.isResultDone()) {
            return;
        }
        long now = bindings.clock().millis();
        long remaining = dispatch.options().deadlineMs() - now;
        if (remaining <= 0L) {
            forward.completeResult(new DispatchResult(
                    Optional.empty(),
                    Optional.of(new Problem("DEADLINE_EXCEEDED", "Observation deadline expired", false, 0L, dispatch.options().traceId()))));
            return;
        }
        bindings.journal().observe(dispatch).whenComplete((res, err) -> {
            if (forward.isResultDone()) {
                return;
            }
            if (err != null) {
                Throwable cause = unwrap(err);
                Problem p = cause instanceof DeviceException de
                        ? de.problem()
                        : new Problem("UNKNOWN", "Observation read failed", false, 0L, dispatch.options().traceId());
                forward.completeResult(new DispatchResult(Optional.empty(), Optional.of(p)));
                return;
            }
            if (res == null) {
                forward.completeResult(new DispatchResult(
                        Optional.empty(),
                        Optional.of(new Problem("UNKNOWN", "Reserved row absent on observation", false, 0L, dispatch.options().traceId()))));
                return;
            }
            if (res.state() == Reservation.State.COMPLETE && res.previous().isPresent()) {
                forward.completeResult(res.previous().get());
                return;
            }
            long delay = OBSERVE_BACKOFF_MS[Math.min(step, OBSERVE_BACKOFF_MS.length - 1)];
            long remAfter = dispatch.options().deadlineMs() - bindings.clock().millis();
            if (remAfter <= 0L) {
                forward.completeResult(new DispatchResult(
                        Optional.empty(),
                        Optional.of(new Problem("DEADLINE_EXCEEDED", "Observation deadline expired", false, 0L, dispatch.options().traceId()))));
                return;
            }
            bindings.timers().schedule(
                    () -> pollObserve(dispatch, forward, step + 1),
                    Math.min(delay, remAfter),
                    TimeUnit.MILLISECONDS);
        });
    }

    /**
     * Creates a pre-failed {@link GatewayRelay.Forward} failing both {@code accepted()} and
     * {@code result()} with the exact same {@link DeviceException} before reservation.
     *
     * @param requestId original request ID
     * @param failure sanitized device exception
     * @return pre-failed forward handle
     */
    public GatewayRelay.Forward failedForward(String requestId, DeviceException failure) {
        OrderedForward forward = new OrderedForward(
                requestId,
                false,
                failure.problem().traceId(),
                bindings.workers(),
                reason -> CompletableFuture.completedFuture(new CancelAck(requestId, CancelState.FINISHED)));
        forward.failBeforeAccept(failure);
        return forward;
    }

    /** Unwraps nested CompletionException wrappers. */
    private static Throwable unwrap(Throwable t) {
        Throwable cur = t;
        while (cur instanceof CompletionException && cur.getCause() != null) {
            cur = cur.getCause();
        }
        return cur;
    }

    /**
     * Ordered {@link GatewayRelay.Forward} mailbox ensuring {@code accepted()} completes strictly
     * before any buffered {@code Progress} or terminal {@code result()}.
     */
    public static final class OrderedForward implements GatewayRelay.Forward {
        private final Object lock = new Object();
        private final String requestId;
        private final boolean cancellable;
        private final String traceId;
        private final Executor workers;
        private final Function<String, CompletionStage<CancelAck>> cancelHandler;
        private final CompletableFuture<Void> acceptedFuture = new CompletableFuture<>();
        private final CompletableFuture<DispatchResult> resultFuture = new CompletableFuture<>();
        private final AtomicReference<CompletableFuture<CancelAck>> cancelStage = new AtomicReference<>();
        private final CoalescingProgressPublisher progressPublisher;

        private boolean acceptedDone;
        private boolean failedPreAccept;
        private Progress bufferedProgress;
        private DispatchResult bufferedResult;
        private Throwable bufferedError;

        /**
         * Creates an ordered forward mailbox.
         *
         * @param requestId original upstream request ID
         * @param cancellable whether the invoked capability permits cancellation
         * @param traceId sanitized trace ID
         * @param workers borrowed worker executor for progress delivery
         * @param cancelHandler callback executing authorized cancellation
         */
        public OrderedForward(
                String requestId,
                boolean cancellable,
                String traceId,
                Executor workers,
                Function<String, CompletionStage<CancelAck>> cancelHandler) {
            this.requestId = Objects.requireNonNull(requestId, "requestId");
            this.cancellable = cancellable;
            this.traceId = Objects.requireNonNull(traceId, "traceId");
            this.workers = Objects.requireNonNull(workers, "workers");
            this.cancelHandler = Objects.requireNonNull(cancelHandler, "cancelHandler");
            this.progressPublisher = new CoalescingProgressPublisher(workers);
        }

        /** Fails both {@code accepted()} and {@code result()} before reservation with the same exception. */
        public void failBeforeAccept(DeviceException ex) {
            synchronized (lock) {
                if (acceptedDone || failedPreAccept) {
                    return;
                }
                failedPreAccept = true;
            }
            acceptedFuture.completeExceptionally(ex);
            progressPublisher.complete();
            resultFuture.completeExceptionally(ex);
        }

        /** Completes {@code accepted()} and flushes any buffered progress or terminal result in order. */
        public void markAccepted() {
            Progress toEmit;
            DispatchResult resToEmit;
            Throwable errToEmit;
            synchronized (lock) {
                if (acceptedDone || failedPreAccept) {
                    return;
                }
                acceptedDone = true;
                toEmit = bufferedProgress;
                bufferedProgress = null;
                resToEmit = bufferedResult;
                bufferedResult = null;
                errToEmit = bufferedError;
                bufferedError = null;
            }
            acceptedFuture.complete(null);
            if (toEmit != null) {
                progressPublisher.offer(toEmit);
            }
            if (resToEmit != null) {
                progressPublisher.complete();
                resultFuture.complete(resToEmit);
            } else if (errToEmit != null) {
                progressPublisher.complete();
                resultFuture.completeExceptionally(errToEmit);
            }
        }

        /** Offers a progress sample, buffering the latest value if {@code accepted()} has not yet fired. */
        public void offerProgress(Progress sample) {
            synchronized (lock) {
                if (failedPreAccept || resultFuture.isDone()) {
                    return;
                }
                if (!acceptedDone) {
                    if (bufferedProgress == null || sample.seq() > bufferedProgress.seq()) {
                        bufferedProgress = sample;
                    }
                    return;
                }
            }
            progressPublisher.offer(sample);
        }

        /** Completes {@code result()}, waiting until {@code accepted()} completes if still pending. */
        public void completeResult(DispatchResult result) {
            Objects.requireNonNull(result, "result");
            synchronized (lock) {
                if (failedPreAccept || resultFuture.isDone()) {
                    return;
                }
                if (!acceptedDone) {
                    bufferedResult = result;
                    return;
                }
            }
            progressPublisher.complete();
            resultFuture.complete(result);
        }

        /** Fails {@code result()} post-acceptance (for example with {@code UNKNOWN} on lost relay). */
        public void failAfterAccept(DeviceException ex) {
            synchronized (lock) {
                if (failedPreAccept || resultFuture.isDone()) {
                    return;
                }
                if (!acceptedDone) {
                    bufferedError = ex;
                    return;
                }
            }
            progressPublisher.complete();
            resultFuture.completeExceptionally(ex);
        }

        /** Returns whether a terminal outcome has already settled. */
        public boolean isResultDone() {
            return resultFuture.isDone();
        }

        /** Returns the acceptance stage completing after durable reservation or duplicate observation. */
        @Override
        public CompletionStage<Void> accepted() {
            return acceptedFuture.minimalCompletionStage();
        }

        /** Returns the terminal {@link DispatchResult} stage. */
        @Override
        public CompletionStage<DispatchResult> result() {
            return resultFuture.minimalCompletionStage();
        }

        /** Returns the single-subscriber coalescing progress publisher. */
        @Override
        public Flow.Publisher<Progress> progress() {
            return progressPublisher;
        }

        /** Requests independent cancellation, sharing the first allowed stage across repeated calls. */
        @Override
        public CompletionStage<CancelAck> cancel(String reason) {
            EnvelopeCodec.requirePlainId(reason, "reason");
            if (!cancellable) {
                return CompletableFuture.<CancelAck>failedFuture(new DeviceException(
                        new Problem("UNSUPPORTED", "Method is not cancellable", false, 0L, traceId)))
                        .minimalCompletionStage();
            }
            CompletableFuture<CancelAck> existing = cancelStage.get();
            if (existing != null) {
                return existing.minimalCompletionStage();
            }
            CompletableFuture<CancelAck> created = new CompletableFuture<>();
            if (!cancelStage.compareAndSet(null, created)) {
                return cancelStage.get().minimalCompletionStage();
            }
            cancelHandler.apply(reason).whenComplete((ack, err) -> {
                if (err != null) {
                    Throwable cause = unwrap(err);
                    // Denial does not lock out future authorized cancels if policy changes,
                    // while propagating ACCESS_DENIED to this caller.
                    cancelStage.compareAndSet(created, null);
                    created.completeExceptionally(cause);
                } else {
                    created.complete(ack);
                }
            });
            return created.minimalCompletionStage();
        }
    }

    /** Single-subscriber coalescing Flow publisher retaining only the newest strictly increasing progress. */
    private static final class CoalescingProgressPublisher implements Flow.Publisher<Progress> {
        private final Object lock = new Object();
        private final Executor workers;
        private final AtomicBoolean subscribed = new AtomicBoolean();
        private Flow.Subscriber<? super Progress> subscriber;
        private long demand;
        private long highestSeq;
        private Progress pending;
        private boolean completed;
        private boolean cancelled;
        private boolean draining;

        /** Creates a coalescing progress publisher. */
        CoalescingProgressPublisher(Executor workers) {
            this.workers = workers;
        }

        /** Admits one subscriber, failing duplicates with {@link IllegalStateException}. */
        @Override
        public void subscribe(Flow.Subscriber<? super Progress> sub) {
            Objects.requireNonNull(sub, "subscriber");
            if (!subscribed.compareAndSet(false, true)) {
                sub.onSubscribe(new Flow.Subscription() {
                    /** Ignores demand on duplicate subscription. */
                    @Override
                    public void request(long n) {}

                    /** Ignores cancel on duplicate subscription. */
                    @Override
                    public void cancel() {}
                });
                sub.onError(new IllegalStateException("Progress publisher admits only one subscriber"));
                return;
            }
            Flow.Subscription subscription = new Flow.Subscription() {
                /** Adds positive demand or fails on nonpositive demand. */
                @Override
                public void request(long n) {
                    if (n <= 0L) {
                        synchronized (lock) {
                            if (cancelled) {
                                return;
                            }
                            cancelled = true;
                            pending = null;
                        }
                        sub.onError(new IllegalArgumentException("Demand must be positive"));
                        return;
                    }
                    synchronized (lock) {
                        if (cancelled) {
                            return;
                        }
                        long updated = demand + n;
                        demand = updated < 0L ? Long.MAX_VALUE : updated;
                    }
                    scheduleDrain();
                }

                /** Releases this observer without cancelling the invocation. */
                @Override
                public void cancel() {
                    synchronized (lock) {
                        cancelled = true;
                        pending = null;
                    }
                }
            };
            synchronized (lock) {
                this.subscriber = sub;
            }
            sub.onSubscribe(subscription);
            scheduleDrain();
        }

        /** Coalesces strictly newer sequence numbers into the single pending slot. */
        void offer(Progress sample) {
            synchronized (lock) {
                if (completed || cancelled || sample.seq() <= highestSeq) {
                    return;
                }
                highestSeq = sample.seq();
                pending = sample;
            }
            scheduleDrain();
        }

        /** Completes the progress stream when the call finishes. */
        void complete() {
            synchronized (lock) {
                if (completed) {
                    return;
                }
                completed = true;
            }
            scheduleDrain();
        }

        /** Schedules at most one worker drain loop. */
        private void scheduleDrain() {
            synchronized (lock) {
                if (draining || subscriber == null || cancelled) {
                    return;
                }
                if (pending == null && !completed) {
                    return;
                }
                if (pending != null && demand <= 0L && !completed) {
                    return;
                }
                draining = true;
            }
            workers.execute(this::drainLoop);
        }

        /** Delivers buffered progress and completion sequentially. */
        private void drainLoop() {
            while (true) {
                Progress item = null;
                boolean finish = false;
                Flow.Subscriber<? super Progress> sub;
                synchronized (lock) {
                    sub = subscriber;
                    if (cancelled || sub == null) {
                        draining = false;
                        return;
                    }
                    if (pending != null && demand > 0L) {
                        item = pending;
                        pending = null;
                        if (demand != Long.MAX_VALUE) {
                            demand--;
                        }
                    } else if (completed && (pending == null || demand == 0L)) {
                        pending = null;
                        finish = true;
                        cancelled = true;
                        draining = false;
                    } else {
                        draining = false;
                        return;
                    }
                }
                if (item != null) {
                    try {
                        sub.onNext(item);
                    } catch (Throwable ex) {
                        synchronized (lock) {
                            cancelled = true;
                            pending = null;
                            draining = false;
                        }
                        return;
                    }
                }
                if (finish) {
                    try {
                        sub.onComplete();
                    } catch (Throwable ignored) {
                        // Isolate subscriber error on completion.
                    }
                    return;
                }
            }
        }
    }
}
