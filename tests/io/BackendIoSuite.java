package io.github.izuloom.korda.mxc.tests;

import static io.github.izuloom.korda.mxc.tests.TestSupport.*;
import static io.github.izuloom.korda.mxc.tests.BackendSupport.*;

import io.github.izuloom.korda.mxc.*;
import java.io.InputStream;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;

/** Actual MXC full-duplex and bounded output behavior after a positive isolated baseline. */
public final class BackendIoSuite {
    private BackendIoSuite() {}
    public static void main(String[] arguments) throws Exception {
        try (Mxc client = Mxc.create(ClientOptions.builder().streamBufferBytes(4096).drainTimeout(Duration.ofSeconds(5)).build())) {
            baseline(client);
            byte[] input = new byte[4 * 1024 * 1024];
            for (int i = 0; i < input.length; i++) input[i] = (byte) (i % 256);
            // Write to the inherited streams. Reopening /dev/stderr traverses procfs,
            // which an unprivileged LXC profile may correctly deny.
            String copyBoth = """
                    /usr/bin/python3 -c 'import sys
                    while chunk := sys.stdin.buffer.read(65536):
                        sys.stdout.buffer.write(chunk)
                        sys.stdout.buffer.flush()
                        sys.stderr.buffer.write(chunk)
                        sys.stderr.buffer.flush()'
                    """.strip();
            ExecutionResult result = client.run(request(copyBoth),
                    new CaptureOptions(input.length, input.length, CaptureOverflow.FAIL, Duration.ofSeconds(5), input));
            check(result.outcome().exitCode() == 0 && Arrays.equals(input, result.stdout()) && Arrays.equals(input, result.stderr()),
                    "Actual child handles simultaneous 4 MiB stdin/stdout/stderr with 4 KiB SDK queues");
            try (MxcProcess child = client.spawn(request("/usr/bin/head -c 524288 /dev/zero"))) {
                InputStream stream = child.stdout().orElseThrow();
                CompletableFuture<Integer> count = new CompletableFuture<>();
                Thread.ofPlatform().start(() -> {
                    try {
                        int total = 0, size;
                        byte[] bytes = new byte[1024];
                        while ((size = stream.read(bytes)) >= 0) { total += size; Thread.sleep(1); }
                        count.complete(total);
                    } catch (Throwable failure) { count.completeExceptionally(failure); }
                });
                WaitResult outcome = child.waitFor();
                int received = await(count);
                check(outcome.succeeded() && received == 524288, "Slow direct output: exit=" + outcome.exitCode()
                        + ", timedOut=" + outcome.timedOut() + ", received=" + received + "/524288");
            }
            for (CaptureOverflow overflow : CaptureOverflow.values()) {
                CaptureOptions limited = new CaptureOptions(8192, 8192, overflow, Duration.ofSeconds(5), new byte[0]);
                if (overflow == CaptureOverflow.FAIL) {
                    MxcException failure = expect(MxcException.class, () -> client.run(request("/usr/bin/head -c 1048576 /dev/zero"), limited));
                    check(failure.code() == ErrorCode.CAPTURE_LIMIT && failure.partialResult().orElseThrow().stdout().length == 8192,
                            "Actual capture limit fails with retained bounded partial output");
                } else {
                    ExecutionResult truncated = client.run(request("/usr/bin/head -c 1048576 /dev/zero"), limited);
                    int stdoutBytes = truncated.stdout().length;
                    check(truncated.outcome().succeeded() && truncated.stdoutTruncated() && stdoutBytes == 8192,
                            "Bounded stdout capture: exit=" + truncated.outcome().exitCode()
                                    + ", timedOut=" + truncated.outcome().timedOut() + ", stdoutBytes=" + stdoutBytes
                                    + ", truncated=" + truncated.stdoutTruncated() + ", stderr=" + truncated.stderrUtf8().strip());
                }
            }
        }
        passed("Actual SDK bounded full-duplex IO");
    }
}
