package acceptance.loader;

import io.github.izuloom.korda.mxc.ErrorCode;
import io.github.izuloom.korda.mxc.Mxc;
import io.github.izuloom.korda.mxc.MxcException;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicReference;

/** Parent holds the actual cross-process extraction lock until the handshake. */
public final class LoaderInterrupted {
    /** Prevents construction of the standalone extraction interruption probe. */
    private LoaderInterrupted() {}
    /** Interrupts a runtime loader that is waiting for another process to release the cache lock. */
    public static void main(String[] arguments) throws Exception {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread waiting = Thread.ofPlatform().start(() -> {
            try (Mxc client = Mxc.create()) { failure.set(new AssertionError("Unexpected unlocked runtime " + client.runtimeInfo())); }
            catch (Throwable error) { failure.set(error); }
        });
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        boolean locked = false;
        while (waiting.isAlive() && System.nanoTime() - deadline < 0) {
            if (Arrays.stream(waiting.getStackTrace()).anyMatch(frame -> frame.getMethodName().equals("lockEntry")
                    && frame.getClassName().equals("io.github.izuloom.korda.mxc.internal.loading.RuntimeLocator"))) {
                locked = true;
                break;
            }
            Thread.onSpinWait();
        }
        if (!locked) throw new AssertionError("Loader did not reach the externally held file lock", failure.get());
        waiting.interrupt();
        waiting.join(Duration.ofSeconds(20));
        if (waiting.isAlive()) throw new AssertionError("Interrupted extraction owner did not stop");
        if (!(failure.get() instanceof MxcException exception) || exception.code() != ErrorCode.IO_ERROR)
            throw new AssertionError("Interrupted extraction must fail explicitly before native loading", failure.get());
        System.out.println("INTERRUPTED_BEFORE_NATIVE_LOAD");
        System.out.flush();
        if (System.in.read() == -1) throw new AssertionError("Parent did not release the lock");
        try (Mxc client = Mxc.create()) {
            if (!client.runtimeInfo().nativeVersion().equals("1.1.0")) throw new AssertionError("Retry loaded wrong cohort");
        }
        System.out.println("PRELOAD_RETRY_PASSED");
    }
}
