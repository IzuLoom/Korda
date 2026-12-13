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
  /** Returns the loaded native runtime identity. */
  RuntimeInfo runtimeInfo();

  /** Checks that the runtime still accepts client work. */
  void checkOpen();

  /** Queries support information from the currently loaded native runtime. */
  PlatformSupport platformSupport();

  /** Queries the native runtime for currently available containment backends. */
  List<AvailableBackend> availableBackends();

  /** Returns the telemetry operations bound to this client lifetime. */
  TelemetryAccess telemetry();

  /** Returns the client defaults for output capture. */
  CaptureOptions defaultCaptureOptions();

  /** Submits a typed request for execution and bounded output capture. */
  MxcOperation<ExecutionResult> run(ContainerRequest request, CaptureOptions options);

  /** Submits a typed request and observes ownership transfer of the created process. */
  MxcOperation<MxcProcess> spawn(ContainerRequest request, SpawnOptions options);

  /** Submits a typed request and observes ownership transfer of the created PTY process. */
  MxcOperation<MxcPtyProcess> spawnPty(ContainerRequest request, PtySize size);

  /** Requests client close and observes final native cleanup. */
  CompletionStage<CleanupReport> closeAsync();

  /** Requests client close and waits for cleanup according to its configured budget. */
  void close();
}
