package io.github.izuloom.korda.signalr.internal.runtime.session;

import io.github.izuloom.korda.signalr.HubValue;
import io.github.izuloom.korda.signalr.internal.binding.BoundInvocation;
import io.github.izuloom.korda.signalr.internal.wire.frame.BodyCodec;
import io.github.izuloom.korda.signalr.internal.wire.frame.FramedPayload;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireEncodeResult;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireEncoder;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireMessage;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireValue;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import java.util.concurrent.RejectedExecutionException;

/**
 * Strict single-in-flight JDK 27 {@link Flow.Subscriber} bridging a server-to-client {@code HubStream}
 * publisher to a {@link HubSession}.
 *
 * <p>Enforces credit reservation prior to every {@code request(1)}, rejects pre-subscription, null,
 * unsolicited, and concurrent emissions, cancels duplicate and post-retirement subscriptions, and
 * preserves strict ordering when a synchronous {@code onNext} is followed immediately by a terminal signal.
 *
 * @param <T> stream item type produced by the hub handler
 */
final class ServerStreamSubscriber<T> implements Flow.Subscriber<T> {

    /**
     * Callbacks connecting this subscriber to its owning {@link HubSession} without exposing session locks.
     */
    interface Sink {

        /**
         * Requests reservation of one outbound ordinary frame slot and maximum frame byte budget before
         * issuing {@code subscription.request(1)}.
         *
         * @param ownerId owning invocation identifier
         */
        void requestStreamCredit(long ownerId);

        /**
         * Submits one encoded outbound {@code StreamItem} payload in strict emission order, shrinking the
         * previously reserved credit to the actual framed byte length.
         *
         * @param ownerId owning invocation identifier
         * @param payload immutable framed {@code StreamItem} payload
         * @param onAdmitted callback invoked once the item is ordered into the outbound queue
         */
        void submitStreamItem(long ownerId, FramedPayload payload, Runnable onAdmitted);

        /**
         * Signals normal stream completion behind all previously submitted items.
         *
         * @param ownerId owning invocation identifier
         */
        void completeStream(long ownerId);

        /**
         * Signals stream failure behind all previously submitted items with a sanitized wire error string.
         *
         * @param ownerId owning invocation identifier
         * @param wireError sanitized wire error string
         */
        void failStream(long ownerId, String wireError);
    }

    private final long ownerId;
    private final String wireInvocationId;
    private final BoundInvocation.BoundStream<T> boundStream;
    private final BodyCodec bodyCodec;
    private final Executor applicationExecutor;
    private final Sink sink;

    private final Object lock = new Object();
    private Flow.Subscription subscription;
    private boolean cancelled;
    private boolean terminalDelivered;
    private boolean creditGranted;
    private boolean requestRunning;
    private boolean itemRequested;
    private boolean handoffInFlight;
    private boolean activeSignal;
    private boolean pendingComplete;
    private String pendingError;

    /**
     * Creates a server stream subscriber bound to one streaming invocation owner.
     *
     * @param ownerId internal monotonic invocation owner identifier
     * @param wireInvocationId non-empty wire invocation identifier for outbound {@code StreamItem}s
     * @param boundStream bound stream descriptor carrying the item codec
     * @param bodyCodec negotiated wire body codec
     * @param applicationExecutor borrowed executor for issuing {@code request(1)} and {@code cancel()}
     * @param sink session callback sink
     */
    ServerStreamSubscriber(
            long ownerId,
            String wireInvocationId,
            BoundInvocation.BoundStream<T> boundStream,
            BodyCodec bodyCodec,
            Executor applicationExecutor,
            Sink sink) {
        this.ownerId = ownerId;
        this.wireInvocationId = Objects.requireNonNull(wireInvocationId, "wireInvocationId");
        this.boundStream = Objects.requireNonNull(boundStream, "boundStream");
        this.bodyCodec = Objects.requireNonNull(bodyCodec, "bodyCodec");
        this.applicationExecutor = Objects.requireNonNull(applicationExecutor, "applicationExecutor");
        this.sink = Objects.requireNonNull(sink, "sink");
    }

    /**
     * Accepts the first subscription while live, cancels duplicate or post-retirement subscriptions,
     * and requests outbound credit before demanding the first item.
     *
     * @param sub upstream subscription
     */
    @Override
    public void onSubscribe(Flow.Subscription sub) {
        if (sub == null) {
            failForViolation();
            return;
        }
        boolean cancelNew = false;
        boolean requestCreditNow = false;
        synchronized (lock) {
            if (cancelled || terminalDelivered || subscription != null) {
                cancelNew = true;
            } else {
                subscription = sub;
                requestCreditNow = true;
            }
        }
        if (cancelNew) {
            cancelQuietly(sub);
            return;
        }
        if (requestCreditNow) {
            sink.requestStreamCredit(ownerId);
        }
    }

    /**
     * Validates emission discipline (subscribed, non-null, demanded, non-concurrent), encodes the item
     * outside locks, and hands it to the session while holding the 1-in-flight handoff gate.
     *
     * @param item emitted stream element
     */
    @Override
    public void onNext(T item) {
        Flow.Subscription subToCancel = null;
        boolean protocolViolation = false;
        synchronized (lock) {
            if (cancelled || terminalDelivered) {
                return;
            }
            if (subscription == null || !itemRequested || handoffInFlight || activeSignal || item == null) {
                subToCancel = subscription;
                subscription = null;
                cancelled = true;
                terminalDelivered = true;
                protocolViolation = true;
            } else {
                activeSignal = true;
                itemRequested = false;
                handoffInFlight = true;
            }
        }
        if (protocolViolation) {
            cancelQuietly(subToCancel);
            sink.failStream(ownerId, HubErrorMessages.INVOCATION_FAILED);
            return;
        }

        FramedPayload encodedPayload;
        try {
            HubValue hubValue = boundStream.encodeItem(item);
            WireMessage.StreamItem wireItem = new WireMessage.StreamItem(
                    Map.of(), wireInvocationId, WireValue.of(hubValue));
            WireEncodeResult encoded = WireEncoder.encode(bodyCodec, wireItem);
            if (encoded instanceof WireEncodeResult.Encoded ok) {
                encodedPayload = ok.payload();
            } else {
                encodedPayload = null;
            }
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (Throwable ignored) {
            encodedPayload = null;
        }

        if (encodedPayload == null) {
            Flow.Subscription activeSub;
            synchronized (lock) {
                activeSignal = false;
                handoffInFlight = false;
                cancelled = true;
                terminalDelivered = true;
                activeSub = subscription;
            }
            cancelQuietly(activeSub);
            sink.failStream(ownerId, HubErrorMessages.INVOCATION_FAILED);
            return;
        }

        synchronized (lock) {
            activeSignal = false;
            if (cancelled || terminalDelivered) {
                handoffInFlight = false;
                return;
            }
        }

        sink.submitStreamItem(ownerId, encodedPayload, this::onItemAdmitted);
    }

    /**
     * Records upstream stream error, deferring delivery behind any in-flight {@code onNext} handoff so
     * committed items are never reordered behind a terminal completion.
     *
     * @param throwable upstream failure
     */
    @Override
    public void onError(Throwable throwable) {
        String wireError = throwable == null
                ? HubErrorMessages.INVOCATION_FAILED
                : HubErrorMessages.wireErrorForThrowable(throwable);
        boolean deliverNow = false;
        synchronized (lock) {
            if (cancelled || terminalDelivered) {
                return;
            }
            if (subscription == null) {
                cancelled = true;
                terminalDelivered = true;
                deliverNow = true;
                wireError = HubErrorMessages.INVOCATION_FAILED;
            } else if (handoffInFlight) {
                pendingError = wireError;
                pendingComplete = false;
            } else {
                terminalDelivered = true;
                deliverNow = true;
            }
        }
        if (deliverNow) {
            sink.failStream(ownerId, wireError);
        }
    }

    /**
     * Records normal upstream completion, deferring delivery behind any in-flight {@code onNext} handoff.
     */
    @Override
    public void onComplete() {
        boolean deliverNow = false;
        boolean protocolError = false;
        synchronized (lock) {
            if (cancelled || terminalDelivered) {
                return;
            }
            if (subscription == null) {
                cancelled = true;
                terminalDelivered = true;
                protocolError = true;
            } else if (handoffInFlight) {
                if (pendingError == null) {
                    pendingComplete = true;
                }
            } else {
                terminalDelivered = true;
                deliverNow = true;
            }
        }
        if (protocolError) {
            sink.failStream(ownerId, HubErrorMessages.INVOCATION_FAILED);
        } else if (deliverNow) {
            sink.completeStream(ownerId);
        }
    }

    /**
     * Called by the session once outbound credit has been reserved, scheduling {@code subscription.request(1)}
     * asynchronously on {@code applicationExecutor} so recursive re-entry never occurs.
     */
    void onCreditGranted() {
        synchronized (lock) {
            if (cancelled || terminalDelivered || subscription == null
                    || handoffInFlight || itemRequested || creditGranted) {
                return;
            }
            creditGranted = true;
            if (requestRunning) {
                return;
            }
        }
        scheduleRequest();
    }

    /** Dispatches the sole pending credit to the application executor, failing the call on rejection. */
    private void scheduleRequest() {
        try {
            applicationExecutor.execute(this::requestOne);
        } catch (RejectedExecutionException rejected) {
            cancelAndFailWith(HubErrorMessages.HUB_BUSY);
        }
    }

    /**
     * Converts reserved output space into demand immediately before calling the publisher outside
     * the lock. Synchronous emission can earn another credit, which waits until this request returns.
     */
    private void requestOne() {
        Flow.Subscription sub;
        synchronized (lock) {
            if (cancelled || terminalDelivered) {
                return;
            }
            sub = subscription;
            creditGranted = false;
            requestRunning = true;
            itemRequested = true;
        }
        try {
            sub.request(1L);
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (Throwable ignored) {
            cancelAndFail();
        }
        synchronized (lock) {
            requestRunning = false;
            if (!creditGranted || cancelled || terminalDelivered) {
                return;
            }
        }
        scheduleRequest();
    }

    /**
     * Cancels the upstream subscription idempotently on cancellation, error, or session close.
     */
    void cancel() {
        Flow.Subscription sub;
        synchronized (lock) {
            if (cancelled) {
                return;
            }
            cancelled = true;
            sub = subscription;
            subscription = null;
        }
        if (sub != null) {
            try {
                applicationExecutor.execute(() -> cancelQuietly(sub));
            } catch (RejectedExecutionException rejected) {
                // Best-effort cancel off-lock when application executor is shut down or rejecting.
                cancelQuietly(sub);
            }
        }
    }

    /**
     * Completes the 1-in-flight handoff after the session has ordered the submitted {@code StreamItem},
     * flushing any deferred terminal signal or requesting renewed credit for the next element.
     */
    private void onItemAdmitted() {
        boolean finishComplete = false;
        String finishError = null;
        boolean needCredit = false;
        synchronized (lock) {
            handoffInFlight = false;
            if (cancelled || terminalDelivered) {
                return;
            }
            if (pendingError != null) {
                terminalDelivered = true;
                finishError = pendingError;
                pendingError = null;
            } else if (pendingComplete) {
                terminalDelivered = true;
                finishComplete = true;
                pendingComplete = false;
            } else if (!creditGranted && !itemRequested) {
                needCredit = true;
            }
        }
        if (finishError != null) {
            sink.failStream(ownerId, finishError);
        } else if (finishComplete) {
            sink.completeStream(ownerId);
        } else if (needCredit) {
            sink.requestStreamCredit(ownerId);
        }
    }

    /**
     * Fails the stream on a publisher contract violation before a valid subscription was installed.
     */
    private void failForViolation() {
        Flow.Subscription sub;
        synchronized (lock) {
            if (cancelled || terminalDelivered) {
                return;
            }
            cancelled = true;
            terminalDelivered = true;
            sub = subscription;
            subscription = null;
        }
        cancelQuietly(sub);
        sink.failStream(ownerId, HubErrorMessages.INVOCATION_FAILED);
    }

    /**
     * Cancels the active subscription and fails the invocation with the generic internal error message.
     */
    private void cancelAndFail() {
        cancelAndFailWith(HubErrorMessages.INVOCATION_FAILED);
    }

    /**
     * Cancels the active subscription and fails the invocation with the specified sanitized wire error.
     *
     * @param wireError sanitized wire error string
     */
    private void cancelAndFailWith(String wireError) {
        Flow.Subscription sub;
        synchronized (lock) {
            if (cancelled || terminalDelivered) {
                return;
            }
            cancelled = true;
            terminalDelivered = true;
            sub = subscription;
            subscription = null;
        }
        cancelQuietly(sub);
        sink.failStream(ownerId, wireError);
    }

    /**
     * Invokes {@link Flow.Subscription#cancel()} while isolating non-VM runtime exceptions.
     *
     * @param sub subscription to cancel, or {@code null}
     */
    private static void cancelQuietly(Flow.Subscription sub) {
        if (sub != null) {
            try {
                sub.cancel();
            } catch (VirtualMachineError vme) {
                throw vme;
            } catch (Throwable ignored) {
                // Isolate throwing subscription cancellations.
            }
        }
    }
}
