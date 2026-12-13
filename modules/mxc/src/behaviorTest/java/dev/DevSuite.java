import io.github.izuloom.korda.mxc.CaptureOptions;
import io.github.izuloom.korda.mxc.Mxc;
import io.github.izuloom.korda.mxc.dev.DevContainerRequest;
import io.github.izuloom.korda.mxc.dev.JsonOptions;
import io.github.izuloom.korda.mxc.dev.MxcDev;
import io.github.izuloom.korda.mxc.dev.TestFeature;
import io.github.izuloom.korda.mxc.tests.BackendSupport;
import java.util.Optional;

/** Executes the mechanism fixture, real packaged-client boundary and requested backend controls. */
public final class DevSuite {
  /** Prevents construction of the standalone Dev verification entry point. */
  private DevSuite() {}

  /** Runs default Dev mechanism and smoke cases or selects the requested backend lane. */
  public static void main(String[] args) throws InterruptedException {
    if (args.length != 0) {
      if (args.length != 1 || !args[0].equals("--backend")) {
        throw new IllegalArgumentException("Run the default suite or select --backend");
      }
      verifyBackend();
      return;
    }
    io.github.izuloom.korda.mxc.dev.DevMechanisms.main(args);
    DevSmoke.main(args);
  }

  /** Exercises Dev typed execution on the explicitly selected native backend. */
  private static void verifyBackend() throws InterruptedException {
    String profile = System.getenv("MXC_TEST_BACKEND");
    if (profile == null) throw new IllegalArgumentException("Missing selected Dev backend");
    String marker = "dev-isolated-" + profile;
    var common = BackendSupport.request("/usr/bin/printf " + marker);
    var request = DevContainerRequest.of(common)
        .withTest(new TestFeature(Optional.of("controlled-dev-feature")))
        .toExactRequest();
    if (JsonOptions.defaults().experimental()) {
      throw new AssertionError("Dev execution permission unexpectedly enabled by default");
    }
    try (var client = Mxc.create()) {
      var dev = MxcDev.attach(client);
      for (var permission : new JsonOptions[] {JsonOptions.defaults(), new JsonOptions(true)}) {
        var result = dev.run(request, permission, CaptureOptions.defaults());
        if (result.outcome().exitCode() != 0 || !BackendSupport.stdout(result).equals(marker)
            || result.stdoutTruncated() || result.stderrTruncated()) {
          throw new AssertionError("Dev workload failed on " + profile + " with experimental="
              + permission.experimental() + ", exit=" + result.outcome().exitCode()
              + ", stderr=" + BackendSupport.stderr(result));
        }
        System.out.println("DEV_BACKEND_PASSED " + profile + " experimental=" + permission.experimental());
      }
    }
  }
}
