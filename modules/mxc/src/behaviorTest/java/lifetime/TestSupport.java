package io.github.izuloom.korda.mxc.tests;

import java.time.Duration;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/** Small assertion helpers; every suite exits unsuccessfully on an unmet assertion. */
public final class TestSupport {
    private static final AtomicInteger ASSERTIONS = new AtomicInteger();
    private static final AtomicInteger REPORTED = new AtomicInteger();
    /** Prevents construction of the shared assertion utility. */
    private TestSupport() {}
    /** Records an assertion and fails with the supplied description if it is false. */
    public static void check(boolean condition, String description) {
        ASSERTIONS.incrementAndGet();
        if (!condition) throw new AssertionError(description);
    }
    /**
     * Requires the action to fail with the requested exception type and returns the observed exception.
     */
    public static <T extends Throwable> T expect(Class<T> type, Throwing action) {
        ASSERTIONS.incrementAndGet();
        try { action.run(); }
        catch (Throwable failure) {
            if (type.isInstance(failure)) return type.cast(failure);
            throw new AssertionError("Expected " + type.getName() + ", received " + failure, failure);
        }
        throw new AssertionError("Expected " + type.getName());
    }
    /** Waits up to fifteen seconds for the supplied completion stage. */
    public static <T> T await(CompletionStage<T> result) throws Exception {
        return result.toCompletableFuture().get(15, TimeUnit.SECONDS);
    }
    /** Waits for an asynchronously observed invariant within the ten second test budget. */
    public static void eventually(BooleanSupplier condition, String description) throws InterruptedException {
        long started = System.nanoTime();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() - started >= Duration.ofSeconds(10).toNanos()) throw new AssertionError(description);
            Thread.sleep(1);
        }
        check(true, description);
    }
    /** Reports the number of assertions executed since the previous report. */
    public static void passed(String suite) {
        int count = ASSERTIONS.get();
        System.out.println(suite + ": " + (count - REPORTED.getAndSet(count)) + " assertions passed");
    }
    /** Assertion callback that can propagate a checked failure. */
    @FunctionalInterface public interface Throwing { /** Runs the checked assertion callback. */ void run() throws Exception; }
}
