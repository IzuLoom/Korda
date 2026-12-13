package io.github.izuloom.korda.mxc.tests;

import io.github.izuloom.korda.mxc.internal.errors.NativeCleanup;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.file.Path;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Runs in a separate 32 MiB heap to exercise a real allocation failure after native acquisition. */
@SuppressWarnings("restricted")
public final class NativeAllocationSuite {
    private static volatile byte[] result;
    /** Prevents construction of the standalone native allocation fixture runner. */
    private NativeAllocationSuite() {}

    /** Exercises lifetime accounting and release against controlled native allocations. */
    public static void main(String[] args) throws Throwable {
        try (Arena library = Arena.ofConfined()) {
            SymbolLookup lookup = SymbolLookup.libraryLookup(Path.of(System.getenv("MXC_TEST_ALLOCATION_FIXTURE")), library);
            Linker linker = Linker.nativeLinker();
            MethodHandle acquire = linker.downcallHandle(lookup.find("allocation_acquire").orElseThrow(),
                    FunctionDescriptor.of(ValueLayout.ADDRESS));
            MethodHandle release = linker.downcallHandle(lookup.find("allocation_release").orElseThrow(),
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));
            MethodHandle live = linker.downcallHandle(lookup.find("allocation_live").orElseThrow(),
                    FunctionDescriptor.of(ValueLayout.JAVA_INT));
            MethodHandle releases = linker.downcallHandle(lookup.find("allocation_releases").orElseThrow(),
                    FunctionDescriptor.of(ValueLayout.JAVA_INT));
            Consumer<MemorySegment> destroy = address -> {
                try { release.invokeExact(address); }
                catch (Throwable failure) { throw new AssertionError(failure); }
            };
            Supplier<byte[]> copy = () -> new byte[64 * 1024 * 1024];
            MemorySegment resource = (MemorySegment) acquire.invokeExact();
            if (resource.address() == 0 || (int) live.invokeExact() != 1) throw new AssertionError("Native acquisition failed");
            try {
                result = NativeCleanup.withRelease(resource, copy, destroy);
                throw new AssertionError("Expected the 64 MiB allocation to exceed the 32 MiB test heap");
            } catch (OutOfMemoryError expected) {
                int liveCount = (int) live.invokeExact();
                int releaseCount = (int) releases.invokeExact();
                if (liveCount != 0 || releaseCount != 1) {
                    throw new AssertionError("After allocation failure: live=" + liveCount + ", destructors=" + releaseCount);
                }
            }
        }
        System.out.println("Native cleanup after allocation failure: zero live resources, one destructor");
    }
}
