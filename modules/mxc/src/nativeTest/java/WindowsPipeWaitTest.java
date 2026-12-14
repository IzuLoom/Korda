package io.github.izuloom.korda.mxc.internal.io;

import java.time.Duration;

/** Verifies owner scheduling independently of the machine's timer resolution and backend support. */
final class WindowsPipeWaitTest {
    /** Prevents construction of this standalone scheduling check. */
    private WindowsPipeWaitTest() {}

    /** Checks bounded retries, steady idle polling and application signals that precede a park. */
    static void verify() {
        var wait = new WindowsPipeWait();
        reachIdle(wait);
        wait.afterScan(true);
        reachIdle(wait);

        byte[] block = new byte[4096];
        var input = new StreamEndpoint(true, block.length, Duration.ofSeconds(1), wait);
        var output = new StreamEndpoint(false, block.length, Duration.ofSeconds(1), wait);
        try {
            input.enqueue(block, 0, 1);
            wait.afterScan(false);
            reachIdle(wait);
            output.enqueue(block, 0, block.length);
            output.remove(1);
            wait.afterScan(false);
            reachIdle(wait);
            input.requestClose(false);
            wait.afterScan(false);
            reachIdle(wait);
            input.requestClose(true);
            wait.afterScan(false);
            reachIdle(wait);
        } finally {
            input.discard();
            output.discard();
            input.releasedByOwner();
            output.releasedByOwner();
        }
    }

    /** Requires immediate retries followed by increasing delays that remain capped during a long idle. */
    private static void reachIdle(WindowsPipeWait wait) {
        for (int i = 0; i < 16; i++) {
            if (wait.retryNanos() != 0) throw new AssertionError("Windows pipe handoff incurred a timer delay");
        }
        for (int millis : new int[] {1, 2, 4, 8, 16, 20}) {
            if (wait.retryNanos() != millis * 1_000_000L) throw new AssertionError("Unexpected Windows pipe backoff");
        }
        for (int i = 0; i < 1000; i++) {
            if (wait.retryNanos() != 20_000_000L) throw new AssertionError("Idle pipe polling did not stabilize");
        }
    }
}
