package io.github.izuloom.korda.mxc.tests;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.file.Path;
import java.util.Objects;

/** Actual C downcall retains a borrowed pointer until the test releases its native condition. */
@SuppressWarnings("restricted")
final class NativeLifetimeFixture implements AutoCloseable {
    private static final Linker LINKER = Linker.nativeLinker();
    private static final SymbolLookup LOOKUP = SymbolLookup.libraryLookup(
            Path.of(Objects.requireNonNull(System.getenv("MXC_TEST_LIFETIME_FIXTURE"))), Arena.global());
    private static final MethodHandle CREATE = bind("create", FunctionDescriptor.of(ValueLayout.ADDRESS));
    private static final MethodHandle BLOCK = bind("block", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
    private static final MethodHandle CALLS = bind("calls", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS));
    private static final MethodHandle RELEASE = bind("release", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));
    private static final MethodHandle OBSERVED = bind("observed", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS));
    private static final MethodHandle DESTROY = bind("destroy", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS));
    private final MemorySegment fixture;
    private volatile boolean callReturned;

    /** Allocates one controlled native lifetime fixture and verifies that creation succeeded. */
    NativeLifetimeFixture() {
        try { fixture = (MemorySegment) CREATE.invokeExact(); }
        catch (Throwable failure) { throw new AssertionError("Controlled lifetime fixture allocation failed", failure); }
        if (fixture.address() == 0) throw new AssertionError("Controlled lifetime fixture allocation returned null");
    }
    /** Runs the controlled blocking downcall while borrowing the caller's memory. */
    int block(MemorySegment borrowed) {
        callReturned = false;
        try { return (int) BLOCK.invokeExact(fixture, borrowed); }
        catch (Throwable failure) { throw new AssertionError("Controlled blocking C downcall failed", failure); }
        finally { callReturned = true; }
    }
    /** Returns the recorded number of calls that reached the native fixture. */
    int calls() { return query(CALLS); }
    /** Returns the value the native fixture observed through the borrowed memory. */
    int observed() { return query(OBSERVED); }
    /**
     * Invokes a typed native query on the allocated fixture and converts invocation failure to a test
     * failure.
     */
    private int query(MethodHandle handle) {
        try { return (int) handle.invokeExact(fixture); }
        catch (Throwable failure) { throw new AssertionError("Controlled lifetime fixture query failed", failure); }
    }
    /** Signals the native fixture to finish its blocked call. */
    void release() {
        try { RELEASE.invokeExact(fixture); }
        catch (Throwable failure) { throw new AssertionError("Controlled lifetime fixture release failed", failure); }
    }
    /**
     * Releases the native fixture after its downcall has returned, retaining storage if it is still in
     * use.
     */
    @Override public void close() {
        release();
        if (!callReturned) throw new AssertionError("Controlled lifetime fixture has no confirmed native return; retaining its storage");
        if (query(DESTROY) != 0) throw new AssertionError("Controlled lifetime fixture still has an in-flight native call");
    }
    /** Resolves a native fixture symbol by suffix with the supplied ABI descriptor. */
    private static MethodHandle bind(String suffix, FunctionDescriptor descriptor) {
        return LINKER.downcallHandle(LOOKUP.find("mxc_test_lifetime_" + suffix).orElseThrow(), descriptor);
    }
}
