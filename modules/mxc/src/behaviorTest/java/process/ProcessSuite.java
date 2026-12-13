package io.github.izuloom.korda.mxc.tests;

import static io.github.izuloom.korda.mxc.tests.TestSupport.*;
import static io.github.izuloom.korda.mxc.tests.BackendSupport.*;

import io.github.izuloom.korda.mxc.*;
import io.github.izuloom.korda.mxc.config.*;
import io.github.izuloom.korda.mxc.internal.process.ProcessOwner;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeoutException;

/** Real SDK process and observer behavior on the selected isolated Linux backend. */
public final class ProcessSuite {
    /** Prevents construction of the standalone process behavior suite. */
    private ProcessSuite() {}
    /** Exercises native execution outcomes, wait and termination through the selected Linux backend. */
    public static void main(String[] arguments) throws Exception {
        try (Mxc client = Mxc.create()) {
            baseline(client);
            ExecutionResult nonzero = client.run(request("/bin/sh -c 'exit 7'"));
            check(nonzero.outcome().exitCode() == 7 && !nonzero.outcome().timedOut()
                    && nonzero.outcome().reason() == TerminationReason.EXITED, "Nonzero workload exit remains native result data");
            var argumentRequest = request("/bin/sh -c 'printf \"%s|%s|%s\" \"$1\" \"$2\" \"$MXC_TEST_VALUE\"' marker '' 'α β'")
                    .toBuilder().environment(Environment.replace(List.of(new EnvironmentEntry("PATH", "/usr/bin:/bin"),
                            new EnvironmentEntry("MXC_TEST_VALUE", "value spaces")))).build();
            ExecutionResult argumentsResult = client.run(argumentRequest);
            check(stdout(argumentsResult).equals("|α β|value spaces"), "Empty arguments, Unicode, spaces and replacement environment retain boundaries");
            Path working = Files.createTempDirectory(Path.of("/var/tmp"), "mxc-工作目录-");
            try {
                // A mapped LXC uid needs search access to the empty test directory.
                Files.setPosixFilePermissions(working, java.nio.file.attribute.PosixFilePermissions.fromString("rwx--x--x"));
                var directoryRequest = request("/bin/pwd").toBuilder().workingDirectory(working)
                        .filesystem(FilesystemPolicy.builder().readonlyPaths(runtimePaths()).readwritePaths(List.of(working)).build())
                        .build();
                ExecutionResult directory = client.run(directoryRequest);
                check(stdout(directory).strip().equals(working.toString()), "Actual child receives exact Unicode working directory");
            } finally { Files.delete(working); }
            ExecutionResult timeout = client.run(request("/bin/sleep 5").toBuilder().timeoutMillis(100).build());
            check(timeout.outcome().timedOut() && timeout.outcome().reason() == TerminationReason.EXECUTION_TIMEOUT,
                    "Native launch-relative deadline remains distinct from observation timeout");
            try (MxcProcess child = client.spawn(request("/bin/sleep 10"))) {
                for (int i = 0; i < 10_000; i++) expect(TimeoutException.class, () -> child.waitFor(Duration.ZERO));
                check(child.poll().isEmpty(), "Observation deadlines leave the process running");
                check(((ProcessOwner<?>) child).waitRegistrationCount() == 0, "Timed synchronous waits do not retain observers");
                List<MxcOperation<WaitResult>> observers = new ArrayList<>();
                for (int i = 0; i < 1024; i++) observers.add(child.waitForAsync());
                check(expect(MxcException.class, child::waitForAsync).code() == ErrorCode.RESOURCE_LIMIT, "Live waiter registry is bounded at 1024");
                for (var observer : observers) observer.cancel();
                check(((ProcessOwner<?>) child).waitRegistrationCount() == 0 && child.poll().isEmpty(),
                        "Observer cancellation removes registrations without terminating the child");
                WaitResult first = await(child.terminate());
                WaitResult repeated = await(child.terminate());
                check(first.equals(repeated) && first.equals(child.waitFor()) && first.equals(child.poll().orElseThrow()),
                        "Terminate, wait and poll share one finalized immutable outcome");
                check(first.reason() == TerminationReason.TERMINATED, "Explicit successful native termination retains its reason");
            }
            for (int i = 0; i < 12; i++) {
                try (MxcProcess child = client.spawn(request("/bin/true"))) {
                    WaitResult result = await(child.terminate());
                    check(result.reason() == TerminationReason.EXITED || result.reason() == TerminationReason.TERMINATED,
                            "Terminate racing exit has one supported native cause");
                    check(child.waitFor().equals(result), "Repeated terminal observer cannot rewrite the race outcome");
                }
            }
        }
        passed("Actual SDK process, timeout, waiter and termination behavior");
    }
}
