import io.github.izuloom.korda.mxc.CancellationDisposition;
import io.github.izuloom.korda.mxc.internal.async.HandlelessCall;
import io.github.izuloom.korda.mxc.internal.lifetime.ClientLifetime;
import io.github.izuloom.korda.mxc.internal.lifetime.ResourceCounters;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Exercises SDK downcall ownership against a controlled Windows event and borrowed native memory. */
final class WindowsLifetimeFixture {
    private static final Duration LIMIT = Duration.ofSeconds(30);
    private static final int BORROWED_VALUE = 42;

    /** Prevents construction of the fixture runner. */
    private WindowsLifetimeFixture() {}

    /** Runs a warmup and reports cancellation and cleanup timings after confirmed native release. */
    static void run(Path dll, String placement, int iterations) throws Exception {
        if (iterations < 1) throw new IllegalArgumentException("Fixture iterations must be positive");
        boolean cancel = switch (placement) {
            case "fixture-cancel" -> true;
            case "fixture-lifecycle" -> false;
            default -> throw new IllegalArgumentException("Unknown Windows fixture placement " + placement);
        };
        var api = NativeApi.load(dll);
        exercise(api, cancel, new Counts());
        System.out.println("WARMUP");
        var before = quiescent();
        var counts = new Counts();
        for (int i = 0; i < iterations; i++) {
            var sample = exercise(api, cancel, counts);
            System.out.println("CLEANUP " + sample.observation() + " " + sample.cleanup());
        }
        var after = quiescent();
        require(counts.allocations == iterations && counts.destructions == iterations,
                "Native lifetime fixture allocations and confirmed destructions differ");
        require(after.handlesAcquired() - before.handlesAcquired() == after.handlesReleased() - before.handlesReleased()
                        && after.descriptorsAcquired() - before.descriptorsAcquired()
                            == after.descriptorsReleased() - before.descriptorsReleased(),
                "Fixture retained SDK handles or stream descriptors");
        System.out.println("QUIESCENT " + counts.allocations + " " + counts.destructions);
    }

    /** Waits for a native invocation to hold an admission, then verifies physical cleanup. */
    private static Sample exercise(NativeApi api, boolean cancel, Counts counts) throws Exception {
        var lifetime = new ClientLifetime(1);
        var borrow = new AtomicReference<MemorySegment>();
        long start = System.nanoTime();
        long observation;
        try (var fixture = new NativeFixture(api)) {
            counts.allocations++;
            var owner = new HandlelessCall<Integer>(lifetime, arena -> {
                var address = arena.allocate(ValueLayout.JAVA_INT);
                address.set(ValueLayout.JAVA_INT, 0, BORROWED_VALUE);
                borrow.set(address);
                return fixture.block(address);
            });
            var operation = owner.operation();
            var cleanup = operation.cleanup().toCompletableFuture();
            fixture.owned = true;
            try {
                if (!cancel) fixture.release();
                owner.start();
                if (cancel) {
                    awaitBlocked(fixture);
                    start = System.nanoTime();
                    require(operation.cancel() == CancellationDisposition.ACCEPTED,
                            "Cancellation must win while the native call is blocked");
                    try {
                        operation.await(LIMIT);
                        throw new AssertionError("Expected a cancelled observation");
                    } catch (CancellationException expected) {
                        observation = System.nanoTime() - start;
                    }
                    require(lifetime.activeAdmissions() == 1 && borrow.get().scope().isAlive()
                                    && fixture.observed() == 0 && !cleanup.isDone(),
                            "The blocked native call lost ownership before release");
                    require(!lifetime.closeAsync().toCompletableFuture().isDone(),
                            "Client close completed before the native call released its borrow");
                } else {
                    require(operation.await(LIMIT) == BORROWED_VALUE, "Native fixture returned the wrong value");
                    observation = System.nanoTime() - start;
                }
            } finally {
                fixture.release();
                require(cleanup.get(LIMIT.toSeconds(), TimeUnit.SECONDS).succeeded(), "Native fixture cleanup failed");
                fixture.owned = false;
            }
            require(fixture.calls() == 1 && fixture.observed() == BORROWED_VALUE && !borrow.get().scope().isAlive(),
                    "Fixture downcall and Java arena did not complete their lifecycle");
            require(lifetime.closeAsync().toCompletableFuture().get(LIMIT.toSeconds(), TimeUnit.SECONDS).succeeded()
                            && lifetime.activeAdmissions() == 0, "Fixture retained an admission after closing");
        }
        counts.destructions++;
        return new Sample(observation, System.nanoTime() - start);
    }

    /** Waits for the first downcall to enter while the fixture gate remains closed. */
    private static void awaitBlocked(NativeFixture fixture) throws InterruptedException {
        long deadline = System.nanoTime() + LIMIT.toNanos();
        while (fixture.calls() == 0) {
            require(System.nanoTime() < deadline, "Native fixture did not enter its downcall");
            Thread.sleep(1);
        }
    }

    /** Confirms ownership counts are balanced after the lifecycle owner confirms completion. */
    private static ResourceCounters.Snapshot quiescent() {
        var snapshot = ResourceCounters.snapshot();
        require(snapshot.liveHandles() == 0 && snapshot.liveDescriptors() == 0 && snapshot.controlOwners() == 0
                        && snapshot.ioOwners() == 0 && snapshot.queryLeases() == 0 && snapshot.queuedBytes() == 0
                        && snapshot.endpointBufferBytes() == 0 && snapshot.captureBytes() == 0,
                "SDK resources remain after fixture cleanup " + snapshot);
        return snapshot;
    }

    /** Aborts the benchmark before publishing an invalid timing. */
    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    /** Counts allocations separately from confirmed native event and storage destruction. */
    private static final class Counts {
        private int allocations;
        private int destructions;

        /** Starts an independent count for a measured batch. */
        private Counts() {}
    }

    /** Time to observe completion and time to confirm native cleanup since the same start. */
    private record Sample(long observation, long cleanup) {}

    /** Resolved entry points for the Windows test DLL. */
    @SuppressWarnings("restricted")
    private record NativeApi(MethodHandle create, MethodHandle block, MethodHandle calls, MethodHandle release,
                             MethodHandle observed, MethodHandle destroy) {
        /** Resolves the fixture once for all waves and retains its code for in-flight calls. */
        private static NativeApi load(Path dll) {
            var symbols = SymbolLookup.libraryLookup(dll, Arena.global());
            var one = FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS);
            var two = FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS);
            return new NativeApi(bind(symbols, "create", FunctionDescriptor.of(ValueLayout.ADDRESS)),
                    bind(symbols, "block", two), bind(symbols, "calls", one), bind(symbols, "release", one),
                    bind(symbols, "observed", one), bind(symbols, "destroy", one));
        }

        /** Binds one exported fixture function with the exact native call signature. */
        private static MethodHandle bind(SymbolLookup symbols, String suffix, FunctionDescriptor type) {
            return Linker.nativeLinker().downcallHandle(symbols.findOrThrow("mxc_test_lifetime_" + suffix), type);
        }
    }

    /** Owns a single Windows fixture until its associated SDK operation has released native memory. */
    private static final class NativeFixture implements AutoCloseable {
        private final NativeApi api;
        private final MemorySegment handle;
        private boolean owned;

        /** Allocates a verified native fixture before the SDK owner starts. */
        private NativeFixture(NativeApi api) {
            this.api = api;
            try {
                handle = (MemorySegment) api.create().invokeExact();
            } catch (Throwable failure) {
                throw new AssertionError("Windows fixture allocation call failed", failure);
            }
            require(handle.address() != 0, "Windows fixture allocation returned null");
        }

        /** Keeps the arena address borrowed until the native event is signalled. */
        private int block(MemorySegment address) {
            try {
                return (int) api.block().invokeExact(handle, address);
            } catch (Throwable failure) {
                throw new AssertionError("Windows fixture downcall failed", failure);
            }
        }

        /** Observes the invocation count while the downcall may still be blocked. */
        private int calls() { return invoke(api.calls()); }

        /** Observes the value read from Java's arena by the native call. */
        private int observed() { return invoke(api.observed()); }

        /** Signals the fixture event so the blocked owner can release the borrowed address. */
        private void release() { require(invoke(api.release()) == 0, "Windows fixture could not signal its event"); }

        /** Destroys the native event and storage after the SDK confirms physical cleanup. */
        @Override public void close() {
            require(!owned, "Native fixture still has an active SDK owner");
            require(invoke(api.destroy()) == 0, "Windows fixture could not close its event");
        }

        /** Invokes a checked unary fixture function with the owned pointer. */
        private int invoke(MethodHandle function) {
            try {
                return (int) function.invokeExact(handle);
            } catch (Throwable failure) {
                throw new AssertionError("Windows fixture operation failed", failure);
            }
        }
    }
}
