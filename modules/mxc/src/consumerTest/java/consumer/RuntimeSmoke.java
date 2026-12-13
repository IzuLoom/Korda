package consumer;

import io.github.izuloom.korda.mxc.BackendId;
import io.github.izuloom.korda.mxc.ConsentActionResult;
import io.github.izuloom.korda.mxc.ConsentDecision;
import io.github.izuloom.korda.mxc.ErrorCode;
import io.github.izuloom.korda.mxc.Mxc;
import io.github.izuloom.korda.mxc.MxcException;
import io.github.izuloom.korda.mxc.config.ContainerRequest;
import io.github.izuloom.korda.mxc.dev.MxcDev;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;

/** Real packaged runtime probe reused by JVM, AOT, packaging and release gates. */
public final class RuntimeSmoke {
  /** Prevents construction of the independent packaged runtime probe. */
  private RuntimeSmoke() {}

  /** Exercise the host's default process containment and both captured pipes. */
  public static void checkHostProcess(Mxc client) throws InterruptedException {
    String runtime = client.runtimeInfo().runtimeId();
    String command;
    String newline = "";
    if (runtime.equals("macos-aarch64")) {
      command = "/bin/sh -c 'printf out; printf err >&2; exit 7'";
    } else if (runtime.equals("windows-x86_64")) {
      if (!client.platformSupport().availableMethods().contains(BackendId.PROCESS_CONTAINER)) {
        System.out.println("WINDOWS_PROCESS_CONTAINER unavailable");
        return;
      }
      Path shell = Path.of(System.getenv("SystemRoot"), "System32", "cmd.exe");
      command = "\"" + shell + "\" /d /c \"echo out&1>&2 echo err&exit /b 7\"";
      newline = "\r\n";
    } else {
      return;
    }
    var request = ContainerRequest.builder(command).timeoutMillis(10000).build();
    var result = client.run(request);
    if (result.outcome().exitCode() != 7 || result.outcome().timedOut()
        || !Arrays.equals(result.stdout(), ("out" + newline).getBytes(StandardCharsets.US_ASCII))
        || !Arrays.equals(result.stderr(), ("err" + newline).getBytes(StandardCharsets.US_ASCII))) {
      throw new AssertionError("Unexpected process exit status or captured streams on " + runtime + ": " + result.outcome());
    }
    if (runtime.equals("windows-x86_64")) System.out.println("WINDOWS_PROCESS_CONTAINER executed");
  }

  /** Observe the Windows consent upcall using a dismissal that preserves stored consent. */
  public static void checkWindowsConsent(Mxc client) {
    if (!client.runtimeInfo().runtimeId().equals("windows-x86_64")) return;
    var telemetry = client.telemetry();
    if (!telemetry.needsConsentPrompt()) {
      System.out.println("WINDOWS_CONSENT_CALLBACK unavailable");
      return;
    }
    var before = telemetry.consentStatus();
    var called = new AtomicBoolean();
    var action = telemetry.requestConsent(prompt -> {
      if (!called.compareAndSet(false, true)) throw new AssertionError("Consent presenter called twice");
      return ConsentDecision.DISMISSED;
    });
    if (!called.get() || action.result() != ConsentActionResult.DISMISSED || !telemetry.consentStatus().equals(before)) {
      throw new AssertionError("Consent dismissal must preserve the original status");
    }
    System.out.println("WINDOWS_CONSENT_CALLBACK dismissed");
  }

  /** Checks the resolved candidate version and digest before exercising the packaged runtime. */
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
      if (!arguments[0].equals(info.sdkVersion()) || !info.nativeVersion().matches("\\d+\\.\\d+\\.\\d+")
          || !info.upstreamCommit().matches("[a-f0-9]{40}")
          || !info.libraryPath().isAbsolute() || !Files.isRegularFile(info.libraryPath())) {
        throw new AssertionError("The installed artifact loaded another runtime cohort");
      }
      String architecture = System.getProperty("os.arch");
      String os = System.getProperty("os.name");
      String system = os.startsWith("Windows") ? "windows-" : os.equals("Mac OS X") ? "macos-" : "linux-";
      String cpu = architecture.equals("aarch64") || architecture.equals("arm64") ? "aarch64" : "x86_64";
      String expected = system + cpu;
      if (!expected.equals(info.runtimeId())) throw new AssertionError("Selected runtime CPU mismatch");
      MxcDev.attach(client);
      client.platformSupport();
      client.availableBackends();
      client.telemetry().consentStatus();
      checkWindowsConsent(client);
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
