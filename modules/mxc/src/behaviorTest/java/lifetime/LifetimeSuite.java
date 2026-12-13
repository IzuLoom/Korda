package io.github.izuloom.korda.mxc.tests;

import static io.github.izuloom.korda.mxc.tests.TestSupport.*;

import io.github.izuloom.korda.mxc.*;
import io.github.izuloom.korda.mxc.internal.async.HandlelessCall;
import io.github.izuloom.korda.mxc.internal.async.Operation;
import io.github.izuloom.korda.mxc.internal.lifetime.ClientLifetime;
import io.github.izuloom.korda.mxc.internal.lifetime.CloseSupport;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Deterministic ownership mechanisms, independent of backend capability claims. */
@SuppressWarnings("try")
public final class LifetimeSuite {
    private static final CleanupReport RELEASED = new CleanupReport(true, List.of());
    /** Prevents construction of the standalone lifetime suite. */
    private LifetimeSuite() {}

    /** Runs the ownership, close and cancellation cases and reports their total assertions. */
    public static void main(String[] arguments) throws Exception {
        admissionAndQueries();
        closeSignalRace();
        retainedHandleless();
        cancellationRaces();
        notificationIsolation();
        passed("Ownership and cancellation mechanisms");
    }

    /** Verifies admission limits, query leases and close waiting for all owners to finish. */
    private static void admissionAndQueries() throws Exception {
        ClientLifetime client = new ClientLifetime(2);
        AtomicInteger signalled = new AtomicInteger();
        var first = client.admit(signalled::incrementAndGet);
        var second = client.admit(signalled::incrementAndGet);
        check(expect(MxcException.class, () -> client.admit(() -> {})).code() == ErrorCode.RESOURCE_LIMIT,
                "Admission fails immediately at the configured bound");
        var query = client.query();
        check(client.activeAdmissions() == 2 && client.activeQueries() == 1, "Queries use a separate lease count");
        var cleanup = client.closeAsync();
        check(signalled.get() == 2, "Close signals all children before waiting");
        check(!cleanup.toCompletableFuture().isDone(), "Close retains physical obligations");
        check(expect(MxcException.class, client::query).code() == ErrorCode.CLOSED, "Closed gate refuses new native query");
        check(expect(MxcException.class, () -> client.admit(() -> {})).code() == ErrorCode.CLOSED,
                "Closed gate refuses new owner");
        MxcCleanupException overdue = expect(MxcCleanupException.class,
                () -> CloseSupport.await(cleanup, Duration.ofMillis(15)));
        check(!overdue.cleanup().toCompletableFuture().isDone(), "Timeout keeps the eventual aggregate cleanup");
        first.release(RELEASED);
        second.release(RELEASED);
        check(!cleanup.toCompletableFuture().isDone(), "In-flight query still prevents aggregate completion");
        query.close(); query.close();
        check(await(cleanup).nativeResourcesReleased(), "All retained resources settle the original cleanup");
        check(client.activeAdmissions() == 0 && client.activeQueries() == 0, "Counters return to zero");
        expect(IllegalStateException.class, () -> first.release(RELEASED));
        check(await(client.closeAsync()).equals(RELEASED), "Repeated close observes the same terminal report");

        for (int run = 0; run < 200; run++) {
            ClientLifetime raced = new ClientLifetime(1);
            CountDownLatch start = new CountDownLatch(1);
            AtomicReference<Throwable> failure = new AtomicReference<>();
            Thread queryThread = Thread.ofPlatform().start(() -> {
                try {
                    start.await();
                    try (var lease = raced.query()) { check(raced.activeQueries() >= 1, "An admitted query owns a lease"); }
                    catch (MxcException closed) { check(closed.code() == ErrorCode.CLOSED, "Losing query reports CLOSED"); }
                } catch (Throwable problem) { failure.set(problem); }
            });
            start.countDown();
            await(raced.closeAsync()); queryThread.join();
            if (failure.get() != null) throw new AssertionError("Query/close race", failure.get());
            check(raced.activeQueries() == 0, "Query/close race leaves no lease");
        }
    }

    /** Races client close signals against child release and checks that cleanup waits for both. */
    private static void closeSignalRace() throws Exception {
        ClientLifetime client = new ClientLifetime(1);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        var child = client.admit(() -> {
            entered.countDown();
            try {
                if (!resume.await(10, TimeUnit.SECONDS)) throw new AssertionError("Signal test timed out");
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new AssertionError(failure);
            }
            throw new IllegalStateException("Controlled close signal failure");
        });
        Thread closer = Thread.ofPlatform().start(client::closeAsync);
        try {
            check(entered.await(5, TimeUnit.SECONDS), "First close reached its admitted child");
            var aggregate = client.closeAsync();
            child.release(RELEASED);
            expect(TimeoutException.class, () -> aggregate.toCompletableFuture().get(30, TimeUnit.MILLISECONDS));
            resume.countDown();
            CleanupReport report = await(aggregate);
            check(report.nativeResourcesReleased() && report.failures().size() == 1
                    && report.failures().getFirst().code() == ErrorCode.INTERNAL_ERROR,
                    "A racing physical release cannot hide the final close signal's failure");
        } finally {
            resume.countDown();
            closer.join();
        }
    }

    /** Checks that blocked native work retains its arena and admission until actual completion. */
    private static void retainedHandleless() throws Exception {
        try (NativeLifetimeFixture fixture = new NativeLifetimeFixture()) {
        ClientLifetime client = new ClientLifetime(1);
        AtomicReference<MemorySegment> borrowed = new AtomicReference<>();
        HandlelessCall<Integer> pending = new HandlelessCall<>(client, arena -> {
            MemorySegment pointer = arena.allocate(ValueLayout.JAVA_INT);
            pointer.set(ValueLayout.JAVA_INT, 0, 42);
            borrowed.set(pointer);
            return fixture.block(pointer);
        });
        pending.start();
        eventually(() -> fixture.calls() == 1, "Controlled C downcall entered and still borrows the owner's confined storage");
        check(pending.operation().cancel() == CancellationDisposition.ACCEPTED, "Observation cancels while retained call runs");
        expect(CancellationException.class, pending.operation()::await);
        check(client.activeAdmissions() == 1, "Cancelled native call keeps its admission slot");
        var aggregate = client.closeAsync();
        expect(MxcCleanupException.class, () -> CloseSupport.await(aggregate, Duration.ofMillis(10)));
        check(!pending.operation().cleanup().toCompletableFuture().isDone(), "Cancelled call still owns its arena");
        check(borrowed.get().scope().isAlive(), "Real blocked C downcall retains its confined Arena through cancellation and timed close");
        fixture.release();
        check(await(pending.operation().cleanup()).nativeResourcesReleased(), "Native-return cleanup releases retained storage");
        await(aggregate);
        check(fixture.calls() == 1 && fixture.observed() == 42 && client.activeAdmissions() == 0,
                "C reads the original borrowed value after cancellation without a second native caller");
        check(!borrowed.get().scope().isAlive(), "Confined storage closes only after the actual C call returned");

        ClientLifetime before = new ClientLifetime(1);
        HandlelessCall<Integer> cancelledBefore = new HandlelessCall<>(before, arena -> fixture.block(arena.allocate(ValueLayout.JAVA_INT)));
        cancelledBefore.operation().cancel();
        cancelledBefore.start();
        await(cancelledBefore.operation().cleanup());
        check(fixture.calls() == 1, "Accepted cancellation before dispatch skips the actual C call");
        await(before.closeAsync());
        }
    }

    /**
     * Races completion and cancellation while checking that exposed future copies cannot modify the owner.
     */
    private static void cancellationRaces() throws Exception {
        for (int run = 0; run < 300; run++) {
            AtomicInteger cancels = new AtomicInteger();
            Operation<Integer> operation = new Operation<>(cancels::incrementAndGet, CompletableFuture.completedFuture(RELEASED));
            var writableCopy = operation.completion().toCompletableFuture();
            writableCopy.complete(99);
            CountDownLatch go = new CountDownLatch(1);
            Thread winner = Thread.ofPlatform().start(() -> {
                try { go.await(); } catch (InterruptedException failure) { throw new AssertionError(failure); }
                operation.succeed(7);
            });
            go.countDown();
            CancellationDisposition disposition = operation.cancel();
            winner.join();
            if (disposition == CancellationDisposition.ACCEPTED) {
                expect(CancellationException.class, operation::await);
                check(operation.cancel() == CancellationDisposition.ALREADY_REQUESTED && cancels.get() == 1,
                        "Cancellation wins once");
            } else {
                check(disposition == CancellationDisposition.ALREADY_COMPLETED && operation.await() == 7,
                        "Completion wins once and writable copy cannot overwrite it");
            }
        }
        Operation<Integer> timeout = new Operation<>(() -> {}, CompletableFuture.completedFuture(RELEASED));
        expect(TimeoutException.class, () -> timeout.await(Duration.ofMillis(1)));
        check(!timeout.terminal(), "Observation timeout does not cancel execution");
        timeout.succeed(5); check(timeout.await() == 5, "Timed-out operation remains observable");
    }

    /** Checks that observation callbacks execute outside the native owner thread. */
    private static void notificationIsolation() throws Exception {
        AtomicReference<Thread> callbackThread = new AtomicReference<>();
        CountDownLatch callback = new CountDownLatch(1);
        Operation<Integer> operation = new Operation<>(() -> {}, CompletableFuture.completedFuture(RELEASED));
        operation.completion().thenAccept(value -> { callbackThread.set(Thread.currentThread()); callback.countDown(); });
        Thread owner = Thread.currentThread();
        operation.succeed(3);
        check(callback.await(5, TimeUnit.SECONDS), "Completion callback delivered");
        check(callbackThread.get() != owner && callbackThread.get().isVirtual(), "Consumer callback runs away from native owner");
    }
}
