package io.github.izuloom.korda.signalr.internal.binding;

import io.github.izuloom.korda.signalr.HubCodec;
import io.github.izuloom.korda.signalr.HubFailure;
import io.github.izuloom.korda.signalr.HubValue;
import java.util.ArrayDeque;
import java.util.Objects;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;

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
    private final Runnable onDispose;
    private final AtomicBoolean disposeInvoked = new AtomicBoolean();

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
        this.streamId = ValueChecks.requireNonEmptyScalarString(streamId, "streamId");
        this.codec = Objects.requireNonNull(codec, "codec");
        if (capacity < 1) {
            throw new IllegalArgumentException("capacity must be positive");
        }
        this.capacity = capacity;
        this.failureFactory = Objects.requireNonNull(failureFactory, "failureFactory");
        this.onDispose = onDispose;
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
        notifyDisposeOnce();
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
     *
     * @param error non-null terminal abort cause
     */
    public void abort(Throwable error) {
        Objects.requireNonNull(error, "error");
        boolean shouldDrain;
        synchronized (lock) {
            if (disposed || cancelled || terminated || immediateError != null) {
                return;
            }
            buffer.clear();
            immediateError = error;
            shouldDrain = subscriber != null && !draining;
        }
        if (shouldDrain) {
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
        boolean newlyCancelled;
        synchronized (lock) {
            if (cancelled) {
                return;
            }
            cancelled = true;
            newlyCancelled = true;
            buffer.clear();
            if (!draining) {
                subscriber = null;
            }
        }
        if (newlyCancelled) {
            notifyDisposeOnce();
        }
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
                boolean completeToSignal = false;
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
                        if (demand != Long.MAX_VALUE) {
                            demand--;
                        }
                    } else if (buffer.isEmpty() && terminalError != null) {
                        errorToSignal = terminalError;
                        terminated = true;
                        subscriber = null;
                        terminateNow = true;
                    } else if (buffer.isEmpty() && completed) {
                        completeToSignal = true;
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
                        if (decoded == null) {
                            throw new IllegalArgumentException("Upload item codec returned null");
                        }
                    } catch (VirtualMachineError vme) {
                        throw vme;
                    } catch (Throwable decodeFailure) {
                        HubFailure bindingError = failureFactory.create(
                                HubFailure.Code.BINDING, "Invalid upload stream item.");
                        Flow.Subscriber<? super T> errTarget = null;
                        synchronized (lock) {
                            if (!cancelled && !terminated) {
                                terminated = true;
                                buffer.clear();
                                errTarget = subscriber;
                                subscriber = null;
                            }
                            draining = false;
                        }
                        if (errTarget != null) {
                            signalErrorSafely(errTarget, bindingError);
                            notifyDisposeOnce();
                        }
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
                    if (errorToSignal != null) {
                        signalErrorSafely(target, errorToSignal);
                    } else if (completeToSignal) {
                        try {
                            target.onComplete();
                        } catch (VirtualMachineError vme) {
                            throw vme;
                        } catch (Throwable ignored) {
                            // Isolate broken terminal callback while ensuring disposal completes.
                        }
                    }
                    notifyDisposeOnce();
                    synchronized (lock) {
                        draining = false;
                    }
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
        notifyDisposeOnce();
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
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (Throwable ignored) {
            return;
        }
        signalErrorSafely(target, error);
    }

    /**
     * Invokes {@link Flow.Subscriber#onError(Throwable)} while isolating non-VM failures.
     *
     * @param target subscriber receiving the error
     * @param error error to signal
     */
    private static <T> void signalErrorSafely(Flow.Subscriber<? super T> target, Throwable error) {
        try {
            target.onError(error);
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (Throwable ignored) {
            // Isolate broken subscriber onError callbacks.
        }
    }

    /**
     * Invokes the optional disposal callback at most once outside locks.
     */
    private void notifyDisposeOnce() {
        if (onDispose != null && disposeInvoked.compareAndSet(false, true)) {
            try {
                onDispose.run();
            } catch (VirtualMachineError vme) {
                throw vme;
            } catch (Throwable ignored) {
                // Isolate disposal listener failures.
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
