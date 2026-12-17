package io.github.izuloom.korda.device;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.device.fixture.EchoCodecs;
import io.github.izuloom.korda.device.internal.ControlRules;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Contract tests for {@code DEV-D04} and {@code DEV-P03}: progress coalescing of sequences 1..1000
 * under backpressure, nonpositive demand rejection, second subscriber rejection, repeated
 * cancellation sharing one stage, non-cancellable {@code UNSUPPORTED}, derived-future cancellation
 * isolation, and 32+32 concurrent bidirectional calls with identical request IDs.
 */
final class DevD04Test {
    /**
     * Offers progress sequences 1..1000 with zero demand, requests one element, verifies only
     * sequence 1000 arrives, then verifies nonpositive demand, second subscriber, repeated
     * cancellation, non-cancellable method and derived stage cancellation isolation.
     */
    @Test
    void enforcesProgressCoalescingDemandAndCancellationSemantics() {
        Endpoint ep = new Endpoint("pc-2", "worker", "i-4");
        Method<String, String> progMethod = EchoCodecs.echoMethod(true, true);
        CallFixture client = new CallFixture("c7", 7L, "down");
        CallOptions opts = new CallOptions("r1", "k1", 1_800_000_010_000L, "t1", "g1");
        CallHandle<String> handle = client.call(ep, progMethod, "ok", opts);

        List<Long> received = new ArrayList<>();
        AtomicBoolean completed = new AtomicBoolean();
        AtomicReference<Flow.Subscription> subRef = new AtomicReference<>();
        handle.progress().subscribe(new Flow.Subscriber<>() {
            /** Records subscription without issuing initial demand. */
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subRef.set(subscription);
            }

            /** Records delivered sequence number. */
            @Override
            public void onNext(Progress item) {
                received.add(item.seq());
            }

            /** Fails test on unexpected progress error. */
            @Override
            public void onError(Throwable throwable) {
                throw new AssertionError(throwable);
            }

            /** Marks completion. */
            @Override
            public void onComplete() {
                completed.set(true);
            }
        });

        for (long seq = 1L; seq <= 1_000L; seq++) {
            byte[] payload = ("{\"n\":" + seq + "}").getBytes(StandardCharsets.UTF_8);
            client.deliverProgress("r1", new Progress("r1", seq, payload));
        }
        assertTrue(received.isEmpty());
        subRef.get().request(1L);
        assertEquals(List.of(1_000L), received);

        // Second subscriber fails after onSubscribe
        AtomicBoolean secondOnSubscribe = new AtomicBoolean();
        AtomicReference<Throwable> secondError = new AtomicReference<>();
        handle.progress().subscribe(new Flow.Subscriber<>() {
            /** Tracks onSubscribe ordering. */
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                secondOnSubscribe.set(true);
            }

            /** Unexpected item callback. */
            @Override
            public void onNext(Progress item) {
                throw new AssertionError("Second subscriber must not receive items");
            }

            /** Captures rejection error. */
            @Override
            public void onError(Throwable throwable) {
                secondError.set(throwable);
            }

            /** Unexpected completion callback. */
            @Override
            public void onComplete() {
                throw new AssertionError("Second subscriber must not complete");
            }
        });
        assertTrue(secondOnSubscribe.get());
        assertTrue(secondError.get() instanceof IllegalStateException);

        // Cancelling a derived future does not cancel the underlying call
        CompletableFuture<String> derived = handle.result().toCompletableFuture();
        derived.cancel(true);
        assertEquals(0, client.cancelSentCount());

        // Repeated explicit cancellation creates exactly one attempt and shares its stage
        CancelAck ack1 = handle.cancel("user_stop").toCompletableFuture().join();
        CancelAck ack2 = handle.cancel("user_stop").toCompletableFuture().join();
        assertEquals(ack1, ack2);
        assertEquals(CancelState.REGISTERED, ack1.state());
        assertEquals(1, client.cancelSentCount());

        // Result completing naturally still settles the call and completes progress
        assertTrue(client.deliverResult("c7", 7L, "down", "r1", EchoCodecs.outputCodec().encode("ok")));
        assertEquals("ok", handle.result().toCompletableFuture().join());
        assertTrue(completed.get());
        assertEquals(0, client.activePermits());

        // Nonpositive demand fails with IllegalArgumentException after onSubscribe
        ControlRules.CoalescingProgressChannel ch = ControlRules.newProgressChannel(true, "st");
        AtomicBoolean sawSubscribe = new AtomicBoolean();
        AtomicReference<Throwable> demandErr = new AtomicReference<>();
        ch.subscribe(new Flow.Subscriber<>() {
            /** Requests zero to trigger negative demand error. */
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                sawSubscribe.set(true);
                subscription.request(0L);
            }

            /** Unexpected item callback. */
            @Override
            public void onNext(Progress item) {
                throw new AssertionError();
            }

            /** Records demand validation failure. */
            @Override
            public void onError(Throwable throwable) {
                demandErr.set(throwable);
            }

            /** Unexpected completion callback. */
            @Override
            public void onComplete() {
                throw new AssertionError();
            }
        });
        assertTrue(sawSubscribe.get());
        assertTrue(demandErr.get() instanceof IllegalArgumentException);

        // Non-cancellable & non-progress method rejects cancel with UNSUPPORTED and completes progress empty
        Method<String, String> plain = EchoCodecs.echoMethod(false, false);
        CallHandle<String> plainHandle = client.call(ep, plain, "ok",
                new CallOptions("r2", "k2", 1_800_000_010_000L, "t2", "g2"));
        CompletionException ce = assertThrows(CompletionException.class,
                () -> plainHandle.cancel("stop").toCompletableFuture().join());
        assertEquals("UNSUPPORTED", ((DeviceException) ce.getCause()).problem().code());
        assertEquals(1, client.cancelSentCount());
        AtomicBoolean emptyCompleted = new AtomicBoolean();
        plainHandle.progress().subscribe(new Flow.Subscriber<>() {
            /** Accepts empty subscription. */
            @Override
            public void onSubscribe(Flow.Subscription subscription) {}

            /** Rejects unexpected items. */
            @Override
            public void onNext(Progress item) {
                throw new AssertionError();
            }

            /** Rejects unexpected error. */
            @Override
            public void onError(Throwable throwable) {
                throw new AssertionError(throwable);
            }

            /** Records empty completion. */
            @Override
            public void onComplete() {
                emptyCompleted.set(true);
            }
        });
        assertTrue(emptyCompleted.get());
        assertTrue(client.deliverResult("c7", 7L, "down", "r2", EchoCodecs.outputCodec().encode("done")));
        assertEquals(0, client.activePermits());
    }

    /**
     * Executes {@code DEV-P03}: 32 up and 32 down requests sharing identical request IDs, completed
     * in reversed order with zero cross-delivery, plus local timeout emitting zero cancellations
     * and late stale-epoch replay unable to settle a new attempt.
     */
    @Test
    void correlates64ConcurrentBidirectionalCallsAndIsolatesTimeouts() {
        Endpoint ep = new Endpoint("pc-2", "worker", "i-4");
        Method<String, String> echo = EchoCodecs.echoMethod(false, true);
        CallFixture up = new CallFixture("c7", 7L, "up");
        CallFixture down = new CallFixture("c7", 7L, "down");

        List<CallHandle<String>> upHandles = new ArrayList<>();
        List<CallHandle<String>> downHandles = new ArrayList<>();
        for (int i = 0; i < 32; i++) {
            String reqId = "req-" + i;
            upHandles.add(up.call(ep, echo, "up-" + i,
                    new CallOptions(reqId, "ku-" + i, 1_800_000_010_000L, "tu-" + i, "gu-" + i)));
            downHandles.add(down.call(ep, echo, "dn-" + i,
                    new CallOptions(reqId, "kd-" + i, 1_800_000_010_000L, "td-" + i, "gd-" + i)));
        }
        assertEquals(32, up.activePermits());
        assertEquals(32, down.activePermits());

        // Expire req-0 locally on up -> DEADLINE_EXCEEDED without sending Cancel
        assertTrue(up.expireWaiter("req-0"));
        CompletionException timeoutEx = assertThrows(CompletionException.class,
                () -> upHandles.get(0).result().toCompletableFuture().join());
        assertEquals("DEADLINE_EXCEEDED", ((DeviceException) timeoutEx.getCause()).problem().code());
        assertEquals(0, up.cancelSentCount());

        // Complete all remaining calls in reversed order
        for (int i = 31; i >= 0; i--) {
            String reqId = "req-" + i;
            if (i > 0) {
                assertTrue(up.deliverResult("c7", 7L, "up", reqId, EchoCodecs.outputCodec().encode("up-out-" + i)));
            }
            assertTrue(down.deliverResult("c7", 7L, "down", reqId, EchoCodecs.outputCodec().encode("dn-out-" + i)));
        }
        for (int i = 1; i < 32; i++) {
            assertEquals("up-out-" + i, upHandles.get(i).result().toCompletableFuture().join());
        }
        for (int i = 0; i < 32; i++) {
            assertEquals("dn-out-" + i, downHandles.get(i).result().toCompletableFuture().join());
        }
        assertEquals(0, up.activePermits());
        assertEquals(0, down.activePermits());

        // Reconnect at epoch 8 and verify late epoch-7 reply cannot resolve epoch-8 attempt
        CallFixture epoch8 = new CallFixture("c8", 8L, "up");
        CallHandle<String> fresh = epoch8.call(ep, echo, "v8",
                new CallOptions("req-0", "k-new", 1_800_000_020_000L, "t-new", "g-new"));
        assertFalse(epoch8.deliverResult("c7", 7L, "up", "req-0", EchoCodecs.outputCodec().encode("stale")));
        assertFalse(fresh.result().toCompletableFuture().isDone());
        assertTrue(epoch8.deliverResult("c8", 8L, "up", "req-0", EchoCodecs.outputCodec().encode("fresh-ok")));
        assertEquals("fresh-ok", fresh.result().toCompletableFuture().join());
        assertEquals(0, epoch8.activePermits());
    }
}
