package docs;

import io.github.izuloom.korda.mxc.CaptureOptions;
import io.github.izuloom.korda.mxc.Mxc;
import io.github.izuloom.korda.mxc.PtySize;

/** Demonstrates starting, resizing and capturing output from a pseudoterminal. */
public final class Terminal {
  /** Prevents construction of the executable terminal example. */
  private Terminal() {}

  /** Starts a PTY, queues capture and checks the result after resizing its terminal. */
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
