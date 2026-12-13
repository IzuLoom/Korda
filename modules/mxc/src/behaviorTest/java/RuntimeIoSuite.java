import io.github.izuloom.korda.mxc.internal.io.IoSuite;

/** Entry point for allocation fault reproduction on a bounded Native Image heap. */
public final class RuntimeIoSuite {
    /** This launcher has no instance state. */
    private RuntimeIoSuite() {}

    /**
     * Runs one allocation fault case in a fresh process.
     *
     * @param args the chosen single-stream or double-output fault case
     * @throws Throwable when the native fixture calls or test checks fail
     */
    public static void main(String[] args) throws Throwable {
        if (args.length != 1) throw new IllegalArgumentException("Expected a single allocation fault case");
        switch (args[0]) {
            case "io-allocation-failure" -> IoSuite.allocationFailure();
            case "io-dual-output-pressure" -> IoSuite.doubleOutputPressure();
            default -> throw new IllegalArgumentException("Unknown I/O fault case " + args[0]);
        }
    }
}
