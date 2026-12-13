package io.github.izuloom.korda.mxc.dev.internal;

import io.github.izuloom.korda.mxc.StdioMode;
import io.github.izuloom.korda.mxc.config.JsonValue;
import io.github.izuloom.korda.mxc.dev.ExactRequest;
import io.github.izuloom.korda.mxc.internal.json.JsonSupport;
import io.github.izuloom.korda.mxc.internal.policy.ExecutionPreflight;
import java.util.Optional;

/** Checks the expected phase and applies the shared host rules before borrowing native work. */
public final class Preflight {
  /** Prevents instantiation of the stateless request validator. */
  private Preflight() {}

  /**
   * Validates the lifecycle phase and host restrictions before opening a native pipe.
   *
   * @param request exact JSON request to inspect
   * @param expectedPhase required phase, or empty for a one-shot request
   * @throws IllegalArgumentException if the request has an unexpected or missing phase
   */
  public static void check(ExactRequest request, Optional<String> expectedPhase) {
    var body = (JsonValue.ObjectValue) JsonSupport.parseRequest(request.json());
    JsonValue phase = body.values().get("phase");
    if (expectedPhase.isPresent()) {
      if (!(phase instanceof JsonValue.StringValue value)
          || !value.value().equals(expectedPhase.get())) {
        throw new IllegalArgumentException("Request phase does not match this operation");
      }
    } else if (phase != null) {
      throw new IllegalArgumentException("One-shot requests cannot contain a lifecycle phase");
    }
    ExecutionPreflight.check(body, StdioMode.PIPE);
  }
}
