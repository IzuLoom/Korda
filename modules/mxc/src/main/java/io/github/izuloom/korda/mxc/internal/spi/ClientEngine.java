package io.github.izuloom.korda.mxc.internal.spi;

import io.github.izuloom.korda.mxc.AvailableBackend;
import io.github.izuloom.korda.mxc.CaptureOptions;
import io.github.izuloom.korda.mxc.CleanupReport;
import io.github.izuloom.korda.mxc.ExecutionResult;
import io.github.izuloom.korda.mxc.MxcOperation;
import io.github.izuloom.korda.mxc.MxcProcess;
import io.github.izuloom.korda.mxc.MxcPtyProcess;
import io.github.izuloom.korda.mxc.PlatformSupport;
import io.github.izuloom.korda.mxc.PtySize;
import io.github.izuloom.korda.mxc.RuntimeInfo;
import io.github.izuloom.korda.mxc.SpawnOptions;
import io.github.izuloom.korda.mxc.config.ContainerRequest;
import java.util.List;
import java.util.concurrent.CompletionStage;

/** Private engine boundary behind the supported Mxc facade. */
public interface ClientEngine extends DevGateway {
  RuntimeInfo runtimeInfo();

  void checkOpen();

  PlatformSupport platformSupport();

  List<AvailableBackend> availableBackends();

  TelemetryAccess telemetry();

  CaptureOptions defaultCaptureOptions();

  MxcOperation<ExecutionResult> run(ContainerRequest request, CaptureOptions options);

  MxcOperation<MxcProcess> spawn(ContainerRequest request, SpawnOptions options);

  MxcOperation<MxcPtyProcess> spawnPty(ContainerRequest request, PtySize size);

  CompletionStage<CleanupReport> closeAsync();

  void close();
}
