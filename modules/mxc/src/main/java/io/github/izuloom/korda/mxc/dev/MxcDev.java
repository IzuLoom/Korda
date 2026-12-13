package io.github.izuloom.korda.mxc.dev;

import io.github.izuloom.korda.mxc.CaptureOptions;
import io.github.izuloom.korda.mxc.ErrorCode;
import io.github.izuloom.korda.mxc.ExecutionResult;
import io.github.izuloom.korda.mxc.Mxc;
import io.github.izuloom.korda.mxc.MxcException;
import io.github.izuloom.korda.mxc.MxcOperation;
import io.github.izuloom.korda.mxc.MxcProcess;
import io.github.izuloom.korda.mxc.MxcPtyProcess;
import io.github.izuloom.korda.mxc.PtySize;
import io.github.izuloom.korda.mxc.SpawnOptions;
import java.util.Objects;
import java.util.Optional;

/**
 * Explicit opt-in Dev view borrowing an existing client and its loader, resource limits and
 * lifecycle. MxcDev borrows Mxc and never owns or closes it. Its operations and processes belong to
 * that same client resource tree. The Dev view is thread-safe; exact request values are immutable.
 * It shares the stable loader and operation protocol.
 *
 * <p>Exact execution and dry-run requests undergo schema and phase validation before native
 * dispatch. The SDK rejects containment, settings and known sandbox ID routes outside the local
 * platform's scope with {@link ErrorCode#UNSUPPORTED_CONTAINMENT}. Windows permits the native
 * process, ProcessContainer, WSLc and IsolationSession selections, subject to the native build and
 * host prerequisites. The native dispatcher diagnoses unavailable backends, phases and malformed
 * identifiers. On Linux, the SDK rejects any supplied UI policy with {@link
 * ErrorCode#POLICY_VALIDATION} because Bubblewrap and LXC ignore it.
 */
public final class MxcDev {
  /**
   * Creates a borrowed Dev view. It cannot outlive or independently close the client, and never
   * loads a second runtime.
   *
   * @param client Open owning stable client.
   * @return a Dev view that borrows the supplied client
   * @throws NullPointerException if {@code client} is {@code null}
   * @throws MxcException if the client is closed or its verified release and runtime do not match
   *     this Dev view
   */
  public static MxcDev attach(Mxc client) {
    Objects.requireNonNull(client);
    var cohort = io.github.izuloom.korda.mxc.internal.spi.DevAccess.cohort();
    var identity = client.runtimeInfo();
    if (!identity.sdkVersion().equals(cohort.sdkVersion())
        || !identity.upstreamCommit().equals(cohort.upstreamCommit())
        || !identity.abiFingerprint().equals(cohort.abiSha256())
        || !cohort
            .schemaSha256()
            .equals(
                io.github.izuloom.korda.mxc.dev.internal.schema.DevSchemaValidation
                    .SCHEMA_SHA256)) {
      throw new MxcException(
          ErrorCode.RUNTIME_MISMATCH,
          "Stable and Dev cohort identities differ",
          Optional.empty(),
          Optional.empty(),
          Optional.empty());
    }
    var engine = (io.github.izuloom.korda.mxc.internal.spi.ClientEngine)
        io.github.izuloom.korda.mxc.internal.spi.DevAccess.borrow(client);
    return new MxcDev(engine, engine.defaultCaptureOptions());
  }

  /**
   * Runs one-shot exact JSON through the same owned capture/cleanup protocol. Nonzero exit stays
   * result data. The synchronous convenience requests cancellation of still-owned work on
   * interruption.
   *
   * @param request Complete exact one-shot request.
   * @param options Separate experimental authorization.
   * @param capture Bounded byte-preserving capture and stdin payload.
   * @return the captured output and terminal result
   * @throws InterruptedException if the calling thread is interrupted while waiting
   * @throws NullPointerException if a required argument or collection entry is {@code null}
   * @throws MxcException if the request cannot be admitted or the native operation fails
   */
  public ExecutionResult run(ExactRequest request, JsonOptions options, CaptureOptions capture)
      throws InterruptedException {
    return awaitOwned(runAsync(request, options, capture));
  }

  /**
   * Runs one-shot exact JSON through the same owned capture/cleanup protocol. Nonzero exit stays
   * result data. Cancellation follows the same operation protocol; an in-flight blocking lifecycle
   * call is not falsely reported preempted.
   *
   * @param request Complete exact one-shot request.
   * @param options Separate experimental authorization.
   * @param capture Bounded byte-preserving capture and stdin payload.
   * @return the operation that publishes the captured output and terminal result
   * @throws NullPointerException if a required argument or collection entry is {@code null}
   * @throws MxcException if the client is closed, rejects admission or cannot accept the requested
   *     execution policy
   */
  public MxcOperation<ExecutionResult> runAsync(
      ExactRequest request, JsonOptions options, CaptureOptions capture) {
    return gateway.run(
        invocation(request, options, Optional.empty()), Objects.requireNonNull(capture));
  }

  /**
   * Spawns exact one-shot JSON, transferring process ownership only after successful publication.
   * The synchronous convenience requests cancellation of still-owned work on interruption.
   *
   * @param request Complete exact one-shot request.
   * @param options Separate experimental authorization.
   * @param spawn Explicit pipe or inherited stdio.
   * @return the caller-owned process
   * @throws InterruptedException if the calling thread is interrupted while waiting
   * @throws NullPointerException if a required argument or collection entry is {@code null}
   * @throws MxcException if the request cannot be admitted or the native operation fails
   */
  public MxcProcess spawn(ExactRequest request, JsonOptions options, SpawnOptions spawn)
      throws InterruptedException {
    return awaitOwned(spawnAsync(request, options, spawn));
  }

  /**
   * Spawns exact one-shot JSON, transferring process ownership only after successful publication.
   * Cancellation follows the same operation protocol; an in-flight blocking lifecycle call is not
   * falsely reported preempted.
   *
   * @param request Complete exact one-shot request.
   * @param options Separate experimental authorization.
   * @param spawn Explicit pipe or inherited stdio.
   * @return the operation that publishes the caller-owned process on success
   * @throws NullPointerException if a required argument or collection entry is {@code null}
   * @throws MxcException if the client is closed, rejects admission or cannot accept the requested
   *     execution policy
   */
  public MxcOperation<MxcProcess> spawnAsync(
      ExactRequest request, JsonOptions options, SpawnOptions spawn) {
    return gateway.spawn(
        invocation(request, options, Optional.empty()), Objects.requireNonNull(spawn));
  }

  /**
   * Spawns exact one-shot JSON with an explicit merged-output PTY. The synchronous convenience
   * requests cancellation of still-owned work on interruption.
   *
   * @param request Complete exact one-shot request.
   * @param options Separate experimental authorization.
   * @param size Explicit terminal dimensions.
   * @return the caller-owned PTY process
   * @throws InterruptedException if the calling thread is interrupted while waiting
   * @throws NullPointerException if a required argument or collection entry is {@code null}
   * @throws MxcException if the request cannot be admitted or the native operation fails
   */
  public MxcPtyProcess spawnPty(ExactRequest request, JsonOptions options, PtySize size)
      throws InterruptedException {
    return awaitOwned(spawnPtyAsync(request, options, size));
  }

  /**
   * Spawns exact one-shot JSON with an explicit merged-output PTY. Cancellation follows the same
   * operation protocol; an in-flight blocking lifecycle call is not falsely reported preempted.
   *
   * @param request Complete exact one-shot request.
   * @param options Separate experimental authorization.
   * @param size Explicit terminal dimensions.
   * @return the operation that publishes a caller-owned PTY process on success
   * @throws NullPointerException if a required argument or collection entry is {@code null}
   * @throws MxcException if the client is closed, rejects admission or cannot accept the requested
   *     execution policy
   */
  public MxcOperation<MxcPtyProcess> spawnPtyAsync(
      ExactRequest request, JsonOptions options, PtySize size) {
    return gateway.spawnPty(
        invocation(request, options, Optional.empty()), Objects.requireNonNull(size));
  }

  /**
   * Validates the exact phase and invokes the corresponding native lifecycle entrypoint. Bubblewrap
   * and LXC report unsupported phase. Windows lifecycle availability depends on the native build
   * and host. An envelope-only call reserves the same bounded client admission slot and uses one
   * platform owner with confined input/result storage, without an IO owner. Cancellation before
   * dispatch skips the native call; after dispatch it cancels observation without killing,
   * preempting or rolling back the handle-free native operation. When the call returns, the owner
   * copies or discards the response, frees every populated result field, and releases admission
   * only after cleanup. Client close tracks that pending cleanup. Interruption of this synchronous
   * facade requests that cancellation and propagates InterruptedException.
   *
   * @param request Complete exact lifecycle request.
   * @param expectedPhase Required matching phase in the document.
   * @param dryRun Native validation-only mode; false is invalid for EXEC on this lifecycle
   *     entrypoint.
   * @param options Separate experimental authorization.
   * @return the successful native response envelope
   * @throws InterruptedException if the calling thread is interrupted while waiting
   * @throws NullPointerException if a required argument or collection entry is {@code null}
   * @throws MxcException if the request cannot be admitted or the native operation fails
   */
  public LifecycleResponse lifecycleJson(
      ExactRequest request, LifecyclePhase expectedPhase, boolean dryRun, JsonOptions options)
      throws InterruptedException {
    return awaitOwned(lifecycleJsonAsync(request, expectedPhase, dryRun, options));
  }

  /**
   * Validates the exact phase and invokes the corresponding native lifecycle entrypoint. Bubblewrap
   * and LXC report unsupported phase. Windows lifecycle availability depends on the native build
   * and host. An envelope-only call reserves the same bounded client admission slot and uses one
   * platform owner with confined input/result storage, without an IO owner. Cancellation before
   * dispatch skips the native call; after dispatch it cancels observation without killing,
   * preempting or rolling back the handle-free native operation. When the call returns, the owner
   * copies or discards the response, frees every populated result field, and releases admission
   * only after cleanup. Client close tracks that pending cleanup. An accepted cancellation
   * completes the observer with CancellationException while cleanup remains pending until native
   * return.
   *
   * @param request Complete exact lifecycle request.
   * @param expectedPhase Required matching phase in the document.
   * @param dryRun Native validation-only mode; false is invalid for EXEC on this lifecycle
   *     entrypoint.
   * @param options Separate experimental authorization.
   * @return the operation that publishes the native response envelope
   * @throws NullPointerException if a required argument or collection entry is {@code null}
   * @throws MxcException if the client is closed, rejects admission or cannot accept the requested
   *     execution policy
   */
  public MxcOperation<LifecycleResponse> lifecycleJsonAsync(
      ExactRequest request, LifecyclePhase expectedPhase, boolean dryRun, JsonOptions options) {
    String phase = Objects.requireNonNull(expectedPhase).wireName();
    var invocation = invocation(request, options, Optional.of(phase));
    if (expectedPhase == LifecyclePhase.EXEC && !dryRun) {
      throw new IllegalArgumentException("Lifecycle EXEC requires validation-only mode");
    }
    return new io.github.izuloom.korda.mxc.internal.spi.MappedOperation<>(
        gateway.lifecycle(invocation, phase, dryRun),
        LifecycleResponse::new);
  }

  /**
   * Requires phase exec and captures without taking ownership of a persistent container. Backend
   * availability and errors come from the native lifecycle entrypoint. The synchronous convenience
   * requests cancellation of still-owned work on interruption.
   *
   * @param request Exact phase exec document identifying an existing container.
   * @param options Separate experimental authorization.
   * @param capture Bounded byte capture and input.
   * @return the captured output and terminal result for the command in the existing container
   * @throws InterruptedException if the calling thread is interrupted while waiting
   * @throws NullPointerException if a required argument or collection entry is {@code null}
   * @throws MxcException if the request cannot be admitted or the native operation fails
   */
  public ExecutionResult runInContainer(
      ExactRequest request, JsonOptions options, CaptureOptions capture)
      throws InterruptedException {
    return awaitOwned(runInContainerAsync(request, options, capture));
  }

  /**
   * Requires phase exec and captures without taking ownership of a persistent container. Backend
   * availability and errors come from the native lifecycle entrypoint. Cancellation follows the
   * same operation protocol; an in-flight blocking lifecycle call is not falsely reported
   * preempted.
   *
   * @param request Exact phase exec document identifying an existing container.
   * @param options Separate experimental authorization.
   * @param capture Bounded byte capture and input.
   * @return the operation that publishes the captured output and terminal result
   * @throws NullPointerException if a required argument or collection entry is {@code null}
   * @throws MxcException if the client is closed, rejects admission or cannot accept the requested
   *     execution policy
   */
  public MxcOperation<ExecutionResult> runInContainerAsync(
      ExactRequest request, JsonOptions options, CaptureOptions capture) {
    return gateway.runInContainer(
        invocation(request, options, Optional.of("exec")), Objects.requireNonNull(capture));
  }

  /**
   * Requires phase exec and requests live pipes without owning the container. The synchronous
   * convenience requests cancellation of still-owned work on interruption.
   *
   * @param request Exact phase exec document.
   * @param options Separate experimental authorization.
   * @return the caller-owned process running in the existing container
   * @throws InterruptedException if the calling thread is interrupted while waiting
   * @throws NullPointerException if a required argument or collection entry is {@code null}
   * @throws MxcException if the request cannot be admitted or the native operation fails
   */
  public MxcProcess spawnInContainer(ExactRequest request, JsonOptions options)
      throws InterruptedException {
    return awaitOwned(spawnInContainerAsync(request, options));
  }

  /**
   * Requires phase exec and requests live pipes without owning the container. Cancellation follows
   * the same operation protocol; an in-flight blocking lifecycle call is not falsely reported
   * preempted.
   *
   * @param request Exact phase exec document.
   * @param options Separate experimental authorization.
   * @return the operation that publishes the caller-owned process on success
   * @throws NullPointerException if a required argument or collection entry is {@code null}
   * @throws MxcException if the client is closed, rejects admission or cannot accept the requested
   *     execution policy
   */
  public MxcOperation<MxcProcess> spawnInContainerAsync(ExactRequest request, JsonOptions options) {
    return gateway.spawnInContainer(invocation(request, options, Optional.of("exec")));
  }

  /**
   * Requires phase exec and requests a PTY without owning the persistent container. The synchronous
   * convenience requests cancellation of still-owned work on interruption.
   *
   * @param request Exact phase exec document.
   * @param options Separate experimental authorization.
   * @param size Explicit terminal dimensions.
   * @return the caller-owned PTY process running in the existing container
   * @throws InterruptedException if the calling thread is interrupted while waiting
   * @throws NullPointerException if a required argument or collection entry is {@code null}
   * @throws MxcException if the request cannot be admitted or the native operation fails
   */
  public MxcPtyProcess spawnPtyInContainer(ExactRequest request, JsonOptions options, PtySize size)
      throws InterruptedException {
    return awaitOwned(spawnPtyInContainerAsync(request, options, size));
  }

  /**
   * Requires phase exec and requests a PTY without owning the persistent container. Cancellation
   * follows the same operation protocol; an in-flight blocking lifecycle call is not falsely
   * reported preempted.
   *
   * @param request Exact phase exec document.
   * @param options Separate experimental authorization.
   * @param size Explicit terminal dimensions.
   * @return the operation that publishes a caller-owned PTY process on success
   * @throws NullPointerException if a required argument or collection entry is {@code null}
   * @throws MxcException if the client is closed, rejects admission or cannot accept the requested
   *     execution policy
   */
  public MxcOperation<MxcPtyProcess> spawnPtyInContainerAsync(
      ExactRequest request, JsonOptions options, PtySize size) {
    return gateway.spawnPtyInContainer(
        invocation(request, options, Optional.of("exec")), Objects.requireNonNull(size));
  }

  /**
   * Uses exact version 1.1.0-alpha, JsonOptions.defaults() and client-default capture budgets.
   * Experimental permission remains false unless the explicit exact overload is used.
   *
   * @param request Typed common Dev request.
   * @return the captured output and terminal result
   * @throws InterruptedException if the calling thread is interrupted while waiting
   * @throws NullPointerException if {@code request} is {@code null}
   * @throws MxcException if the request cannot be admitted or the native operation fails
   */
  public ExecutionResult run(DevContainerRequest request) throws InterruptedException {
    return awaitOwned(runAsync(request));
  }

  /**
   * Uses exact version 1.1.0-alpha, JsonOptions.defaults() and client-default capture budgets.
   * Experimental permission remains false unless the explicit exact overload is used.
   *
   * @param request Typed common Dev request.
   * @return the operation that publishes the captured output and terminal result
   * @throws NullPointerException if {@code request} is {@code null}
   * @throws MxcException if the client is closed, rejects admission or cannot accept the requested
   *     execution policy
   */
  public MxcOperation<ExecutionResult> runAsync(DevContainerRequest request) {
    return runAsync(
        Objects.requireNonNull(request).toExactRequest(),
        JsonOptions.defaults(),
        defaultCapture);
  }

  private final io.github.izuloom.korda.mxc.internal.spi.DevGateway gateway;

  private final CaptureOptions defaultCapture;

  /**
   * Creates a Dev view that borrows a client's operation gateway.
   *
   * @param gateway the existing client's gateway
   * @param defaultCapture the client's default capture budget
   */
  MxcDev(io.github.izuloom.korda.mxc.internal.spi.DevGateway gateway, CaptureOptions defaultCapture) {
    this.gateway = Objects.requireNonNull(gateway);
    this.defaultCapture = Objects.requireNonNull(defaultCapture);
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

  /**
   * Validates the request against the expected phase and prepares it for the borrowed gateway.
   *
   * @param request the complete exact document
   * @param options the independent experimental invocation options
   * @param phase the required lifecycle phase, if any
   * @return the validated invocation with its experimental permission
   */
  private io.github.izuloom.korda.mxc.internal.spi.ExactInvocation invocation(
      ExactRequest request, JsonOptions options, Optional<String> phase) {
    Objects.requireNonNull(request);
    Objects.requireNonNull(options);
    io.github.izuloom.korda.mxc.dev.internal.Preflight.check(request, phase);
    return new io.github.izuloom.korda.mxc.internal.spi.ExactInvocation(
        request.json(), options.experimental());
  }
}
