# Execution, ownership and bounded IO

`Mxc` owns admission and child process lifetimes. Keep it in a try-with-resources
scope. A spawned `MxcProcess` is separately owned and must also be closed. Its
stdin/stdout/stderr wrappers are borrowed children; closing the process closes
them. A Dev view borrows the same client and never owns another native engine.

## Build a typed request

The examples below use this Linux helper. It grants read access to standard
tool and library locations, replaces the environment explicitly and selects
Bubblewrap. For macOS, use `Containment.process()` and filesystem grants for the
Seatbelt workload. On Windows, use `Containment.process()` with an appropriate
Windows command line and filesystem grants for ProcessContainer. Review these
grants for your application. Save the Linux helper as
`src/main/java/docs/Requests.java`.

<!-- mxc-example: java Requests.java support -->
```java
package docs;

import io.github.izuloom.korda.mxc.config.ContainerRequest;
import io.github.izuloom.korda.mxc.config.Containment;
import io.github.izuloom.korda.mxc.config.Environment;
import io.github.izuloom.korda.mxc.config.EnvironmentEntry;
import io.github.izuloom.korda.mxc.config.FilesystemPolicy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

public final class Requests {
  private Requests() {}

  public static ContainerRequest command(String trustedCommandLine) {
    var tools = List.of("/usr", "/bin", "/lib", "/lib64", "/etc/ld.so.cache").stream()
        .map(Path::of).filter(Files::exists).toList();
    return ContainerRequest.builder(trustedCommandLine)
        .containment(Containment.bubblewrap())
        .environment(Environment.replace(List.of(new EnvironmentEntry("LANG", "C"))))
        .filesystem(FilesystemPolicy.builder().readonlyPaths(tools).build())
        .timeout(Duration.ofSeconds(20)).build();
  }
}
```

`commandLine` is trusted upstream command-line text, not an argv array. The SDK
preserves it and does not promise shell-injection safety or invent quoting rules.
These examples use fixed trusted text. Treat an explicitly invoked shell and
any interpolation according to that shell's rules; do not concatenate untrusted
arguments into these examples.

An omitted field, an explicit empty list, `false`, zero and explicit JSON null
have distinct schema semantics. Typed configuration preserves supported presence
choices. `Environment.backendDefault()` lets the backend select its defaults.
`Environment.replace(...)` supplies the full ordered environment, including an
explicitly empty one. `Environment.overlay(...)` applies the entries over the
backend's defaults. Java reads the host environment only for helpers whose
no-argument overload explicitly requests it.
`timeoutMillis(0)` has the upstream meaning of no execution timeout; omitting the
field is a separate choice. Duration authoring requires an exact millisecond
value in the unsigned 32-bit range.

For Windows ProcessContainer, a missing timeout, zero, or `4294967295` gives
the process an unlimited execution budget.

## Capture a bounded result

<!-- mxc-example: java Capture.java backend -->
```java
package docs;

import io.github.izuloom.korda.mxc.CaptureOptions;
import io.github.izuloom.korda.mxc.CaptureOverflow;
import io.github.izuloom.korda.mxc.Mxc;
import java.time.Duration;

public final class Capture {
  private Capture() {}

  public static void main(String[] args) throws Exception {
    var capture = CaptureOptions.defaults().withMaxStdoutBytes(4096)
        .withMaxStderrBytes(4096).withOverflow(CaptureOverflow.FAIL)
        .withDrainTimeout(Duration.ofSeconds(2));
    try (Mxc client = Mxc.create()) {
      var result = client.run(Requests.command("/usr/bin/printf mxc-example"), capture);
      if (result.outcome().exitCode() != 0 || !result.stdoutUtf8().equals("mxc-example")) {
        throw new AssertionError("Workload did not produce its required output");
      }
      System.out.println(result.stdoutUtf8());
    }
  }
}
```

Capture defaults retain at most 16 MiB per output direction and accept at most
16 MiB of input. Per-direction retained-output limits can be set from zero to
`2147483639` bytes; choose much smaller budgets for normal workloads. `FAIL`
reports `OUTPUT_LIMIT` and retained partial output. `TRUNCATE` retains only the
budgeted prefix and reports truncation while continuing to drain. Captured bytes
are binary and defensively copied. UTF-8/text accessors reject malformed data
instead of replacing it silently. A nonzero workload exit is a result, not an
SDK exception, and must be checked as above.

## Full duplex: drain both outputs while writing

Claiming a stream commits that direction to manual use. Start both output drains
and the input writer concurrently. Waiting while ignoring a claimed output can
block a child once bounded buffers fill. The first wait discards only unclaimed
outputs and closes only unclaimed stdin. `poll()` only reads a cached terminal
result: it claims/discards nothing, starts no wait and calls no native function.

<!-- mxc-example: java Duplex.java backend -->
```java
package docs;

import io.github.izuloom.korda.mxc.Mxc;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.concurrent.Executors;

public final class Duplex {
  private Duplex() {}

  public static void main(String[] args) throws Exception {
    byte[] payload = new byte[512 * 1024];
    for (int i = 0; i < payload.length; i++) payload[i] = (byte) i;
    try (Mxc client = Mxc.create();
         var process = client.spawn(Requests.command("/usr/bin/cat"));
         var tasks = Executors.newVirtualThreadPerTaskExecutor()) {
      var input = process.stdin().orElseThrow();
      var output = process.stdout().orElseThrow();
      var error = process.stderr().orElseThrow();
      var writing = tasks.submit(() -> {
        try (input) { input.write(payload); }
        return null;
      });
      var reading = tasks.submit(() -> {
        var hash = MessageDigest.getInstance("SHA-256");
        byte[] chunk = new byte[8192];
        long count = 0;
        for (int size; (size = output.read(chunk)) != -1;) {
          hash.update(chunk, 0, size);
          count += size;
          if (count > payload.length) throw new AssertionError("Unexpected output size");
        }
        if (count != payload.length) throw new AssertionError("Incomplete output");
        return hash.digest();
      });
      var errors = tasks.submit(() -> error.transferTo(OutputStream.nullOutputStream()));
      var result = process.waitFor();
      writing.get();
      if (result.exitCode() != 0 || errors.get() != 0L
          || !Arrays.equals(reading.get(), MessageDigest.getInstance("SHA-256").digest(payload))) {
        throw new AssertionError("Full-duplex transfer failed");
      }
    }
  }
}
```

Do not call `capture()` after any endpoint was claimed or after the first
wait/discard transition. Capture claims untouched directions atomically. Separate
directions progress independently; multiple readers of the same wrapper share
one sequence rather than receive independent copies. Closing stdin delivers the
accepted bytes within its close budget and then closes the pipe; it does not
request termination or prove the workload processed every byte.

Size the heap for concurrent stdout and stderr queues, retained capture results
and the Native Image runtime. On the tested GraalVM build, two unread 16 MiB
queues exhausted a 32 MiB heap. After the SDK reported an IO error and the
consumer released its buffers, a subsequent first telemetry query could hang.
For a small heap, drain both outputs as they arrive and size queue and capture
limits for the number of live processes. [Integration review](../reviews/mxc-implementation.md)

## Observation timeout, owning cancellation and cleanup

For Windows ProcessContainer, MXC v1.1.0 applies the request's execution
timeout during a blocking native wait. A native poll can still report a running
process after that timeout. For piped and inherited streams, the SDK starts
the finite execution budget after launch returns. At expiry its control
owner polls once more and calls `kill_for_timeout` if the process is still
running. The eventual `WaitResult` reports `timedOut()` as `true` and
`reason()` as `EXECUTION_TIMEOUT` after native finalization. On Linux, the
native poll applies the request's execution deadline directly.

`await(Duration)` limits that observation only. It does not change the request's
execution deadline or terminate the process. Cancelling a detached
`completion().toCompletableFuture()` also affects only that observer. Request
operation cancellation explicitly with `operation.cancel()`.

An owned `runAsync`/capture cancellation requests process termination. Cancelling
a `waitForAsync` observation merely detaches the wait and leaves the separately
owned process running. Use `process.terminate()` when that process should end.
Cancellation disposition describes admission of the request, not proof that
native access has already stopped.

<!-- mxc-example: java Cancel.java backend -->
```java
package docs;

import io.github.izuloom.korda.mxc.Mxc;
import io.github.izuloom.korda.mxc.MxcCleanupException;
import java.time.Duration;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeoutException;

public final class Cancel {
  private Cancel() {}

  public static void main(String[] args) throws Exception {
    Mxc client = Mxc.create();
    try {
      var operation = client.runAsync(Requests.command("/usr/bin/sleep 10"));
      try {
        var early = operation.await(Duration.ofMillis(10));
        throw new AssertionError("Workload ended before cancellation: " + early.outcome().exitCode());
      } catch (TimeoutException expected) {
        operation.cancel();
      }
      try { operation.await(); }
      catch (CancellationException expected) { /* Result publication only. */ }
      var cleanup = operation.cleanup().toCompletableFuture().get();
      if (!cleanup.nativeResourcesReleased() || !cleanup.failures().isEmpty()) {
        throw new AssertionError("Cleanup did not complete successfully");
      }
    } finally {
      try { client.close(); }
      catch (MxcCleanupException overdue) {
        var eventual = overdue.cleanup().toCompletableFuture().get();
        if (!eventual.nativeResourcesReleased() || !eventual.failures().isEmpty()) throw overdue;
      }
    }
  }
}
```

`close()` uses the configured close budget and can report `MxcCleanupException`
while safe native cleanup continues. Its observer-only `cleanup()` stage tracks
the actual eventual outcome. `closeAsync()` exposes that outcome directly.
Retain and inspect it when a deadline expires. Client defaults are 64 admitted
processes, 256 KiB per stream buffer, a 2-second output drain budget and a
5-second close budget. Buffers and admission are bounded; cancellation/completion
does not bypass physical native ownership obligations.

## PTY: merged output and ordered finalization

PTY size is `(columns, rows)`, each `1..32767`, with default `80 x 24`.
`stdout()` is merged terminal output and `stderr()` is absent. Resize is
serialized; cancelling an already dispatched resize only cancels that observation
and does not kill the child. Cached size changes only after native success.

<!-- mxc-example: java Terminal.java pty -->
```java
package docs;

import io.github.izuloom.korda.mxc.CaptureOptions;
import io.github.izuloom.korda.mxc.Mxc;
import io.github.izuloom.korda.mxc.PtySize;

public final class Terminal {
  private Terminal() {}

  public static void main(String[] args) throws Exception {
    // Fixed trusted shell text; no caller-controlled interpolation.
    var request = Requests.command("/bin/sh -c 'printf mxc-pty; sleep 1'");
    try (Mxc client = Mxc.create(); var terminal = client.spawnPty(request, new PtySize(80, 24))) {
      var capture = terminal.capture(CaptureOptions.defaults());
      terminal.resize(new PtySize(100, 30));
      var result = capture.await();
      if (result.outcome().exitCode() != 0 || !result.stdoutUtf8().contains("mxc-pty")) {
        throw new AssertionError("PTY workload output is incomplete");
      }
      var cleanup = capture.cleanup().toCompletableFuture().get();
      if (!cleanup.nativeResourcesReleased()) throw new AssertionError("PTY cleanup pending");
    }
  }
}
```

Normal PTY completion drains bridge output to natural EOF before native finalization.
A slow consumer can therefore observe the child exit before `poll()` or wait
publishes its finalized result. Expiring the drain budget reports `DRAIN_TIMEOUT`
with available partial output; it is not successful complete capture. Explicitly
closing output discards its remainder. The pinned upstream bridge can hide some
reader/sink errors as EOF without native diagnostics, so a complete-looking
stream cannot certify every terminal byte was delivered. On Linux and macOS,
closing PTY input requests canonical-mode VEOF. Raw-mode applications need
their own completion protocol.

LXC can also lose bytes before they reach the MXC bridge. With Ubuntu's
`1:5.0.3-2ubuntu7.3` package, a child writing 24,576 bytes exited successfully
after the LXC terminal relay discarded part of a short write. The SDK and the
upstream C ABI both observed early EOF. For workloads that require complete
PTY output, use an LXC package containing the terminal write-loop fix. Debian
13's `1:6.0.4-4+deb13u4` backport delivered every byte in the same test.
[LXC fix](https://github.com/lxc/lxc/commit/b964611b3f2453c9cc5027c0211caba6f92f1071) ·
[Debian backport](https://sources.debian.org/patches/lxc/1%3A6.0.4-4%2Bdeb13u4/0105-cherry-pick-fix-heavy-io-pts.patch/)
