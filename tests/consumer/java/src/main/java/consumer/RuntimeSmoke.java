package consumer;

import io.github.izuloom.korda.mxc.ErrorCode;
import io.github.izuloom.korda.mxc.Mxc;
import io.github.izuloom.korda.mxc.MxcException;
import io.github.izuloom.korda.mxc.dev.MxcDev;
import java.nio.file.Files;

/** Real packaged runtime probe reused by JVM, AOT, packaging and release gates. */
public final class RuntimeSmoke {
  private RuntimeSmoke() {}

  public static void main(String[] arguments) {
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
      String expected = architecture.equals("aarch64") ? "linux-aarch64" : "linux-x86_64";
      if (!expected.equals(info.runtimeId())) throw new AssertionError("Selected runtime CPU mismatch");
      MxcDev.attach(client);
      client.platformSupport();
      client.availableBackends();
      client.telemetry().consentStatus();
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
