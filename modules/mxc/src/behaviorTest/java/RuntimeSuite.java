import io.github.izuloom.korda.mxc.internal.diagnostics.ConsentFixtureSuite;
import io.github.izuloom.korda.mxc.internal.io.IoSuite;
import io.github.izuloom.korda.mxc.internal.lifetime.ReleaseFailureSuite;
import io.github.izuloom.korda.mxc.internal.lifetime.SandboxAllocationSuite;
import io.github.izuloom.korda.mxc.internal.lifetime.SandboxLeaseSuite;
import io.github.izuloom.korda.mxc.tests.*;

/** Statically registers the isolated JVM and Native Image behavior cases. */
public final class RuntimeSuite {
    /** This launcher only exposes its process entry point. */
    private RuntimeSuite() {}

    /**
     * Executes one behavior suite against the packaged candidate.
     *
     * @param args the suite name and optional mechanism-only selector
     * @throws Throwable when a product assertion or native fixture fails
     */
    public static void main(String[] args) throws Throwable {
        if (args.length < 1 || args.length > 2 || args.length == 2 && !args[1].equals("mechanisms"))
            throw new IllegalArgumentException("Expected a suite and optional mechanisms selector");
        boolean mechanisms = args.length == 2;
        String[] noArgs = {};
        try {
            switch (args[0]) {
                case "ownership" -> {
                    LifetimeSuite.main(noArgs);
                    NativeOwnershipSuite.main(noArgs);
                    SandboxLeaseSuite.main(noArgs);
                    SandboxAllocationSuite.main(noArgs);
                    ReleaseFailureSuite.main(noArgs);
                }
                case "errors" -> ErrorSuite.main(noArgs);
                case "native-allocation" -> NativeAllocationSuite.main(noArgs);
                case "platform" -> PlatformSuite.main(noArgs);
                case "telemetry" -> {
                    TelemetrySuite.main(noArgs);
                    ConsentFixtureSuite.main(noArgs);
                }
                case "container" -> {
                    if (mechanisms) ContainerSuite.unsupported();
                    else ContainerSuite.main(noArgs);
                }
                case "process" -> {
                    if (mechanisms) NativeOwnershipSuite.main(noArgs);
                    else ProcessSuite.main(noArgs);
                }
                case "streams" -> {
                    if (mechanisms) IoSuite.main(noArgs);
                    else BackendIoSuite.main(noArgs);
                }
                case "async" -> {
                    if (mechanisms) {
                        LifetimeSuite.main(noArgs);
                        AsyncSuite.mechanisms();
                    } else AsyncSuite.main(noArgs);
                }
                case "pty" -> {
                    if (mechanisms) PtySuite.validateSizes();
                    else PtySuite.main(noArgs);
                }
                case "policy" -> {
                    if (mechanisms) PolicySuite.mechanisms();
                    else PolicySuite.main(noArgs);
                }
                case "dev" -> DevSuite.main(mechanisms ? noArgs : new String[] {"--backend"});
                case "io-mechanisms" -> IoSuite.main(noArgs);
                case "io-allocation-failure" -> IoSuite.allocationFailure();
                case "io-dual-output-pressure" -> IoSuite.doubleOutputPressure();
                case "callback-mechanisms" -> ConsentFixtureSuite.main(noArgs);
                case "policy-mechanisms" -> PolicySuite.mechanisms();
                case "lifecycle-errors" -> ContainerSuite.unsupported();
                case "release-failure" -> ReleaseFailureSuite.main(noArgs);
                default -> throw new IllegalArgumentException("Unknown behavior suite " + args[0]);
            }
        } catch (BackendSupport.BackendUnavailable unavailable) {
            System.err.println("BLOCKED actual SDK backend capability: " + unavailable.getMessage());
            System.exit(2);
        }
    }
}
