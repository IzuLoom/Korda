package io.github.izuloom.korda.signalr.internal.runtime.session;

import io.github.izuloom.korda.signalr.HubAccess;
import io.github.izuloom.korda.signalr.HubCall;
import io.github.izuloom.korda.signalr.HubEndpoint;
import io.github.izuloom.korda.signalr.HubFailure;
import io.github.izuloom.korda.signalr.HubIdentity;
import io.github.izuloom.korda.signalr.ServerOptions;
import io.github.izuloom.korda.signalr.SignalRServer;
import io.github.izuloom.korda.signalr.internal.binding.DefaultServerBackend;
import io.github.izuloom.korda.signalr.internal.binding.EndpointDescriptor;
import io.github.izuloom.korda.signalr.internal.binding.FailureFactory;
import io.github.izuloom.korda.signalr.internal.binding.ServerBackendBridge;
import io.github.izuloom.korda.signalr.internal.runtime.routing.HubDirectory;
import io.github.izuloom.korda.signalr.internal.transport.SessionCallbacks;
import io.github.izuloom.korda.signalr.internal.transport.TerminalHandoff;
import io.github.izuloom.korda.signalr.internal.transport.TransportKind;
import io.github.izuloom.korda.signalr.internal.transport.TransportOutput;
import io.github.izuloom.korda.signalr.internal.wire.frame.BodyCodec;
import io.github.izuloom.korda.signalr.internal.wire.frame.FramedPayload;
import io.github.izuloom.korda.signalr.internal.wire.frame.HandshakeCodec;
import io.github.izuloom.korda.signalr.internal.wire.frame.HubProtocol;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireDecodeResult;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireDecoder;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireEncodeResult;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireEncoder;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireMessage;
import io.github.izuloom.korda.signalr.internal.wire.json.JsonBodyCodec;
import io.github.izuloom.korda.signalr.internal.wire.pack.MessagePackBodyCodec;
import io.github.izuloom.korda.signalr.spi.Format;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Delayed;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * Deterministic test harness for {@link HubSession} and {@link ServerAssembly} providing a manually
 * advanced monotonic clock, explicit FIFO scheduler and application executor queues, recording transport
 * output and callbacks, and wire framing helpers for both JSON and MessagePack protocols.
 */
final class SessionTestHarness {

    static final FailureFactory FAILURES = captureFailureFactory();

    /** Prevents instantiation of this test-support namespace. */
    private SessionTestHarness() {}

    /**
     * Returns an authenticated test {@link HubIdentity} for {@code userId} with the supplied claims.
     *
     * @param userId non-empty user routing key and subject
     * @param claims immutable claim map
     * @return authenticated test identity
     */
    static HubIdentity userIdentity(String userId, Map<String, List<String>> claims) {
        return new HubIdentity(
                true,
                "https://issuer.test",
                "tenant-1",
                userId,
                Optional.of(userId),
                claims,
                Optional.of(Instant.parse("2030-01-01T00:00:00Z")));
    }

    /**
     * Returns a permissive {@link HubAccess} allowing all connections and invocations.
     *
     * @return permissive access policy
     */
    static HubAccess allowAllAccess() {
        return new HubAccess() {
            /** Allows every connection. */
            @Override
            public boolean allowConnection(String path, HubIdentity identity) {
                return true;
            }

            /** Allows every invocation. */
            @Override
            public boolean allowInvocation(HubCall call, String target) {
                return true;
            }
        };
    }

    /**
     * Returns the {@link BodyCodec} matching {@code protocol}.
     *
     * @param protocol JSON or MessagePack
     * @return matching stateless body codec
     */
    static BodyCodec codecFor(HubProtocol protocol) {
        return protocol == HubProtocol.JSON ? JsonBodyCodec.INSTANCE : MessagePackBodyCodec.INSTANCE;
    }

    /**
     * Encodes a UTF-8 JSON SignalR handshake request terminated by {@code 0x1E}.
     *
     * @param protocol protocol name
     * @param version protocol version
     * @return framed handshake request bytes
     */
    static byte[] handshakeRequestBytes(String protocol, int version) {
        return ("{\"protocol\":\"" + protocol + "\",\"version\":" + version + "}\u001E")
                .getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Encodes one {@link WireMessage} using {@code protocol}'s body codec and framing.
     *
     * @param protocol JSON or MessagePack
     * @param message immutable wire message
     * @return framed wire bytes
     */
    static byte[] encodeMessage(HubProtocol protocol, WireMessage message) {
        WireEncodeResult res = WireEncoder.encode(codecFor(protocol), message);
        if (!(res instanceof WireEncodeResult.Encoded ok)) {
            throw new AssertionError("Failed to encode test message: " + res);
        }
        return ok.payload().toByteArray();
    }

    /**
     * Concatenates multiple byte arrays in order.
     *
     * @param chunks byte arrays to concatenate
     * @return concatenated byte array
     */
    static byte[] concat(byte[]... chunks) {
        int total = 0;
        for (byte[] c : chunks) {
            total += c.length;
        }
        byte[] out = new byte[total];
        int pos = 0;
        for (byte[] c : chunks) {
            System.arraycopy(c, 0, out, pos, c.length);
            pos += c.length;
        }
        return out;
    }

    /**
     * Decodes a framed handshake response payload using {@link HandshakeCodec#parseResponse(byte[])}.
     *
     * @param payload framed handshake response payload ending in {@code 0x1E}
     * @return parsed handshake response
     */
    static HandshakeCodec.Response decodeHandshakeResponse(FramedPayload payload) {
        byte[] bytes = payload.toByteArray();
        if (bytes.length < 1 || bytes[bytes.length - 1] != 0x1E) {
            throw new AssertionError("Handshake response missing trailing 0x1E");
        }
        byte[] unframed = new byte[bytes.length - 1];
        System.arraycopy(bytes, 0, unframed, 0, unframed.length);
        HandshakeCodec.ResponseParseResult parsed = HandshakeCodec.parseResponse(unframed);
        if (!(parsed instanceof HandshakeCodec.ResponseParseResult.Parsed ok)) {
            throw new AssertionError("Invalid handshake response: " + parsed);
        }
        return ok.response();
    }

    /**
     * Decodes a list of post-handshake outbound {@link FramedPayload}s into {@link WireMessage} instances.
     *
     * @param protocol active wire protocol
     * @param payloads outbound framed payloads (excluding the initial handshake response)
     * @return ordered list of decoded Hub wire messages
     */
    static List<WireMessage> decodeMessages(HubProtocol protocol, List<FramedPayload> payloads) {
        WireDecoder decoder = WireDecoder.active(codecFor(protocol), 1_048_576);
        List<WireMessage> out = new ArrayList<>();
        for (FramedPayload payload : payloads) {
            ByteBuffer buf = payload.asReadOnlyBuffer();
            while (buf.hasRemaining()) {
                WireDecodeResult res = decoder.feed(buf, false);
                if (res instanceof WireDecodeResult.Message msg) {
                    out.add(msg.message());
                } else if (res instanceof WireDecodeResult.NeedMore) {
                    break;
                } else {
                    throw new AssertionError("Unexpected decode result: " + res);
                }
            }
        }
        return out;
    }

    /**
     * Captures the root-owned {@link FailureFactory} without reflection via {@link ServerBackendBridge}.
     *
     * @return root-owned failure factory
     */
    private static FailureFactory captureFailureFactory() {
        FailureFactory[] holder = new FailureFactory[1];
        HubEndpoint ep = HubEndpoint.builder("/factory-init", allowAllAccess()).build();
        ScheduledExecutorService sched = Executors.newSingleThreadScheduledExecutor();
        try {
            ServerBackendBridge.withFactory(
                    (catalog, options, appExec, scheduler, factory) -> {
                        holder[0] = factory;
                        return new DefaultServerBackend(catalog, options, appExec, scheduler, factory);
                    },
                    () -> SignalRServer.create(List.of(ep), ServerOptions.defaults(), Runnable::run, sched));
        } finally {
            sched.shutdownNow();
        }
        return Objects.requireNonNull(holder[0]);
    }

    /** Manually controlled monotonic nanosecond clock for deterministic timer boundary tests. */
    static final class ManualClock implements LongSupplier {

        private long nowNanos = 1_000_000_000L;

        /** Creates a manual clock starting at 1 second. */
        ManualClock() {}

        /** Returns the current monotonic timestamp in nanoseconds. */
        @Override
        public long getAsLong() {
            return nowNanos;
        }

        /**
         * Advances the clock by {@code millis} milliseconds.
         *
         * @param millis non-negative milliseconds to advance
         */
        void advanceMillis(long millis) {
            nowNanos += TimeUnit.MILLISECONDS.toNanos(millis);
        }

        /**
         * Advances the clock by {@code nanos} nanoseconds.
         *
         * @param nanos non-negative nanoseconds to advance
         */
        void advanceNanos(long nanos) {
            nowNanos += nanos;
        }
    }

    /** Deterministic FIFO {@link Executor} with controllable task execution and rejection injection. */
    static final class ManualExecutor implements Executor {

        private final ArrayDeque<Runnable> queue = new ArrayDeque<>();
        private boolean rejecting;
        private int executedCount;

        /** Creates an idle manual executor. */
        ManualExecutor() {}

        /**
         * Enables or disables {@link RejectedExecutionException} injection on {@link #execute(Runnable)}.
         *
         * @param rejecting {@code true} to reject all new submissions
         */
        void setRejecting(boolean rejecting) {
            this.rejecting = rejecting;
        }

        /** Enqueues {@code command} or throws {@link RejectedExecutionException} when rejecting. */
        @Override
        public void execute(Runnable command) {
            Objects.requireNonNull(command, "command");
            if (rejecting) {
                throw new RejectedExecutionException("ManualExecutor rejecting work");
            }
            queue.addLast(command);
        }

        /**
         * Returns the number of queued tasks waiting to execute.
         *
         * @return pending task count
         */
        int pendingCount() {
            return queue.size();
        }

        /**
         * Returns the total number of tasks executed so far.
         *
         * @return executed task count
         */
        int executedCount() {
            return executedCount;
        }

        /**
         * Executes the single next queued task if present.
         *
         * @return {@code true} if a task ran
         */
        boolean runNext() {
            Runnable next = queue.pollFirst();
            if (next == null) {
                return false;
            }
            executedCount++;
            next.run();
            return true;
        }

        /**
         * Drains all currently queued tasks until empty.
         *
         * @return number of tasks executed
         */
        int runAll() {
            int count = 0;
            while (runNext()) {
                count++;
            }
            return count;
        }
    }

    /**
     * Deterministic {@link ScheduledExecutorService} driven by {@link ManualClock}, supporting manual
     * pumping of immediate tasks and due timers as well as rejection injection.
     */
    static final class ManualScheduler implements ScheduledExecutorService {

        private final ManualClock clock;
        private final ArrayDeque<Runnable> immediateQueue = new ArrayDeque<>();
        private final PriorityQueue<ManualTimerTask> timers = new PriorityQueue<>();
        private final AtomicLong seqGen = new AtomicLong();
        private boolean rejecting;

        /**
         * Creates a manual scheduler bound to {@code clock}.
         *
         * @param clock deterministic monotonic clock
         */
        ManualScheduler(ManualClock clock) {
            this.clock = clock;
        }

        /**
         * Enables or disables {@link RejectedExecutionException} injection.
         *
         * @param rejecting {@code true} to reject new tasks and timers
         */
        void setRejecting(boolean rejecting) {
            this.rejecting = rejecting;
        }

        /** Enqueues an immediate runnable. */
        @Override
        public void execute(Runnable command) {
            Objects.requireNonNull(command, "command");
            if (rejecting) {
                throw new RejectedExecutionException("ManualScheduler rejecting work");
            }
            immediateQueue.addLast(command);
        }

        /** Schedules a delayed runnable against the manual clock. */
        @Override
        public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
            Objects.requireNonNull(command, "command");
            Objects.requireNonNull(unit, "unit");
            if (rejecting) {
                throw new RejectedExecutionException("ManualScheduler rejecting timer");
            }
            long fireAt = clock.getAsLong() + Math.max(0L, unit.toNanos(delay));
            ManualTimerTask task = new ManualTimerTask(command, fireAt, seqGen.incrementAndGet());
            timers.add(task);
            return task;
        }

        /**
         * Drains all queued immediate tasks and all timers whose deadline has been reached.
         *
         * @return total number of tasks and timers executed
         */
        int pumpAll() {
            int ran = 0;
            while (true) {
                boolean progressed = false;
                while (!immediateQueue.isEmpty()) {
                    immediateQueue.pollFirst().run();
                    ran++;
                    progressed = true;
                }
                while (!timers.isEmpty()) {
                    ManualTimerTask head = timers.peek();
                    if (head.cancelled) {
                        timers.poll();
                        continue;
                    }
                    if (head.fireAtNanos > clock.getAsLong()) {
                        break;
                    }
                    timers.poll();
                    head.run();
                    ran++;
                    progressed = true;
                    break;
                }
                if (!progressed) {
                    return ran;
                }
            }
        }

        /**
         * Advances the clock by {@code millis} milliseconds and pumps all due timers and tasks.
         *
         * @param millis milliseconds to advance
         */
        void advanceMillisAndPump(long millis) {
            clock.advanceMillis(millis);
            pumpAll();
        }

        /**
         * Pumps both this scheduler and {@code executor} alternately until both reach quiescence.
         *
         * @param executor paired manual application executor
         */
        void pumpUntilIdle(ManualExecutor executor) {
            while (true) {
                int s = pumpAll();
                int e = executor.runAll();
                if (s == 0 && e == 0) {
                    return;
                }
            }
        }

        /** Returns the number of live uncancelled timers still scheduled. */
        int activeTimerCount() {
            int count = 0;
            for (ManualTimerTask t : timers) {
                if (!t.cancelled && !t.done) {
                    count++;
                }
            }
            return count;
        }

        /** Unsupported callable schedule overload for unit tests. */
        @Override
        public <V> ScheduledFuture<V> schedule(Callable<V> callable, long delay, TimeUnit unit) {
            throw new UnsupportedOperationException();
        }

        /** Unsupported periodic schedule overload for unit tests. */
        @Override
        public ScheduledFuture<?> scheduleAtFixedRate(Runnable c, long i, long p, TimeUnit u) {
            throw new UnsupportedOperationException();
        }

        /** Unsupported fixed-delay schedule overload for unit tests. */
        @Override
        public ScheduledFuture<?> scheduleWithFixedDelay(Runnable c, long i, long d, TimeUnit u) {
            throw new UnsupportedOperationException();
        }

        /** No-op shutdown for borrowed test scheduler. */
        @Override
        public void shutdown() {}

        /** Returns empty list without shutting down. */
        @Override
        public List<Runnable> shutdownNow() {
            return List.of();
        }

        /** Always reports live so borrowed-executor contracts are verified. */
        @Override
        public boolean isShutdown() {
            return false;
        }

        /** Always reports non-terminated. */
        @Override
        public boolean isTerminated() {
            return false;
        }

        /** Always returns true immediately. */
        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) {
            return true;
        }

        /** Unsupported submit overload. */
        @Override
        public <T> Future<T> submit(Callable<T> task) {
            throw new UnsupportedOperationException();
        }

        /** Unsupported submit overload. */
        @Override
        public <T> Future<T> submit(Runnable task, T result) {
            throw new UnsupportedOperationException();
        }

        /** Unsupported submit overload. */
        @Override
        public Future<?> submit(Runnable task) {
            throw new UnsupportedOperationException();
        }

        /** Unsupported invokeAll overload. */
        @Override
        public <T> List<Future<T>> invokeAll(Collection<? extends Callable<T>> tasks) {
            throw new UnsupportedOperationException();
        }

        /** Unsupported invokeAll overload. */
        @Override
        public <T> List<Future<T>> invokeAll(Collection<? extends Callable<T>> tasks, long t, TimeUnit u) {
            throw new UnsupportedOperationException();
        }

        /** Unsupported invokeAny overload. */
        @Override
        public <T> T invokeAny(Collection<? extends Callable<T>> tasks) {
            throw new UnsupportedOperationException();
        }

        /** Unsupported invokeAny overload. */
        @Override
        public <T> T invokeAny(Collection<? extends Callable<T>> tasks, long t, TimeUnit u) {
            throw new UnsupportedOperationException();
        }

        /** Comparable timer entry scheduled in {@link ManualScheduler}. */
        private final class ManualTimerTask implements ScheduledFuture<Void> {
            private final Runnable action;
            private final long fireAtNanos;
            private final long seq;
            private boolean cancelled;
            private boolean done;

            /**
             * Creates a scheduled timer task.
             *
             * @param action callback to execute
             * @param fireAtNanos monotonic fire time
             * @param seq tie-breaking sequence number
             */
            private ManualTimerTask(Runnable action, long fireAtNanos, long seq) {
                this.action = action;
                this.fireAtNanos = fireAtNanos;
                this.seq = seq;
            }

            /** Runs the timer callback if not cancelled. */
            private void run() {
                if (!cancelled && !done) {
                    done = true;
                    action.run();
                }
            }

            /** Returns remaining delay relative to the manual clock. */
            @Override
            public long getDelay(TimeUnit unit) {
                return unit.convert(fireAtNanos - clock.getAsLong(), TimeUnit.NANOSECONDS);
            }

            /** Compares timer tasks by fire time then creation sequence. */
            @Override
            public int compareTo(Delayed other) {
                if (other instanceof ManualTimerTask o) {
                    int cmp = Long.compare(this.fireAtNanos, o.fireAtNanos);
                    return cmp != 0 ? cmp : Long.compare(this.seq, o.seq);
                }
                return Long.compare(getDelay(TimeUnit.NANOSECONDS), other.getDelay(TimeUnit.NANOSECONDS));
            }

            /** Cancels this scheduled task idempotently. */
            @Override
            public boolean cancel(boolean mayInterruptIfRunning) {
                if (done || cancelled) {
                    return false;
                }
                cancelled = true;
                return true;
            }

            /** Returns whether this task was cancelled. */
            @Override
            public boolean isCancelled() {
                return cancelled;
            }

            /** Returns whether this task has completed or been cancelled. */
            @Override
            public boolean isDone() {
                return done || cancelled;
            }

            /** Returns null immediately once complete. */
            @Override
            public Void get() {
                return null;
            }

            /** Returns null immediately once complete. */
            @Override
            public Void get(long timeout, TimeUnit unit) {
                return null;
            }
        }
    }

    /** Recorded outbound frame pairing its transport {@link Format} and immutable {@link FramedPayload}. */
    record SentFrame(Format format, FramedPayload payload) {}

    /** Recording {@link TransportOutput} supporting manual write-completion barriers and pause/writable control. */
    static final class RecordingTransportOutput implements TransportOutput {

        final List<SentFrame> sent = new ArrayList<>();
        final ArrayDeque<CompletableFuture<Void>> pendingWrites = new ArrayDeque<>();
        private boolean holdWrites;
        private boolean paused;
        private final List<Runnable> writableListeners = new ArrayList<>();

        /** Creates an immediately completing recording transport output. */
        RecordingTransportOutput() {}

        /**
         * Controls whether subsequent {@link #send} calls complete immediately or wait on
         * {@link #pendingWrites} futures.
         *
         * @param holdWrites {@code true} to hold write completion futures
         */
        void setHoldWrites(boolean holdWrites) {
            this.holdWrites = holdWrites;
        }

        /**
         * Updates transport backpressure state, notifying registered writable listeners when unpaused.
         *
         * @param paused {@code true} to pause outbound sends
         */
        void setPaused(boolean paused) {
            this.paused = paused;
            if (!paused && !writableListeners.isEmpty()) {
                List<Runnable> copy = new ArrayList<>(writableListeners);
                writableListeners.clear();
                for (Runnable r : copy) {
                    r.run();
                }
            }
        }

        /**
         * Completes the oldest held write normally.
         */
        void completeNextWrite() {
            CompletableFuture<Void> next = pendingWrites.pollFirst();
            if (next != null) {
                next.complete(null);
            }
        }

        /**
         * Fails the oldest held write exceptionally.
         *
         * @param error write error
         */
        void failNextWrite(Throwable error) {
            CompletableFuture<Void> next = pendingWrites.pollFirst();
            if (next != null) {
                next.completeExceptionally(error);
            }
        }

        /** Records {@code payload} and returns either a completed or held completion stage. */
        @Override
        public CompletionStage<Void> send(Format format, FramedPayload payload) {
            sent.add(new SentFrame(format, payload));
            if (holdWrites) {
                CompletableFuture<Void> future = new CompletableFuture<>();
                pendingWrites.addLast(future);
                return future.minimalCompletionStage();
            }
            return CompletableFuture.completedStage(null);
        }

        /** Returns 0 or total bytes of currently held writes. */
        @Override
        public int bufferedBytes() {
            return pendingWrites.size() * 64;
        }

        /** Returns whether transport backpressure is currently active. */
        @Override
        public boolean isPaused() {
            return paused;
        }

        /** Registers a writability listener or invokes it immediately when writable. */
        @Override
        public void onWritable(Runnable listener) {
            if (!paused) {
                listener.run();
            } else {
                writableListeners.add(listener);
            }
        }

        /**
         * Returns all post-handshake payloads (skipping index 0, the handshake reply).
         *
         * @return list of post-handshake framed payloads
         */
        List<FramedPayload> postHandshakePayloads() {
            List<FramedPayload> out = new ArrayList<>();
            for (int i = 1; i < sent.size(); i++) {
                out.add(sent.get(i).payload());
            }
            return out;
        }
    }

    /** Recorded handshake acceptance parameters observed by {@link RecordingCallbacks}. */
    record HandshakeEvent(
            long epoch,
            String protocolName,
            int protocolVersion,
            Format transferFormat,
            boolean statefulReconnectActive,
            int sentFramesAtCallback) {}

    /** Recording {@link SessionCallbacks} verifying handshake ordering, intake pauses, and terminal handoff. */
    static final class RecordingCallbacks implements SessionCallbacks {

        private final RecordingTransportOutput output;
        final List<HandshakeEvent> handshakes = new ArrayList<>();
        final List<Boolean> intakePauses = new ArrayList<>();
        final List<TerminalHandoff> closingHandoffs = new ArrayList<>();
        int closedCount;
        CompletableFuture<Void> closingGate;

        /**
         * Creates callbacks linked to {@code output} so handshake ordering relative to writes is captured.
         *
         * @param output paired transport output
         */
        RecordingCallbacks(RecordingTransportOutput output) {
            this.output = output;
        }

        /** Records handshake acceptance metadata and current sent frame count. */
        @Override
        public void onHandshakeAccepted(
                long epoch,
                String protocolName,
                int protocolVersion,
                Format transferFormat,
                boolean statefulReconnectActive) {
            handshakes.add(new HandshakeEvent(
                    epoch, protocolName, protocolVersion, transferFormat, statefulReconnectActive, output.sent.size()));
        }

        /** Records intake pause/resume transitions. */
        @Override
        public void onIntakePaused(long epoch, boolean paused) {
            intakePauses.add(paused);
        }

        /** Records terminal handoff and returns either an immediately completed stage or {@link #closingGate}. */
        @Override
        public CompletionStage<Void> onSessionClosing(TerminalHandoff handoff) {
            closingHandoffs.add(handoff);
            return closingGate != null ? closingGate : CompletableFuture.completedStage(null);
        }

        /** Increments the closed callback counter. */
        @Override
        public void onSessionClosed() {
            closedCount++;
        }
    }

    /** Helper container bundling one {@link HubSession} with its deterministic test collaborators. */
    static final class SessionFixture {
        final ManualClock clock = new ManualClock();
        final ManualScheduler scheduler = new ManualScheduler(clock);
        final ManualExecutor appExecutor = new ManualExecutor();
        final RecordingTransportOutput output = new RecordingTransportOutput();
        final RecordingCallbacks callbacks = new RecordingCallbacks(output);
        final HubDirectory directory;
        final HubSession session;

        /**
         * Builds a deterministic session fixture for the supplied endpoint, options, and transport parameters.
         *
         * @param endpoint endpoint descriptor
         * @param options server options
         * @param identity initial caller identity
         * @param connectionId logical connection identifier
         * @param transportKind transport kind
         * @param statefulNegotiated whether stateful reconnect was negotiated
         */
        SessionFixture(
                EndpointDescriptor endpoint,
                ServerOptions options,
                HubIdentity identity,
                String connectionId,
                TransportKind transportKind,
                boolean statefulNegotiated) {
            this.directory = new HubDirectory(endpoint.path(), FAILURES);
            this.session = new HubSession(
                    endpoint,
                    directory,
                    options,
                    identity,
                    connectionId,
                    1L,
                    transportKind,
                    statefulNegotiated,
                    output,
                    callbacks,
                    JsonBodyCodec.INSTANCE,
                    MessagePackBodyCodec.INSTANCE,
                    appExecutor,
                    scheduler,
                    FAILURES,
                    clock,
                    null);
        }

        /** Pumps both scheduler and application executor until quiescent. */
        void pump() {
            scheduler.pumpUntilIdle(appExecutor);
        }

        /**
         * Performs a standard handshake for {@code protocol} and {@code version} and pumps until {@code ACTIVE}.
         *
         * @param protocol JSON or MessagePack
         * @param version protocol version (1 or 2)
         */
        void completeHandshake(HubProtocol protocol, int version) {
            session.receive(1L, ByteBuffer.wrap(handshakeRequestBytes(protocol.wireName(), version)));
            pump();
        }

        /**
         * Delivers one encoded inbound {@link WireMessage} on epoch 1 and pumps until quiescent.
         *
         * @param protocol active protocol
         * @param msg inbound message
         */
        void sendInbound(HubProtocol protocol, WireMessage msg) {
            session.receive(1L, ByteBuffer.wrap(encodeMessage(protocol, msg)));
            pump();
        }
    }
}
