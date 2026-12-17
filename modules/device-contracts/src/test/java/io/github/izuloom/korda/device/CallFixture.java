package io.github.izuloom.korda.device;

import io.github.izuloom.korda.device.internal.ControlRules;
import io.github.izuloom.korda.device.internal.FieldLimits;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Pure-JDK test fixture implementing {@link DeviceClient} and {@link CallHandle} for verifying
 * bidirectional waiter correlation ({@code DEV-P03}), progress backpressure coalescing, independent
 * cancellation and timeout isolation ({@code DEV-D04}).
 */
public final class CallFixture implements DeviceClient {
    private final String direction;
    private final String connectionId;
    private final long epoch;
    private final Map<WaiterKey, ActiveCall<?>> waiters = new ConcurrentHashMap<>();
    private final AtomicInteger permitCounter = new AtomicInteger(0);
    private final AtomicInteger cancelSentCount = new AtomicInteger(0);

    /**
     * Creates a bidirectional call fixture bound to one connection, epoch and direction.
     *
     * @param connectionId connection identifier
     * @param epoch positive fencing epoch
     * @param direction {@code "up"} or {@code "down"}
     */
    public CallFixture(String connectionId, long epoch, String direction) {
        this.connectionId = FieldLimits.requirePlainId(connectionId, "connectionId");
        this.epoch = FieldLimits.requirePositiveLong(epoch, "epoch");
        this.direction = FieldLimits.requirePlainId(direction, "direction");
    }

    /**
     * Returns the current number of active waiter permits held on this fixture.
     *
     * @return live permit count (must return to {@code 0} at quiescence)
     */
    public int activePermits() {
        return permitCounter.get();
    }

    /**
     * Returns the total number of explicit authorized Cancel attempts issued on this fixture.
     *
     * @return cancel transmission count
     */
    public int cancelSentCount() {
        return cancelSentCount.get();
    }

    /**
     * Initiates a typed asynchronous call, validating arguments before consuming a waiter permit.
     *
     * @param <I> input domain type
     * @param <O> output domain type
     * @param target resolved target endpoint
     * @param method method definition
     * @param input domain input value
     * @param options call options
     * @return non-null call handle
     */
    @Override
    public <I, O> CallHandle<O> call(Endpoint target, Method<I, O> method, I input, CallOptions options) {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(method, "method");
        Objects.requireNonNull(input, "input");
        Objects.requireNonNull(options, "options");
        // Encode synchronously before consuming permits so invalid inputs consume zero permits.
        byte[] encoded = method.inputCodec().encode(input);
        FieldLimits.validateJsonObjectBytes(encoded, FieldLimits.MAX_PAYLOAD_BYTES, "input");
        WaiterKey key = new WaiterKey(connectionId, epoch, direction, options.requestId());
        ActiveCall<O> call = new ActiveCall<>(this, key, method, options);
        if (waiters.putIfAbsent(key, call) != null) {
            throw new IllegalStateException("Duplicate live requestId on connection");
        }
        permitCounter.incrementAndGet();
        return call;
    }

    /**
     * Delivers a wire response payload to the exact waiter matching
     * {@code (connId, respEpoch, respDirection, requestId)}. Stale or mismatched replies are
     * ignored without affecting other waiters.
     *
     * @param connId response connection ID
     * @param respEpoch response fencing epoch
     * @param respDirection response direction
     * @param requestId response request ID
     * @param payload UTF-8 JSON output bytes
     * @return {@code true} if an active waiter was resolved
     */
    public boolean deliverResult(
            String connId, long respEpoch, String respDirection, String requestId, byte[] payload) {
        WaiterKey key = new WaiterKey(connId, respEpoch, respDirection, requestId);
        ActiveCall<?> active = waiters.get(key);
        if (active == null) {
            return false;
        }
        return active.completeFromBytes(payload);
    }

    /**
     * Offers a progress notice to the exact active waiter.
     *
     * @param requestId request ID on this fixture's connection, epoch and direction
     * @param progress progress notice
     * @return {@code true} if queued immediately, {@code false} if coalesced or closed
     */
    public boolean deliverProgress(String requestId, Progress progress) {
        WaiterKey key = new WaiterKey(connectionId, epoch, direction, requestId);
        ActiveCall<?> active = waiters.get(key);
        return active != null && active.offerProgress(progress);
    }

    /**
     * Triggers a local deadline timeout on an active waiter without emitting any cancellation.
     *
     * @param requestId request ID to time out
     * @return {@code true} if the waiter timed out
     */
    public boolean expireWaiter(String requestId) {
        WaiterKey key = new WaiterKey(connectionId, epoch, direction, requestId);
        ActiveCall<?> active = waiters.get(key);
        if (active == null) {
            return false;
        }
        return active.failWith(new DeviceException(new Problem(
                "DEADLINE_EXCEEDED", "Local waiter deadline exceeded", false, 0L, active.options.traceId())));
    }

    /**
     * Removes a waiter by identity comparison and decrements the permit counter at most once.
     *
     * @param key composite waiter key
     * @param owner exact waiter instance
     */
    private void releaseWaiter(WaiterKey key, ActiveCall<?> owner) {
        if (waiters.remove(key, owner)) {
            permitCounter.decrementAndGet();
        }
    }

    /**
     * Composite waiter key {@code (connectionId, epoch, direction, requestId)}.
     */
    private static final class WaiterKey {
        final String connectionId;
        final long epoch;
        final String direction;
        final String requestId;

        /**
         * Creates a waiter key.
         *
         * @param connectionId connection identifier
         * @param epoch fencing epoch
         * @param direction call direction
         * @param requestId attempt request ID
         */
        WaiterKey(String connectionId, long epoch, String direction, String requestId) {
            this.connectionId = connectionId;
            this.epoch = epoch;
            this.direction = direction;
            this.requestId = requestId;
        }

        /**
         * Compares all four correlation fields.
         *
         * @param o candidate object
         * @return {@code true} if all four fields match
         */
        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof WaiterKey that)) {
                return false;
            }
            return epoch == that.epoch
                    && connectionId.equals(that.connectionId)
                    && direction.equals(that.direction)
                    && requestId.equals(that.requestId);
        }

        /**
         * Computes a hash code from all four correlation fields.
         *
         * @return hash code
         */
        @Override
        public int hashCode() {
            return Objects.hash(connectionId, epoch, direction, requestId);
        }
    }

    /**
     * Single active call handle backed by a coalescing progress channel and one-shot cancellation.
     *
     * @param <O> decoded output type
     */
    private static final class ActiveCall<O> implements CallHandle<O> {
        private final CallFixture owner;
        private final WaiterKey key;
        private final Method<?, O> method;
        private final CallOptions options;
        private final CompletableFuture<O> resultFuture = new CompletableFuture<>();
        private final ControlRules.CoalescingProgressChannel progressChannel;
        private final Object cancelLock = new Object();
        private CompletionStage<CancelAck> sharedCancel;

        /**
         * Creates an active call handle.
         *
         * @param owner owning fixture
         * @param key correlation waiter key
         * @param method method definition
         * @param options invocation options
         */
        ActiveCall(CallFixture owner, WaiterKey key, Method<?, O> method, CallOptions options) {
            this.owner = owner;
            this.key = key;
            this.method = method;
            this.options = options;
            this.progressChannel = ControlRules.newProgressChannel(method.progress(), null);
        }

        /**
         * Decodes raw output bytes and completes the waiter once, releasing its permit.
         *
         * @param payload UTF-8 JSON output bytes
         * @return {@code true} if this call completed the waiter
         */
        boolean completeFromBytes(byte[] payload) {
            O decoded = method.outputCodec().decode(payload.clone());
            boolean won = resultFuture.complete(decoded);
            if (won) {
                owner.releaseWaiter(key, this);
                progressChannel.complete();
            }
            return won;
        }

        /**
         * Fails the waiter with {@code ex}, releasing its permit once.
         *
         * @param ex operational failure
         * @return {@code true} if this call settled the waiter
         */
        boolean failWith(DeviceException ex) {
            boolean won = resultFuture.completeExceptionally(ex);
            if (won) {
                owner.releaseWaiter(key, this);
                progressChannel.complete();
            }
            return won;
        }

        /**
         * Offers a progress notice to the coalescing progress channel.
         *
         * @param progress progress notice
         * @return {@code true} if queued immediately, {@code false} if coalesced or closed
         */
        boolean offerProgress(Progress progress) {
            return progressChannel.offer(progress);
        }

        /**
         * Returns a defensive minimal stage so cancelling a derived future never cancels the call.
         *
         * @return terminal result stage
         */
        @Override
        public CompletionStage<O> result() {
            return resultFuture.minimalCompletionStage();
        }

        /**
         * Returns the coalescing progress publisher.
         *
         * @return progress publisher
         */
        @Override
        public Flow.Publisher<Progress> progress() {
            return progressChannel;
        }

        /**
         * Issues at most one authorized cancellation attempt and shares its stage across repeated
         * calls.
         *
         * @param reason safe cancellation reason identifier
         * @return stage resolving to {@link CancelAck} or failing with {@code UNSUPPORTED}
         */
        @Override
        public CompletionStage<CancelAck> cancel(String reason) {
            FieldLimits.requirePlainId(reason, "reason");
            if (!method.cancellable()) {
                return CompletableFuture.failedFuture(new DeviceException(new Problem(
                        "UNSUPPORTED", "Capability does not support cancellation", false, 0L, options.traceId())));
            }
            synchronized (cancelLock) {
                if (sharedCancel != null) {
                    return sharedCancel;
                }
                CancelState state = resultFuture.isDone() ? CancelState.FINISHED : CancelState.REGISTERED;
                owner.cancelSentCount.incrementAndGet();
                sharedCancel = CompletableFuture.completedStage(new CancelAck(options.requestId(), state));
                return sharedCancel;
            }
        }
    }
}
