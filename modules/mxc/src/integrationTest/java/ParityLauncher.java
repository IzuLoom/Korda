package acceptance.linux;

import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass;

import java.io.PrintWriter;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;

/** Standard JUnit Platform integration; unavailable required tests are never skips. */
public final class ParityLauncher {
    /** Prevents construction of the standalone JUnit launcher. */
    private ParityLauncher() {}
    /** Runs the selected backend parity suite and prints its JUnit result and failures. */
    public static void main(String[] arguments) {
        var listener = new SummaryGeneratingListener();
        LauncherFactory.create().execute(LauncherDiscoveryRequestBuilder.request()
                .selectors(selectClass(ParityTest.class)).build(), listener);
        var result = listener.getSummary();
        result.printTo(new PrintWriter(System.out, true));
        result.printFailuresTo(new PrintWriter(System.err, true));
        if (result.getTestsFoundCount() != 1 || result.getTestsSkippedCount() != 0 || result.getTestsAbortedCount() != 0)
            throw new AssertionError("Missing, skipped or aborted parity corpus cannot satisfy Linux acceptance");
        if (!result.getFailures().isEmpty()) System.exit(result.getFailures().stream()
                .allMatch(failure -> failure.getException() instanceof ParityTest.BaselineUnavailable) ? 2 : 1);
    }
}
