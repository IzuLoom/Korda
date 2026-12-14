package io.github.izuloom.korda.mxc.internal.io;

import java.util.concurrent.locks.LockSupport;

/** Bounded backoff for synchronous Windows pipes, which cannot signal data readiness to the owner. */
final class WindowsPipeWait implements PipeWakeup {
    // The producer often refills the pipe between two PeekNamedPipe calls. A timer on the
    // first empty scan turns these brief handoffs into millisecond gaps on Windows.
    private static final int RECHECKS = 16;
    private static final int MAX_MILLIS = 20;
    private int emptyScans;
    private volatile boolean signalled;
    private volatile Thread parked;

    /** Signals application-side work without taking the owner's lock or waiting for a timer. */
    @Override public void signal() {
        signalled = true;
        LockSupport.unpark(parked);
    }

    /** Rescans immediately after progress and backs off only while consecutive scans find no work. */
    void afterScan(boolean progress) {
        if (progress || signalled) {
            signalled = false;
            emptyScans = 0;
            return;
        }
        long delay = retryNanos();
        if (delay == 0) {
            Thread.onSpinWait();
            return;
        }
        parked = Thread.currentThread();
        try {
            // A signal before publication is visible here. A later signal supplies the park permit.
            if (!signalled) LockSupport.parkNanos(this, delay);
        } finally {
            parked = null;
        }
    }

    /** Returns zero for a bounded burst of probes, then 1, 2, 4, 8, 16 and at most 20 ms. */
    long retryNanos() {
        if (emptyScans < RECHECKS) {
            emptyScans++;
            return 0;
        }
        int millis = 1 << (emptyScans - RECHECKS);
        if (millis >= MAX_MILLIS) return MAX_MILLIS * 1_000_000L;
        emptyScans++;
        return millis * 1_000_000L;
    }
}
