package io.github.izuloom.korda.mxc.tests;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;

/** Actual C downcall retains a borrowed pointer until the test releases its native condition. */
@SuppressWarnings("restricted")
public final class NativeLifetimeFixture implements AutoCloseable {
    private static final Linker LINKER = Linker.nativeLinker();
    private static final SymbolLookup LOOKUP = SymbolLookup.libraryLookup(
            Path.of(Objects.requireNonNull(System.getenv("MXC_TEST_LIFETIME_FIXTURE"))), Arena.global());
    private static final MethodHandle CREATE = bind("create", FunctionDescriptor.of(ValueLayout.ADDRESS));
    private static final MethodHandle BLOCK = bind("block", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
    private static final MethodHandle CALLS = bind("calls", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS));
    private static final MethodHandle RELEASE = bind("release", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));
    private static final MethodHandle OBSERVED = bind("observed", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS));
    private static final MethodHandle DESTROY = bind("destroy", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS));
    private static final MethodHandle MAC_SNAPSHOT = System.getProperty("os.name").equals("Mac OS X")
            ? bind("snapshot", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS)) : null;
    private final MemorySegment fixture;
    private volatile boolean callReturned;

    /** Reads this process's Darwin counters through the same int(void*) ABI as the fixture queries. */
    public static Map<String, Long> macSnapshot() {
        try (var arena = Arena.ofConfined()) {
            var counts = arena.allocate(ValueLayout.JAVA_LONG, 5);
            int status = (int) MAC_SNAPSHOT.invokeExact(counts);
            if (status != 0) throw new AssertionError("Darwin process snapshot failed: " + status);
            return Map.of("fds", counts.getAtIndex(ValueLayout.JAVA_LONG, 0),
                    "osThreads", counts.getAtIndex(ValueLayout.JAVA_LONG, 1),
                    "owners", counts.getAtIndex(ValueLayout.JAVA_LONG, 2),
                    "ptyBridges", counts.getAtIndex(ValueLayout.JAVA_LONG, 3),
                    "rssBytes", counts.getAtIndex(ValueLayout.JAVA_LONG, 4));
        } catch (Throwable failure) {
            throw new AssertionError("Could not measure macOS process resources", failure);
        }
    }

    /** Allocates the controlled native lifetime fixture and rejects a failed allocation. */
    NativeLifetimeFixture() {
        try { fixture = (MemorySegment) CREATE.invokeExact(); }
        catch (Throwable failure) { throw new AssertionError("Controlled lifetime fixture allocation failed", failure); }
        if (fixture.address() == 0) throw new AssertionError("Controlled lifetime fixture allocation returned null");
    }
    /** Runs a controlled native call while it borrows the caller's memory. */
    int block(MemorySegment borrowed) {
        callReturned = false;
        try { return (int) BLOCK.invokeExact(fixture, borrowed); }
        catch (Throwable failure) { throw new AssertionError("Controlled blocking C downcall failed", failure); }
        finally { callReturned = true; }
    }
    /** Returns the number of recorded invocations of the controlled native call. */
    int calls() { return query(CALLS); }
    /** Returns the value read by native code from the borrowed memory. */
    int observed() { return query(OBSERVED); }
    /** Invokes the selected native query with the fixture's handle. */
    private int query(MethodHandle handle) {
        try { return (int) handle.invokeExact(fixture); }
        catch (Throwable failure) { throw new AssertionError("Controlled lifetime fixture query failed", failure); }
    }
    /** Releases the native call's test barrier so the downcall can return. */
    void release() {
        try { RELEASE.invokeExact(fixture); }
        catch (Throwable failure) { throw new AssertionError("Controlled lifetime fixture release failed", failure); }
    }
    /** Destroys native storage once the in-flight native call is confirmed to have returned. */
    @Override public void close() {
        release();
        if (!callReturned) throw new AssertionError("Controlled lifetime fixture has no confirmed native return; retaining its storage");
        if (query(DESTROY) != 0) throw new AssertionError("Controlled lifetime fixture still has an in-flight native call");
    }
    /** Resolves a test fixture symbol by its suffix and expected ABI descriptor. */
    private static MethodHandle bind(String suffix, FunctionDescriptor descriptor) {
        return LINKER.downcallHandle(LOOKUP.find("mxc_test_lifetime_" + suffix).orElseThrow(), descriptor);
    }
}
