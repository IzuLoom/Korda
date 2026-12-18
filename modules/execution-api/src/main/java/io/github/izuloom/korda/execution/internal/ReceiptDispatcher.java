package io.github.izuloom.korda.execution.internal;

import io.github.izuloom.korda.execution.ExecutionJournal;
import io.github.izuloom.korda.execution.ExecutionReceipt;
import io.github.izuloom.korda.execution.JournalPage;
import io.github.izuloom.korda.execution.ReceiptAttempt;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.DoubleSupplier;

/**
 * Finite-pass outbox receipt dispatcher with bounded 5-second send deadlines, pre-dispatch byte
 * integrity verification, capped exponential backoff ({@code [max(1000, B/2), B]} where
 * {@code B = min(60000, 1000 * 2^min(n, 6))}), and continuation preservation across invocations
 * (XA-F / XA-M / XA-S).
 */
public final class ReceiptDispatcher {
    /** Fixed send timeout bound per receipt delivery attempt in milliseconds (5 s). */
    public static final long SEND_TIMEOUT_MS = 5_000L;

    /** Minimum backoff delay in milliseconds (1 s). */
    public static final long MIN_BACKOFF_MS = 1_000L;

    /** Maximum backoff delay in milliseconds (60 s). */
    public static final long MAX_BACKOFF_MS = 60_000L;

    private final ExecutionJournal journal;
    private final ReceiptSender sender;
    private final Executor io;
    private final ScheduledExecutorService timers;
    private final DoubleSupplier jitterSource;
    private final long sendTimeoutMs;
    private Optional<String> continuation = Optional.empty();

    /**
     * Host-supplied asynchronous receipt delivery transport receiving canonical encoded receipt
     * bytes and completing with {@code true} only after durable authenticated receiver commit.
     */
    @FunctionalInterface
    public interface ReceiptSender {
        /**
         * Attempts to deliver {@code receipt} (and its canonical encoded bytes) to the receiver.
         *
         * @param receipt immutable receipt value
         * @param canonicalBytes canonical {@code execution/receipt/1} bytes
         * @param payloadDigest lowercase SHA-256 hex digest of {@code canonicalBytes}
         * @return stage completing with {@code true} on verified durable receiver acknowledgement
         */
        CompletionStage<Boolean> send(
                ExecutionReceipt receipt, byte[] canonicalBytes, String payloadDigest);
    }

    /**
     * Constructs a receipt dispatcher using production jitter and a 5-second send bound.
     *
     * @param journal durable execution journal
     * @param sender authenticated receipt transport
     * @param io bounded worker executor
     * @param timers lightweight timeout scheduler
     */
    public ReceiptDispatcher(
            ExecutionJournal journal,
            ReceiptSender sender,
            Executor io,
            ScheduledExecutorService timers) {
        this(journal, sender, io, timers, () -> ThreadLocalRandom.current().nextDouble(), SEND_TIMEOUT_MS);
    }

    /**
     * Constructs a receipt dispatcher with injectable jitter source and timeout bound for
     * deterministic testing.
     *
     * @param journal durable execution journal
     * @param sender authenticated receipt transport
     * @param io bounded worker executor
     * @param timers lightweight timeout scheduler
     * @param jitterSource uniform double supplier in {@code [0.0, 1.0]}
     * @param sendTimeoutMs send attempt timeout in milliseconds
     */
    public ReceiptDispatcher(
            ExecutionJournal journal,
            ReceiptSender sender,
            Executor io,
            ScheduledExecutorService timers,
            DoubleSupplier jitterSource,
            long sendTimeoutMs) {
        this.journal = Objects.requireNonNull(journal, "journal");
        this.sender = Objects.requireNonNull(sender, "sender");
        this.io = Objects.requireNonNull(io, "io");
        this.timers = Objects.requireNonNull(timers, "timers");
        this.jitterSource = Objects.requireNonNull(jitterSource, "jitterSource");
        if (sendTimeoutMs < 1L) {
            throw new IllegalArgumentException("sendTimeoutMs must be positive");
        }
        this.sendTimeoutMs = sendTimeoutMs;
    }

    /**
     * Computes the whole-millisecond backoff delay for prior failed attempt count {@code attempts}
     * using {@code B = min(60000, 1000 * 2^min(n, 6))} and uniform jitter in
     * {@code [max(1000, B/2), B]}.
     *
     * @param attempts nonnegative prior failed attempt count
     * @param unitRandom random value in {@code [0.0, 1.0]} (0.0 yields lower endpoint, 1.0 yields upper)
     * @return whole-millisecond {@link Duration} in {@code 1000..60000} ms
     */
    public static Duration computeBackoff(long attempts, double unitRandom) {
        if (attempts < 0L) {
            throw new IllegalArgumentException("attempts must be nonnegative");
        }
        double clamped = Math.max(0.0, Math.min(1.0, unitRandom));
        long exp = Math.min(attempts, 6L);
        long upper = Math.min(MAX_BACKOFF_MS, MIN_BACKOFF_MS << exp);
        long lower = Math.max(MIN_BACKOFF_MS, upper / 2L);
        long span = upper - lower;
        long delayMs = (clamped >= 1.0) ? upper : lower + (long) Math.floor(clamped * (span + 1L));
        if (delayMs > upper) {
            delayMs = upper;
        }
        return Duration.ofMillis(delayMs);
    }

    /**
     * Executes one bounded outbox page read (1..256), preserving the pass continuation across calls
     * until the finite pass completes and wraps back to {@link Optional#empty()}.
     *
     * @param limit maximum outbox entries to inspect in this page ({@code 1..256})
     * @return number of receipts processed in this page
     */
    public synchronized int pumpPage(int limit) {
        Validation.requirePageLimit(limit, "limit");
        JournalPage<ReceiptAttempt> page = journal.outbox(continuation, limit);
        Objects.requireNonNull(page, "journal.outbox returned null");
        continuation = page.next();
        int processed = 0;
        for (ReceiptAttempt attempt : page.values()) {
            deliverOne(attempt);
            processed++;
        }
        return processed;
    }

    /**
     * Returns whether an in-progress finite outbox sweep still holds a continuation token.
     *
     * @return {@code true} if more pages remain in the active sweep
     */
    public synchronized boolean hasContinuation() {
        return continuation.isPresent();
    }

    /**
     * Resets the saved continuation to start a fresh sweep from the beginning.
     */
    public synchronized void resetContinuation() {
        continuation = Optional.empty();
    }

    /**
     * Encodes, verifies, sends with a bounded timeout, and either acknowledges or defers a single
     * receipt attempt.
     */
    private void deliverOne(ReceiptAttempt attempt) {
        ExecutionReceipt receipt = attempt.receipt();
        byte[] canonical = ExecutionCodec.encodeReceipt(receipt);
        ExecutionReceipt roundTripped = ExecutionCodec.decodeReceipt(canonical);
        if (!roundTripped.equals(receipt)) {
            throw Errors.of("INTEGRITY_FAILURE", Errors.INTERNAL_TRACE);
        }
        String digest = ExecutionCodec.sha256Hex(canonical);

        CompletableFuture<Boolean> bounded = new CompletableFuture<>();
        ScheduledFuture<?> timer = timers.schedule(
                () -> bounded.completeExceptionally(new TimeoutException("receipt send timed out")),
                sendTimeoutMs,
                TimeUnit.MILLISECONDS);
        try {
            io.execute(() -> {
                try {
                    CompletionStage<Boolean> stage = sender.send(receipt, canonical.clone(), digest);
                    stage.whenComplete((ok, err) -> {
                        if (err != null) {
                            bounded.completeExceptionally(err);
                        } else {
                            bounded.complete(Boolean.TRUE.equals(ok));
                        }
                    });
                } catch (Throwable ex) {
                    bounded.completeExceptionally(ex);
                }
            });
        } catch (Throwable ex) {
            bounded.completeExceptionally(ex);
        }

        boolean acknowledged = false;
        try {
            acknowledged = Boolean.TRUE.equals(bounded.join());
        } catch (Throwable ignored) {
            acknowledged = false;
        } finally {
            timer.cancel(false);
        }

        if (acknowledged) {
            journal.ack(receipt.receiptId(), receipt.revision());
        } else {
            Duration delay = computeBackoff(attempt.attempts(), jitterSource.getAsDouble());
            journal.defer(receipt.receiptId(), receipt.revision(), attempt.attempts(), delay);
        }
    }
}
