package docs;

import io.github.izuloom.korda.mxc.Mxc;

/** Prints the runtime identity and platform capabilities available to an SDK client. */
public final class InspectRuntime {
  /** Prevents construction of the executable runtime example. */
  private InspectRuntime() {}

  /** Opens an SDK client and prints its version, native backend and platform information. */
  public static void main(String[] args) {
    try (Mxc client = Mxc.create()) {
      var runtime = client.runtimeInfo();
      System.out.println(runtime.sdkVersion() + " " + runtime.nativeVersion()
          + " " + runtime.runtimeId());
      System.out.println(client.platformSupport());
      System.out.println(client.availableBackends());
    }
  }
}
