package io.github.izuloom.korda.mxc.internal.process;

/** Darwin can report output EOF or accept a kill shortly before the native wait sees the exit. */
final class MacExitPoll {
    private static final long IDLE_NANOS = 20_000_000;
    private long interval = IDLE_NANOS;
    private boolean drained;
    private boolean killed;

    /** Shortens the poll interval once per transition, then backs off for a still-running child. */
    long nextNanos(boolean outputDrained, boolean killIssued) {
        if ((outputDrained && !drained) || (killIssued && !killed)) interval = 250_000;
        drained = outputDrained;
        killed = killIssued;
        long delay = interval;
        interval = Math.min(IDLE_NANOS, interval * 2);
        return delay;
    }
}
