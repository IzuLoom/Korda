package docs;

import io.github.izuloom.korda.mxc.CaptureOptions;
import io.github.izuloom.korda.mxc.Mxc;
import io.github.izuloom.korda.mxc.dev.ExactRequest;
import io.github.izuloom.korda.mxc.dev.JsonOptions;
import io.github.izuloom.korda.mxc.dev.MxcDev;

/** Demonstrates exact request execution through the explicitly selected Dev API. */
public final class DevCapture {
  /** Prevents construction of the executable Dev API example. */
  private DevCapture() {}

  /** Borrows the Dev facade and verifies the captured output of an exact request. */
  public static void main(String[] args) throws Exception {
    try (Mxc client = Mxc.create()) {
      var dev = MxcDev.attach(client);
      var exact = ExactRequest.from(Requests.command("/usr/bin/printf mxc-dev"));
      var result = dev.run(exact, JsonOptions.defaults(), CaptureOptions.defaults());
      if (result.outcome().exitCode() != 0 || !result.stdoutUtf8().equals("mxc-dev")) {
        throw new AssertionError("Dev workload failed");
      }
    }
  }
}
