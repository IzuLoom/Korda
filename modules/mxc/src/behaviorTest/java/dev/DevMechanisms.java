package io.github.izuloom.korda.mxc.dev;

import io.github.izuloom.korda.mxc.CaptureOptions;
import io.github.izuloom.korda.mxc.ErrorCode;
import io.github.izuloom.korda.mxc.ExecutionResult;
import io.github.izuloom.korda.mxc.MxcException;
import io.github.izuloom.korda.mxc.MxcOperation;
import io.github.izuloom.korda.mxc.MxcProcess;
import io.github.izuloom.korda.mxc.MxcPtyProcess;
import io.github.izuloom.korda.mxc.PtySize;
import io.github.izuloom.korda.mxc.SpawnOptions;
import io.github.izuloom.korda.mxc.config.ContainerRequest;
import io.github.izuloom.korda.mxc.config.JsonValue;
import java.time.Duration;
import io.github.izuloom.korda.mxc.internal.spi.*;

/** Labeled gateway fixture: proves validation order and zero forbidden dispatch. */
public final class DevMechanisms {
  /** Prevents construction of the standalone Dev API mechanism suite. */
  private DevMechanisms() {}

  private static int assertions;

  /** Counts one Dev mechanism assertion and reports its ordinal on failure. */
  private static void check(boolean condition) {
    assertions++;
    if (!condition) throw new AssertionError("Dev mechanism assertion " + assertions);
  }

  /** Requires a local capability refusal with the expected category and no fabricated native details. */
  private static void refused(Runnable action, ErrorCode code) {
    try {
      action.run();
    } catch (MxcException failure) {
      check(failure.code() == code);
      check(failure.nativeDetail().isEmpty());
      return;
    }
    throw new AssertionError("Expected preflight refusal");
  }

  /** Checks Dev preflight, exact request preservation, experimental switches and dispatch routes. */
  public static void main(String[] args) {
    var gateway = new CountingGateway();
    var customCapture = CaptureOptions.defaults().withDrainTimeout(Duration.ofMillis(239));
    var dev = new MxcDev(gateway, customCapture);
    for (String prefix : new String[] {"iso", "microvm", "wsb", "wslc", "w365"}) {
      ExactRequest request =
          ExactRequest.of(
              "{\"version\":\"1.1.0-alpha\",\"phase\":\"stop\",\"sandboxId\":\""
                  + prefix
                  + ":opaque:do-not-parse\"}");
      for (boolean dryRun : new boolean[] {false, true}) {
        refused(
            () ->
                dev.lifecycleJsonAsync(
                    request, LifecyclePhase.STOP, dryRun, JsonOptions.defaults()),
            ErrorCode.UNSUPPORTED_CONTAINMENT);
        check(gateway.calls == 0);
      }
    }
    String base =
        "{\"version\":\"1.1.0-alpha\",\"process\":{\"commandLine\":\"true\"},\"containment\":\"bubblewrap\"";
    for (String block :
        new String[] {
          "appContainer",
          "macos_sandbox",
          "processContainer",
          "seatbelt",
          "wslc",
          "hyperlight",
          "microvm",
          "windowsSandbox"
        }) {
      String body = block.equals("microvm") ? "{\"image\":\"localhost/image\"}" : "{}";
      String selectedBase =
          block.equals("appContainer") || block.equals("macos_sandbox")
              ? base.replace("1.1.0-alpha", "0.9.0-alpha")
              : (block.equals("microvm") ? base.replace("bubblewrap", "microvm") : base);
      ExactRequest request =
          ExactRequest.of(selectedBase + ",\"" + block + "\":" + body + ",\"ui\":{}}");
      refused(
          () -> dev.runAsync(request, JsonOptions.defaults(), CaptureOptions.defaults()),
          ErrorCode.UNSUPPORTED_CONTAINMENT);
      check(gateway.calls == 0);
    }
    for (String document :
        new String[] {
          "{\"version\":\"1.1.0-alpha\",\"phase\":\"provision\",\"containment\":\"isolation_session\",\"network\":{\"egress\":{\"default\":\"allow\"},\"ingress\":{\"default\":\"allow\",\"hostLoopback\":\"allow\"}},\"isolationSession\":{}}",
          "{\"version\":\"1.1.0-alpha\",\"phase\":\"provision\",\"containment\":\"w365_agents\",\"w365Agents\":{}}"
        }) {
      ExactRequest request = ExactRequest.of(document);
      for (boolean dryRun : new boolean[] {false, true}) {
        refused(
            () ->
                dev.lifecycleJsonAsync(
                    request, LifecyclePhase.PROVISION, dryRun, JsonOptions.defaults()),
            ErrorCode.UNSUPPORTED_CONTAINMENT);
        check(gateway.calls == 0);
      }
    }
    ExactRequest ui = ExactRequest.of(base + ",\"ui\":{}}");
    refused(
        () -> dev.spawnAsync(ui, JsonOptions.defaults(), SpawnOptions.defaults()),
        ErrorCode.POLICY_VALIDATION);
    check(gateway.calls == 0);
    ExactRequest exact = ExactRequest.of(base + "}");
    for (boolean permission : new boolean[] {false, true}) {
      try {
        dev.runAsync(exact, new JsonOptions(permission), CaptureOptions.defaults());
      } catch (DispatchObserved expected) {
        check(gateway.experimental == permission);
      }
    }
    check(gateway.calls == 2);
    var typed = DevContainerRequest.of(ContainerRequest.builder("true").build());
    try {
      dev.runAsync(typed);
      throw new AssertionError("Expected the borrowed gateway to receive the typed request");
    } catch (DispatchObserved expected) {
      check(gateway.capture == customCapture);
      check(!gateway.experimental);
      check(ExactRequest.of(gateway.json).version().equals("1.1.0-alpha"));
    }
    var exec = ExactRequest.of("{\"version\":\"1.0.0\",\"phase\":\"exec\","
        + "\"sandboxId\":\"unregistered:opaque\",\"process\":{\"commandLine\":\"true\"}}");
    int prior = gateway.calls;
    try {
      dev.lifecycleJsonAsync(exec, LifecyclePhase.EXEC, false, JsonOptions.defaults());
      throw new AssertionError("Lifecycle EXEC must be validation only");
    } catch (IllegalArgumentException expected) {
      check(gateway.calls == prior);
    }
    try {
      dev.lifecycleJsonAsync(exec, LifecyclePhase.START, true, JsonOptions.defaults());
      throw new AssertionError("Mismatched phase must be rejected");
    } catch (IllegalArgumentException expected) {
      check(gateway.calls == prior);
    }
    check(!JsonOptions.defaults().experimental());
    check(ExactRequest.of(exact.json()).equals(exact));
    check(!ExactRequest.of(" " + exact.json()).equals(exact));
    System.out.println("DEV_MECHANISMS assertions=" + assertions + " forbiddenDispatches=0");
  }

  /** Signals that Dev preflight reached the test gateway without invoking native code. */
  private static final class DispatchObserved extends RuntimeException {
    private static final long serialVersionUID = 1L;
  }

  /** Captures exact native inputs offered to the Dev gateway and stops at the dispatch boundary. */
  private static final class CountingGateway implements DevGateway {
    int calls;
    boolean experimental;
    CaptureOptions capture;
    String json;

    /** Records the exact JSON and experimental mode before signaling that dispatch was reached. */
    private <T> MxcOperation<T> observed(ExactInvocation request) {
      calls++;
      experimental = request.experimental();
      json = request.json();
      throw new DispatchObserved();
    }

    /** Records the capture options and exact request sent to the ordinary run route. */
    @Override
    public MxcOperation<ExecutionResult> run(ExactInvocation request, CaptureOptions options) {
      capture = options;
      return observed(request);
    }

    /** Records the exact request sent to the ordinary process spawn route. */
    @Override
    public MxcOperation<MxcProcess> spawn(ExactInvocation request, SpawnOptions options) {
      return observed(request);
    }

    /** Records the exact request sent to the ordinary PTY spawn route. */
    @Override
    public MxcOperation<MxcPtyProcess> spawnPty(ExactInvocation request, PtySize size) {
      return observed(request);
    }

    /** Records the exact request sent to the lifecycle route. */
    @Override
    public MxcOperation<JsonValue.ObjectValue> lifecycle(
        ExactInvocation request, String phase, boolean dryRun) {
      return observed(request);
    }

    /** Records the exact request sent to the container capture route. */
    @Override
    public MxcOperation<ExecutionResult> runInContainer(
        ExactInvocation request, CaptureOptions options) {
      return observed(request);
    }

    /** Records the exact request sent to the existing container process route. */
    @Override
    public MxcOperation<MxcProcess> spawnInContainer(ExactInvocation request) {
      return observed(request);
    }

    /** Records the exact request sent to the existing container PTY route. */
    @Override
    public MxcOperation<MxcPtyProcess> spawnPtyInContainer(ExactInvocation request, PtySize size) {
      return observed(request);
    }
  }
}
