import io.github.izuloom.korda.mxc.ErrorCode;
import io.github.izuloom.korda.mxc.Mxc;
import io.github.izuloom.korda.mxc.MxcException;
import io.github.izuloom.korda.mxc.RuntimeInfo;
import io.github.izuloom.korda.mxc.dev.ExactRequest;
import io.github.izuloom.korda.mxc.dev.JsonOptions;
import io.github.izuloom.korda.mxc.dev.LifecyclePhase;
import io.github.izuloom.korda.mxc.dev.MxcDev;

/** Uses the actual packaged SDK; no command or remote backend is dispatched. */
public final class DevSmoke {
  /** Prevents construction of the standalone Dev API smoke probe. */
  private DevSmoke() {}

  /**
   * Verifies the Dev facade against the loaded SDK, including exact request validation and client closure.
   */
  public static void main(String[] args) throws InterruptedException {
    Mxc client = Mxc.create();
    RuntimeInfo identity = client.runtimeInfo();
    MxcDev dev = MxcDev.attach(client);
    if (identity.runtimeId().isEmpty()) throw new AssertionError("Missing runtime identity");
    ExactRequest request =
        ExactRequest.of(
            "{\"version\":\"1.1.0-alpha\",\"phase\":\"stop\",\"sandboxId\":\"w365:must-not-dispatch\"}");
    try {
      dev.lifecycleJsonAsync(request, LifecyclePhase.STOP, true, JsonOptions.defaults());
      throw new AssertionError("Remote route accepted");
    } catch (MxcException expected) {
      if (expected.code() != ErrorCode.UNSUPPORTED_CONTAINMENT
          || expected.nativeDetail().isPresent()) throw expected;
    }
    // Both routes are rejected by native validation before any backend starts.
    for (boolean dryRun : new boolean[] {false, true}) {
      nativeRefusal(dev, "w365", ErrorCode.MALFORMED_ID, dryRun);
      nativeRefusal(dev, "unregistered:opaque", ErrorCode.UNSUPPORTED_CONTAINMENT, dryRun);
    }
    client.close();
    if (!client.runtimeInfo().equals(identity))
      throw new AssertionError("Cached runtime identity changed after close");
    try {
      MxcDev.attach(client);
      throw new AssertionError("Closed parent borrowed");
    } catch (MxcException expected) {
      if (expected.code() != ErrorCode.CLOSED) throw expected;
    }
    System.out.println(
        "DEV_REAL_SDK runtime=" + identity.runtimeId() + " version=" + identity.nativeVersion());
  }

  /** Checks that native lifecycle validation rejects the supplied identifier with the expected code. */
  private static void nativeRefusal(MxcDev dev, String id, ErrorCode code, boolean dryRun)
      throws InterruptedException {
    var request = ExactRequest.of("{\"version\":\"1.0.0\",\"phase\":\"stop\",\"sandboxId\":\"" + id + "\"}");
    try {
      dev.lifecycleJson(request, LifecyclePhase.STOP, dryRun, JsonOptions.defaults());
      throw new AssertionError("Expected native lifecycle validation to reject the identifier");
    } catch (MxcException failure) {
      if (failure.code() != code || failure.nativeDetail().isEmpty()) throw failure;
    }
  }
}
