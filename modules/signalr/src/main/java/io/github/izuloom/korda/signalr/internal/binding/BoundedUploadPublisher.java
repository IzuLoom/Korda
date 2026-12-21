package io.github.izuloom.korda.signalr.internal.binding;

import io.github.izuloom.korda.signalr.HubCodec;
import io.github.izuloom.korda.signalr.HubFailure;
import io.github.izuloom.korda.signalr.HubValue;
import java.util.ArrayDeque;
import java.util.Objects;
import java.util.concurrent.Flow;

/**
 * Single-subscriber bounded JDK 27 {@link Flow.Publisher} decoding raw {@link HubValue} upload items in strict
 * FIFO order outside locks, supporting provisional argument-binding gating and clean disposal.
 *
 * @param <T> decoded stream item type
 */
public final class BoundedUploadPublisher<T> implements Flow.Publisher<T> {

    private static final Flow.Subscription NO_OP_SUBSCRIPTION = new NoOpSubscription();

    private final String streamId;
    private final HubCodec<T> codec;
    private final int capacity;
    private final FailureFactory failureFactory;
    private Runnable onDispose;
    private Runnable onSubscriberFailure;

    private final Object lock = new Object();
    private final ArrayDeque<HubValue> buffer;
    private boolean activated;
    private boolean disposed;
    private boolean subscriberClaimed;
    private Flow.Subscriber<? super T> subscriber;
    private boolean onSubscribeDelivered;
    private boolean cancelled;
    private boolean terminated;
    private boolean completed;
    private Throwable terminalError;
    private Throwable immediateError;
    private long demand;
    private boolean draining;

    /**
     * Creates a bounded upload publisher with optional provisional gating and disposal callback.
     *
     * @param streamId non-null, non-empty client stream identifier
     * @param codec non-null item codec
     * @param capacity positive maximum buffered raw items
     * @param failureFactory non-null server failure factory for codec errors
     * @param startGated {@code true} to gate subscription until {@link #activate()} is called
     * @param onDispose optional callback executed at most once upon disposal, cancellation, or termination
     */
    public BoundedUploadPublisher(
            String streamId,
            HubCodec<T> codec,
            int capacity,
            FailureFactory failureFactory,
            boolean startGated,
            Runnable onDispose) {
        this(streamId, codec, capacity, failureFactory, startGated, onDispose, null);
    }

    /**
     * Creates an upload with owner callbacks. Both run outside locks at most once. A failure of
     * the accepted subscriber is reported before disposal without passing on application exceptions.
     *
     * @param streamId nonempty client stream identifier
     * @param codec item decoder
     * @param capacity maximum queued items
     * @param failureFactory factory for sanitized binding failures
     * @param startGated whether to defer subscription until activation
     * @param onDispose optional signal releasing the owner's upload reservation
     * @param onSubscriberFailure optional signal for a throwing subscriber while the owner is live
     * @throws NullPointerException if the stream identifier, codec or failure factory is null
     * @throws IllegalArgumentException if the identifier is invalid or capacity is nonpositive
     */
    public BoundedUploadPublisher(
            String streamId,
            HubCodec<T> codec,
            int capacity,
            FailureFactory failureFactory,
            boolean startGated,
            Runnable onDispose,
            Runnable onSubscriberFailure) {
        this.streamId = ValueChecks.requireNonEmptyScalarString(streamId, "streamId");
        this.codec = Objects.requireNonNull(codec, "codec");
        if (capacity < 1) {
            throw new IllegalArgumentException("capacity must be positive");
        }
        this.capacity = capacity;
        this.failureFactory = Objects.requireNonNull(failureFactory, "failureFactory");
        this.onDispose = onDispose;
        this.onSubscriberFailure = onSubscriberFailure;
        this.activated = !startGated;
        this.buffer = new ArrayDeque<>(Math.min(capacity, 16));
    }

    /**
     * Creates an immediately active bounded upload publisher with no disposal callback.
     *
     * @param streamId non-null, non-empty client stream identifier
     * @param codec non-null item codec
     * @param capacity positive maximum buffered raw items
     * @param failureFactory non-null server failure factory for codec errors
     */
    public BoundedUploadPublisher(
            String streamId,
            HubCodec<T> codec,
            int capacity,
            FailureFactory failureFactory) {
        this(streamId, codec, capacity, failureFactory, false, null);
    }

    /**
     * Returns the stream identifier associated with this upload publisher.
     *
     * @return client stream identifier
     */
    public String streamId() {
        return streamId;
    }

    /**
     * Transitions this publisher from provisional to active state so a single subscriber may attach.
     *
     * @throws IllegalStateException if already disposed
     */
    public void activate() {
        synchronized (lock) {
            if (disposed) {
                throw new IllegalStateException("Cannot activate a disposed upload publisher");
            }
            activated = true;
        }
    }

    /**
     * Permanently disposes this publisher, clearing any buffered items and invoking the disposal hook at most once.
     */
    public void disposeProvisional() {
        synchronized (lock) {
            disposed = true;
            cancelled = true;
            terminated = true;
            buffer.clear();
            subscriber = null;
        }
        releaseOwner(false);
    }

    /**
     * Returns whether this publisher has been disposed.
     *
     * @return {@code true} if disposed
     */
    public boolean isDisposed() {
        synchronized (lock) {
            return disposed;
        }
    }

    /**
     * Returns whether this publisher has been activated for subscription.
     *
     * @return {@code true} if activated
     */
    public boolean isActivated() {
        synchronized (lock) {
            return activated && !disposed;
        }
    }

    /**
     * Returns whether the subscription or publisher has been cancelled.
     *
     * @return {@code true} if cancelled
     */
    public boolean isCancelled() {
        synchronized (lock) {
            return cancelled;
        }
    }

    /**
     * Returns the current number of buffered raw items awaiting demand.
     *
     * @return buffered raw item count
     */
    public int bufferedCount() {
        synchronized (lock) {
            return buffer.size();
        }
    }

    /**
     * Enqueues a raw upload item if buffer capacity permits and the publisher is still accepting input.
     *
     * @param rawItem non-null raw wire item
     * @return {@code true} if buffered, {@code false} if full, completed, cancelled, or terminated
     */
    public boolean offer(HubValue rawItem) {
        Objects.requireNonNull(rawItem, "rawItem");
        boolean shouldDrain;
        synchronized (lock) {
            if (disposed || cancelled || terminated || completed || terminalError != null
                    || immediateError != null || buffer.size() >= capacity) {
                return false;
            }
            buffer.addLast(rawItem);
            shouldDrain = subscriber != null && !draining;
        }
        if (shouldDrain) {
            drain();
        }
        return true;
    }

    /**
     * Signals normal end-of-stream once all previously buffered items have been delivered.
     */
    public void complete() {
        boolean shouldDrain;
        synchronized (lock) {
            if (disposed || cancelled || terminated || completed || terminalError != null || immediateError != null) {
                return;
            }
            completed = true;
            shouldDrain = subscriber != null && !draining;
        }
        if (shouldDrain) {
            drain();
        }
    }

    /**
     * Signals terminal failure after all previously buffered items have been delivered in order.
     *
     * @param error non-null terminal failure
     */
    public void fail(Throwable error) {
        Objects.requireNonNull(error, "error");
        boolean shouldDrain;
        synchronized (lock) {
            if (disposed || cancelled || terminated || completed || terminalError != null || immediateError != null) {
                return;
            }
            terminalError = error;
            shouldDrain = subscriber != null && !draining;
        }
        if (shouldDrain) {
            drain();
        }
    }

    /**
     * Immediately drops buffered items and terminates any attached subscriber with {@code error}.
     * Without a subscriber, release the owner now and retain the failure for a late subscription.
     *
     * @param error non-null terminal abort cause
     */
    public void abort(Throwable error) {
        Objects.requireNonNull(error, "error");
        boolean shouldDrain;
        boolean unobserved;
        synchronized (lock) {
            if (disposed || cancelled || terminated || immediateError != null) {
                return;
            }
            buffer.clear();
            immediateError = error;
            unobserved = subscriber == null;
            shouldDrain = !unobserved && !draining;
        }
        if (unobserved) {
            releaseOwner(false);
        } else if (shouldDrain) {
            drain();
        }
    }

    /**
     * Subscribes at most one subscriber according to JDK 27 Flow rules.
     *
     * @param subscriber non-null subscriber
     * @throws NullPointerException if {@code subscriber} is null
     * @throws IllegalStateException if called while this publisher is still provisionally gated
     */
    @Override
    public void subscribe(Flow.Subscriber<? super T> subscriber) {
        Objects.requireNonNull(subscriber, "subscriber");
        boolean rejectDuplicate = false;
        boolean rejectDisposed = false;
        synchronized (lock) {
            if (disposed) {
                rejectDisposed = true;
            } else if (!activated) {
                throw new IllegalStateException("Upload publisher cannot be subscribed before argument binding completes");
            } else if (subscriberClaimed) {
                rejectDuplicate = true;
            } else {
                subscriberClaimed = true;
                this.subscriber = subscriber;
            }
        }
        if (rejectDisposed) {
            deliverImmediateError(subscriber, new IllegalStateException("Upload publisher has been disposed"));
            return;
        }
        if (rejectDuplicate) {
            deliverImmediateError(subscriber, new IllegalStateException("Upload publisher allows only one subscriber"));
            return;
        }
        drain();
    }

    /**
     * Adds positive demand saturating at {@link Long#MAX_VALUE}, or records an {@link IllegalArgumentException}
     * protocol violation for nonpositive demand.
     *
     * @param n requested item count
     */
    private void onRequest(long n) {
        boolean shouldDrain;
        synchronized (lock) {
            if (cancelled || terminated) {
                return;
            }
            if (n <= 0L) {
                buffer.clear();
                if (immediateError == null) {
                    immediateError = new IllegalArgumentException("Demand must be positive");
                }
            } else if (demand != Long.MAX_VALUE) {
                long next = demand + n;
                demand = (next < 0L) ? Long.MAX_VALUE : next;
            }
            shouldDrain = !draining;
        }
        if (shouldDrain) {
            drain();
        }
    }

    /**
     * Idempotently cancels the active subscription, drops buffered items, suppresses future signals, and notifies
     * the disposal callback outside locks.
     */
    private void onCancel() {
        synchronized (lock) {
            if (cancelled || terminated) {
                return;
            }
            cancelled = true;
            buffer.clear();
            subscriber = null;
        }
        releaseOwner(false);
    }

    /**
     * Serializes all subscriber callbacks and item decoding outside locks using a single-owner drain loop.
     */
    private void drain() {
        synchronized (lock) {
            if (draining) {
                return;
            }
            draining = true;
        }
        try {
            while (true) {
                Flow.Subscriber<? super T> target;
                boolean deliverSubscribe = false;
                HubValue nextRaw = null;
                Throwable errorToSignal = null;
                boolean terminateNow = false;

                synchronized (lock) {
                    target = subscriber;
                    if (target == null) {
                        draining = false;
                        return;
                    }
                    if (!onSubscribeDelivered) {
                        onSubscribeDelivered = true;
                        deliverSubscribe = true;
                    } else if (cancelled || terminated) {
                        buffer.clear();
                        subscriber = null;
                        draining = false;
                        return;
                    } else if (immediateError != null) {
                        errorToSignal = immediateError;
                        buffer.clear();
                        terminated = true;
                        subscriber = null;
                        terminateNow = true;
                    } else if (demand > 0L && !buffer.isEmpty()) {
                        nextRaw = buffer.pollFirst();
                    } else if (buffer.isEmpty() && (terminalError != null || completed)) {
                        errorToSignal = terminalError;
                        terminated = true;
                        subscriber = null;
                        terminateNow = true;
                    } else {
                        draining = false;
                        return;
                    }
                }

                if (deliverSubscribe) {
                    try {
                        target.onSubscribe(new UploadSubscription());
                    } catch (VirtualMachineError vme) {
                        throw vme;
                    } catch (Throwable ignored) {
                        cancelBrokenSubscriber();
                        return;
                    }
                    continue;
                }

                if (nextRaw != null) {
                    T decoded;
                    try {
                        decoded = codec.decode(nextRaw);
                    } catch (VirtualMachineError vme) {
                        throw vme;
                    } catch (Throwable ignored) {
                        decoded = null;
                    }
                    // Application decoding can reenter the subscription or race a parent abort.
                    // Claim delivery only after decoding, while holding the same lock as cancellation.
                    synchronized (lock) {
                        if (cancelled || terminated || immediateError != null) {
                            continue;
                        }
                        if (decoded == null) {
                            terminated = true;
                            buffer.clear();
                            subscriber = null;
                        } else if (demand != Long.MAX_VALUE) {
                            demand--;
                        }
                    }
                    if (decoded == null) {
                        HubFailure bindingError = failureFactory.create(
                                HubFailure.Code.BINDING, "Invalid upload stream item.");
                        signalTerminal(target, bindingError);
                        return;
                    }
                    try {
                        target.onNext(decoded);
                    } catch (VirtualMachineError vme) {
                        throw vme;
                    } catch (Throwable ignored) {
                        cancelBrokenSubscriber();
                        return;
                    }
                    continue;
                }

                if (terminateNow) {
                    signalTerminal(target, errorToSignal);
                    return;
                }
            }
        } catch (VirtualMachineError vme) {
            synchronized (lock) {
                draining = false;
            }
            throw vme;
        }
    }

    /**
     * Delivers the accepted subscriber's terminal signal outside the lock and releases the upload.
     *
     * @param target subscriber whose terminal outcome was claimed
     * @param error terminal failure, or null for normal completion
     */
    private void signalTerminal(Flow.Subscriber<? super T> target, Throwable error) {
        try {
            if (error == null) {
                target.onComplete();
            } else {
                target.onError(error);
            }
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (Throwable ignored) {
            cancelBrokenSubscriber();
            return;
        }
        synchronized (lock) {
            draining = false;
        }
        releaseOwner(false);
    }

    /**
     * Cancels a subscriber that threw from a Flow callback, clearing queued data and suppressing further calls.
     */
    private void cancelBrokenSubscriber() {
        synchronized (lock) {
            cancelled = true;
            terminated = true;
            buffer.clear();
            subscriber = null;
            draining = false;
        }
        releaseOwner(true);
    }

    /**
     * Delivers a no-op subscription followed by an error to a rejected subscriber outside locks.
     *
     * @param target rejected subscriber
     * @param error rejection error
     */
    private static <T> void deliverImmediateError(Flow.Subscriber<? super T> target, Throwable error) {
        try {
            target.onSubscribe(NO_OP_SUBSCRIPTION);
            target.onError(error);
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (Throwable ignored) {
            // A rejected subscriber cannot affect the active upload.
        }
    }

    /**
     * Detaches both callbacks together before notifying the owner outside the lock.
     *
     * @param subscriberFailed whether the active subscriber threw from a signal
     */
    private void releaseOwner(boolean subscriberFailed) {
        Runnable failure;
        Runnable disposal;
        synchronized (lock) {
            failure = subscriberFailed ? onSubscriberFailure : null;
            disposal = onDispose;
            onSubscriberFailure = null;
            onDispose = null;
        }
        notifyOwner(failure);
        notifyOwner(disposal);
    }

    /**
     * Isolates owner hook failures so disposal can still run.
     *
     * @param callback optional owner notification
     */
    private static void notifyOwner(Runnable callback) {
        if (callback != null) {
            try {
                callback.run();
            } catch (VirtualMachineError vme) {
                throw vme;
            } catch (Throwable ignored) {
                // The owner is already detached.
            }
        }
    }

    /** Active subscription delegating demand and cancellation to the enclosing publisher. */
    private final class UploadSubscription implements Flow.Subscription {

        /** Creates a subscription bound to the enclosing upload publisher. */
        private UploadSubscription() {}

        /**
         * Requests {@code n} items from the upload publisher.
         *
         * @param n requested item count
         */
        @Override
        public void request(long n) {
            onRequest(n);
        }

        /**
         * Cancels this subscription and drops any buffered upload items.
         */
        @Override
        public void cancel() {
            onCancel();
        }
    }

    /** Inert subscription delivered to rejected duplicate or post-disposal subscribers. */
    private static final class NoOpSubscription implements Flow.Subscription {

        /** Creates the singleton inert subscription. */
        private NoOpSubscription() {}

        /**
         * Ignores demand on a rejected subscription.
         *
         * @param n requested item count
         */
        @Override
        public void request(long n) {}

        /** Ignores cancellation on a rejected subscription. */
        @Override
        public void cancel() {}
    }
}
