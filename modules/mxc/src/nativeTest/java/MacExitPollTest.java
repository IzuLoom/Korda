package io.github.izuloom.korda.mxc.internal.process;

/** Checks the Darwin control owner's poll schedule without timing live processes. */
public final class MacExitPollTest {
    /** Prevents construction of the standalone schedule check. */
    private MacExitPollTest() {}

    /** Verifies each exit hint, both orders of arrival and hints that arrive in the same poll. */
    public static void verify() {
        var drainedFirst = new MacExitPoll();
        expect(drainedFirst, false, false, 20_000_000);
        backoff(drainedFirst, true, false);
        backoff(drainedFirst, true, true);

        var killedFirst = new MacExitPoll();
        expect(killedFirst, false, true, 250_000);
        expect(killedFirst, false, true, 500_000);
        backoff(killedFirst, true, true);
        backoff(new MacExitPoll(), true, true);
    }

    /** Requires a bounded burst of short waits, then a stable idle delay while the hint persists. */
    private static void backoff(MacExitPoll poll, boolean drained, boolean killed) {
        for (int nanos : new int[] {250_000, 500_000, 1_000_000, 2_000_000, 4_000_000, 8_000_000, 16_000_000})
            expect(poll, drained, killed, nanos);
        for (int i = 0; i < 1000; i++) expect(poll, drained, killed, 20_000_000);
    }

    /** Reports the observed state and delay when a transition is missed or repeated. */
    private static void expect(MacExitPoll poll, boolean drained, boolean killed, long expected) {
        long actual = poll.nextNanos(drained, killed);
        if (actual != expected) throw new AssertionError("Darwin exit poll drained=" + drained + " killed=" + killed
                + " expected " + expected + " ns, observed " + actual + " ns");
    }
}
