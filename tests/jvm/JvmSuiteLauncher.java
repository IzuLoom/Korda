package acceptance.jvm;

import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass;

import java.io.PrintWriter;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;

/** Standard JUnit Platform launcher with blocked-versus-failed reporting. */
public final class JvmSuiteLauncher {
    private JvmSuiteLauncher() {}
    public static void main(String[] arguments) {
        var request = LauncherDiscoveryRequestBuilder.request().selectors(selectClass(JvmAcceptanceTest.class)).build();
        var listener = new SummaryGeneratingListener();
        LauncherFactory.create().execute(request, listener);
        var summary = listener.getSummary();
        summary.printTo(new PrintWriter(System.out, true));
        summary.printFailuresTo(new PrintWriter(System.err, true));
        if (summary.getTestsFoundCount() < 14 || summary.getTestsSkippedCount() != 0 || summary.getTestsAbortedCount() != 0)
            throw new AssertionError("Missing, skipped or aborted JUnit cases do not satisfy the JVM matrix");
        if (!summary.getFailures().isEmpty()) {
            boolean onlyBlocked = summary.getFailures().stream().allMatch(failure -> failure.getException() instanceof JvmAcceptanceTest.BlockedGate);
            System.exit(onlyBlocked ? 2 : 1);
        }
    }
}
