package consumer;

import io.github.izuloom.korda.mxc.ErrorCode;
import io.github.izuloom.korda.mxc.Mxc;
import io.github.izuloom.korda.mxc.MxcException;
import io.github.izuloom.korda.mxc.config.ContainerRequest;
import io.github.izuloom.korda.mxc.dev.MxcDev;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.nio.file.Files;

/** Real packaged runtime probe reused by JVM, AOT, packaging and release gates. */
public final class RuntimeSmoke {
  private RuntimeSmoke() {}

  /** Exercise the default macOS containment and both captured pipes. */
  public static void checkHostProcess(Mxc client) throws InterruptedException {
    if (!client.runtimeInfo().runtimeId().equals("macos-aarch64")) return;
    var request = ContainerRequest.builder("/bin/sh -c 'printf out; printf err >&2; exit 7'")
        .timeoutMillis(10000).build();
    var result = client.run(request);
    if (result.outcome().exitCode() != 7 || result.outcome().timedOut()
        || !Arrays.equals(result.stdout(), "out".getBytes(StandardCharsets.US_ASCII))
        || !Arrays.equals(result.stderr(), "err".getBytes(StandardCharsets.US_ASCII))) {
      throw new AssertionError("Unexpected macOS process exit status or captured streams: " + result.outcome());
    }
  }

  public static void main(String[] arguments) throws InterruptedException {
    if (arguments.length != 2 || !arguments[1].matches("[a-f0-9]{64}")) {
      throw new IllegalArgumentException("Pass the resolved SDK version and candidate JAR SHA-256");
    }
    if (!Mxc.class.getModule().isNativeAccessEnabled()) {
      throw new AssertionError("SDK calling module lacks the mode-specific native-access permission");
    }
    Mxc client = Mxc.create();
    var info = client.runtimeInfo();
    try (client) {
      if (!arguments[0].equals(info.sdkVersion()) || !"1.1.0".equals(info.nativeVersion())
          || !"c66201839d63cae2239db5e92f1f1d6076cf5181".equals(info.upstreamCommit())
          || !info.libraryPath().isAbsolute() || !Files.isRegularFile(info.libraryPath())) {
        throw new AssertionError("The installed artifact loaded another runtime cohort");
      }
      String architecture = System.getProperty("os.arch");
      String system = System.getProperty("os.name").equals("Mac OS X") ? "macos-" : "linux-";
      String cpu = architecture.equals("aarch64") || architecture.equals("arm64") ? "aarch64" : "x86_64";
      String expected = system + cpu;
      if (!expected.equals(info.runtimeId())) throw new AssertionError("Selected runtime CPU mismatch");
      MxcDev.attach(client);
      client.platformSupport();
      client.availableBackends();
      client.telemetry().consentStatus();
      checkHostProcess(client);
    }
    if (!info.equals(client.runtimeInfo())) throw new AssertionError("Cached diagnostics lost at close");
    try {
      MxcDev.attach(client);
      throw new AssertionError("A closed client cannot lend a Dev view");
    } catch (MxcException expected) {
      if (expected.code() != ErrorCode.CLOSED) throw expected;
    }
    System.out.println("real-runtime version=" + info.sdkVersion() + " runtime=" + info.runtimeId()
        + " nativeImage=" + info.nativeImage() + " candidateSha256=" + arguments[1]);
    System.out.println("MXC_LOADED_LIBRARY " + info.libraryPath());
  }
}
