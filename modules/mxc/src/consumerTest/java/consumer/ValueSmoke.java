package consumer;

import io.github.izuloom.korda.mxc.ClientOptions;
import io.github.izuloom.korda.mxc.Mxc;
import io.github.izuloom.korda.mxc.config.ContainerRequest;
import io.github.izuloom.korda.mxc.config.Environment;
import io.github.izuloom.korda.mxc.config.EnvironmentEntry;
import io.github.izuloom.korda.mxc.config.JsonValue;
import io.github.izuloom.korda.mxc.dev.ExactRequest;
import io.github.izuloom.korda.mxc.dev.JsonOptions;
import java.util.Arrays;
import java.util.List;

/** Public value and nullness assertions requiring no native permission or backend. */
public final class ValueSmoke {
  /** Prevents construction of the standalone public value probe. */
  private ValueSmoke() {}

  /**
   * Verifies typed request encoding and public configuration and null handling without launching the
   * runtime.
   */
  public static void main(String[] arguments) {
    var request = ContainerRequest.builder("/usr/bin/printf mxc")
        .environment(Environment.replace(List.of(new EnvironmentEntry("LANG", "C"))))
        .timeoutMillis(0).build();
    if (!ExactRequest.from(request).json().equals(request.toJson())
        || JsonOptions.defaults().experimental()
        || !(JsonValue.parse(request.toJson()) instanceof JsonValue.ObjectValue)) {
      throw new AssertionError("Typed stable / explicit Dev value contract changed");
    }
    // Javac accepts these expressions. Runtime rejection is separate from Kotlin's
    // JSpecify-aware compile errors and must happen before any native acquisition.
    expectNull(() -> Mxc.create((ClientOptions) null));
    expectNull(() -> Environment.replace(Arrays.asList((EnvironmentEntry) null)));
    expectNull(() -> ContainerRequest.builder(null));
    System.out.println("consumer values and Java runtime null checks passed");
  }

  /** Requires the supplied public API call to reject a null value. */
  private static void expectNull(Runnable action) {
    try {
      action.run();
      throw new AssertionError("Expected NullPointerException");
    } catch (NullPointerException expected) {
      // The intended Java runtime contract, not a claim about javac null analysis.
    }
  }
}
