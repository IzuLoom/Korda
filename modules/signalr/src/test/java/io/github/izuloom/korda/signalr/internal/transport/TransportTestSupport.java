package io.github.izuloom.korda.signalr.internal.transport;

import io.github.izuloom.korda.signalr.HubAccess;
import io.github.izuloom.korda.signalr.HubCall;
import io.github.izuloom.korda.signalr.HubFailure;
import io.github.izuloom.korda.signalr.HubIdentity;
import io.github.izuloom.korda.signalr.ServerOptions;
import io.github.izuloom.korda.signalr.internal.binding.EndpointCatalog;
import io.github.izuloom.korda.signalr.internal.binding.EndpointDescriptor;
import io.github.izuloom.korda.signalr.internal.binding.FailureFactory;
import io.github.izuloom.korda.signalr.internal.binding.ValueChecks;
import io.github.izuloom.korda.signalr.spi.Exchange;
import io.github.izuloom.korda.signalr.spi.Format;
import io.github.izuloom.korda.signalr.spi.SocketListener;
import io.github.izuloom.korda.signalr.spi.SocketWriter;
import io.github.izuloom.korda.signalr.spi.TransportRequest;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Constructor;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Delayed;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic test doubles for clocks, schedulers, entropy, exchanges, WebSocket writers, and hub sessions used
 * across SR-HTTP and SR-C03/SR-C06 tests.
 */
final class TransportTestSupport {

    private static final Pattern JSON_STRING_FIELD = Pattern.compile("\"([^\"]+)\":\"([^\"]*)\"");
    private static final Pattern JSON_INT_FIELD = Pattern.compile("\"([^\"]+)\":(-?\\d+)");

    /** Prevents instantiation of this static test utility holder. */
    private TransportTestSupport() {}

    /**
     * Constructs a {@link FailureFactory} producing real {@link HubFailure} instances via the package-private
     * factory path for test assertions without touching production root classes.
     *
     * @return test failure factory
     */
    static FailureFactory failureFactory() {
        return (code, summary) -> {
            try {
                Constructor<HubFailure> ctor = HubFailure.class.getDeclaredConstructor(HubFailure.Code.class, String.class);
                ctor.setAccessible(true);
                return ctor.newInstance(code, summary);
            } catch (ReflectiveOperationException ex) {
                throw new AssertionError("Unable to construct HubFailure in test", ex);
            }
        };
    }

    /**
     * Creates a standard authenticated test {@link HubIdentity}.
     *
     * @param subject subject identifier
     * @param tenant tenant identifier
     * @param userId optional routing user ID
     * @param claims claim map
     * @param expiresAt optional UTC expiration instant
     * @return immutable hub identity
     */
    static HubIdentity authIdentity(
            String subject,
            String tenant,
            String userId,
            Map<String, List<String>> claims,
            Instant expiresAt) {
        return new HubIdentity(
                true,
                "https://issuer.example",
                tenant,
                subject,
                Optional.ofNullable(userId),
                claims,
                Optional.ofNullable(expiresAt));
    }

    /**
     * Creates a default permissive {@link HubAccess} allowing all connections and invocations and using default
     * refresh semantics.
     *
     * @return permissive hub access policy
     */
    static HubAccess allowAllAccess() {
        return new HubAccess() {
            /**
             * Allows every connection attempt.
             *
             * @param path endpoint path
             * @param identity verified caller identity
             * @return {@code true}
             */
            @Override
            public boolean allowConnection(String path, HubIdentity identity) {
                return true;
            }

            /**
             * Allows every invocation attempt.
             *
             * @param call hub call
             * @param target canonical target name
             * @return {@code true}
             */
            @Override
            public boolean allowInvocation(HubCall call, String target) {
                return true;
            }
        };
    }

    /**
     * Builds an immutable {@link EndpointDescriptor} with configurable flags and no targets.
     *
     * @param path canonical endpoint path
     * @param access authorization policy
     * @param statefulReconnect whether stateful reconnect is enabled
     * @param authRefresh whether authentication refresh is enabled
     * @param closeOnAuthExpiry whether connections close on UTC credential expiry
     * @return immutable endpoint descriptor
     */
    static EndpointDescriptor endpoint(
            String path,
            HubAccess access,
            boolean statefulReconnect,
            boolean authRefresh,
            boolean closeOnAuthExpiry) {
        return new EndpointDescriptor(
                path,
                access,
                ValueChecks.noOpLifecycle(),
                statefulReconnect,
                authRefresh,
                closeOnAuthExpiry,
                Map.of());
    }

    /**
     * Creates a deterministic {@link TransportEngine} wired to the supplied endpoints, clock, scheduler, entropy, and
     * session factory.
     *
     * @param endpoints registered endpoint descriptors
     * @param sessionFactory session factory double
     * @param clock manual monotonic + UTC clock
     * @param scheduler deterministic scheduler
     * @param entropy scripted random byte source
     * @return configured transport engine
     */
    static TransportEngine createEngine(
            List<EndpointDescriptor> endpoints,
            SessionFactory sessionFactory,
            ManualClock clock,
            DeterministicScheduler scheduler,
            Consumer<byte[]> entropy) {
        return new TransportEngine(
                new EndpointCatalog(endpoints),
                ServerOptions.defaults(),
                sessionFactory,
                Runnable::run,
                scheduler,
                failureFactory(),
                clock::nanoTime,
                clock::utcNow,
                entropy);
    }

    /**
     * Extracts a JSON string property from a compact JSON object in tests.
     *
     * @param json compact JSON payload
     * @param key property name
     * @return string value, or {@code null} if absent
     */
    static String extractJsonString(String json, String key) {
        Matcher matcher = JSON_STRING_FIELD.matcher(json);
        while (matcher.find()) {
            if (matcher.group(1).equals(key)) {
                return matcher.group(2);
            }
        }
        return null;
    }

    /**
     * Extracts a JSON integer property from a compact JSON object in tests.
     *
     * @param json compact JSON payload
     * @param key property name
     * @return parsed integer, or {@code null} if absent
     */
    static Integer extractJsonInt(String json, String key) {
        Matcher matcher = JSON_INT_FIELD.matcher(json);
        while (matcher.find()) {
            if (matcher.group(1).equals(key)) {
                return Integer.parseInt(matcher.group(2));
            }
        }
        return null;
    }

    /**
     * Awaits a completion stage synchronously within 5 seconds for deterministic test assertions.
     *
     * @param stage completion stage to wait for
     */
    static void await(CompletionStage<Void> stage) {
        try {
            stage.toCompletableFuture().get(5, TimeUnit.SECONDS);
        } catch (Exception ex) {
            throw new AssertionError("Stage did not complete cleanly", ex);
        }
    }

    /**
     * Independent monotonic nanosecond and UTC instant clocks for deterministic boundary tests.
     */
    static final class ManualClock {
        private final AtomicLong nanos = new AtomicLong(1_000_000_000L);
        private final AtomicReference<Instant> utc = new AtomicReference<>(Instant.parse("2026-06-01T12:00:00Z"));

        /** Creates a manual clock initialized to deterministic non-zero monotonic and UTC values. */
        ManualClock() {}

        /**
         * Returns current monotonic nanoseconds.
         *
         * @return monotonic time in nanoseconds
         */
        long nanoTime() {
            return nanos.get();
        }

        /**
         * Returns current UTC instant.
         *
         * @return UTC instant
         */
        Instant utcNow() {
            return utc.get();
        }

        /**
         * Advances the monotonic clock only by {@code millis} milliseconds.
         *
         * @param millis milliseconds to advance
         */
        void advanceMillis(long millis) {
            nanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(millis));
        }

        /**
         * Advances the UTC clock only by {@code duration}.
         *
         * @param duration duration to advance
         */
        void advanceUtc(Duration duration) {
            utc.updateAndGet(cur -> cur.plus(duration));
        }

        /**
         * Advances both monotonic and UTC clocks together by {@code millis} milliseconds.
         *
         * @param millis milliseconds to advance
         */
        void advanceBothMillis(long millis) {
            advanceMillis(millis);
            advanceUtc(Duration.ofMillis(millis));
        }
    }

    /**
     * Deterministic entropy generator supporting scripted colliding sequences followed by sequential unique 128-bit
     * values, while counting total calls.
     */
    static final class ScriptedEntropy implements Consumer<byte[]> {

        private final ArrayDeque<byte[]> scripted = new ArrayDeque<>();
        private final AtomicLong counter = new AtomicLong(1L);
        private final AtomicInteger calls = new AtomicInteger(0);

        /** Creates a deterministic sequential entropy source. */
        ScriptedEntropy() {}

        /**
         * Enqueues a fixed 16-byte value to be returned on the next {@link #accept(byte[])} call.
         *
         * @param bytes exact 16-byte array
         */
        void enqueue(byte[] bytes) {
            scripted.addLast(bytes.clone());
        }

        /**
         * Returns how many times random bytes were requested.
         *
         * @return invocation count
         */
        int callCount() {
            return calls.get();
        }

        /**
         * Fills {@code target} from the scripted queue or a deterministic counter.
         *
         * @param target destination byte array
         */
        @Override
        public void accept(byte[] target) {
            calls.incrementAndGet();
            byte[] next = scripted.pollFirst();
            if (next != null) {
                System.arraycopy(next, 0, target, 0, Math.min(next.length, target.length));
                return;
            }
            long value = counter.getAndIncrement();
            Arrays.fill(target, (byte) 0);
            for (int i = 0; i < 8 && i < target.length; i++) {
                target[target.length - 1 - i] = (byte) (value >>> (i * 8));
            }
        }
    }

    /**
     * Deterministic {@link ScheduledExecutorService} coupled to {@link ManualClock} allowing exact due execution,
     * early firing, overdue firing, and simulated rejection.
     */
    static final class DeterministicScheduler implements ScheduledExecutorService {

        private final ManualClock clock;
        private final PriorityQueue<ScheduledTask> queue = new PriorityQueue<>(
                Comparator.comparingLong((ScheduledTask t) -> t.dueNanos).thenComparingLong(t -> t.seq));
        private final AtomicLong seqGen = new AtomicLong();
        private final AtomicBoolean rejectSubmissions = new AtomicBoolean(false);
        private boolean shutdown = false;

        /**
         * Creates a deterministic scheduler reading time from {@code clock}.
         *
         * @param clock manual monotonic clock
         */
        DeterministicScheduler(ManualClock clock) {
            this.clock = clock;
        }

        /**
         * Enables or disables simulated {@link RejectedExecutionException} on future schedule calls.
         *
         * @param reject {@code true} to reject submissions
         */
        void setRejectSubmissions(boolean reject) {
            rejectSubmissions.set(reject);
        }

        /**
         * Runs all non-cancelled tasks whose scheduled due time is at or before {@code clock.nanoTime()}.
         *
         * @return number of tasks executed
         */
        int runDueTasks() {
            int ran = 0;
            while (true) {
                ScheduledTask next;
                synchronized (queue) {
                    ScheduledTask head = queue.peek();
                    if (head == null || head.dueNanos > clock.nanoTime()) {
                        break;
                    }
                    next = queue.poll();
                }
                if (next.cancelled.get()) {
                    continue;
                }
                next.runnable.run();
                ran++;
            }
            return ran;
        }

        /**
         * Runs the earliest pending non-cancelled task immediately regardless of its scheduled due time (for testing
         * early-fire rescheduling and overdue stale callbacks).
         *
         * @return {@code true} if a task was executed
         */
        boolean fireNextTaskEarly() {
            ScheduledTask next;
            synchronized (queue) {
                while ((next = queue.poll()) != null && next.cancelled.get()) {
                    // skip cancelled
                }
            }
            if (next == null) {
                return false;
            }
            next.runnable.run();
            return true;
        }

        /**
         * Schedules a one-shot command at {@code clock.nanoTime() + delay}.
         *
         * @param command task to schedule
         * @param delay non-negative delay
         * @param unit time unit
         * @return cancellable scheduled future
         */
        @Override
        public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
            if (shutdown || rejectSubmissions.get()) {
                throw new RejectedExecutionException("DeterministicScheduler rejected task");
            }
            long delayNanos = unit.toNanos(Math.max(0L, delay));
            long due = clock.nanoTime() + delayNanos;
            ScheduledTask task = new ScheduledTask(command, due, seqGen.getAndIncrement());
            synchronized (queue) {
                queue.add(task);
            }
            return task;
        }

        /**
         * Unsupported callable schedule overload for tests.
         *
         * @param callable callable task
         * @param delay delay
         * @param unit time unit
         * @param <V> result type
         * @return never returns
         */
        @Override
        public <V> ScheduledFuture<V> schedule(Callable<V> callable, long delay, TimeUnit unit) {
            throw new UnsupportedOperationException();
        }

        /**
         * Unsupported fixed-rate schedule overload for tests.
         *
         * @param command task
         * @param initialDelay initial delay
         * @param period period
         * @param unit time unit
         * @return never returns
         */
        @Override
        public ScheduledFuture<?> scheduleAtFixedRate(Runnable command, long initialDelay, long period, TimeUnit unit) {
            throw new UnsupportedOperationException();
        }

        /**
         * Unsupported fixed-delay schedule overload for tests.
         *
         * @param command task
         * @param initialDelay initial delay
         * @param delay delay
         * @param unit time unit
         * @return never returns
         */
        @Override
        public ScheduledFuture<?> scheduleWithFixedDelay(
                Runnable command, long initialDelay, long delay, TimeUnit unit) {
            throw new UnsupportedOperationException();
        }

        /** Marks this scheduler shut down. */
        @Override
        public void shutdown() {
            shutdown = true;
        }

        /**
         * Marks this scheduler shut down and clears pending tasks.
         *
         * @return empty list
         */
        @Override
        public List<Runnable> shutdownNow() {
            shutdown = true;
            synchronized (queue) {
                queue.clear();
            }
            return List.of();
        }

        /**
         * Returns whether this scheduler has been shut down.
         *
         * @return {@code true} if shut down
         */
        @Override
        public boolean isShutdown() {
            return shutdown;
        }

        /**
         * Returns whether this scheduler has terminated.
         *
         * @return {@code true} if shut down
         */
        @Override
        public boolean isTerminated() {
            return shutdown;
        }

        /**
         * Immediately returns shutdown state without blocking.
         *
         * @param timeout timeout
         * @param unit unit
         * @return {@code true} if shut down
         */
        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) {
            return shutdown;
        }

        /**
         * Unsupported submit overload.
         *
         * @param task callable
         * @param <T> type
         * @return never returns
         */
        @Override
        public <T> Future<T> submit(Callable<T> task) {
            throw new UnsupportedOperationException();
        }

        /**
         * Unsupported submit overload.
         *
         * @param task runnable
         * @param result result
         * @param <T> type
         * @return never returns
         */
        @Override
        public <T> Future<T> submit(Runnable task, T result) {
            throw new UnsupportedOperationException();
        }

        /**
         * Unsupported submit overload.
         *
         * @param task runnable
         * @return never returns
         */
        @Override
        public Future<?> submit(Runnable task) {
            throw new UnsupportedOperationException();
        }

        /**
         * Unsupported invokeAll overload.
         *
         * @param tasks callables
         * @param <T> type
         * @return never returns
         */
        @Override
        public <T> List<Future<T>> invokeAll(Collection<? extends Callable<T>> tasks) {
            throw new UnsupportedOperationException();
        }

        /**
         * Unsupported invokeAll overload.
         *
         * @param tasks callables
         * @param timeout timeout
         * @param unit unit
         * @param <T> type
         * @return never returns
         */
        @Override
        public <T> List<Future<T>> invokeAll(Collection<? extends Callable<T>> tasks, long timeout, TimeUnit unit) {
            throw new UnsupportedOperationException();
        }

        /**
         * Unsupported invokeAny overload.
         *
         * @param tasks callables
         * @param <T> type
         * @return never returns
         */
        @Override
        public <T> T invokeAny(Collection<? extends Callable<T>> tasks) {
            throw new UnsupportedOperationException();
        }

        /**
         * Unsupported invokeAny overload.
         *
         * @param tasks callables
         * @param timeout timeout
         * @param unit unit
         * @param <T> type
         * @return never returns
         */
        @Override
        public <T> T invokeAny(Collection<? extends Callable<T>> tasks, long timeout, TimeUnit unit) {
            throw new UnsupportedOperationException();
        }

        /**
         * Runs an immediate command inline.
         *
         * @param command task
         */
        @Override
        public void execute(Runnable command) {
            if (shutdown || rejectSubmissions.get()) {
                throw new RejectedExecutionException();
            }
            command.run();
        }

        /** Scheduled future entry tracked in {@link DeterministicScheduler}. */
        private final class ScheduledTask implements ScheduledFuture<Object> {
            private final Runnable runnable;
            private final long dueNanos;
            private final long seq;
            private final AtomicBoolean cancelled = new AtomicBoolean(false);

            /**
             * Creates a scheduled task record.
             *
             * @param runnable task body
             * @param dueNanos due monotonic timestamp
             * @param seq FIFO tie-breaker sequence
             */
            private ScheduledTask(Runnable runnable, long dueNanos, long seq) {
                this.runnable = runnable;
                this.dueNanos = dueNanos;
                this.seq = seq;
            }

            /**
             * Returns remaining delay relative to {@code clock.nanoTime()}.
             *
             * @param unit desired time unit
             * @return remaining delay
             */
            @Override
            public long getDelay(TimeUnit unit) {
                return unit.convert(dueNanos - clock.nanoTime(), TimeUnit.NANOSECONDS);
            }

            /**
             * Orders delayed tasks by due timestamp.
             *
             * @param other other delayed item
             * @return comparison result
             */
            @Override
            public int compareTo(Delayed other) {
                return Long.compare(getDelay(TimeUnit.NANOSECONDS), other.getDelay(TimeUnit.NANOSECONDS));
            }

            /**
             * Cancels this scheduled task and removes it from the queue.
             *
             * @param mayInterruptIfRunning unused
             * @return {@code true} if cancelled by this call
             */
            @Override
            public boolean cancel(boolean mayInterruptIfRunning) {
                if (cancelled.compareAndSet(false, true)) {
                    synchronized (queue) {
                        queue.remove(this);
                    }
                    return true;
                }
                return false;
            }

            /**
             * Returns whether this task was cancelled.
             *
             * @return {@code true} if cancelled
             */
            @Override
            public boolean isCancelled() {
                return cancelled.get();
            }

            /**
             * Returns whether this task is cancelled.
             *
             * @return {@code true} if cancelled
             */
            @Override
            public boolean isDone() {
                return cancelled.get();
            }

            /**
             * Unsupported blocking get.
             *
             * @return never returns
             */
            @Override
            public Object get() throws InterruptedException, ExecutionException {
                throw new UnsupportedOperationException();
            }

            /**
             * Unsupported timed blocking get.
             *
             * @param timeout timeout
             * @param unit unit
             * @return never returns
             */
            @Override
            public Object get(long timeout, TimeUnit unit) {
                throw new UnsupportedOperationException();
            }
        }
    }

    /**
     * Recorded WebSocket frame sent through {@link ScriptedSocketWriter}.
     *
     * @param format WebSocket message format
     * @param bytes copied payload bytes
     */
    record SentWsFrame(Format format, byte[] bytes) {}

    /**
     * Controllable {@link SocketWriter} double recording sent frames, close codes, and allowing delayed send/close
     * completion.
     */
    static final class ScriptedSocketWriter implements SocketWriter {

        private final List<SentWsFrame> sentFrames = new CopyOnWriteArrayList<>();
        private final ArrayDeque<CompletableFuture<Void>> pendingSends = new ArrayDeque<>();
        private final AtomicBoolean delaySends = new AtomicBoolean(false);
        private final AtomicBoolean delayClose = new AtomicBoolean(false);
        private final AtomicReference<CompletableFuture<Void>> pendingClose = new AtomicReference<>();
        private final AtomicInteger closeCode = new AtomicInteger(-1);
        private final AtomicReference<String> closeReason = new AtomicReference<>();
        private final AtomicInteger closeCalls = new AtomicInteger(0);

        /** Creates a scripted socket writer completing sends and closes immediately by default. */
        ScriptedSocketWriter() {}

        /**
         * Configures whether subsequent sends stall until manually completed via {@link #completeNextSend()}.
         *
         * @param delay {@code true} to hold sends pending
         */
        void setDelaySends(boolean delay) {
            delaySends.set(delay);
        }

        /**
         * Configures whether close stalls until manually completed via {@link #completeClose()}.
         *
         * @param delay {@code true} to hold close pending
         */
        void setDelayClose(boolean delay) {
            delayClose.set(delay);
        }

        /**
         * Records a sent WebSocket message without mutating {@code bytes}'s position.
         *
         * @param format payload format
         * @param bytes borrowed buffer
         * @return send completion stage
         */
        @Override
        public CompletionStage<Void> send(Format format, ByteBuffer bytes) {
            int posBefore = bytes.position();
            ByteBuffer dup = bytes.duplicate();
            byte[] copy = new byte[dup.remaining()];
            dup.get(copy);
            if (bytes.position() != posBefore) {
                throw new AssertionError("SocketWriter mutated buffer position");
            }
            sentFrames.add(new SentWsFrame(format, copy));
            if (delaySends.get()) {
                CompletableFuture<Void> f = new CompletableFuture<>();
                synchronized (pendingSends) {
                    pendingSends.addLast(f);
                }
                return f;
            }
            return CompletableFuture.completedStage(null);
        }

        /**
         * Records a close handshake call.
         *
         * @param code WebSocket close status code
         * @param reason public close reason
         * @return close completion stage
         */
        @Override
        public CompletionStage<Void> close(int code, String reason) {
            closeCalls.incrementAndGet();
            closeCode.compareAndSet(-1, code);
            closeReason.compareAndSet(null, reason);
            if (delayClose.get()) {
                CompletableFuture<Void> f = new CompletableFuture<>();
                pendingClose.compareAndSet(null, f);
                return pendingClose.get();
            }
            return CompletableFuture.completedStage(null);
        }

        /**
         * Completes the oldest held send stage normally.
         *
         * @return {@code true} if a pending send was completed
         */
        boolean completeNextSend() {
            CompletableFuture<Void> f;
            synchronized (pendingSends) {
                f = pendingSends.pollFirst();
            }
            return f != null && f.complete(null);
        }

        /**
         * Fails the oldest held send stage exceptionally.
         *
         * @param error failure cause
         * @return {@code true} if a pending send was failed
         */
        boolean failNextSend(Throwable error) {
            CompletableFuture<Void> f;
            synchronized (pendingSends) {
                f = pendingSends.pollFirst();
            }
            return f != null && f.completeExceptionally(error);
        }

        /**
         * Completes a held close handshake stage normally.
         *
         * @return {@code true} if a pending close was completed
         */
        boolean completeClose() {
            CompletableFuture<Void> f = pendingClose.get();
            return f != null && f.complete(null);
        }

        /**
         * Returns all recorded outbound WebSocket frames in order.
         *
         * @return unmodifiable list of sent frames
         */
        List<SentWsFrame> sentFrames() {
            return List.copyOf(sentFrames);
        }

        /**
         * Returns the recorded close status code, or {@code -1} if close was not called.
         *
         * @return close code
         */
        int closeCode() {
            return closeCode.get();
        }

        /**
         * Returns the recorded close reason.
         *
         * @return close reason, or {@code null}
         */
        String closeReason() {
            return closeReason.get();
        }

        /**
         * Returns how many times {@link #close(int, String)} was invoked.
         *
         * @return close invocation count
         */
        int closeCalls() {
            return closeCalls.get();
        }
    }

    /**
     * Controllable {@link Exchange} test double supporting caller-thread assertions, delayed reads/writes/upgrades,
     * reentrant {@code onOpen}, synchronous {@code cancelRead} races, and exact byte/header inspection.
     */
    static final class ScriptedExchange implements Exchange {

        private final TransportRequest request;
        private final CompletableFuture<Void> disconnected = new CompletableFuture<>();
        private final ByteArrayOutputStream writtenBody = new ByteArrayOutputStream();
        private final List<byte[]> writeChunks = new CopyOnWriteArrayList<>();
        private final List<Boolean> flushFlags = new CopyOnWriteArrayList<>();
        private final AtomicInteger status = new AtomicInteger(-1);
        private final AtomicReference<Map<String, String>> responseHeaders = new AtomicReference<>(Map.of());
        private final AtomicInteger startCalls = new AtomicInteger(0);
        private final AtomicInteger upgradeCalls = new AtomicInteger(0);
        private final AtomicInteger abortCalls = new AtomicInteger(0);
        private final AtomicInteger cancelReadCalls = new AtomicInteger(0);
        private final AtomicReference<Thread> decisionThread = new AtomicReference<>();
        private final AtomicReference<SocketListener> capturedListener = new AtomicReference<>();
        private final ScriptedSocketWriter socketWriter = new ScriptedSocketWriter();

        private CompletableFuture<ByteBuffer> bodyFuture;
        private int readLimitObserved = -1;
        private Runnable onCancelReadHook;
        private CompletableFuture<Void> customStartFuture;
        private final ArrayDeque<CompletableFuture<Void>> writeFutures = new ArrayDeque<>();
        private boolean delayWrites = false;
        private boolean reentrantWsOpen = false;
        private boolean delayWsUpgrade = false;
        private CompletableFuture<SocketWriter> wsUpgradeFuture;
        private Throwable failNextWriteError;

        /**
         * Creates a scripted exchange for {@code request}.
         *
         * @param request immutable transport request snapshot
         */
        ScriptedExchange(TransportRequest request) {
            this.request = request;
        }

        /**
         * Supplies an immediate UTF-8 request body to return from {@link #readBody(int)}.
         *
         * @param utf8Body UTF-8 request body
         * @return this exchange for chaining
         */
        ScriptedExchange withBody(String utf8Body) {
            return withBodyBytes(utf8Body.getBytes(StandardCharsets.UTF_8));
        }

        /**
         * Supplies an immediate binary request body to return from {@link #readBody(int)}.
         *
         * @param bytes raw body bytes
         * @return this exchange for chaining
         */
        ScriptedExchange withBodyBytes(byte[] bytes) {
            this.bodyFuture = CompletableFuture.completedFuture(ByteBuffer.wrap(bytes.clone()).asReadOnlyBuffer());
            return this;
        }

        /**
         * Supplies an externally controllable {@link CompletableFuture} for {@link #readBody(int)}.
         *
         * @param future controllable body future
         * @return this exchange for chaining
         */
        ScriptedExchange withPendingBody(CompletableFuture<ByteBuffer> future) {
            this.bodyFuture = future;
            return this;
        }

        /**
         * Configures a callback executed synchronously inside {@link #cancelRead()}.
         *
         * @param hook callback run inside cancelRead
         * @return this exchange for chaining
         */
        ScriptedExchange withOnCancelReadHook(Runnable hook) {
            this.onCancelReadHook = hook;
            return this;
        }

        /**
         * Configures an explicit start completion future (for simulating start failure or delay).
         *
         * @param future start completion future
         * @return this exchange for chaining
         */
        ScriptedExchange withStartFuture(CompletableFuture<Void> future) {
            this.customStartFuture = future;
            return this;
        }

        /**
         * Configures whether {@link #write(ByteBuffer, boolean)} stages stall until manually completed.
         *
         * @param delay {@code true} to hold writes pending
         * @return this exchange for chaining
         */
        ScriptedExchange withDelayWrites(boolean delay) {
            this.delayWrites = delay;
            return this;
        }

        /**
         * Configures the next {@link #write(ByteBuffer, boolean)} to fail with {@code error}.
         *
         * @param error write error
         * @return this exchange for chaining
         */
        ScriptedExchange failWritesWith(Throwable error) {
            this.failNextWriteError = error;
            return this;
        }

        /**
         * Configures WebSocket {@link #upgrade(SocketListener)} to invoke {@code onOpen} reentrantly before returning.
         *
         * @param reentrant {@code true} for reentrant open
         * @return this exchange for chaining
         */
        ScriptedExchange withReentrantWsOpen(boolean reentrant) {
            this.reentrantWsOpen = reentrant;
            return this;
        }

        /**
         * Configures WebSocket {@link #upgrade(SocketListener)} to remain pending until manually completed or failed.
         *
         * @param delay {@code true} to hold upgrade pending
         * @return this exchange for chaining
         */
        ScriptedExchange withDelayWsUpgrade(boolean delay) {
            this.delayWsUpgrade = delay;
            return this;
        }

        /**
         * Returns the immutable request snapshot.
         *
         * @return transport request
         */
        @Override
        public TransportRequest request() {
            return request;
        }

        /**
         * Returns the scripted body stage and records the requested limit.
         *
         * @param limit body octet limit
         * @return body completion stage
         */
        @Override
        public CompletionStage<ByteBuffer> readBody(int limit) {
            this.readLimitObserved = limit;
            if (bodyFuture == null) {
                return CompletableFuture.completedStage(ByteBuffer.allocate(0).asReadOnlyBuffer());
            }
            return bodyFuture;
        }

        /**
         * Records {@code cancelRead()} and runs any configured synchronous hook.
         */
        @Override
        public void cancelRead() {
            cancelReadCalls.incrementAndGet();
            if (onCancelReadHook != null) {
                onCancelReadHook.run();
            }
        }

        /**
         * Records HTTP response start status, headers, and calling thread.
         *
         * @param code HTTP status code
         * @param headers immutable response headers
         * @return start completion stage
         */
        @Override
        public CompletionStage<Void> start(int code, Map<String, String> headers) {
            startCalls.incrementAndGet();
            decisionThread.compareAndSet(null, Thread.currentThread());
            status.set(code);
            responseHeaders.set(Collections.unmodifiableMap(new LinkedHashMap<>(headers)));
            if (customStartFuture != null) {
                return customStartFuture;
            }
            return CompletableFuture.completedStage(null);
        }

        /**
         * Records written bytes and flush flag without mutating {@code bytes}'s position.
         *
         * @param bytes borrowed buffer slice
         * @param flush flush flag
         * @return write completion stage
         */
        @Override
        public CompletionStage<Void> write(ByteBuffer bytes, boolean flush) {
            if (failNextWriteError != null) {
                return CompletableFuture.failedStage(failNextWriteError);
            }
            int pos = bytes.position();
            ByteBuffer dup = bytes.duplicate();
            byte[] copy = new byte[dup.remaining()];
            dup.get(copy);
            if (bytes.position() != pos) {
                throw new AssertionError("Exchange.write mutated buffer position");
            }
            synchronized (writtenBody) {
                writtenBody.writeBytes(copy);
            }
            writeChunks.add(copy);
            flushFlags.add(flush);
            if (delayWrites) {
                CompletableFuture<Void> f = new CompletableFuture<>();
                synchronized (writeFutures) {
                    writeFutures.addLast(f);
                }
                return f;
            }
            return CompletableFuture.completedStage(null);
        }

        /**
         * Claims WebSocket upgrade synchronously on the calling thread and delivers {@code onOpen} according to
         * configured mode.
         *
         * @param listener server socket listener
         * @return upgrade completion stage
         */
        @Override
        public CompletionStage<SocketWriter> upgrade(SocketListener listener) {
            upgradeCalls.incrementAndGet();
            decisionThread.compareAndSet(null, Thread.currentThread());
            capturedListener.set(listener);
            if (delayWsUpgrade) {
                wsUpgradeFuture = new CompletableFuture<>();
                return wsUpgradeFuture;
            }
            if (reentrantWsOpen) {
                listener.onOpen(socketWriter);
                return CompletableFuture.completedStage(socketWriter);
            }
            CompletableFuture<SocketWriter> stage = CompletableFuture.completedFuture(socketWriter);
            listener.onOpen(socketWriter);
            return stage;
        }

        /**
         * Completes a held WebSocket upgrade normally and triggers {@link SocketListener#onOpen(SocketWriter)}.
         */
        void completeWsUpgrade() {
            SocketListener listener = capturedListener.get();
            if (listener != null) {
                listener.onOpen(socketWriter);
            }
            if (wsUpgradeFuture != null) {
                wsUpgradeFuture.complete(socketWriter);
            }
        }

        /**
         * Fails a held WebSocket upgrade before {@code onOpen}.
         *
         * @param failure upgrade failure
         */
        void failWsUpgrade(Throwable failure) {
            if (wsUpgradeFuture != null) {
                wsUpgradeFuture.completeExceptionally(failure);
            }
        }

        /**
         * Returns the disconnect observation stage.
         *
         * @return disconnect stage
         */
        @Override
        public CompletionStage<Void> disconnected() {
            return disconnected;
        }

        /**
         * Triggers peer disconnect notification.
         */
        void triggerDisconnect() {
            disconnected.complete(null);
        }

        /**
         * Records abort and completes disconnect stage.
         */
        @Override
        public void abort() {
            abortCalls.incrementAndGet();
            disconnected.complete(null);
        }

        /**
         * Completes the oldest held HTTP write stage normally.
         *
         * @return {@code true} if a pending write was completed
         */
        boolean completeNextWrite() {
            CompletableFuture<Void> f;
            synchronized (writeFutures) {
                f = writeFutures.pollFirst();
            }
            return f != null && f.complete(null);
        }

        /**
         * Fails the oldest held HTTP write stage exceptionally.
         *
         * @param err write error
         * @return {@code true} if a pending write was failed
         */
        boolean failNextWrite(Throwable err) {
            CompletableFuture<Void> f;
            synchronized (writeFutures) {
                f = writeFutures.pollFirst();
            }
            return f != null && f.completeExceptionally(err);
        }

        /**
         * Returns the recorded HTTP status code, or {@code -1} if {@code start} was never invoked.
         *
         * @return HTTP status code
         */
        int status() {
            return status.get();
        }

        /**
         * Returns the recorded HTTP response headers.
         *
         * @return immutable response header map
         */
        Map<String, String> headers() {
            return responseHeaders.get();
        }

        /**
         * Returns the concatenated response body bytes.
         *
         * @return body bytes
         */
        byte[] bodyBytes() {
            synchronized (writtenBody) {
                return writtenBody.toByteArray();
            }
        }

        /**
         * Returns the concatenated response body decoded as UTF-8.
         *
         * @return UTF-8 body text
         */
        String bodyUtf8() {
            return new String(bodyBytes(), StandardCharsets.UTF_8);
        }

        /**
         * Returns individual written byte chunks in call order.
         *
         * @return list of chunks
         */
        List<byte[]> writeChunks() {
            return List.copyOf(writeChunks);
        }

        /**
         * Returns flush flags passed to {@link #write(ByteBuffer, boolean)} in order.
         *
         * @return list of flush flags
         */
        List<Boolean> flushFlags() {
            return List.copyOf(flushFlags);
        }

        /**
         * Returns how many times {@link #start(int, Map)} was invoked.
         *
         * @return start call count
         */
        int startCalls() {
            return startCalls.get();
        }

        /**
         * Returns how many times {@link #upgrade(SocketListener)} was invoked.
         *
         * @return upgrade call count
         */
        int upgradeCalls() {
            return upgradeCalls.get();
        }

        /**
         * Returns how many times {@link #abort()} was invoked.
         *
         * @return abort call count
         */
        int abortCalls() {
            return abortCalls.get();
        }

        /**
         * Returns how many times {@link #cancelRead()} was invoked.
         *
         * @return cancelRead call count
         */
        int cancelReadCalls() {
            return cancelReadCalls.get();
        }

        /**
         * Returns the thread that invoked the first {@code start} or {@code upgrade} decision.
         *
         * @return decision thread
         */
        Thread decisionThread() {
            return decisionThread.get();
        }

        /**
         * Returns the body read limit passed to {@link #readBody(int)}.
         *
         * @return observed read limit
         */
        int readLimitObserved() {
            return readLimitObserved;
        }

        /**
         * Returns the captured WebSocket {@link SocketListener}.
         *
         * @return captured socket listener, or {@code null}
         */
        SocketListener socketListener() {
            return capturedListener.get();
        }

        /**
         * Returns the controllable {@link ScriptedSocketWriter} for this WebSocket exchange.
         *
         * @return scripted socket writer
         */
        ScriptedSocketWriter socketWriter() {
            return socketWriter;
        }
    }

    /**
     * Recording {@link SessionFactory} creating controllable {@link RecordingSession} doubles.
     */
    static final class RecordingSessionFactory implements SessionFactory {

        private final List<RecordingSession> sessions = new CopyOnWriteArrayList<>();

        /** Creates an empty recording session factory. */
        RecordingSessionFactory() {}

        /**
         * Creates and records one {@link RecordingSession}.
         *
         * @param endpoint endpoint descriptor
         * @param initialIdentity initial verified identity
         * @param connectionId public connection ID
         * @param initialEpoch initial epoch
         * @param transportKind bound transport kind
         * @param statefulReconnectNegotiated stateful reconnect flag
         * @param initialWriter initial outbound writer
         * @param callbacks transport callbacks
         * @return recording session
         */
        @Override
        public TransportSession open(
                EndpointDescriptor endpoint,
                HubIdentity initialIdentity,
                String connectionId,
                long initialEpoch,
                TransportKind transportKind,
                boolean statefulReconnectNegotiated,
                TransportOutput initialWriter,
                SessionCallbacks callbacks) {
            RecordingSession session = new RecordingSession(
                    endpoint,
                    initialIdentity,
                    connectionId,
                    initialEpoch,
                    transportKind,
                    statefulReconnectNegotiated,
                    initialWriter,
                    callbacks);
            sessions.add(session);
            return session;
        }

        /**
         * Returns all opened sessions in creation order.
         *
         * @return list of recording sessions
         */
        List<RecordingSession> sessions() {
            return List.copyOf(sessions);
        }

        /**
         * Returns the most recently opened session.
         *
         * @return latest recording session
         */
        RecordingSession last() {
            return sessions.getLast();
        }
    }

    /**
     * Recorded inbound delivery event observed on {@link RecordingSession#receive(long, ByteBuffer)}.
     *
     * @param epoch physical epoch
     * @param bytes copied received bytes
     */
    record ReceivedChunk(long epoch, byte[] bytes) {}

    /**
     * Recorded refresh event observed on {@link RecordingSession#refresh(long, HubIdentity)}.
     *
     * @param epoch physical epoch
     * @param identity refreshed identity
     */
    record RefreshEvent(long epoch, HubIdentity identity) {}

    /**
     * Controllable {@link TransportSession} test double recording all transport-to-session calls.
     */
    static final class RecordingSession implements TransportSession {

        final EndpointDescriptor endpoint;
        final HubIdentity initialIdentity;
        final String connectionId;
        final long initialEpoch;
        final TransportKind transportKind;
        final boolean statefulReconnectNegotiated;
        final SessionCallbacks callbacks;

        private final AtomicReference<TransportOutput> currentWriter;
        private final List<ReceivedChunk> received = new CopyOnWriteArrayList<>();
        private final List<RefreshEvent> refreshes = new CopyOnWriteArrayList<>();
        private final List<Long> detachedEpochs = new CopyOnWriteArrayList<>();
        private final List<Long> resumedEpochs = new CopyOnWriteArrayList<>();
        private final List<TransportEndCause> endCauses = new CopyOnWriteArrayList<>();

        private volatile boolean delayResume = false;
        private volatile CompletableFuture<Void> resumeFuture;
        private volatile boolean autoNotifySessionClosedOnEnd = true;

        /**
         * Creates a recording session double.
         *
         * @param endpoint endpoint descriptor
         * @param initialIdentity initial identity
         * @param connectionId public connection ID
         * @param initialEpoch initial epoch
         * @param transportKind transport kind
         * @param statefulReconnectNegotiated stateful reconnect flag
         * @param initialWriter initial writer
         * @param callbacks transport callbacks
         */
        RecordingSession(
                EndpointDescriptor endpoint,
                HubIdentity initialIdentity,
                String connectionId,
                long initialEpoch,
                TransportKind transportKind,
                boolean statefulReconnectNegotiated,
                TransportOutput initialWriter,
                SessionCallbacks callbacks) {
            this.endpoint = endpoint;
            this.initialIdentity = initialIdentity;
            this.connectionId = connectionId;
            this.initialEpoch = initialEpoch;
            this.transportKind = transportKind;
            this.statefulReconnectNegotiated = statefulReconnectNegotiated;
            this.currentWriter = new AtomicReference<>(initialWriter);
            this.callbacks = callbacks;
        }

        /**
         * Returns the current outbound writer installed on this session.
         *
         * @return current transport output
         */
        TransportOutput writer() {
            return currentWriter.get();
        }

        /**
         * Configures whether {@link #resume(long, TransportOutput)} returns a manually controlled future.
         *
         * @param delay {@code true} to hold resume pending
         */
        void setDelayResume(boolean delay) {
            this.delayResume = delay;
        }

        /**
         * Configures whether {@link #end(TransportEndCause)} automatically invokes
         * {@link SessionCallbacks#onSessionClosed()}.
         *
         * @param autoClose {@code true} to auto-notify closed
         */
        void setAutoNotifySessionClosedOnEnd(boolean autoClose) {
            this.autoNotifySessionClosedOnEnd = autoClose;
        }

        /**
         * Returns the held resume future when {@link #setDelayResume(boolean)} is enabled.
         *
         * @return pending resume future
         */
        CompletableFuture<Void> resumeFuture() {
            return resumeFuture;
        }

        /**
         * Records inbound bytes delivered for {@code epoch}.
         *
         * @param epoch physical epoch
         * @param bytes read-only inbound buffer
         */
        @Override
        public void receive(long epoch, ByteBuffer bytes) {
            ByteBuffer dup = bytes.duplicate();
            byte[] copy = new byte[dup.remaining()];
            dup.get(copy);
            received.add(new ReceivedChunk(epoch, copy));
        }

        /**
         * Records a refresh only after the session installs its target epoch, matching HubSession.
         *
         * @param epoch physical epoch
         * @param identity refreshed identity
         * @return completed stage
         */
        @Override
        public CompletionStage<Void> refresh(long epoch, HubIdentity identity) {
            long currentEpoch = resumedEpochs.isEmpty() ? initialEpoch : resumedEpochs.getLast();
            if (epoch != currentEpoch) {
                return CompletableFuture.completedStage(null);
            }
            refreshes.add(new RefreshEvent(epoch, identity));
            return CompletableFuture.completedStage(null);
        }

        /**
         * Records a stateful WebSocket detach notification.
         *
         * @param epoch detached epoch
         */
        @Override
        public void detach(long epoch) {
            detachedEpochs.add(epoch);
        }

        /**
         * Records a stateful WebSocket resume and installs {@code writer}.
         *
         * @param newEpoch newly installed epoch
         * @param writer replacement outbound writer
         * @return resume stage
         */
        @Override
        public CompletionStage<Void> resume(long newEpoch, TransportOutput writer) {
            resumedEpochs.add(newEpoch);
            currentWriter.set(writer);
            if (delayResume) {
                resumeFuture = new CompletableFuture<>();
                return resumeFuture;
            }
            return CompletableFuture.completedStage(null);
        }

        /**
         * Records terminal {@code end(cause)} notification and optionally completes close callbacks.
         *
         * @param cause terminal transport cause
         * @return completed stage
         */
        @Override
        public CompletionStage<Void> end(TransportEndCause cause) {
            endCauses.add(cause);
            if (autoNotifySessionClosedOnEnd) {
                callbacks.onSessionClosed();
            }
            return CompletableFuture.completedStage(null);
        }

        /**
         * Returns all received byte chunks in delivery order.
         *
         * @return list of received chunks
         */
        List<ReceivedChunk> received() {
            return List.copyOf(received);
        }

        /**
         * Returns all concatenated received bytes decoded as UTF-8.
         *
         * @return UTF-8 concatenated inbound text
         */
        String receivedUtf8() {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            for (ReceivedChunk chunk : received) {
                out.writeBytes(chunk.bytes());
            }
            return out.toString(StandardCharsets.UTF_8);
        }

        /**
         * Returns all recorded refresh events.
         *
         * @return list of refresh events
         */
        List<RefreshEvent> refreshes() {
            return List.copyOf(refreshes);
        }

        /**
         * Returns all detached epochs in order.
         *
         * @return list of detached epochs
         */
        List<Long> detachedEpochs() {
            return List.copyOf(detachedEpochs);
        }

        /**
         * Returns all resumed epochs in order.
         *
         * @return list of resumed epochs
         */
        List<Long> resumedEpochs() {
            return List.copyOf(resumedEpochs);
        }

        /**
         * Returns all terminal end causes received.
         *
         * @return list of end causes
         */
        List<TransportEndCause> endCauses() {
            return List.copyOf(endCauses);
        }
    }
}
