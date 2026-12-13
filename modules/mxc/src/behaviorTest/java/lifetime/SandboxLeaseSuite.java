package io.github.izuloom.korda.mxc.internal.lifetime;

import static io.github.izuloom.korda.mxc.tests.TestSupport.*;

import io.github.izuloom.korda.mxc.CleanupReport;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** The control owner keeps its confined storage throughout the call despite concurrent close requests. */
public final class SandboxLeaseSuite {
    /** Prevents construction of the standalone native sandbox lease suite. */
    private SandboxLeaseSuite() {}

    /**
     * Checks that client close waits for a concurrent owner and releases its native handle exactly once.
     */
    public static void main(String[] args) throws Exception {
        ClientLifetime client = new ClientLifetime(1);
        CountDownLatch closing = new CountDownLatch(1);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        AtomicInteger signals = new AtomicInteger();
        AtomicInteger destructors = new AtomicInteger();
        AtomicReference<OwnedSandbox> shared = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        var child = client.admit(() -> {
            signals.incrementAndGet();
            closing.countDown();
        });
        Thread owner = Thread.ofPlatform().start(() -> {
            try {
                Arena storage = Arena.ofConfined();
                MemorySegment handle = storage.allocateFrom(ValueLayout.JAVA_INT, 41);
                OwnedSandbox sandbox = new OwnedSandbox(handle, ignored -> {
                    storage.close();
                    destructors.incrementAndGet();
                });
                shared.set(sandbox);
                int observed = sandbox.call(pointer -> {
                    expect(IllegalStateException.class, sandbox::close);
                    entered.countDown();
                    try {
                        if (!resume.await(10, TimeUnit.SECONDS)) throw new AssertionError("Owner wait timed out");
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(interrupted);
                    }
                    return pointer.get(ValueLayout.JAVA_INT, 0);
                });
                check(observed == 41, "Admitted call retains its native storage through concurrent close");
                sandbox.close();
                sandbox.close();
                check(sandbox.nativeResourcesReleased() && !storage.scope().isAlive(), "One owner released its native storage");
                expect(IllegalStateException.class, () -> sandbox.call(pointer -> 0));
                child.release(new CleanupReport(true, List.of()));
            } catch (Throwable problem) {
                failure.set(problem);
            }
        });
        try {
            check(entered.await(5, TimeUnit.SECONDS), "Control owner holds a live call lease");
            var cleanup = client.closeAsync();
            check(closing.await(5, TimeUnit.SECONDS), "Close signals the owner");
            for (int request = 0; request < 32; request++) {
                check(client.closeAsync() == cleanup, "Concurrent close returns the original aggregate");
                expect(IllegalStateException.class, shared.get()::close);
                expect(IllegalStateException.class, () -> shared.get().call(pointer -> 0));
            }
            check(!cleanup.toCompletableFuture().isDone() && destructors.get() == 0,
                    "No competing caller can finish cleanup while the control owner borrows the handle");
            resume.countDown();
            owner.join();
            if (failure.get() != null) throw new AssertionError("Control owner failed", failure.get());
            check(await(cleanup).nativeResourcesReleased() && signals.get() == 1 && destructors.get() == 1,
                    "Admission, native destructor and client close converge exactly once");
        } finally {
            resume.countDown();
            owner.join();
        }
        passed("Sandbox control-owner lease races");
    }
}
