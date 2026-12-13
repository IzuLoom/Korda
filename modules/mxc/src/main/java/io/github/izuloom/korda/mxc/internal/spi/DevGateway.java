package io.github.izuloom.korda.mxc.internal.spi;

import io.github.izuloom.korda.mxc.CaptureOptions;
import io.github.izuloom.korda.mxc.ExecutionResult;
import io.github.izuloom.korda.mxc.MxcOperation;
import io.github.izuloom.korda.mxc.MxcProcess;
import io.github.izuloom.korda.mxc.MxcPtyProcess;
import io.github.izuloom.korda.mxc.PtySize;
import io.github.izuloom.korda.mxc.SpawnOptions;
import io.github.izuloom.korda.mxc.config.JsonValue;

/** Exact same-module bridge; this package is not exported or an extension API. */
public interface DevGateway {
  /** Runs an exact JSON request and observes its captured execution result. */
  MxcOperation<ExecutionResult> run(ExactInvocation request, CaptureOptions options);

  /** Starts an exact JSON process request and observes the transferred process owner. */
  MxcOperation<MxcProcess> spawn(ExactInvocation request, SpawnOptions options);

  /** Starts an exact JSON PTY request with the supplied initial terminal size. */
  MxcOperation<MxcPtyProcess> spawnPty(ExactInvocation request, PtySize size);

  /** Invokes an exact lifecycle phase in either dry run or execution mode and observes its JSON result. */
  MxcOperation<JsonValue.ObjectValue> lifecycle(
      ExactInvocation request, String expectedPhase, boolean dryRun);

  /** Runs a request in an existing native container and captures its output. */
  MxcOperation<ExecutionResult> runInContainer(ExactInvocation request, CaptureOptions options);

  /** Starts a process in an existing native container and observes the transferred process owner. */
  MxcOperation<MxcProcess> spawnInContainer(ExactInvocation request);

  /** Starts a PTY process in an existing native container with the supplied initial size. */
  MxcOperation<MxcPtyProcess> spawnPtyInContainer(ExactInvocation request, PtySize size);
}
