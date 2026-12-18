package io.github.izuloom.korda.mcp.device.internal;

import io.github.izuloom.korda.device.CancelAck;
import io.github.izuloom.korda.device.CancelState;
import io.github.izuloom.korda.mcp.CancelStatus;
import io.github.izuloom.korda.mcp.Progress;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Paired-hop progress and cancellation projection observer for {@code mcp-device} (MD06, MD11, MD12).
 *
 * <p>Requires inbound DEV-C01 progress samples to carry exact {@code streamId == expectedDeviceRequestId},
 * drops mismatched streams, malformed payloads, stale or duplicate sequence numbers, retains only
 * the single newest increasing sample under zero subscriber demand, and translates DEV-C01
 * {@link CancelAck} replies strictly matching {@code expectedDeviceRequestId} into MCP
 * {@link CancelStatus} values without fabricating terminal outcomes.
 */
public final class AttemptObserver implements Flow.Publisher<Progress>, Flow.Subscriber<io.github.izuloom.korda.device.Progress> {

    private final Object lock = new Object();
    private final String expectedDeviceRequestId;
    private final Executor worker;
    private final AtomicBoolean subscribedByCaller = new AtomicBoolean();
    private final AtomicReference<Flow.Subscription> upstreamSub = new AtomicReference<>();
    private final AtomicLong highestAcceptedSeq = new AtomicLong(0L);

    private Flow.Subscriber<? super Progress> downstream;
    private long demand;
    private Progress latestPending;
    private boolean completed;
    private boolean cancelled;
    private boolean draining;

    /**
     * Creates an attempt observer pinned to the exact hop-local {@code expectedDeviceRequestId}.
     *
     * @param expectedDeviceRequestId hop-local device request ID ({@code U}) required on every progress/cancel
     * @param worker borrowed worker executor for downstream subscriber callbacks
     */
    public AttemptObserver(String expectedDeviceRequestId, Executor worker) {
        this.expectedDeviceRequestId = Objects.requireNonNull(expectedDeviceRequestId, "expectedDeviceRequestId");
        this.worker = Objects.requireNonNull(worker, "worker");
    }

    /**
     * Maps a DEV-C01 {@link CancelAck} to MCP {@link CancelStatus}, requiring exact
     * {@code requestId} agreement (MD12).
     *
     * @param expectedRequestId expected hop-local request ID ({@code U})
     * @param ack received DEV-C01 cancellation acknowledgment (may be null on error)
     * @return projected MCP {@link CancelStatus}
     */
    public static CancelStatus mapCancelAck(String expectedRequestId, CancelAck ack) {
        if (ack == null || !expectedRequestId.equals(ack.requestId())) {
            return CancelStatus.UNKNOWN;
        }
        return switch (ack.state()) {
            case REGISTERED, DELIVERED, STOPPED -> CancelStatus.REQUESTED;
            case FINISHED -> CancelStatus.ALREADY_TERMINAL;
            case UNKNOWN -> CancelStatus.UNKNOWN;
        };
    }

    /**
     * Attaches to the upstream DEV-C01 progress publisher and requests unbounded coalescable input.
     *
     * @param subscription upstream Flow subscription
     */
    @Override
    public void onSubscribe(Flow.Subscription subscription) {
        Objects.requireNonNull(subscription, "subscription");
        if (!upstreamSub.compareAndSet(null, subscription)) {
            subscription.cancel();
            return;
        }
        if (completed) {
            subscription.cancel();
            return;
        }
        subscription.request(Long.MAX_VALUE);
    }

    /**
     * Validates stream identity, decodes the bounded progress payload, drops stale or duplicate
     * sequences, and coalesces the newest sample into the single pending slot.
     *
     * @param item upstream DEV-C01 progress sample
     */
    @Override
    public void onNext(io.github.izuloom.korda.device.Progress item) {
        if (item == null || completed) {
            return;
        }
        if (!expectedDeviceRequestId.equals(item.streamId())) {
            return;
        }
        Progress decoded;
        try {
            decoded = DeviceProgressCodec.decodePayload(item.seq(), item.payload());
        } catch (IllegalArgumentException ex) {
            return;
        }
        while (true) {
            long prev = highestAcceptedSeq.get();
            if (decoded.sequence() <= prev) {
                return;
            }
            if (highestAcceptedSeq.compareAndSet(prev, decoded.sequence())) {
                break;
            }
        }
        synchronized (lock) {
            if (completed || cancelled) {
                return;
            }
            latestPending = decoded;
        }
        scheduleDrain();
    }

    /** Ignores upstream progress errors because terminal outcome belongs exclusively to result(). */
    @Override
    public void onError(Throwable throwable) {
        finish();
    }

    /** Completes downstream progress observation when upstream completes. */
    @Override
    public void onComplete() {
        finish();
    }

    /**
     * Disposes the upstream subscription and completes any downstream progress subscriber.
     */
    public void finish() {
        Flow.Subscription up = upstreamSub.getAndSet(null);
        if (up != null) {
            try {
                up.cancel();
            } catch (Throwable ignored) {
                // Best-effort upstream subscription cleanup.
            }
        }
        synchronized (lock) {
            if (completed) {
                return;
            }
            completed = true;
        }
        scheduleDrain();
    }

    /**
     * Admits one downstream MCP progress subscriber, rejecting a second subscriber with
     * {@link IllegalStateException} and nonpositive demand with {@link IllegalArgumentException}.
     *
     * @param subscriber downstream MCP progress subscriber
     */
    @Override
    public void subscribe(Flow.Subscriber<? super Progress> subscriber) {
        Objects.requireNonNull(subscriber, "subscriber");
        if (!subscribedByCaller.compareAndSet(false, true)) {
            subscriber.onSubscribe(new Flow.Subscription() {
                /** Ignores demand on rejected duplicate subscription. */
                @Override
                public void request(long n) {}

                /** Ignores cancel on rejected duplicate subscription. */
                @Override
                public void cancel() {}
            });
            subscriber.onError(new IllegalStateException("Progress publisher admits only one subscriber"));
            return;
        }
        Flow.Subscription sub = new Flow.Subscription() {
            /** Adds positive demand or terminates with {@link IllegalArgumentException}. */
            @Override
            public void request(long n) {
                if (n <= 0L) {
                    synchronized (lock) {
                        if (cancelled) {
                            return;
                        }
                        cancelled = true;
                        latestPending = null;
                    }
                    subscriber.onError(new IllegalArgumentException("Demand must be positive"));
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

            /** Cancels observation without cancelling the underlying device invocation. */
            @Override
            public void cancel() {
                synchronized (lock) {
                    cancelled = true;
                    latestPending = null;
                }
            }
        };
        synchronized (lock) {
            this.downstream = subscriber;
        }
        subscriber.onSubscribe(sub);
        scheduleDrain();
    }

    /** Schedules at most one worker drain loop. */
    private void scheduleDrain() {
        synchronized (lock) {
            if (draining || downstream == null || cancelled) {
                return;
            }
            if (latestPending == null && !completed) {
                return;
            }
            if (latestPending != null && demand <= 0L && !completed) {
                return;
            }
            draining = true;
        }
        worker.execute(this::drainLoop);
    }

    /** Delivers coalesced progress and completion sequentially on the worker pool. */
    private void drainLoop() {
        while (true) {
            Progress item = null;
            boolean done = false;
            Flow.Subscriber<? super Progress> sub;
            synchronized (lock) {
                sub = downstream;
                if (cancelled || sub == null) {
                    draining = false;
                    return;
                }
                if (latestPending != null && demand > 0L) {
                    item = latestPending;
                    latestPending = null;
                    if (demand != Long.MAX_VALUE) {
                        demand--;
                    }
                } else if (completed && (latestPending == null || demand == 0L)) {
                    latestPending = null;
                    done = true;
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
                        latestPending = null;
                        draining = false;
                    }
                    return;
                }
            }
            if (done) {
                try {
                    sub.onComplete();
                } catch (Throwable ignored) {
                    // Isolate subscriber errors on completion.
                }
                return;
            }
        }
    }
}
