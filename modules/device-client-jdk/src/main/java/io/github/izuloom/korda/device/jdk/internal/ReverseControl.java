package io.github.izuloom.korda.device.jdk.internal;

import io.github.izuloom.korda.device.CallOptions;
import io.github.izuloom.korda.device.CancelState;
import io.github.izuloom.korda.device.Cancellation;
import io.github.izuloom.korda.device.Capability;
import io.github.izuloom.korda.device.Decision;
import io.github.izuloom.korda.device.DeviceAuthenticator;
import io.github.izuloom.korda.device.DeviceAuthorizer;
import io.github.izuloom.korda.device.DeviceException;
import io.github.izuloom.korda.device.Dispatch;
import io.github.izuloom.korda.device.DispatchJournal;
import io.github.izuloom.korda.device.DispatchResult;
import io.github.izuloom.korda.device.Endpoint;
import io.github.izuloom.korda.device.InvocationContext;
import io.github.izuloom.korda.device.Lease;
import io.github.izuloom.korda.device.Manifest;
import io.github.izuloom.korda.device.Principal;
import io.github.izuloom.korda.device.Problem;
import io.github.izuloom.korda.device.Progress;
import io.github.izuloom.korda.device.ProgressSink;
import io.github.izuloom.korda.device.Reservation;
import io.github.izuloom.korda.device.Services;
import io.github.izuloom.korda.device.Verdict;
import java.time.Clock;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Worker-side reverse invocation and independent cancellation coordinator for DEV-C01
 * {@code device-client-jdk}.
 *
 * <p>Enforces that protected reverse handlers run only when an extended {@link Lease}
 * ({@code ownerNode} and {@code ownerExpiresMs}) was installed, validates grant resolution,
 * eight-field dispatch digest, local policy decision, authoritative {@link DispatchJournal#joinDelivery}
 * and conditional {@link DispatchJournal#consume}, commits {@link DispatchJournal#complete}
 * before transmitting results, and evaluates every inbound {@code Cancel} independently via
 * {@link DeviceAuthorizer#decideCancellation} returning {@link CancelState#UNKNOWN} over WSS
 * without signalling the handler when cancellation is denied.
 */
public final class ReverseControl {

    private final Endpoint localInstance;
    private final Services services;
    private final Map<Waiters.MethodKey, Capability> capabilitiesByKey;
    private final DeviceAuthenticator verifier;
    private final DeviceAuthorizer localAuthorizer;
    private final DispatchJournal journal;
    private final Executor workers;
    private final Clock clock;
    private final int maxCalls;
    private final Object quotaLock = new Object();
    private final Map<Waiters.MethodKey, Integer> activeByMethod = new HashMap<>();
    private final ConcurrentHashMap<Waiters.Key, ActiveReverse> activeCalls = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Waiters.Key, CompletedReverse> recentTerminals = new ConcurrentHashMap<>();
    private int activeTotal;

    /**
     * Creates a reverse control coordinator bound to a frozen {@link Services} manifest.
     *
     * @param manifest frozen endpoint capability manifest
     * @param services registered services instance
     * @param verifier host authenticator resolving forwarded grant references
     * @param localAuthorizer local authorizer intersecting invoke and cancel policy
     * @param journal host dispatch journal performing join, consume and complete
     * @param workers borrowed worker executor for off-transport handler execution
     * @param clock host UTC clock
     * @param maxCalls maximum simultaneous reverse calls permitted by profile
     */
    public ReverseControl(
            Manifest manifest,
            Services services,
            DeviceAuthenticator verifier,
            DeviceAuthorizer localAuthorizer,
            DispatchJournal journal,
            Executor workers,
            Clock clock,
            int maxCalls) {
        Objects.requireNonNull(manifest, "manifest");
        this.localInstance = manifest.instance();
        this.services = Objects.requireNonNull(services, "services");
        this.verifier = Objects.requireNonNull(verifier, "verifier");
        this.localAuthorizer = Objects.requireNonNull(localAuthorizer, "localAuthorizer");
        this.journal = Objects.requireNonNull(journal, "journal");
        this.workers = Objects.requireNonNull(workers, "workers");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.maxCalls = maxCalls;
        Map<Waiters.MethodKey, Capability> map = new HashMap<>();
        for (Capability cap : manifest.methods()) {
            map.put(new Waiters.MethodKey(cap.service(), cap.methodId(), cap.version()), cap);
        }
        this.capabilitiesByKey = Map.copyOf(map);
    }

    /**
     * Handles an inbound {@code Invoke} frame delivered on the active transport session.
     *
     * @param frame decoded invoke frame
     * @param leaseSupplier supplier returning the current extended {@link Lease} (or {@code null}
     *     when only minimum {@code Registered} was received)
     * @param negotiatedMaxBytes current negotiated envelope byte ceiling
     * @param writer active serialized frame writer
     */
    public void handleInvoke(
            EnvelopeCodec.InvokeFrame frame,
            Supplier<Lease> leaseSupplier,
            int negotiatedMaxBytes,
            SerialWriter writer) {
        if (!"down".equals(frame.direction())) {
            sendError(writer, frame, new Problem("PROTOCOL", "Unexpected invoke direction", false, 0L, frame.traceId()));
            return;
        }
        Lease lease = leaseSupplier.get();
        if (lease == null) {
            sendError(writer, frame, new Problem(
                    "ACCESS_DENIED", "Protected reverse handler requires extended Registered lease", false, 0L, frame.traceId()));
            return;
        }
        if (!lease.connectionId().equals(frame.connectionId()) || lease.epoch() != frame.epoch()) {
            sendError(writer, frame, new Problem("STALE_ROUTE", "Connection or epoch mismatch", true, 1_000L, frame.traceId()));
            return;
        }
        if (!localInstance.equals(frame.target())) {
            sendError(writer, frame, new Problem("ACCESS_DENIED", "Target endpoint mismatch", false, 0L, frame.traceId()));
            return;
        }
        Waiters.MethodKey mk = new Waiters.MethodKey(frame.service(), frame.methodId(), frame.version());
        Capability capability = capabilitiesByKey.get(mk);
        if (capability == null) {
            sendError(writer, frame, new Problem("UNSUPPORTED", "Method not registered", false, 0L, frame.traceId()));
            return;
        }
        long now = clock.millis();
        if (frame.deadlineMs() <= now || lease.expiresMs() <= now) {
            sendError(writer, frame, new Problem("DEADLINE_EXCEEDED", "Invocation deadline expired", false, 0L, frame.traceId()));
            return;
        }
        Waiters.Key key = new Waiters.Key(frame.connectionId(), frame.epoch(), "down", frame.requestId());
        if (!tryAcquireQuota(mk, capability)) {
            sendError(writer, frame, new Problem("BUSY", "Reverse capacity saturated", true, 1_000L, frame.traceId()));
            return;
        }
        CallOptions options = new CallOptions(
                frame.requestId(), frame.idempotencyKey(), frame.deadlineMs(), frame.traceId(), frame.grantRef());
        workers.execute(() -> authorizeAndExecute(frame, key, mk, capability, options, lease, leaseSupplier, negotiatedMaxBytes, writer));
    }

    /**
     * Handles an inbound {@code Cancel} frame for a gateway-initiated reverse invocation.
     *
     * <p>Evaluates {@link DeviceAuthorizer#decideCancellation} freshly on every request. Denials
     * never toggle the handler's {@link Cancellation} signal and return {@link CancelState#UNKNOWN}
     * over Wire v1 WebSocket.
     *
     * @param frame decoded cancel frame
     * @param currentEpochSupplier supplier of the active installed epoch
     * @param currentConnectionId active connection ID
     * @param writer active serialized frame writer
     */
    public void handleCancel(
            EnvelopeCodec.CancelFrame frame,
            LongSupplier currentEpochSupplier,
            String currentConnectionId,
            SerialWriter writer) {
        if (!"down".equals(frame.direction())) {
            return;
        }
        long currentEpoch = currentEpochSupplier.getAsLong();
        if (!Objects.equals(currentConnectionId, frame.connectionId()) || currentEpoch != frame.epoch()) {
            return;
        }
        Waiters.Key key = new Waiters.Key(frame.connectionId(), frame.epoch(), "down", frame.requestId());
        ActiveReverse active = activeCalls.get(key);
        if (active == null) {
            CompletedReverse done = recentTerminals.get(key);
            if (done == null || !done.capability.cancellable()) {
                sendCancelAck(writer, frame, CancelState.UNKNOWN);
                return;
            }
            workers.execute(() -> evaluateCancel(frame, done.dispatch, null, currentEpochSupplier, writer));
            return;
        }
        if (!active.capability.cancellable()) {
            sendCancelAck(writer, frame, CancelState.UNKNOWN);
            return;
        }
        workers.execute(() -> evaluateCancel(frame, active.dispatch, active, currentEpochSupplier, writer));
    }

    /**
     * Returns the current number of active reverse invocations on this connector.
     *
     * @return active reverse invocation count
     */
    public int activeCount() {
        synchronized (quotaLock) {
            return activeTotal;
        }
    }

    /**
     * Clears live session tracking for a terminated connection without sending physical cancels.
     *
     * @param connectionId terminated connection ID
     * @param epoch terminated lease epoch
     */
    public void clearSession(String connectionId, long epoch) {
        activeCalls.keySet().removeIf(k -> k.connectionId().equals(connectionId) && k.epoch() == epoch);
        recentTerminals.keySet().removeIf(k -> k.connectionId().equals(connectionId) && k.epoch() == epoch);
    }

    /** Runs grant resolution, local decision, joinDelivery, consume, handler and complete. */
    private void authorizeAndExecute(
            EnvelopeCodec.InvokeFrame frame,
            Waiters.Key key,
            Waiters.MethodKey mk,
            Capability capability,
            CallOptions options,
            Lease initialLease,
            Supplier<Lease> leaseSupplier,
            int negotiatedMaxBytes,
            SerialWriter writer) {
        boolean quotaHeld = true;
        try {
            Principal principal = verifier.resolve(frame.grantRef(), frame.target(), capability)
                    .toCompletableFuture()
                    .join();
            long now = clock.millis();
            if (principal == null || principal.validUntilMs() <= now) {
                sendError(writer, frame, new Problem("ACCESS_DENIED", "Grant expired or invalid", false, 0L, frame.traceId()));
                return;
            }
            String digest = EnvelopeCodec.dispatchDigest(principal.subject(), frame.target(), capability, frame.payload());
            Decision decision = localAuthorizer.decide(principal, capability, frame.target(), options, digest)
                    .toCompletableFuture()
                    .join();
            now = clock.millis();
            if (decision == null || decision.expiresMs() <= now) {
                sendError(writer, frame, new Problem("ACCESS_DENIED", "Local policy denied invocation", false, 0L, frame.traceId()));
                return;
            }
            if (decision.verdict() == Verdict.APPROVAL_REQUIRED) {
                sendError(writer, frame, new Problem("APPROVAL_REQUIRED", "Invocation requires approval", false, 0L, frame.traceId()));
                return;
            }
            if (decision.verdict() != Verdict.ALLOW) {
                sendError(writer, frame, new Problem("ACCESS_DENIED", "Local policy denied invocation", false, 0L, frame.traceId()));
                return;
            }
            Lease liveLease = leaseSupplier.get();
            if (liveLease == null
                    || !liveLease.connectionId().equals(initialLease.connectionId())
                    || liveLease.epoch() != initialLease.epoch()
                    || liveLease.expiresMs() <= now
                    || frame.deadlineMs() <= now) {
                sendError(writer, frame, new Problem("STALE_ROUTE", "Lease no longer active", true, 1_000L, frame.traceId()));
                return;
            }
            Dispatch dispatch = new Dispatch(principal, frame.target(), capability, options, digest, frame.payload(), 0);
            Reservation reservation = journal.joinDelivery(liveLease, dispatch).toCompletableFuture().join();
            if (reservation == null || !digest.equals(reservation.digest())) {
                sendError(writer, frame, new Problem("IDEMPOTENCY_CONFLICT", "Reservation digest mismatch", false, 0L, frame.traceId()));
                return;
            }
            if (reservation.state() == Reservation.State.COMPLETE) {
                sendAccepted(writer, frame);
                if (reservation.previous().isPresent()) {
                    sendDispatchResult(writer, frame, reservation.previous().get(), negotiatedMaxBytes);
                } else {
                    sendError(writer, frame, new Problem("UNKNOWN", "Completed result unavailable", false, 0L, frame.traceId()));
                }
                return;
            }
            if (reservation.state() == Reservation.State.IN_FLIGHT) {
                sendAccepted(writer, frame);
                return;
            }

            // State is NEW: register active call, emit Accepted before consuming, then consume once.
            ActiveReverse active = new ActiveReverse(dispatch, capability, liveLease.epoch());
            if (activeCalls.putIfAbsent(key, active) != null) {
                sendError(writer, frame, new Problem("BUSY", "Duplicate active requestId", false, 0L, frame.traceId()));
                return;
            }
            sendAccepted(writer, frame);
            Boolean consumed = journal.consume(reservation, liveLease, decision).toCompletableFuture().join();
            if (!Boolean.TRUE.equals(consumed)) {
                activeCalls.remove(key, active);
                Reservation observed = journal.observe(dispatch).toCompletableFuture().join();
                if (observed != null && observed.state() == Reservation.State.COMPLETE && observed.previous().isPresent()) {
                    sendDispatchResult(writer, frame, observed.previous().get(), negotiatedMaxBytes);
                } else {
                    sendError(writer, frame, new Problem("UNKNOWN", "Consumption did not win", false, 0L, frame.traceId()));
                }
                return;
            }

            // Consumed once: invoke frozen Services handler on worker thread.
            ProgressSink sink = createProgressSink(frame, capability, active, negotiatedMaxBytes, writer);
            InvocationContext ctx = new InvocationContext(
                    frame.target(), principal, options, liveLease.epoch(), active.cancellation, sink);
            quotaHeld = false;
            services.invoke(capability, ctx, frame.payload()).whenComplete((outBytes, err) -> {
                active.terminal.set(true);
                activeCalls.remove(key, active);
                recentTerminals.put(key, new CompletedReverse(dispatch, capability));
                try {
                    DispatchResult dr;
                    if (err != null) {
                        Problem p = toSafeProblem(unwrap(err), frame.traceId());
                        dr = new DispatchResult(Optional.empty(), Optional.of(p));
                    } else {
                        dr = new DispatchResult(Optional.of(outBytes), Optional.empty());
                    }
                    try {
                        journal.complete(reservation, dr).toCompletableFuture().join();
                    } catch (Throwable completeErr) {
                        sendError(writer, frame, new Problem("UNKNOWN", "Terminal commit failed", false, 0L, frame.traceId()));
                        return;
                    }
                    sendDispatchResult(writer, frame, dr, negotiatedMaxBytes);
                } finally {
                    releaseQuota(mk);
                }
            });
        } catch (Throwable ex) {
            Problem p = toSafeProblem(unwrap(ex), frame.traceId());
            sendError(writer, frame, p);
        } finally {
            if (quotaHeld) {
                releaseQuota(mk);
            }
        }
    }

    /** Evaluates an inbound cancellation independently and signals the handler only on ALLOW. */
    private void evaluateCancel(
            EnvelopeCodec.CancelFrame frame,
            Dispatch dispatch,
            ActiveReverse active,
            LongSupplier currentEpochSupplier,
            SerialWriter writer) {
        try {
            Decision decision = localAuthorizer.decideCancellation(dispatch, frame.reason())
                    .toCompletableFuture()
                    .join();
            long now = clock.millis();
            if (decision == null || decision.verdict() != Verdict.ALLOW || decision.expiresMs() <= now) {
                sendCancelAck(writer, frame, CancelState.UNKNOWN);
                return;
            }
            if (currentEpochSupplier.getAsLong() != frame.epoch()) {
                sendCancelAck(writer, frame, CancelState.UNKNOWN);
                return;
            }
            if (active == null || active.terminal.get()) {
                sendCancelAck(writer, frame, CancelState.FINISHED);
                return;
            }
            // Re-verify principal validity before toggling cooperative cancellation flag.
            if (dispatch.caller().validUntilMs() <= clock.millis()) {
                sendCancelAck(writer, frame, CancelState.UNKNOWN);
                return;
            }
            active.cancelRequested.set(true);
            sendCancelAck(writer, frame, CancelState.DELIVERED);
        } catch (Throwable ex) {
            sendCancelAck(writer, frame, CancelState.UNKNOWN);
        }
    }

    /** Creates a nonblocking progress sink enforcing capability flag, monotonic seq and limits. */
    private ProgressSink createProgressSink(
            EnvelopeCodec.InvokeFrame frame,
            Capability capability,
            ActiveReverse active,
            int negotiatedMaxBytes,
            SerialWriter writer) {
        AtomicLong lastSeq = new AtomicLong(0L);
        String progressKey = frame.connectionId() + ":" + frame.epoch() + ":down:" + frame.requestId();
        return progress -> {
            Objects.requireNonNull(progress, "progress");
            if (!capability.progress() || active.terminal.get()) {
                return false;
            }
            long prev = lastSeq.get();
            if (progress.seq() <= prev || !lastSeq.compareAndSet(prev, progress.seq())) {
                return false;
            }
            byte[] encoded = EnvelopeCodec.encodeProgress(new EnvelopeCodec.ProgressFrame(
                    EnvelopeCodec.WIRE_VERSION,
                    frame.connectionId(),
                    frame.epoch(),
                    "down",
                    frame.requestId(),
                    progress));
            if (encoded.length > negotiatedMaxBytes) {
                return false;
            }
            return writer.offerProgress(progressKey, encoded);
        };
    }

    /** Emits Accepted before terminal result. */
    private static void sendAccepted(SerialWriter writer, EnvelopeCodec.InvokeFrame frame) {
        byte[] bytes = EnvelopeCodec.encodeAccepted(new EnvelopeCodec.AcceptedFrame(
                EnvelopeCodec.WIRE_VERSION,
                frame.connectionId(),
                frame.epoch(),
                "down",
                frame.requestId(),
                "RESERVED"));
        writer.enqueueControl(bytes);
    }

    /** Emits Result or Error respecting negotiated maxBytes without truncation. */
    private static void sendDispatchResult(
            SerialWriter writer, EnvelopeCodec.InvokeFrame frame, DispatchResult result, int negotiatedMaxBytes) {
        if (result.output().isPresent()) {
            byte[] bytes = EnvelopeCodec.encodeResult(new EnvelopeCodec.ResultFrame(
                    EnvelopeCodec.WIRE_VERSION,
                    frame.connectionId(),
                    frame.epoch(),
                    "down",
                    frame.requestId(),
                    result.output().get()));
            if (bytes.length > negotiatedMaxBytes) {
                sendError(writer, frame, new Problem("UNKNOWN", "Result exceeds negotiated envelope", false, 0L, frame.traceId()));
                return;
            }
            writer.enqueueControl(bytes);
        } else {
            Problem p = result.failure().orElseGet(() ->
                    new Problem("INTERNAL", "Handler failed without problem", false, 0L, frame.traceId()));
            sendError(writer, frame, p);
        }
    }

    /** Emits a sanitized Error frame on control priority. */
    private static void sendError(SerialWriter writer, EnvelopeCodec.InvokeFrame frame, Problem problem) {
        byte[] bytes = EnvelopeCodec.encodeError(new EnvelopeCodec.ErrorFrame(
                EnvelopeCodec.WIRE_VERSION,
                frame.connectionId(),
                frame.epoch(),
                "down",
                frame.requestId(),
                problem));
        writer.enqueueControl(bytes);
    }

    /** Emits a CancelAck control frame. */
    private static void sendCancelAck(SerialWriter writer, EnvelopeCodec.CancelFrame frame, CancelState state) {
        byte[] bytes = EnvelopeCodec.encodeCancelAck(new EnvelopeCodec.CancelAckFrame(
                EnvelopeCodec.WIRE_VERSION,
                frame.connectionId(),
                frame.epoch(),
                "down",
                frame.requestId(),
                state));
        writer.enqueueControl(bytes);
    }

    /** Acquires connection and per-method concurrency slots atomically. */
    private boolean tryAcquireQuota(Waiters.MethodKey mk, Capability capability) {
        int capLimit = Math.min(capability.maxParallel(), maxCalls);
        synchronized (quotaLock) {
            if (activeTotal >= maxCalls) {
                return false;
            }
            int current = activeByMethod.getOrDefault(mk, 0);
            if (current >= capLimit) {
                return false;
            }
            activeTotal++;
            activeByMethod.put(mk, current + 1);
            return true;
        }
    }

    /** Releases connection and per-method concurrency slots once. */
    private void releaseQuota(Waiters.MethodKey mk) {
        synchronized (quotaLock) {
            activeTotal = Math.max(0, activeTotal - 1);
            int cur = activeByMethod.getOrDefault(mk, 0);
            if (cur <= 1) {
                activeByMethod.remove(mk);
            } else {
                activeByMethod.put(mk, cur - 1);
            }
        }
    }

    /** Converts any throwable into a sanitized DEV-C01 Problem. */
    private static Problem toSafeProblem(Throwable ex, String traceId) {
        if (ex instanceof DeviceException de) {
            return de.problem();
        }
        return new Problem("INTERNAL", "Invocation failed", false, 0L, traceId);
    }

    /** Unwraps nested CompletionException wrappers. */
    private static Throwable unwrap(Throwable t) {
        Throwable cur = t;
        while (cur instanceof CompletionException && cur.getCause() != null) {
            cur = cur.getCause();
        }
        return cur;
    }

    /** Live reverse execution state. */
    private static final class ActiveReverse {
        final Dispatch dispatch;
        final Capability capability;
        final long epoch;
        final AtomicBoolean cancelRequested = new AtomicBoolean();
        final AtomicBoolean terminal = new AtomicBoolean();
        final Cancellation cancellation = cancelRequested::get;

        /** Creates a live reverse call tracker. */
        ActiveReverse(Dispatch dispatch, Capability capability, long epoch) {
            this.dispatch = dispatch;
            this.capability = capability;
            this.epoch = epoch;
        }
    }

    /** Minimal terminal metadata retained for post-completion cancel authorization checks. */
    private record CompletedReverse(Dispatch dispatch, Capability capability) {}
}
