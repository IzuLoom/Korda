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
  MxcOperation<ExecutionResult> run(ExactInvocation request, CaptureOptions options);

  MxcOperation<MxcProcess> spawn(ExactInvocation request, SpawnOptions options);

  MxcOperation<MxcPtyProcess> spawnPty(ExactInvocation request, PtySize size);

  MxcOperation<JsonValue.ObjectValue> lifecycle(
      ExactInvocation request, String expectedPhase, boolean dryRun);

  MxcOperation<ExecutionResult> runInContainer(ExactInvocation request, CaptureOptions options);

  MxcOperation<MxcProcess> spawnInContainer(ExactInvocation request);

  MxcOperation<MxcPtyProcess> spawnPtyInContainer(ExactInvocation request, PtySize size);
}
