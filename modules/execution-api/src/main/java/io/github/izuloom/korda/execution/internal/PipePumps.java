package io.github.izuloom.korda.execution.internal;

import io.github.izuloom.korda.execution.Channel;
import io.github.izuloom.korda.execution.ChannelEnd;
import io.github.izuloom.korda.execution.EvidenceStore;
import io.github.izuloom.korda.execution.ExecutionId;
import io.github.izuloom.korda.execution.OutputAvailable;
import io.github.izuloom.korda.execution.OutputGap;
import io.github.izuloom.korda.execution.OutputPolicy;
import io.github.izuloom.korda.execution.Overflow;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Independent stdout and stderr drain pumps using 32 KiB read buffers, bounded 64 KiB / 100 ms
 * {@link OutputAvailable} aggregation, {@link Overflow#GAP} / {@link Overflow#TERMINATE} policy
 * enforcement, fenced {@link EvidenceStore} persistence, and a 5-second post-exit drain deadline.
 */
public final class PipePumps {
    /** Fixed per-channel drain buffer size (32 KiB). */
    public static final int BUFFER_BYTES = 32_768;

    /** Byte threshold for flushing coalesced {@link OutputAvailable} announcements (64 KiB). */
    public static final int COALESCE_BYTES = 65_536;

    /** Monotonic time threshold for flushing coalesced {@link OutputAvailable} announcements (100 ms). */
    public static final long COALESCE_NANOS = 100_000_000L;

    /** Post-exit drain deadline in milliseconds (5 s). */
    public static final long POST_EXIT_DRAIN_DEADLINE_MS = 5_000L;

    private final ExecutionId executionId;
    private final long writerEpoch;
    private final OutputPolicy policy;
    private final EvidenceStore evidence;
    private final Executor io;
    private final ScheduledExecutorService timers;
    private final LongSupplier tickerNanos;
    private final Consumer<OutputAvailable> onAvailable;
    private final Consumer<OutputGap> onGap;
    private final Consumer<String> onStopCause;

    private final CompletableFuture<ChannelResult> stdoutFuture = new CompletableFuture<>();
    private final CompletableFuture<ChannelResult> stderrFuture = new CompletableFuture<>();
    private final AtomicReference<Thread> stdoutThread = new AtomicReference<>();
    private final AtomicReference<Thread> stderrThread = new AtomicReference<>();
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean drainDeadlineTriggered = new AtomicBoolean();

    private volatile InputStream stdoutStream;
    private volatile InputStream stderrStream;
    private volatile ScheduledFuture<?> deadlineTask;

    /**
     * Constructs a dual-channel pipe pump coordinator for one active execution epoch.
     *
     * @param executionId owning execution identifier
     * @param writerEpoch live fencing epoch
     * @param policy per-channel retention and overflow policy
     * @param evidence fenced output evidence spool
     * @param io bounded blocking I/O executor
     * @param timers lightweight timer scheduler
     * @param tickerNanos monotonic nanosecond clock
     * @param onAvailable callback invoked after persisted retained bytes are ready for announcement
     * @param onGap callback invoked when an omitted byte range is finalized
     * @param onStopCause callback invoked on {@code OUTPUT_LIMIT} or {@code OUTPUT_INCOMPLETE}
     */
    public PipePumps(
            ExecutionId executionId,
            long writerEpoch,
            OutputPolicy policy,
            EvidenceStore evidence,
            Executor io,
            ScheduledExecutorService timers,
            LongSupplier tickerNanos,
            Consumer<OutputAvailable> onAvailable,
            Consumer<OutputGap> onGap,
            Consumer<String> onStopCause) {
        this.executionId = Objects.requireNonNull(executionId, "executionId");
        this.writerEpoch = writerEpoch;
        this.policy = Objects.requireNonNull(policy, "policy");
        this.evidence = Objects.requireNonNull(evidence, "evidence");
        this.io = Objects.requireNonNull(io, "io");
        this.timers = Objects.requireNonNull(timers, "timers");
        this.tickerNanos = Objects.requireNonNull(tickerNanos, "tickerNanos");
        this.onAvailable = Objects.requireNonNull(onAvailable, "onAvailable");
        this.onGap = Objects.requireNonNull(onGap, "onGap");
        this.onStopCause = Objects.requireNonNull(onStopCause, "onStopCause");
    }

    /**
     * Starts both independent stdout and stderr drain tasks immediately on {@code io}.
     *
     * @param stdout borrowed process stdout stream
     * @param stderr borrowed process stderr stream
     */
    public void start(InputStream stdout, InputStream stderr) {
        Objects.requireNonNull(stdout, "stdout");
        Objects.requireNonNull(stderr, "stderr");
        if (!started.compareAndSet(false, true)) {
            return;
        }
        this.stdoutStream = stdout;
        this.stderrStream = stderr;
        io.execute(() -> drainChannel(Channel.STDOUT, stdout, stdoutThread, stdoutFuture));
        io.execute(() -> drainChannel(Channel.STDERR, stderr, stderrThread, stderrFuture));
    }

    /**
     * Arms the 5-second post-exit drain deadline so stalled pipe EOFs freeze explicitly as
     * incomplete rather than hanging finalization indefinitely.
     */
    public void armPostExitDeadline() {
        armPostExitDeadline(POST_EXIT_DRAIN_DEADLINE_MS);
    }

    /**
     * Arms a custom post-exit drain deadline in milliseconds (used by tests with shortened timers).
     *
     * @param deadlineMs post-exit drain bound in milliseconds
     */
    public void armPostExitDeadline(long deadlineMs) {
        if (stdoutFuture.isDone() && stderrFuture.isDone()) {
            return;
        }
        deadlineTask = timers.schedule(this::enforcePostExitDeadline, deadlineMs, TimeUnit.MILLISECONDS);
    }

    /**
     * Returns a future completing once both channels have frozen, carrying both {@link ChannelEnd}
     * records and aggregate fault flags.
     *
     * @return completion future for combined drain settlement
     */
    public CompletableFuture<DrainSummary> awaitAll() {
        return stdoutFuture.thenCombine(stderrFuture, (out, err) -> {
            ScheduledFuture<?> task = deadlineTask;
            if (task != null) {
                task.cancel(false);
            }
            Map<Channel, ChannelEnd> ends = new EnumMap<>(Channel.class);
            ends.put(Channel.STDOUT, out.end());
            ends.put(Channel.STDERR, err.end());
            boolean outputLimit = out.outputLimit() || err.outputLimit();
            boolean incomplete = out.incomplete() || err.incomplete()
                    || !out.end().eof() || !err.end().eof();
            return new DrainSummary(ends, outputLimit, incomplete);
        });
    }

    /**
     * Forces termination of any still-blocked drainers after the post-exit deadline expires.
     */
    private void enforcePostExitDeadline() {
        if (!drainDeadlineTriggered.compareAndSet(false, true)) {
            return;
        }
        if (!stdoutFuture.isDone()) {
            closeStreamQuietly(stdoutStream);
            Thread t = stdoutThread.get();
            if (t != null) {
                t.interrupt();
            }
        }
        if (!stderrFuture.isDone()) {
            closeStreamQuietly(stderrStream);
            Thread t = stderrThread.get();
            if (t != null) {
                t.interrupt();
            }
        }
    }

    /**
     * Drains one channel independently using 32 KiB reads, persisting before announcing and
     * freezing exactly once on EOF or failure.
     */
    private void drainChannel(
            Channel channel,
            InputStream in,
            AtomicReference<Thread> threadSlot,
            CompletableFuture<ChannelResult> done) {
        threadSlot.set(Thread.currentThread());
        byte[] buf = new byte[BUFFER_BYTES];
        long cap = policy.bytesPerChannel();
        long observed = 0L;
        long pendingFrom = -1L;
        long pendingThrough = -1L;
        long lastAnnounceNanos = tickerNanos.getAsLong();
        boolean limitTriggered = false;
        boolean eofReached = false;
        boolean failed = false;

        try {
            while (true) {
                int n = in.read(buf);
                if (n < 0) {
                    eofReached = !drainDeadlineTriggered.get();
                    break;
                }
                if (n == 0) {
                    continue;
                }
                long nextObserved = Math.addExact(observed, n);
                byte[] chunk = Arrays.copyOf(buf, n);
                evidence.append(executionId, writerEpoch, channel, observed, chunk);

                if (observed < cap) {
                    long retainedEnd = Math.min(nextObserved, cap);
                    if (pendingFrom < 0L) {
                        pendingFrom = observed;
                    }
                    pendingThrough = retainedEnd;
                    long nowNanos = tickerNanos.getAsLong();
                    if ((pendingThrough - pendingFrom) >= COALESCE_BYTES
                            || (nowNanos - lastAnnounceNanos) >= COALESCE_NANOS) {
                        onAvailable.accept(new OutputAvailable(channel, pendingFrom, pendingThrough));
                        pendingFrom = -1L;
                        pendingThrough = -1L;
                        lastAnnounceNanos = nowNanos;
                    }
                }

                if (nextObserved > cap && !limitTriggered && policy.overflow() == Overflow.TERMINATE) {
                    limitTriggered = true;
                    onStopCause.accept("OUTPUT_LIMIT");
                }
                observed = nextObserved;
            }
        } catch (Throwable ex) {
            failed = true;
            eofReached = false;
            onStopCause.accept("OUTPUT_INCOMPLETE");
        } finally {
            closeStreamQuietly(in);
            threadSlot.set(null);
            if (pendingFrom >= 0L && pendingThrough > pendingFrom) {
                try {
                    onAvailable.accept(new OutputAvailable(channel, pendingFrom, pendingThrough));
                } catch (Throwable ignored) {
                    // Best-effort flush before terminal freeze
                }
            }
            if (observed > cap) {
                try {
                    onGap.accept(new OutputGap(channel, cap, observed));
                } catch (Throwable ignored) {
                    // Best-effort gap signal before terminal freeze
                }
            }
            ChannelEnd end;
            try {
                end = evidence.freeze(executionId, writerEpoch, channel, eofReached && !failed);
            } catch (Throwable ex) {
                failed = true;
                long retained = Math.min(observed, cap);
                end = new ChannelEnd(
                        observed,
                        retained,
                        true,
                        false,
                        Validation.EMPTY_SHA256,
                        Validation.EMPTY_SHA256);
            }
            done.complete(new ChannelResult(end, limitTriggered, failed || !end.eof()));
        }
    }

    /** Closes {@code stream} ignoring I/O exceptions during shutdown. */
    private static void closeStreamQuietly(InputStream stream) {
        if (stream != null) {
            try {
                stream.close();
            } catch (IOException ignored) {
                // Safe to ignore on teardown
            }
        }
    }

    /** Single-channel drain outcome carrying sealed end metadata and fault flags. */
    private record ChannelResult(ChannelEnd end, boolean outputLimit, boolean incomplete) {}

    /**
     * Combined drain settlement across both output channels.
     *
     * @param channels immutable end records for stdout and stderr
     * @param outputLimit {@code true} if {@link Overflow#TERMINATE} triggered on either channel
     * @param incomplete {@code true} if either channel suffered a spool error or missed EOF
     */
    public record DrainSummary(
            Map<Channel, ChannelEnd> channels, boolean outputLimit, boolean incomplete) {}
}
