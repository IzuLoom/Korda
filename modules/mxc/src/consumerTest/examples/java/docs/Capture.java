package docs;

import io.github.izuloom.korda.mxc.CaptureOptions;
import io.github.izuloom.korda.mxc.CaptureOverflow;
import io.github.izuloom.korda.mxc.Mxc;
import java.time.Duration;

/** Demonstrates bounded capture of a simple command's output. */
public final class Capture {
  /** Prevents construction of the executable capture example. */
  private Capture() {}

  /** Executes a command with finite output and drain limits and validates its captured result. */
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
