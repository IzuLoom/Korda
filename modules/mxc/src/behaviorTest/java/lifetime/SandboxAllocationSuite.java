package io.github.izuloom.korda.mxc.internal.lifetime;

import java.lang.foreign.Arena;
import java.lang.foreign.ValueLayout;
import java.util.concurrent.atomic.AtomicInteger;

/** An actual 64 MiB allocation in an admitted callback exceeds this suite's 32 MiB heap. */
public final class SandboxAllocationSuite {
    private static volatile byte[] copied;

    /** Prevents construction of the standalone sandbox allocation suite. */
    private SandboxAllocationSuite() {}

    /**
     * Checks that sandbox destruction still executes when an owned call fails to allocate its expected
     * result.
     */
    public static void main(String[] args) {
        Arena storage = Arena.ofConfined();
        AtomicInteger destructors = new AtomicInteger();
        OwnedSandbox owner = new OwnedSandbox(storage.allocate(ValueLayout.JAVA_INT), address -> {
            storage.close();
            destructors.incrementAndGet();
        });
        try {
            copied = owner.call(address -> new byte[64 * 1024 * 1024]);
            throw new AssertionError("The bounded-heap allocation unexpectedly succeeded");
        } catch (OutOfMemoryError expected) {
            owner.close();
            owner.close();
            if (!owner.nativeResourcesReleased() || destructors.get() != 1 || storage.scope().isAlive()) {
                throw new AssertionError("An aborted sandbox call retained its lease or repeated destruction");
            }
        }
        System.out.println("Sandbox call allocation failure: lease released and one native destructor");
    }
}
