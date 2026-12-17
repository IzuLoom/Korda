package io.github.izuloom.korda.device.internal;

import io.github.izuloom.korda.device.Cancellation;
import io.github.izuloom.korda.device.Progress;
import io.github.izuloom.korda.device.ProgressSink;

import java.util.Objects;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Pure DEV-C01 cooperative cancellation, single-slot coalescing progress publisher and stream
 * correlation rewrite rules.
 */
public final class ControlRules {
    /** Prevents instantiation of this stateless control utility. */
    private ControlRules() {}

    /**
     * Creates a thread-safe monotonic {@link Cancellation} flag initially {@code false}.
     *
     * @return new cancellation flag holder
     */
    public static MonotonicCancellation newCancellation() {
        return new MonotonicCancellation();
    }

    /**
     * Creates a single-subscriber coalescing progress channel implementing both {@link ProgressSink}
     * and {@link Flow.Publisher}.
     *
     * @param progressEnabled whether the capability declared {@code progress = true}
     * @param expectedStreamId optional stream identifier enforced on offers, or {@code null} to allow
     *     any valid stream ID
     * @return new progress channel
     */
    public static CoalescingProgressChannel newProgressChannel(boolean progressEnabled, String expectedStreamId) {
        if (expectedStreamId != null) {
            FieldLimits.requirePlainId(expectedStreamId, "expectedStreamId");
        }
        return new CoalescingProgressChannel(progressEnabled, expectedStreamId);
    }

    /**
     * Translates an attempt-scoped progress stream identifier from a worker attempt ID to the
     * upstream request ID while leaving independent stream IDs unchanged.
     *
     * @param progress progress notice received from the worker hop
     * @param workerRequestId downstream worker attempt identifier
     * @param upstreamRequestId original upstream request identifier
     * @return translated progress notice (or an identical copy when stream ID is independent)
     */
    public static Progress translateRelayProgress(
            Progress progress, String workerRequestId, String upstreamRequestId) {
        Objects.requireNonNull(progress, "progress");
        FieldLimits.requirePlainId(workerRequestId, "workerRequestId");
        FieldLimits.requirePlainId(upstreamRequestId, "upstreamRequestId");
        if (progress.streamId().equals(workerRequestId)) {
            return new Progress(upstreamRequestId, progress.seq(), progress.payload());
        }
        return new Progress(progress.streamId(), progress.seq(), progress.payload());
    }

    /**
     * Thread-safe monotonic {@link Cancellation} implementation that transitions from {@code false}
     * to {@code true} at most once following an authorized cancellation decision.
     */
    public static final class MonotonicCancellation implements Cancellation {
        private final AtomicBoolean cancelled = new AtomicBoolean(false);

        /** Creates a cancellation flag starting at {@code false}. */
        public MonotonicCancellation() {}

        /**
         * Transitions the flag to {@code true} once.
         *
         * @return {@code true} if this call performed the single {@code false -> true} transition
         */
        public boolean trigger() {
            return cancelled.compareAndSet(false, true);
        }

        /**
         * Returns whether authorized cancellation has been signalled.
         *
         * @return {@code true} once triggered, else {@code false}
         */
        @Override
        public boolean requested() {
            return cancelled.get();
        }
    }

    /**
     * Single-subscriber coalescing {@link ProgressSink} and {@link Flow.Publisher} obeying DEV-C01
     * backpressure, monotonicity and completion rules.
     */
    public static final class CoalescingProgressChannel implements ProgressSink, Flow.Publisher<Progress> {
        private final boolean progressEnabled;
        private final String expectedStreamId;
        private final Object lock = new Object();

        private long lastOfferedSeq;
        private Progress latestBuffered;
        private boolean closed;
        private boolean subscriberAttached;
        private ChannelSubscription activeSubscription;

        /**
         * Creates a progress channel for one invocation.
         *
         * @param progressEnabled whether progress notices are permitted for the capability
         * @param expectedStreamId optional enforced stream ID, or {@code null}
         */
        public CoalescingProgressChannel(boolean progressEnabled, String expectedStreamId) {
            this.progressEnabled = progressEnabled;
            this.expectedStreamId = expectedStreamId;
        }

        /**
         * Offers a strictly increasing progress notice without blocking.
         *
         * <p>Returns {@code true} when queued for immediate delivery and {@code false} when
         * coalesced into the single latest-value slot or when closed/unsubscribed.
         *
         * @param progress progress notice to offer
         * @return {@code true} if queued for delivery, {@code false} if coalesced or closed
         * @throws NullPointerException if {@code progress} is null
         * @throws IllegalArgumentException if progress is disabled, stream ID mismatches, or
         *     sequence is not strictly increasing
         */
        @Override
        public boolean offer(Progress progress) {
            Objects.requireNonNull(progress, "progress");
            if (!progressEnabled) {
                throw new IllegalArgumentException("Progress is not enabled for this capability");
            }
            if (expectedStreamId != null && !expectedStreamId.equals(progress.streamId())) {
                throw new IllegalArgumentException("Progress streamId does not match expected stream");
            }
            Progress copy = new Progress(progress.streamId(), progress.seq(), progress.payload());
            ChannelSubscription toDrain = null;
            boolean queuedImmediately;
            synchronized (lock) {
                if (copy.seq() <= lastOfferedSeq) {
                    throw new IllegalArgumentException("Progress sequence must be strictly increasing");
                }
                lastOfferedSeq = copy.seq();
                if (closed) {
                    return false;
                }
                if (activeSubscription != null && activeSubscription.cancelled) {
                    return false;
                }
                boolean coalesced = latestBuffered != null;
                latestBuffered = copy;
                if (activeSubscription != null && activeSubscription.demand > 0L) {
                    queuedImmediately = !coalesced;
                    toDrain = activeSubscription;
                } else {
                    queuedImmediately = false;
                }
            }
            if (toDrain != null) {
                toDrain.drain();
            }
            return queuedImmediately;
        }

        /**
         * Marks the invocation settled and completes any attached subscriber even without demand.
         */
        public void complete() {
            ChannelSubscription toDrain;
            synchronized (lock) {
                if (closed) {
                    return;
                }
                closed = true;
                toDrain = activeSubscription;
            }
            if (toDrain != null) {
                toDrain.drain();
            }
        }

        /**
         * Attaches the sole allowed {@link Flow.Subscriber}, invoking {@code onSubscribe} first.
         *
         * <p>A second subscriber is rejected via {@code onSubscribe} followed immediately by
         * {@code onError(IllegalStateException)}. Non-progress methods complete empty immediately
         * after {@code onSubscribe}.
         *
         * @param subscriber subscriber requesting progress notices
         * @throws NullPointerException if {@code subscriber} is null
         */
        @Override
        public void subscribe(Flow.Subscriber<? super Progress> subscriber) {
            Objects.requireNonNull(subscriber, "subscriber");
            if (!progressEnabled) {
                EmptySubscription empty = new EmptySubscription();
                subscriber.onSubscribe(empty);
                if (!empty.cancelled) {
                    subscriber.onComplete();
                }
                return;
            }
            ChannelSubscription sub;
            synchronized (lock) {
                if (subscriberAttached) {
                    EmptySubscription rejected = new EmptySubscription();
                    subscriber.onSubscribe(rejected);
                    if (!rejected.cancelled) {
                        subscriber.onError(new IllegalStateException("Only one progress subscriber is allowed"));
                    }
                    return;
                }
                subscriberAttached = true;
                sub = new ChannelSubscription(subscriber);
                activeSubscription = sub;
            }
            subscriber.onSubscribe(sub);
            sub.drain();
        }

        /**
         * Minimal subscription used for immediate completion or rejection after {@code onSubscribe}.
         */
        private static final class EmptySubscription implements Flow.Subscription {
            private volatile boolean cancelled;

            /** Creates an empty subscription. */
            EmptySubscription() {}

            /**
             * Accepts demand requests on an already-terminating subscription.
             *
             * @param n requested element count
             */
            @Override
            public void request(long n) {
                // Terminal signal is already delivered or pending on subscribe.
            }

            /** Marks the subscription cancelled. */
            @Override
            public void cancel() {
                cancelled = true;
            }
        }

        /**
         * Serialized single-subscriber subscription delivering coalesced latest progress under
         * positive demand and completing immediately on channel closure.
         */
        private final class ChannelSubscription implements Flow.Subscription {
            private final Flow.Subscriber<? super Progress> subscriber;
            private long demand;
            private boolean cancelled;
            private boolean draining;
            private boolean terminated;
            private Throwable pendingError;

            /**
             * Creates a subscription bound to {@code subscriber}.
             *
             * @param subscriber downstream subscriber
             */
            ChannelSubscription(Flow.Subscriber<? super Progress> subscriber) {
                this.subscriber = subscriber;
            }

            /**
             * Adds positive demand or schedules an {@link IllegalArgumentException} error for
             * nonpositive demand.
             *
             * @param n requested element count
             */
            @Override
            public void request(long n) {
                synchronized (lock) {
                    if (cancelled || terminated) {
                        return;
                    }
                    if (n <= 0L) {
                        pendingError = new IllegalArgumentException("Demand must be positive");
                    } else {
                        long updated = demand + n;
                        demand = updated < 0L ? Long.MAX_VALUE : updated;
                    }
                }
                drain();
            }

            /**
             * Stops delivery to this subscriber without affecting the underlying business work.
             */
            @Override
            public void cancel() {
                synchronized (lock) {
                    cancelled = true;
                    latestBuffered = null;
                }
            }

            /**
             * Drains buffered progress, error or completion signals sequentially on one thread at a
             * time.
             */
            void drain() {
                synchronized (lock) {
                    if (draining) {
                        return;
                    }
                    draining = true;
                }
                try {
                    while (true) {
                        Progress nextItem = null;
                        Throwable err = null;
                        boolean completeNow = false;
                        synchronized (lock) {
                            if (cancelled || terminated) {
                                draining = false;
                                return;
                            }
                            if (pendingError != null) {
                                err = pendingError;
                                pendingError = null;
                                terminated = true;
                            } else if (latestBuffered != null && demand > 0L) {
                                nextItem = latestBuffered;
                                latestBuffered = null;
                                if (demand != Long.MAX_VALUE) {
                                    demand--;
                                }
                            } else if (closed) {
                                latestBuffered = null;
                                completeNow = true;
                                terminated = true;
                            } else {
                                draining = false;
                                return;
                            }
                        }
                        if (err != null) {
                            subscriber.onError(err);
                            return;
                        }
                        if (nextItem != null) {
                            subscriber.onNext(nextItem);
                        }
                        if (completeNow) {
                            subscriber.onComplete();
                            return;
                        }
                    }
                } finally {
                    synchronized (lock) {
                        draining = false;
                    }
                }
            }
        }
    }
}
