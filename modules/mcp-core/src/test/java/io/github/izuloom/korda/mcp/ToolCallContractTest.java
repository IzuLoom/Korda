package io.github.izuloom.korda.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** Contract tests for {@link ToolCall} covering MC05 and ML02 progress coalescing and cancellation. */
final class ToolCallContractTest {

    /**
     * Verifies ML02 semantics: shared read-only terminal stage, single subscriber, coalescing
     * samples 1..10 to latest pending sample 10 before demand, nonpositive demand error,
     * second-subscriber error, and at-most-once cancellation returning ALREADY_TERMINAL after completion.
     */
    @Test
    void verifiesCoalescingDemandAndSingleTerminalStage() {
        CoalescingToolCall call = new CoalescingToolCall();
        assertSame(call.result(), call.result());

        List<Progress> observed = new ArrayList<>();
        AtomicBoolean completed = new AtomicBoolean();
        AtomicReference<Flow.Subscription> subRef = new AtomicReference<>();
        call.progress().subscribe(new RecordingSubscriber(subRef, observed, completed));

        // Emit progress 1 through 10 without demand, then request one: must deliver 10 only.
        for (int i = 1; i <= 10; i++) {
            call.emitProgress(new Progress(i, i, Optional.of(10.0d), Optional.of("step-" + i)));
        }
        assertTrue(observed.isEmpty());
        subRef.get().request(1L);
        assertEquals(1, observed.size());
        assertEquals(10L, observed.get(0).sequence());
        assertEquals(10.0d, observed.get(0).value());

        // Second subscriber must fail with IllegalStateException via onError.
        AtomicReference<Throwable> secondErr = new AtomicReference<>();
        call.progress().subscribe(new ErrorCapturingSubscriber(secondErr, 1L));
        assertInstanceOf(IllegalStateException.class, secondErr.get());

        // Cancel twice before terminal shares acknowledgement and dispatches stop at most once.
        CompletionStage<CancelStatus> c1 = call.cancel();
        CompletionStage<CancelStatus> c2 = call.cancel();
        assertSame(c1, c2);
        assertEquals(1, call.cancelSignals());
        assertEquals(CancelStatus.REQUESTED, c1.toCompletableFuture().join());

        // Resolve terminal result and confirm subsequent cancel reports ALREADY_TERMINAL.
        ToolResult terminal = new ToolResult(Outcome.CANCELLED, List.of(), Optional.empty(), Optional.empty());
        call.finish(terminal);
        assertEquals(terminal, call.result().toCompletableFuture().join());
        assertTrue(completed.get());
        assertEquals(CancelStatus.ALREADY_TERMINAL, call.cancel().toCompletableFuture().join());
    }

    /** Verifies nonpositive demand fails via onError with IllegalArgumentException. */
    @Test
    void rejectsNonPositiveProgressDemand() {
        CoalescingToolCall call = new CoalescingToolCall();
        AtomicReference<Throwable> err = new AtomicReference<>();
        call.progress().subscribe(new ErrorCapturingSubscriber(err, 0L));
        assertInstanceOf(IllegalArgumentException.class, err.get());
    }

    /** In-memory reference {@link ToolCall} double exercising ML02 backpressure and terminal rules. */
    private static final class CoalescingToolCall implements ToolCall {
        private final CompletableFuture<ToolResult> resultFuture = new CompletableFuture<>();
        private final CompletionStage<ToolResult> readOnlyResult = resultFuture.minimalCompletionStage();
        private final AtomicBoolean subscribed = new AtomicBoolean();
        private final AtomicReference<CompletionStage<CancelStatus>> cancelStage = new AtomicReference<>();
        private final AtomicInteger cancelCount = new AtomicInteger();
        private final Object lock = new Object();
        private Flow.Subscriber<? super Progress> subscriber;
        private Progress pending;
        private long demand;
        private boolean terminal;
        private boolean closed;

        /** Emits one progress observation, coalescing to the latest sample when demand is zero. */
        private void emitProgress(Progress sample) {
            Flow.Subscriber<? super Progress> target = null;
            Progress toDeliver = null;
            synchronized (lock) {
                if (terminal || closed) {
                    return;
                }
                if (subscriber != null && demand > 0L) {
                    demand--;
                    target = subscriber;
                    toDeliver = sample;
                } else {
                    pending = sample;
                }
            }
            if (target != null) {
                target.onNext(toDeliver);
            }
        }

        /** Completes the call once, dropping any undemanded progress sample. */
        private void finish(ToolResult result) {
            Flow.Subscriber<? super Progress> toComplete = null;
            synchronized (lock) {
                if (terminal) {
                    return;
                }
                terminal = true;
                pending = null;
                if (subscriber != null && !closed) {
                    closed = true;
                    toComplete = subscriber;
                }
            }
            resultFuture.complete(result);
            if (toComplete != null) {
                toComplete.onComplete();
            }
        }

        /** Returns the number of underlying cancel signals sent. */
        private int cancelSignals() {
            return cancelCount.get();
        }

        /** Returns the shared read-only terminal stage. */
        @Override
        public CompletionStage<ToolResult> result() {
            return readOnlyResult;
        }

        /** Returns a single-subscriber coalescing progress publisher. */
        @Override
        public Flow.Publisher<Progress> progress() {
            return sub -> {
                if (!subscribed.compareAndSet(false, true)) {
                    sub.onError(new IllegalStateException("Only one progress subscriber is permitted"));
                    return;
                }
                synchronized (lock) {
                    subscriber = sub;
                }
                sub.onSubscribe(new CoalescingSubscription());
            };
        }

        /** Signals cancellation at most once, returning ALREADY_TERMINAL after completion. */
        @Override
        public CompletionStage<CancelStatus> cancel() {
            if (resultFuture.isDone()) {
                return CompletableFuture.completedFuture(CancelStatus.ALREADY_TERMINAL).minimalCompletionStage();
            }
            CompletionStage<CancelStatus> existing = cancelStage.get();
            if (existing != null) {
                return existing;
            }
            CompletableFuture<CancelStatus> created = new CompletableFuture<>();
            CompletionStage<CancelStatus> view = created.minimalCompletionStage();
            if (cancelStage.compareAndSet(null, view)) {
                cancelCount.incrementAndGet();
                created.complete(CancelStatus.REQUESTED);
                return view;
            }
            return cancelStage.get();
        }

        /** Subscription draining coalesced samples under positive demand. */
        private final class CoalescingSubscription implements Flow.Subscription {
            /** Requests {@code n} samples or signals IllegalArgumentException when {@code n <= 0}. */
            @Override
            public void request(long n) {
                Flow.Subscriber<? super Progress> target = null;
                Progress toDeliver = null;
                boolean badDemand = false;
                boolean finishNow = false;
                synchronized (lock) {
                    if (closed) {
                        return;
                    }
                    if (n <= 0L) {
                        closed = true;
                        target = subscriber;
                        badDemand = true;
                    } else if (terminal) {
                        closed = true;
                        target = subscriber;
                        finishNow = true;
                    } else if (pending != null) {
                        toDeliver = pending;
                        pending = null;
                        demand = saturatingAdd(demand, n - 1L);
                        target = subscriber;
                    } else {
                        demand = saturatingAdd(demand, n);
                    }
                }
                if (badDemand) {
                    target.onError(new IllegalArgumentException("Demand must be positive"));
                } else if (finishNow) {
                    target.onComplete();
                } else if (toDeliver != null) {
                    target.onNext(toDeliver);
                }
            }

            /** Stops progress observation without cancelling the underlying call. */
            @Override
            public void cancel() {
                synchronized (lock) {
                    closed = true;
                    pending = null;
                }
            }

            /** Adds two nonnegative longs saturating at {@link Long#MAX_VALUE}. */
            private static long saturatingAdd(long a, long b) {
                long sum = a + b;
                return sum < 0L ? Long.MAX_VALUE : sum;
            }
        }
    }

    /** Subscriber recording delivered items and terminal completion. */
    private static final class RecordingSubscriber implements Flow.Subscriber<Progress> {
        private final AtomicReference<Flow.Subscription> subRef;
        private final List<Progress> observed;
        private final AtomicBoolean completed;

        /** Creates a subscriber capturing subscription, items, and completion state. */
        private RecordingSubscriber(
                AtomicReference<Flow.Subscription> subRef,
                List<Progress> observed,
                AtomicBoolean completed) {
            this.subRef = subRef;
            this.observed = observed;
            this.completed = completed;
        }

        /** Stores the subscription without immediately requesting demand. */
        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            subRef.set(subscription);
        }

        /** Appends a delivered progress sample. */
        @Override
        public void onNext(Progress item) {
            observed.add(item);
        }

        /** Fails if an unexpected error occurs on the happy path. */
        @Override
        public void onError(Throwable throwable) {
            throw new AssertionError("Unexpected progress error", throwable);
        }

        /** Marks normal progress stream completion. */
        @Override
        public void onComplete() {
            completed.set(true);
        }
    }

    /** Subscriber requesting a configured initial demand and capturing any delivered error. */
    private static final class ErrorCapturingSubscriber implements Flow.Subscriber<Progress> {
        private final AtomicReference<Throwable> errorSink;
        private final long initialDemand;

        /** Creates a subscriber requesting {@code initialDemand} on subscribe. */
        private ErrorCapturingSubscriber(AtomicReference<Throwable> errorSink, long initialDemand) {
            this.errorSink = errorSink;
            this.initialDemand = initialDemand;
        }

        /** Issues the configured demand to trigger validation if nonpositive. */
        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            subscription.request(initialDemand);
        }

        /** Ignores items because this subscriber tests error signalling. */
        @Override
        public void onNext(Progress item) {}

        /** Records the received error into {@code errorSink}. */
        @Override
        public void onError(Throwable throwable) {
            errorSink.set(throwable);
        }

        /** Ignores completion because this subscriber checks errors. */
        @Override
        public void onComplete() {}
    }
}
