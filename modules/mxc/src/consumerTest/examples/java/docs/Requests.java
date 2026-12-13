package docs;

import io.github.izuloom.korda.mxc.config.ContainerRequest;
import io.github.izuloom.korda.mxc.config.Containment;
import io.github.izuloom.korda.mxc.config.Environment;
import io.github.izuloom.korda.mxc.config.EnvironmentEntry;
import io.github.izuloom.korda.mxc.config.FilesystemPolicy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

/** Defines the test policy and request builder shared by Linux consumer examples. */
public final class Requests {
  /** Prevents construction of the shared request helper. */
  private Requests() {}

  /**
   * Builds a Bubblewrap request using explicitly allowed existing tool paths and a replacement
   * environment.
   */
  public static ContainerRequest command(String trustedCommandLine) {
    var tools = List.of("/usr", "/bin", "/lib", "/lib64", "/etc/ld.so.cache").stream()
        .map(Path::of).filter(Files::exists).toList();
    return ContainerRequest.builder(trustedCommandLine)
        .containment(Containment.bubblewrap())
        .environment(Environment.replace(List.of(new EnvironmentEntry("LANG", "C"))))
        .filesystem(FilesystemPolicy.builder().readonlyPaths(tools).build())
        .timeout(Duration.ofSeconds(20)).build();
  }
}
