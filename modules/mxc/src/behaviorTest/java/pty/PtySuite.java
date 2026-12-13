package io.github.izuloom.korda.mxc.tests;

import static io.github.izuloom.korda.mxc.tests.TestSupport.*;
import static io.github.izuloom.korda.mxc.tests.BackendSupport.*;

import io.github.izuloom.korda.mxc.*;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Arrays;
import java.util.HexFormat;

/** Actual native PTY merged output, resize and slow post-exit bridge draining. */
public final class PtySuite {
    /** Prevents construction of the standalone PTY behavior suite. */
    private PtySuite() {}
    /** Checks upper and lower bounds of terminal dimensions. */
    public static void validateSizes() throws Exception {
        expect(IllegalArgumentException.class, () -> new PtySize(0, 24));
        expect(IllegalArgumentException.class, () -> new PtySize(80, 32768));
        expect(IllegalArgumentException.class, () -> new PtySize(65535, 24));
        passed("PTY size bounds");
    }

    /** Runs the PTY backend cases covering output, resizing and drain behavior. */
    public static void main(String[] arguments) throws Exception {
        validateSizes();
        try (Mxc client = Mxc.create(ClientOptions.builder().streamBufferBytes(4096).drainTimeout(Duration.ofSeconds(5)).build())) {
            baseline(client);
            try (MxcPtyProcess child = client.spawnPty(request("/bin/sh -c 'sleep 0.25; stty size; printf stdout; printf stderr >&2'"), new PtySize(80,24))) {
                check(child.stderr().isEmpty(), "Native PTY exposes merged output and no separate stderr");
                InputStream output = child.stdout().orElseThrow();
                child.resize(new PtySize(100,40));
                PtySize resized = child.size();
                check(resized.equals(new PtySize(100,40)) && child.size().equals(resized), "Successful native resize updates cached dimensions");
                String text = new String(output.readAllBytes(), StandardCharsets.UTF_8);
                check(child.waitFor().exitCode() == 0 && text.contains("40 100") && text.contains("stdout") && text.contains("stderr"),
                        "Native PTY dimensions and merged stdout/stderr reach the child and reader");
            }
            slowReader(client, 24576);
            slowReader(client, Integer.parseInt(System.getenv("MXC_TEST_PTY_BURST_BYTES")));
        }
        drainTimeout();
        passed("Actual SDK PTY merged IO, resize and drain barrier");
    }

    /** Verifies payload integrity when a PTY reader deliberately waits before draining output. */
    private static void slowReader(Mxc client, int expected) throws Exception {
        try (MxcPtyProcess child = client.spawnPty(request("/usr/bin/head -c " + expected + " /dev/zero"), new PtySize(80, 24))) {
            InputStream output = child.stdout().orElseThrow();
            Thread.sleep(1500); // Longer than the upstream bridge's one-second finalization cutoff.
            byte[] bytes = output.readAllBytes();
            WaitResult outcome = child.waitFor();
            int mismatch = Arrays.mismatch(new byte[expected], bytes);
            int offset = Math.max(0, mismatch);
            String preview = new String(bytes, offset, Math.min(bytes.length - offset, 80),
                    StandardCharsets.ISO_8859_1).replaceAll("[^ -~]", ".");
            String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            System.out.println("Slow PTY reader after EOF: exit=" + outcome.exitCode() + ", timedOut=" + outcome.timedOut()
                    + ", reason=" + outcome.reason() + ", received=" + bytes.length + "/" + expected + ", sha256=" + digest
                    + ", firstMismatch=" + mismatch + ", mergedOutputAtMismatch=" + (mismatch < 0 ? "" : preview));
            check(outcome.succeeded() && mismatch < 0, "Slow PTY reader must receive all " + expected + " NUL bytes and exit successfully");
        }
    }

    /** Exercises timeout when a PTY consumer does not drain available bytes. */
    private static void drainTimeout() throws Exception {
        Mxc client = Mxc.create(ClientOptions.builder().streamBufferBytes(4096)
                .drainTimeout(Duration.ofMillis(200)).build());
        try {
            MxcPtyProcess child = client.spawnPty(request("/usr/bin/head -c 24576 /dev/zero"), new PtySize(80, 24));
            try {
                InputStream output = child.stdout().orElseThrow();
                // With its only output queue claimed and full, the IO owner must mark incomplete
                // delivery before the control owner can finalize the native PTY bridge.
                WaitResult result = child.waitFor(Duration.ofSeconds(10));
                check(result.exitCode() == 0 && !result.timedOut(), "PTY drain timeout preserves the process outcome");
                byte[] chunk = new byte[1024];
                int delivered = 0;
                try {
                    for (int n; (n = output.read(chunk)) >= 0;) delivered += n;
                    throw new AssertionError("A timed-out PTY direct reader must not receive clean EOF");
                } catch (IOException incomplete) {
                    check(delivered > 0 && delivered < 24576, "Reader receives the buffered prefix followed by incomplete output");
                }
                CleanupReport report = await(child.closeAsync());
                check(report.nativeResourcesReleased() && report.failures().stream()
                        .anyMatch(failure -> failure.code() == ErrorCode.DRAIN_TIMEOUT),
                        "PTY cleanup releases its native resources and retains the drain timeout");
            } finally {
                await(child.closeAsync());
            }
        } finally {
            await(client.closeAsync());
        }
    }
}
