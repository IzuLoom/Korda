package io.github.izuloom.korda.signalr.internal.runtime.session;

import io.github.izuloom.korda.signalr.HubCodec;
import io.github.izuloom.korda.signalr.HubFailure;
import io.github.izuloom.korda.signalr.HubValue;
import io.github.izuloom.korda.signalr.internal.binding.BoundedUploadPublisher;
import io.github.izuloom.korda.signalr.internal.binding.FailureFactory;
import java.util.ArrayDeque;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/**
 * Per-upload stream bridge pairing an invocation-owned wire upload binding with a
 * {@link BoundedUploadPublisher}, dispatching all publisher signals and item decoding onto the
 * borrowed {@code applicationExecutor} while maintaining exact item-count and retained-byte accounting.
 */
final class UploadChannel {

    /**
     * Callbacks posted back to the owning {@link HubSession} when upload credit frees, a subscriber
     * throws, or the upload disposes.
     */
    interface Listener {

        /**
         * Notifies the session that one upload item was dequeued for decoding, releasing its retained bytes
         * and freeing one slot of upload buffer capacity.
         *
         * @param channel upload channel that freed credit
         * @param freedBytes exact inbound framed byte count released
         */
        void onUploadCreditFreed(UploadChannel channel, int freedBytes);

        /**
         * Notifies the session that the accepted Flow subscriber threw from a signal callback so the
         * owning invocation fails cleanly.
         *
         * @param channel upload channel whose subscriber failed
         */
        void onUploadSubscriberFailure(UploadChannel channel);

        /**
         * Notifies the session that this upload channel has been disposed or terminated, releasing any
         * remaining retained byte charges.
         *
         * @param channel disposed upload channel
         * @param releasedBytes remaining inbound framed bytes released on disposal
         */
        void onUploadDisposed(UploadChannel channel, int releasedBytes);

        /**
         * Notifies the session that the application executor rejected upload delivery work.
         *
         * @param channel affected upload channel
         */
        void onUploadExecutorRejected(UploadChannel channel);
    }

    /** Internal queued signal delivered sequentially to the attached {@link BoundedUploadPublisher}. */
    private sealed interface Action permits Action.Offer, Action.Complete, Action.Fail, Action.Abort {

        /**
         * Enqueue one raw item into the upload publisher.
         *
         * @param rawItem decoded raw wire value
         * @param frameBytes exact inbound framed byte charge
         */
        record Offer(HubValue rawItem, int frameBytes) implements Action {}

        /** Deliver normal end-of-stream behind prior queued items. */
        enum Complete implements Action {
            /** Singleton normal completion action. */
            INSTANCE
        }

        /**
         * Deliver a stream error behind prior queued items.
         *
         * @param error sanitized stream failure
         */
        record Fail(Throwable error) implements Action {}

        /**
         * Immediately drop buffered items and abort the upload publisher.
         *
         * @param error sanitized abort cause
         */
        record Abort(Throwable error) implements Action {}
    }

    private final long parentOwnerId;
    private final String streamId;
    private final int capacity;
    private final FailureFactory failureFactory;
    private final Executor applicationExecutor;
    private final Listener listener;

    private final Object lock = new Object();
    private final ArrayDeque<Action> pendingActions = new ArrayDeque<>();
    private final ArrayDeque<Integer> bufferedItemSizes = new ArrayDeque<>();
    private BoundedUploadPublisher<?> publisher;
    private int pendingItems;
    private boolean wireBound = true;
    private boolean endReceived;
    private boolean closed;
    private boolean pumping;
    private boolean disposedNotified;

    /**
     * Creates a provisional upload channel owned by {@code parentOwnerId} for {@code streamId}.
     *
     * @param parentOwnerId internal monotonic owner ID of the parent invocation
     * @param streamId non-empty client upload stream identifier
     * @param capacity maximum buffered undelivered items ({@code streamBufferCapacity})
     * @param failureFactory root-owned server failure factory
     * @param applicationExecutor borrowed executor running publisher signals and item decoding
     * @param listener session callback listener
     */
    UploadChannel(
            long parentOwnerId,
            String streamId,
            int capacity,
            FailureFactory failureFactory,
            Executor applicationExecutor,
            Listener listener) {
        this.parentOwnerId = parentOwnerId;
        this.streamId = Objects.requireNonNull(streamId, "streamId");
        this.capacity = capacity;
        this.failureFactory = Objects.requireNonNull(failureFactory, "failureFactory");
        this.applicationExecutor = Objects.requireNonNull(applicationExecutor, "applicationExecutor");
        this.listener = Objects.requireNonNull(listener, "listener");
    }

    /**
     * Returns the internal owner identifier of the invocation that reserved this upload stream.
     *
     * @return parent invocation owner ID
     */
    long parentOwnerId() {
        return parentOwnerId;
    }

    /**
     * Returns the exact wire stream identifier bound to this upload channel.
     *
     * @return client stream ID
     */
    String streamId() {
        return streamId;
    }

    /**
     * Returns whether this upload channel is still bound to the session's active wire upload table.
     *
     * @return {@code true} while still accepting wire items
     */
    boolean isWireBound() {
        synchronized (lock) {
            return wireBound;
        }
    }

    /**
     * Marks this upload channel as unbound from the session's wire upload table.
     */
    void markWireUnbound() {
        synchronized (lock) {
            wireBound = false;
        }
    }

    /**
     * Returns whether this upload channel has space for at least one more buffered item.
     *
     * @return {@code true} if accepting another item without pausing intake
     */
    boolean hasCapacity() {
        synchronized (lock) {
            return !closed && !endReceived && pendingItems < capacity;
        }
    }

    /**
     * Returns whether this upload channel has been closed or disposed.
     *
     * @return {@code true} if closed
     */
    boolean isClosed() {
        synchronized (lock) {
            return closed;
        }
    }

    /**
     * Creates a provisionally gated {@link BoundedUploadPublisher} wired with byte-credit accounting,
     * {@code onDispose}, and {@code onSubscriberFailure} hooks for use during {@code Arguments.decode}.
     *
     * @param <T> decoded stream element type
     * @param codec user-supplied element codec
     * @return newly created provisionally gated publisher
     */
    <T> BoundedUploadPublisher<T> createProvisionalPublisher(HubCodec<T> codec) {
        Objects.requireNonNull(codec, "codec");
        HubCodec<T> accountingCodec = new AccountingCodec<>(codec);
        return new BoundedUploadPublisher<>(
                streamId,
                accountingCodec,
                capacity,
                failureFactory,
                true,
                this::onPublisherDisposed,
                this::onPublisherSubscriberFailed);
    }

    /**
     * Attaches the activated {@link BoundedUploadPublisher} after post-binding handler admission and
     * starts draining any provisionally buffered upload items onto {@code applicationExecutor}.
     *
     * @param boundPublisher activated publisher produced during argument binding
     */
    void attachPublisher(BoundedUploadPublisher<?> boundPublisher) {
        Objects.requireNonNull(boundPublisher, "boundPublisher");
        boolean shouldSchedule = false;
        boolean disposeNow = false;
        synchronized (lock) {
            if (closed) {
                disposeNow = true;
            } else {
                this.publisher = boundPublisher;
                if (!pendingActions.isEmpty() && !pumping) {
                    pumping = true;
                    shouldSchedule = true;
                }
            }
        }
        if (disposeNow) {
            boundPublisher.disposeProvisional();
        } else if (shouldSchedule) {
            schedulePump();
        }
    }

    /**
     * Enqueues a raw upload item if buffer capacity permits, scheduling asynchronous delivery on
     * {@code applicationExecutor} when an activated publisher is attached.
     *
     * @param rawItem non-null raw wire payload value
     * @param frameBytes exact inbound framed byte size charged for this item
     * @return {@code true} if accepted, {@code false} if full or already terminated
     */
    boolean offerItem(HubValue rawItem, int frameBytes) {
        Objects.requireNonNull(rawItem, "rawItem");
        boolean shouldSchedule = false;
        synchronized (lock) {
            if (closed || endReceived || pendingItems >= capacity) {
                return false;
            }
            pendingItems++;
            bufferedItemSizes.addLast(frameBytes);
            pendingActions.addLast(new Action.Offer(rawItem, frameBytes));
            if (publisher != null && !pumping) {
                pumping = true;
                shouldSchedule = true;
            }
        }
        if (shouldSchedule) {
            schedulePump();
        }
        return true;
    }

    /**
     * Enqueues normal end-of-stream behind all previously accepted upload items.
     */
    void complete() {
        boolean shouldSchedule = false;
        synchronized (lock) {
            if (closed || endReceived) {
                return;
            }
            endReceived = true;
            wireBound = false;
            pendingActions.addLast(Action.Complete.INSTANCE);
            if (publisher != null && !pumping) {
                pumping = true;
                shouldSchedule = true;
            }
        }
        if (shouldSchedule) {
            schedulePump();
        }
    }

    /**
     * Enqueues a terminal stream error behind all previously accepted upload items.
     *
     * @param error sanitized stream failure
     */
    void fail(Throwable error) {
        Objects.requireNonNull(error, "error");
        boolean shouldSchedule = false;
        synchronized (lock) {
            if (closed || endReceived) {
                return;
            }
            endReceived = true;
            wireBound = false;
            pendingActions.addLast(new Action.Fail(error));
            if (publisher != null && !pumping) {
                pumping = true;
                shouldSchedule = true;
            }
        }
        if (shouldSchedule) {
            schedulePump();
        }
    }

    /**
     * Immediately drops buffered items and aborts the upload channel, returning any unreleased
     * retained byte charges if no publisher was attached yet.
     *
     * @param error sanitized abort cause
     */
    void abort(Throwable error) {
        Objects.requireNonNull(error, "error");
        boolean shouldSchedule = false;
        int releasedNow = 0;
        boolean notifyDisposed = false;
        synchronized (lock) {
            if (closed) {
                return;
            }
            closed = true;
            endReceived = true;
            wireBound = false;
            if (publisher == null) {
                releasedNow = clearRemainingBytesLocked();
                pendingActions.clear();
                if (!disposedNotified) {
                    disposedNotified = true;
                    notifyDisposed = true;
                }
            } else {
                releasedNow = clearRemainingBytesLocked();
                pendingActions.clear();
                pendingActions.addLast(new Action.Abort(error));
                if (!pumping) {
                    pumping = true;
                    shouldSchedule = true;
                }
            }
        }
        if (notifyDisposed) {
            listener.onUploadDisposed(this, releasedNow);
        } else if (releasedNow > 0) {
            listener.onUploadCreditFreed(this, releasedNow);
        }
        if (shouldSchedule) {
            schedulePump();
        }
    }

    /**
     * Disposes a provisional upload before handler execution, returning all retained byte charges.
     *
     * @return total retained inbound bytes released
     */
    int disposeProvisional() {
        BoundedUploadPublisher<?> pub;
        int released;
        synchronized (lock) {
            closed = true;
            endReceived = true;
            wireBound = false;
            disposedNotified = true;
            pendingActions.clear();
            released = clearRemainingBytesLocked();
            pub = publisher;
            publisher = null;
        }
        if (pub != null) {
            pub.disposeProvisional();
        }
        return released;
    }

    /**
     * Schedules the single-drainer upload pump onto {@code applicationExecutor}.
     */
    private void schedulePump() {
        try {
            applicationExecutor.execute(this::drainPump);
        } catch (RejectedExecutionException rejected) {
            int released;
            boolean notify;
            synchronized (lock) {
                pumping = false;
                closed = true;
                wireBound = false;
                pendingActions.clear();
                released = clearRemainingBytesLocked();
                notify = !disposedNotified;
                disposedNotified = true;
            }
            if (notify) {
                listener.onUploadDisposed(this, released);
            }
            listener.onUploadExecutorRejected(this);
        }
    }

    /**
     * Drains queued upload actions into the attached {@link BoundedUploadPublisher} on an application
     * worker thread outside all locks.
     */
    private void drainPump() {
        while (true) {
            Action action;
            BoundedUploadPublisher<?> pub;
            synchronized (lock) {
                action = pendingActions.pollFirst();
                pub = publisher;
                if (action == null || pub == null) {
                    pumping = false;
                    return;
                }
            }

            switch (action) {
                case Action.Offer offer -> {
                    boolean accepted = pub.offer(offer.rawItem());
                    if (!accepted) {
                        // Publisher already cancelled or terminated; drop any remaining unconsumed byte charge.
                        int freed = 0;
                        synchronized (lock) {
                            Integer size = bufferedItemSizes.pollFirst();
                            if (size != null) {
                                freed = size;
                                if (pendingItems > 0) {
                                    pendingItems--;
                                }
                            }
                        }
                        if (freed > 0) {
                            listener.onUploadCreditFreed(this, freed);
                        }
                    }
                }
                case Action.Complete _ -> pub.complete();
                case Action.Fail fail -> pub.fail(fail.error());
                case Action.Abort abort -> pub.abort(abort.error());
            }
        }
    }

    /**
     * Invoked by {@link BoundedUploadPublisher} when the accepted subscriber throws from a Flow signal.
     */
    private void onPublisherSubscriberFailed() {
        listener.onUploadSubscriberFailure(this);
    }

    /**
     * Invoked by {@link BoundedUploadPublisher} once the upload subscription cancels, terminates, or disposes.
     */
    private void onPublisherDisposed() {
        int released;
        boolean shouldNotify;
        synchronized (lock) {
            closed = true;
            wireBound = false;
            pendingActions.clear();
            released = clearRemainingBytesLocked();
            shouldNotify = !disposedNotified;
            disposedNotified = true;
        }
        if (shouldNotify) {
            listener.onUploadDisposed(this, released);
        }
    }

    /**
     * Releases one dequeued item's byte charge and credit when {@link AccountingCodec} begins decoding it.
     */
    private void onItemDequeuedForDecode() {
        int freed = 0;
        synchronized (lock) {
            Integer size = bufferedItemSizes.pollFirst();
            if (size != null) {
                freed = size;
            }
            if (pendingItems > 0) {
                pendingItems--;
            }
        }
        listener.onUploadCreditFreed(this, freed);
    }

    /**
     * Sums and clears all remaining buffered item byte charges while holding {@link #lock}.
     *
     * @return sum of cleared byte charges
     */
    private int clearRemainingBytesLocked() {
        int sum = 0;
        while (!bufferedItemSizes.isEmpty()) {
            sum += bufferedItemSizes.pollFirst();
        }
        pendingItems = 0;
        return sum;
    }

    /**
     * Wrapping {@link HubCodec} notifying {@link UploadChannel} whenever {@link BoundedUploadPublisher}
     * dequeues an item from its buffer for decoding.
     *
     * @param <T> decoded element type
     */
    private final class AccountingCodec<T> implements HubCodec<T> {

        private final HubCodec<T> delegate;

        /**
         * Wraps {@code delegate} to report dequeued upload items.
         *
         * @param delegate user-supplied element codec
         */
        private AccountingCodec(HubCodec<T> delegate) {
            this.delegate = delegate;
        }

        /**
         * Releases the dequeued item's buffer credit and delegates decoding to the underlying codec.
         *
         * @param value raw wire item
         * @return decoded element
         */
        @Override
        public T decode(HubValue value) {
            onItemDequeuedForDecode();
            return delegate.decode(value);
        }

        /**
         * Delegates encoding unchanged.
         *
         * @param value element to encode
         * @return encoded wire value
         */
        @Override
        public HubValue encode(T value) {
            return delegate.encode(value);
        }
    }
}
