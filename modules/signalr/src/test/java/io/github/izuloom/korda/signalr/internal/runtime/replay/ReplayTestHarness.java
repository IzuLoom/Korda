package io.github.izuloom.korda.signalr.internal.runtime.replay;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import io.github.izuloom.korda.signalr.HubValue;
import io.github.izuloom.korda.signalr.internal.wire.frame.BodyCodec;
import io.github.izuloom.korda.signalr.internal.wire.frame.FramedPayload;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireDecodeResult;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireDecoder;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireEncodeResult;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireEncoder;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireMessage;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireValue;
import io.github.izuloom.korda.signalr.spi.Format;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.LongSupplier;

/**
 * Deterministic test infrastructure supplying fake monotonic clocks, controllable timers, scripted transport writers,
 * and wire codec helpers for SR-ACK tests.
 */
final class ReplayTestHarness {

    /**
     * Prevents instantiation of this utility holder.
     */
    private ReplayTestHarness() {}

    /**
     * Manually controlled monotonic nanosecond clock.
     */
    static final class FakeClock implements LongSupplier {

        private long nowNanos;

        /**
         * Creates a fake clock starting at the supplied nanosecond reading.
         *
         * @param initialNanos starting monotonic timestamp
         */
        FakeClock(long initialNanos) {
            this.nowNanos = initialNanos;
        }

        /**
         * Creates a fake clock starting at {@code 0}.
         */
        FakeClock() {
            this(0L);
        }

        /**
         * Returns the current simulated monotonic timestamp in nanoseconds.
         *
         * @return simulated monotonic nanoseconds
         */
        @Override
        public long getAsLong() {
            return nowNanos;
        }

        /**
         * Advances the simulated clock by {@code millis} milliseconds.
         *
         * @param millis non-negative milliseconds to advance
         */
        void advanceMillis(long millis) {
            if (millis < 0L) {
                throw new IllegalArgumentException("millis must be non-negative");
            }
            nowNanos += millis * 1_000_000L;
        }

        /**
         * Advances the simulated clock by {@code nanos} nanoseconds.
         *
         * @param nanos non-negative nanoseconds to advance
         */
        void advanceNanos(long nanos) {
            if (nanos < 0L) {
                throw new IllegalArgumentException("nanos must be non-negative");
            }
            nowNanos += nanos;
        }
    }

    /**
     * Deterministic manual timer scheduler bound to a {@link FakeClock} tracking active registrations.
     */
    static final class FakeScheduler implements ReplayPump.TimerScheduler {

        /**
         * Scheduled timer entry with cancellation and firing state.
         */
        static final class ScheduledTask implements ReplayPump.TimerRegistration {
            private final long fireAtNanos;
            private final Runnable task;
            private boolean cancelled;
            private boolean fired;

            /**
             * Creates a scheduled timer entry.
             *
             * @param fireAtNanos target monotonic timestamp
             * @param task callback to execute when due
             */
            ScheduledTask(long fireAtNanos, Runnable task) {
                this.fireAtNanos = fireAtNanos;
                this.task = task;
            }

            /**
             * Marks this timer registration cancelled so it will not fire.
             */
            @Override
            public void cancel() {
                cancelled = true;
            }

            /**
             * Reports whether this timer is still pending (neither cancelled nor fired).
             *
             * @return {@code true} if still live
             */
            boolean isActive() {
                return !cancelled && !fired;
            }
        }

        private final FakeClock clock;
        private final List<ScheduledTask> tasks = new ArrayList<>();

        /**
         * Creates a deterministic scheduler driven by {@code clock}.
         *
         * @param clock fake monotonic clock
         */
        FakeScheduler(FakeClock clock) {
            this.clock = clock;
        }

        /**
         * Schedules a task to fire after {@code delayNanos} relative to the fake clock.
         *
         * @param delayNanos monotonic delay in nanoseconds
         * @param task callback to run when fired
         * @return cancellation handle
         */
        @Override
        public ReplayPump.TimerRegistration schedule(long delayNanos, Runnable task) {
            ScheduledTask entry = new ScheduledTask(clock.getAsLong() + delayNanos, task);
            tasks.add(entry);
            return entry;
        }

        /**
         * Returns the number of currently active (uncancelled, unfired) timer registrations.
         *
         * @return live timer registration count
         */
        int activeCount() {
            int count = 0;
            for (ScheduledTask task : tasks) {
                if (task.isActive()) {
                    count++;
                }
            }
            return count;
        }

        /**
         * Executes every active task whose scheduled deadline is at or before the current clock time.
         *
         * @return number of tasks executed
         */
        int fireDue() {
            int firedCount = 0;
            while (true) {
                ScheduledTask nextDue = null;
                long now = clock.getAsLong();
                for (ScheduledTask task : tasks) {
                    if (task.isActive() && (now - task.fireAtNanos) >= 0L) {
                        if (nextDue == null || (task.fireAtNanos - nextDue.fireAtNanos) < 0L) {
                            nextDue = task;
                        }
                    }
                }
                if (nextDue == null) {
                    break;
                }
                nextDue.fired = true;
                firedCount++;
                nextDue.task.run();
            }
            return firedCount;
        }

        /**
         * Fires the earliest active task immediately even if the clock has not reached its deadline,
         * simulating a spurious early wakeup to verify elapsed-time re-checking.
         *
         * @return {@code true} if an active task was fired
         */
        boolean fireEarliestPrematurely() {
            ScheduledTask earliest = null;
            for (ScheduledTask task : tasks) {
                if (task.isActive()) {
                    if (earliest == null || (task.fireAtNanos - earliest.fireAtNanos) < 0L) {
                        earliest = task;
                    }
                }
            }
            if (earliest == null) {
                return false;
            }
            earliest.fired = true;
            earliest.task.run();
            return true;
        }
    }

    /**
     * Recorded outbound wire frame captured by {@link ScriptedWriter}.
     *
     * @param format transfer format passed to the writer
     * @param bytes defensive copy of the transmitted frame bytes
     * @param completion manual completion latch controlling when this write settles
     */
    record CapturedSend(Format format, byte[] bytes, CompletableFuture<ReplayPump.WriteOutcome> completion) {}

    /**
     * Controllable {@link ReplayPump.TransportWriter} supporting synchronous auto-flush, manual latches,
     * injected failures, null stages, and synchronous throws.
     */
    static final class ScriptedWriter implements ReplayPump.TransportWriter {

        private final boolean autoFlush;
        private final List<CapturedSend> sends = new ArrayList<>();
        private RuntimeException throwOnNextSend;
        private boolean returnNullOnNextSend;
        private int failOnSendIndex = -1;
        private ReplayPump.WriteOutcome forcedOutcome;
        private Throwable forcedException;

        /**
         * Creates a scripted writer in either immediate auto-flush or manual-latch mode.
         *
         * @param autoFlush {@code true} to complete every send synchronously as {@code FLUSHED}
         */
        ScriptedWriter(boolean autoFlush) {
            this.autoFlush = autoFlush;
        }

        /**
         * Configures the next send invocation to throw {@code exception} synchronously.
         *
         * @param exception runtime exception to throw
         */
        void throwSynchronouslyOnNext(RuntimeException exception) {
            this.throwOnNextSend = exception;
        }

        /**
         * Configures the next send invocation to return {@code null} instead of a completion stage.
         */
        void returnNullOnNext() {
            this.returnNullOnNextSend = true;
        }

        /**
         * Configures the send at zero-based {@code index} to settle immediately with {@code outcome}.
         *
         * @param index zero-based send index
         * @param outcome forced write outcome
         */
        void forceOutcomeAt(int index, ReplayPump.WriteOutcome outcome) {
            this.failOnSendIndex = index;
            this.forcedOutcome = outcome;
            this.forcedException = null;
        }

        /**
         * Configures the send at zero-based {@code index} to fail immediately with {@code cause}.
         *
         * @param index zero-based send index
         * @param cause forced failure cause
         */
        void forceFailureAt(int index, Throwable cause) {
            this.failOnSendIndex = index;
            this.forcedOutcome = null;
            this.forcedException = cause;
        }

        /**
         * Records the outbound frame bytes and returns either an immediate or manually controlled stage.
         *
         * @param format transfer format
         * @param payload framed bytes
         * @return write completion stage
         */
        @Override
        public CompletionStage<ReplayPump.WriteOutcome> send(Format format, ByteBuffer payload) {
            if (throwOnNextSend != null) {
                RuntimeException ex = throwOnNextSend;
                throwOnNextSend = null;
                throw ex;
            }
            if (returnNullOnNextSend) {
                returnNullOnNextSend = false;
                return null;
            }
            ByteBuffer copy = payload.duplicate();
            byte[] raw = new byte[copy.remaining()];
            copy.get(raw);
            int idx = sends.size();
            CompletableFuture<ReplayPump.WriteOutcome> future = new CompletableFuture<>();
            sends.add(new CapturedSend(format, raw, future));
            if (idx == failOnSendIndex) {
                if (forcedException != null) {
                    future.completeExceptionally(forcedException);
                } else if (forcedOutcome != null) {
                    future.complete(forcedOutcome);
                }
            } else if (autoFlush) {
                future.complete(ReplayPump.WriteOutcome.FLUSHED);
            }
            return future;
        }

        /**
         * Returns all captured sends in transmission order.
         *
         * @return list of captured sends
         */
        List<CapturedSend> sends() {
            return sends;
        }

        /**
         * Completes the captured send at {@code index} as {@code FLUSHED}.
         *
         * @param index zero-based send index
         */
        void flush(int index) {
            sends.get(index).completion().complete(ReplayPump.WriteOutcome.FLUSHED);
        }

        /**
         * Decodes all captured sends through a fresh active {@link WireDecoder} for {@code codec}.
         *
         * @param codec active body codec
         * @return decoded Hub messages in transmission order
         */
        List<WireMessage> decodeAll(BodyCodec codec) {
            WireDecoder decoder = WireDecoder.active(codec, WireDecoder.DEFAULT_MAX_INBOUND_BYTES);
            List<WireMessage> decoded = new ArrayList<>();
            for (CapturedSend send : sends) {
                ByteBuffer buf = ByteBuffer.wrap(send.bytes());
                while (buf.hasRemaining()) {
                    WireDecodeResult result = decoder.feed(buf, false);
                    WireDecodeResult.Message msg = assertInstanceOf(WireDecodeResult.Message.class, result);
                    decoded.add(msg.message());
                }
            }
            return decoded;
        }
    }

    /**
     * Encodes a {@link WireMessage} through {@link WireEncoder} and asserts encoding succeeded.
     *
     * @param codec target body codec
     * @param message immutable Hub message
     * @return immutable framed payload
     */
    static FramedPayload encode(BodyCodec codec, WireMessage message) {
        WireEncodeResult result = WireEncoder.encode(codec, message);
        WireEncodeResult.Encoded encoded = assertInstanceOf(WireEncodeResult.Encoded.class, result);
        return encoded.payload();
    }

    /**
     * Encodes a simple Invocation message targeting {@code Echo} with a single string argument.
     *
     * @param codec target body codec
     * @param id optional invocation identifier (may be null for notifications)
     * @param arg single text argument
     * @return immutable framed payload
     */
    static FramedPayload echoInvocation(BodyCodec codec, String id, String arg) {
        return encode(
                codec,
                new WireMessage.Invocation(
                        Map.of(),
                        Optional.ofNullable(id),
                        "Echo",
                        List.of(WireValue.of(new HubValue.Text(arg))),
                        List.of()));
    }

    /**
     * Creates a synthetic fixed-length framed payload of exactly {@code length} bytes for exact boundary testing.
     *
     * @param length positive byte length
     * @param fill fill byte value
     * @return immutable framed payload of length {@code length}
     */
    static FramedPayload sizedPayload(int length, byte fill) {
        byte[] bytes = new byte[length];
        Arrays.fill(bytes, fill);
        return FramedPayload.copyOf(bytes);
    }

    /**
     * Parses a hex string (spaces ignored) into a byte array.
     *
     * @param hex hexadecimal string
     * @return decoded byte array
     */
    static byte[] hex(String hex) {
        return HexFormat.of().parseHex(hex.replace(" ", ""));
    }
}
