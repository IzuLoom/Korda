package io.github.izuloom.korda.mxc;

import io.github.izuloom.korda.mxc.config.ContainerRequest;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletionStage;

/**
 * An owned, thread-safe client for the verified native runtime. Close the client to stop admission
 * and release its operations, processes and native queries.
 *
 * <p>{@link #close()} waits within the configured budget. {@link MxcCleanupException} provides the
 * ongoing cleanup stage if that wait fails. Active native work retains its resources until it can
 * safely release them. Calls on each native handle are serialized. User continuations run outside
 * the control lock.
 *
 * <p>On Linux, execution rejects any supplied UI policy with {@link ErrorCode#POLICY_VALIDATION}
 * because Bubblewrap and LXC ignore it. Requests can retain that field for authoring and
 * serialization.
 */
public final class Mxc implements AutoCloseable {
  /**
   * Creates a client with ClientOptions.defaults(), validates native access and loads one verified
   * exact runtime cohort. Fails before accepting work when loading cannot meet the contract.
   *
   * @return an open client owned by the caller
   * @throws MxcException if native access is unavailable or the selected runtime cannot be verified
   *     or loaded
   */
  public static Mxc create() {
    return create(ClientOptions.defaults());
  }

  /**
   * Creates a client using the supplied immutable options; native library lifetime remains
   * process-wide.
   *
   * @param options Explicit resource budgets and optional verified runtime directory.
   * @return an open client owned by the caller
   * @throws NullPointerException if {@code options} is {@code null}
   * @throws MxcException if native access is unavailable or the selected runtime cannot be verified
   *     or loaded
   */
  public static Mxc create(ClientOptions options) {
    return new Mxc(Objects.requireNonNull(options));
  }

  /**
   * Returns the verified immutable runtime identity snapshot without a native call or query lease;
   * it remains readable after client close.
   *
   * @return the loaded runtime's verified identity
   */
  public RuntimeInfo runtimeInfo() {
    return engine.runtimeInfo();
  }

  /**
   * Runs fresh native tooling discovery synchronously on the calling thread; host probing may
   * block. Acquires a counted open-client query lease atomically with the close gate, frees all
   * native return storage before releasing it, and fails CLOSED if admission has closed. Client
   * close waits for an existing query lease; this lease does not consume a process/lifecycle
   * admission slot. The result is advisory and does not authorize weaker fallback.
   *
   * @return the current host's native tooling capabilities and any reported limits
   * @throws MxcException if the client is closed or native tooling discovery fails
   */
  public PlatformSupport platformSupport() {
    return engine.platformSupport();
  }

  /**
   * Returns fresh native host discovery synchronously on the calling thread; host probing may
   * block. Acquires a counted open-client query lease atomically with the close gate and releases
   * it only after all native return storage is freed. New calls after admission closes fail CLOSED;
   * close waits for existing query leases, which do not consume process/lifecycle slots. A reported
   * Hyperlight backend is still unavailable through the pinned SDK streaming dispatch.
   *
   * @return the backends currently reported by native discovery
   * @throws MxcException if the client is closed or native backend discovery fails
   */
  public List<AvailableBackend> availableBackends() {
    return engine.availableBackends();
  }

  /**
   * Returns the same borrowed telemetry view after checking that the client is open; retrieval
   * after close fails CLOSED. The cached view does not itself hold a query lease. Each native
   * method on it acquires its own counted open-client query lease.
   *
   * @return the borrowed telemetry view for this client
   * @throws MxcException if the client is closed
   */
  public Telemetry telemetry() {
    engine.checkOpen();
    return telemetry;
  }

  /**
   * Runs owned byte-preserving capture and releases its process resources; nonzero exit remains
   * result data. Uses default capture limits with this client drainTimeout. On
   * InterruptedException, the synchronous convenience requests cancellation of its still-owned
   * operation before returning; the client retains cleanup tracking.
   *
   * @param request Immutable complete stable Linux request.
   * @return the captured output and terminal result
   * @throws InterruptedException if the calling thread is interrupted while waiting
   * @throws NullPointerException if {@code request} is {@code null}
   * @throws MxcException if the request cannot be admitted or the native operation fails
   */
  public ExecutionResult run(ContainerRequest request) throws InterruptedException {
    return run(request, captureDefaults());
  }

  /**
   * Admits a bounded asynchronous run operation. Cancellation before publication prevents ownership
   * transfer; cancellation after terminal publication returns ALREADY_COMPLETED. Uses default
   * capture limits with this client drainTimeout.
   *
   * @param request Immutable complete stable Linux request.
   * @return the operation that publishes the captured output and terminal result
   * @throws NullPointerException if {@code request} is {@code null}
   * @throws MxcException if the client is closed, rejects admission or cannot accept the requested
   *     execution policy
   */
  public MxcOperation<ExecutionResult> runAsync(ContainerRequest request) {
    return runAsync(request, captureDefaults());
  }

  /**
   * Runs owned byte-preserving capture and releases its process resources; nonzero exit remains
   * result data. On InterruptedException, the synchronous convenience requests cancellation of its
   * still-owned operation before returning; the client retains cleanup tracking.
   *
   * @param request Immutable complete stable Linux request.
   * @param options Explicit bounded invocation options.
   * @return the captured output and terminal result
   * @throws InterruptedException if the calling thread is interrupted while waiting
   * @throws NullPointerException if a required argument or collection entry is {@code null}
   * @throws MxcException if the request cannot be admitted or the native operation fails
   */
  public ExecutionResult run(ContainerRequest request, CaptureOptions options)
      throws InterruptedException {
    return awaitOwned(runAsync(request, options));
  }

  /**
   * Admits a bounded asynchronous run operation. Cancellation before publication prevents ownership
   * transfer; cancellation after terminal publication returns ALREADY_COMPLETED. Uses explicit
   * options.
   *
   * @param request Immutable complete stable Linux request.
   * @param options Explicit bounded invocation options.
   * @return the operation that publishes the captured output and terminal result
   * @throws NullPointerException if a required argument or collection entry is {@code null}
   * @throws MxcException if the client is closed, rejects admission or cannot accept the requested
   *     execution policy
   */
  public MxcOperation<ExecutionResult> runAsync(ContainerRequest request, CaptureOptions options) {
    return engine.run(Objects.requireNonNull(request), Objects.requireNonNull(options));
  }

  /**
   * Spawns a caller-owned process; successful native spawn may still be followed by launcher
   * failure and does not certify initialized isolation. Uses PIPE stdio. On InterruptedException,
   * the synchronous convenience requests cancellation of its still-owned operation before
   * returning; the client retains cleanup tracking.
   *
   * @param request Immutable complete stable Linux request.
   * @return the caller-owned process
   * @throws InterruptedException if the calling thread is interrupted while waiting
   * @throws NullPointerException if {@code request} is {@code null}
   * @throws MxcException if the request cannot be admitted or the native operation fails
   */
  public MxcProcess spawn(ContainerRequest request) throws InterruptedException {
    return spawn(request, SpawnOptions.defaults());
  }

  /**
   * Admits a bounded asynchronous spawn operation. Cancellation before publication prevents
   * ownership transfer; cancellation after terminal publication returns ALREADY_COMPLETED. Uses
   * PIPE stdio.
   *
   * @param request Immutable complete stable Linux request.
   * @return the operation that publishes the caller-owned process on success
   * @throws NullPointerException if {@code request} is {@code null}
   * @throws MxcException if the client is closed, rejects admission or cannot accept the requested
   *     execution policy
   */
  public MxcOperation<MxcProcess> spawnAsync(ContainerRequest request) {
    return spawnAsync(request, SpawnOptions.defaults());
  }

  /**
   * Spawns a caller-owned process; successful native spawn may still be followed by launcher
   * failure and does not certify initialized isolation. On InterruptedException, the synchronous
   * convenience requests cancellation of its still-owned operation before returning; the client
   * retains cleanup tracking.
   *
   * @param request Immutable complete stable Linux request.
   * @param options Explicit bounded invocation options.
   * @return the caller-owned process
   * @throws InterruptedException if the calling thread is interrupted while waiting
   * @throws NullPointerException if a required argument or collection entry is {@code null}
   * @throws MxcException if the request cannot be admitted or the native operation fails
   */
  public MxcProcess spawn(ContainerRequest request, SpawnOptions options)
      throws InterruptedException {
    return awaitOwned(spawnAsync(request, options));
  }

  /**
   * Admits a bounded asynchronous spawn operation. Cancellation before publication prevents
   * ownership transfer; cancellation after terminal publication returns ALREADY_COMPLETED. Uses
   * explicit options.
   *
   * @param request Immutable complete stable Linux request.
   * @param options Explicit bounded invocation options.
   * @return the operation that publishes the caller-owned process on success
   * @throws NullPointerException if a required argument or collection entry is {@code null}
   * @throws MxcException if the client is closed, rejects admission or cannot accept the requested
   *     execution policy
   */
  public MxcOperation<MxcProcess> spawnAsync(ContainerRequest request, SpawnOptions options) {
    return engine.spawn(Objects.requireNonNull(request), Objects.requireNonNull(options));
  }

  /**
   * Spawns an explicit caller-owned merged-output PTY without an implicit terminal for ordinary
   * spawn. Cancellation before successful publication owns cleanup; the synchronous form requests
   * cancellation on interruption.
   *
   * @param request Stable Linux request.
   * @param size Explicit initial terminal dimensions.
   * @return the caller-owned PTY process
   * @throws InterruptedException if the calling thread is interrupted while waiting
   * @throws NullPointerException if a required argument or collection entry is {@code null}
   * @throws MxcException if the request cannot be admitted or the native operation fails
   */
  public MxcPtyProcess spawnPty(ContainerRequest request, PtySize size)
      throws InterruptedException {
    return awaitOwned(spawnPtyAsync(request, size));
  }

  /**
   * Spawns an explicit caller-owned merged-output PTY without an implicit terminal for ordinary
   * spawn. Cancellation before successful publication owns cleanup; the synchronous form requests
   * cancellation on interruption.
   *
   * @param request Stable Linux request.
   * @param size Explicit initial terminal dimensions.
   * @return the operation that publishes a caller-owned PTY process on success
   * @throws NullPointerException if a required argument or collection entry is {@code null}
   * @throws MxcException if the client is closed, rejects admission or cannot accept the requested
   *     execution policy
   */
  public MxcOperation<MxcPtyProcess> spawnPtyAsync(ContainerRequest request, PtySize size) {
    return engine.spawnPty(Objects.requireNonNull(request), Objects.requireNonNull(size));
  }

  /**
   * Atomically closes admission, requests closure of owned pending/live resources, and completes
   * only at actual safe cleanup. Calls are idempotent and expose one semantic read-only completion.
   *
   * @return the read-only stage that completes with the actual cleanup report
   */
  public CompletionStage<CleanupReport> closeAsync() {
    return engine.closeAsync();
  }

  /**
   * Initiates asynchronous close and observes it for ClientOptions.closeTimeout. Deadline expiry
   * throws MxcCleanupException with CLEANUP_TIMEOUT. Interruption restores the current thread
   * interrupt flag and throws MxcCleanupException with CANCELLED and InterruptedException cause.
   * Completed cleanup failures throw with the first failure code. Every case retains actual cleanup
   * observation and never frees resources still accessible by native work.
   *
   * @throws MxcCleanupException if cleanup exceeds the budget, reports failure or the caller is
   *     interrupted
   */
  public void close() {
    engine.close();
  }

  private final io.github.izuloom.korda.mxc.internal.spi.ClientEngine engine;
  private final ClientOptions options;
  private final Telemetry telemetry;

  static {
    io.github.izuloom.korda.mxc.internal.spi.DevAccess.installAccessor(client -> {
      client.engine.checkOpen();
      return client.engine;
    });
  }

  /**
   * Opens the client engine and creates its borrowed telemetry view.
   *
   * @param options the resource limits and runtime selection for this client
   */
  private Mxc(ClientOptions options) {
    this.options = options;
    this.engine = io.github.izuloom.korda.mxc.internal.container.ClientEngineImpl.open(options);
    this.telemetry = new Telemetry(engine.telemetry());
  }

  /**
   * Applies the client's configured drain budget to the default capture options.
   *
   * @return the client-adjusted capture options
   */
  private CaptureOptions captureDefaults() {
    return CaptureOptions.defaults().withDrainTimeout(options.drainTimeout());
  }

  /**
   * Awaits an operation that this call owns and requests its cancellation on interruption.
   *
   * @param <T> the operation result type
   * @param operation the operation to observe
   * @return the published result
   * @throws InterruptedException if this wait is interrupted
   */
  private static <T> T awaitOwned(MxcOperation<T> operation) throws InterruptedException {
    try {
      return operation.await();
    } catch (InterruptedException failure) {
      operation.cancel();
      throw failure;
    }
  }
}
