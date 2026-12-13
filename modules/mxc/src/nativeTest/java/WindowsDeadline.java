import io.github.izuloom.korda.mxc.Mxc;
import io.github.izuloom.korda.mxc.TerminationReason;
import io.github.izuloom.korda.mxc.config.ContainerRequest;
import io.github.izuloom.korda.mxc.config.FilesystemPolicy;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Exercises the distinction between a Windows process deadline and an observer deadline. */
final class WindowsDeadline {
    /** Prevents construction of the ProcessContainer deadline verifier. */
    private WindowsDeadline() {}

    /**
     * Verifies natural completion, timed observation and explicit termination using the packaged Windows
     * client.
     */
    static void verify(Mxc client, Path workload) throws Exception {
        var files = FilesystemPolicy.builder().readonlyPaths(List.of(workload)).build();
        String executable = "\"" + workload + "\"";
        var quick = ContainerRequest.builder(executable + " separate").filesystem(files).timeoutMillis(5000).build();
        var exit = client.run(quick).outcome();
        require(!exit.timedOut() && exit.reason() == TerminationReason.EXITED && exit.exitCode() == 7,
                "Natural process exit before the execution deadline");

        for (long timeout : new long[] {8000, 0, 0xffff_ffffL}) {
            var sleeping = ContainerRequest.builder(executable + " sleep").filesystem(files).timeoutMillis(timeout).build();
            try (var process = client.spawn(sleeping)) {
                try {
                    process.waitFor(Duration.ofMillis(30));
                    throw new AssertionError("A short observation wait completed while the child should be running");
                } catch (TimeoutException expected) {
                    require(process.poll().isEmpty(), "An observer timeout must leave the child running");
                }
                var observer = process.waitForAsync().completion();
                var terminated = process.terminate().toCompletableFuture().get(5, TimeUnit.SECONDS);
                require(!terminated.timedOut() && terminated.reason() == TerminationReason.TERMINATED,
                        "An explicit termination must retain its reason with request timeout " + timeout);
                require(observer.toCompletableFuture().get(5, TimeUnit.SECONDS).equals(terminated)
                                && process.waitFor().equals(terminated),
                        "All terminal observers must see the same result");
            }
        }
    }

    /** Fails when observed Windows deadline behavior differs from the test expectation. */
    private static void require(boolean condition, String detail) {
        if (!condition) throw new AssertionError(detail);
    }
}
