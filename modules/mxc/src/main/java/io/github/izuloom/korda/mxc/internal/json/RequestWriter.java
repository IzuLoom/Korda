package io.github.izuloom.korda.mxc.internal.json;

import io.github.izuloom.korda.mxc.config.ContainerRequest;
import java.util.Objects;
import java.util.Optional;

/** Same-module adapter for the generated, explicit typed wire mapping. */
public final class RequestWriter {
  /** Prevents construction of the typed request writer. */
  private RequestWriter() {}

  /** Encodes a typed request for the selected schema version and test feature set. */
  public static String write(
      ContainerRequest request, String version, Optional<Optional<String>> test) {
    return GeneratedRequestCodec.write(
        Objects.requireNonNull(request),
        Objects.requireNonNull(version),
        Objects.requireNonNull(test));
  }
}
