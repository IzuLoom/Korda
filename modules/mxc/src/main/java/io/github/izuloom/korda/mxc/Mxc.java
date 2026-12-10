package io.github.izuloom.korda.mxc;

import io.github.izuloom.korda.mxc.config.ContainerRequest;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletionStage;

/**
 * Thread-safe Linux SDK client owning admitted operations and live process resources. Validation:
 * Non-null and immutable-value rules apply. The caller owns Mxc. It tracks accepted operations,
 * child processes and active native-query leases until actual cleanup. close initiates idempotent
 * cleanup and observes it only within the configured budget; timeout or interruption never permits
 * early free. MxcCleanupException preserves the live cleanup stage. Pending native work retains its
 * resources until quiescence. The facade is thread-safe. Per-native-handle calls are serialized by
 * the private control owner. No user continuation runs under the control lock.
 */
public final class Mxc implements AutoCloseable {
  /**
   * Creates a client with ClientOptions.defaults(), validates native access and loads one verified
   * exact runtime cohort. Fails before accepting work when loading cannot meet the contract. The
   * caller owns Mxc. It tracks accepted operations, child processes and active native-query leases
   * until actual cleanup. close initiates idempotent cleanup and observes it only within the
   * configured budget; timeout or interruption never permits early free. MxcCleanupException
   * preserves the live cleanup stage. Pending native work retains its resources until quiescence.
   * The facade is thread-safe. Per-native-handle calls are serialized by the private control owner.
   * No user continuation runs under the control lock.
   *
   * @return the observed result described above
   * @throws MxcException if the native/runtime/capability contract fails; workload nonzero exit
   *     alone is not such a failure
   */
  public static Mxc create() {
    return create(ClientOptions.defaults());
  }

  /**
   * Creates a client using the supplied immutable options; native library lifetime remains
   * process-wide. The caller owns Mxc. It tracks accepted operations, child processes and active
   * native-query leases until actual cleanup. close initiates idempotent cleanup and observes it
   * only within the configured budget; timeout or interruption never permits early free.
   * MxcCleanupException preserves the live cleanup stage. Pending native work retains its resources
   * until quiescence. The facade is thread-safe. Per-native-handle calls are serialized by the
   * private control owner. No user continuation runs under the control lock.
   *
   * @param options Explicit resource budgets and optional verified runtime directory.
   * @return the observed result described above
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
   *     violated
   * @throws MxcException if the native/runtime/capability contract fails; workload nonzero exit
   *     alone is not such a failure
   */
  public static Mxc create(ClientOptions options) {
    return new Mxc(Objects.requireNonNull(options));
  }

  /**
   * Returns the verified immutable runtime identity snapshot without a native call or query lease;
   * it remains readable after client close. The caller owns Mxc. It tracks accepted operations,
   * child processes and active native-query leases until actual cleanup. close initiates idempotent
   * cleanup and observes it only within the configured budget; timeout or interruption never
   * permits early free. MxcCleanupException preserves the live cleanup stage. Pending native work
   * retains its resources until quiescence. The facade is thread-safe. Per-native-handle calls are
   * serialized by the private control owner. No user continuation runs under the control lock.
   *
   * @return the observed result described above
   */
  public RuntimeInfo runtimeInfo() {
    return engine.runtimeInfo();
  }

  /**
   * Runs fresh native tooling discovery synchronously on the calling thread; host probing may
   * block. Acquires a counted open-client query lease atomically with the close gate, frees all
   * native return storage before releasing it, and fails CLOSED if admission has closed. Client
   * close waits for an existing query lease; this lease does not consume a process/lifecycle
   * admission slot. The result is advisory and does not authorize weaker fallback. The caller owns
   * Mxc. It tracks accepted operations, child processes and active native-query leases until actual
   * cleanup. close initiates idempotent cleanup and observes it only within the configured budget;
   * timeout or interruption never permits early free. MxcCleanupException preserves the live
   * cleanup stage. Pending native work retains its resources until quiescence. The facade is
   * thread-safe. Per-native-handle calls are serialized by the private control owner. No user
   * continuation runs under the control lock.
   *
   * @return the observed result described above
   * @throws MxcException if the native/runtime/capability contract fails; workload nonzero exit
   *     alone is not such a failure
   */
  public PlatformSupport platformSupport() {
    return engine.platformSupport();
  }

  /**
   * Returns fresh native host discovery synchronously on the calling thread; host probing may
   * block. Acquires a counted open-client query lease atomically with the close gate and releases
   * it only after all native return storage is freed. New calls after admission closes fail CLOSED;
   * close waits for existing query leases, which do not consume process/lifecycle slots. A reported
   * Hyperlight backend is still unavailable through the pinned SDK streaming dispatch. The caller
   * owns Mxc. It tracks accepted operations, child processes and active native-query leases until
   * actual cleanup. close initiates idempotent cleanup and observes it only within the configured
   * budget; timeout or interruption never permits early free. MxcCleanupException preserves the
   * live cleanup stage. Pending native work retains its resources until quiescence. The facade is
   * thread-safe. Per-native-handle calls are serialized by the private control owner. No user
   * continuation runs under the control lock.
   *
   * @return the observed result described above
   * @throws MxcException if the native/runtime/capability contract fails; workload nonzero exit
   *     alone is not such a failure
   */
  public List<AvailableBackend> availableBackends() {
    return engine.availableBackends();
  }

  /**
   * Returns the same borrowed telemetry view after checking that the client is open; retrieval
   * after close fails CLOSED. The cached view does not itself hold a query lease. Each native
   * method on it acquires its own counted open-client query lease. The caller owns Mxc. It tracks
   * accepted operations, child processes and active native-query leases until actual cleanup. close
   * initiates idempotent cleanup and observes it only within the configured budget; timeout or
   * interruption never permits early free. MxcCleanupException preserves the live cleanup stage.
   * Pending native work retains its resources until quiescence. The facade is thread-safe.
   * Per-native-handle calls are serialized by the private control owner. No user continuation runs
   * under the control lock.
   *
   * @return the observed result described above
   * @throws MxcException if the native/runtime/capability contract fails; workload nonzero exit
   *     alone is not such a failure
   */
  public Telemetry telemetry() {
    engine.checkOpen();
    return telemetry;
  }

  /**
   * Runs owned byte-preserving capture and releases its process resources; nonzero exit remains
   * result data. Uses default capture limits with this client drainTimeout. On
   * InterruptedException, the synchronous convenience requests cancellation of its still-owned
   * operation before returning; the client retains cleanup tracking. The pinned Bubblewrap/LXC
   * engine accepts and ignores a supplied ui block (models.rs ui_specified documentation). Java
   * deliberately rejects every present ui object, including {}, with POLICY_VALIDATION and
   * nativeDetail empty before native entry. Structural authoring/ExactRequest may retain the field;
   * invocation cannot pretend it is enforced. The caller owns Mxc. It tracks accepted operations,
   * child processes and active native-query leases until actual cleanup. close initiates idempotent
   * cleanup and observes it only within the configured budget; timeout or interruption never
   * permits early free. MxcCleanupException preserves the live cleanup stage. Pending native work
   * retains its resources until quiescence. The facade is thread-safe. Per-native-handle calls are
   * serialized by the private control owner. No user continuation runs under the control lock.
   *
   * @param request Immutable complete stable Linux request.
   * @return the observed result described above
   * @throws InterruptedException if this waiting observer is interrupted; the operation-specific
   *     cancellation rule still applies
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws MxcException if the native/runtime/capability contract fails; workload nonzero exit
   *     alone is not such a failure
   */
  public ExecutionResult run(ContainerRequest request) throws InterruptedException {
    return run(request, captureDefaults());
  }

  /**
   * Admits a bounded asynchronous run operation. Cancellation before publication prevents ownership
   * transfer; cancellation after terminal publication returns ALREADY_COMPLETED. Uses default
   * capture limits with this client drainTimeout. The pinned Bubblewrap/LXC engine accepts and
   * ignores a supplied ui block (models.rs ui_specified documentation). Java deliberately rejects
   * every present ui object, including {}, with POLICY_VALIDATION and nativeDetail empty before
   * native entry. Structural authoring/ExactRequest may retain the field; invocation cannot pretend
   * it is enforced. The caller owns Mxc. It tracks accepted operations, child processes and active
   * native-query leases until actual cleanup. close initiates idempotent cleanup and observes it
   * only within the configured budget; timeout or interruption never permits early free.
   * MxcCleanupException preserves the live cleanup stage. Pending native work retains its resources
   * until quiescence. The facade is thread-safe. Per-native-handle calls are serialized by the
   * private control owner. No user continuation runs under the control lock.
   *
   * @param request Immutable complete stable Linux request.
   * @return the observed result described above
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws MxcException if the native/runtime/capability contract fails; workload nonzero exit
   *     alone is not such a failure
   */
  public MxcOperation<ExecutionResult> runAsync(ContainerRequest request) {
    return runAsync(request, captureDefaults());
  }

  /**
   * Runs owned byte-preserving capture and releases its process resources; nonzero exit remains
   * result data. On InterruptedException, the synchronous convenience requests cancellation of its
   * still-owned operation before returning; the client retains cleanup tracking. The pinned
   * Bubblewrap/LXC engine accepts and ignores a supplied ui block (models.rs ui_specified
   * documentation). Java deliberately rejects every present ui object, including {}, with
   * POLICY_VALIDATION and nativeDetail empty before native entry. Structural authoring/ExactRequest
   * may retain the field; invocation cannot pretend it is enforced. The caller owns Mxc. It tracks
   * accepted operations, child processes and active native-query leases until actual cleanup. close
   * initiates idempotent cleanup and observes it only within the configured budget; timeout or
   * interruption never permits early free. MxcCleanupException preserves the live cleanup stage.
   * Pending native work retains its resources until quiescence. The facade is thread-safe.
   * Per-native-handle calls are serialized by the private control owner. No user continuation runs
   * under the control lock.
   *
   * @param request Immutable complete stable Linux request.
   * @param options Explicit bounded invocation options.
   * @return the observed result described above
   * @throws InterruptedException if this waiting observer is interrupted; the operation-specific
   *     cancellation rule still applies
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws MxcException if the native/runtime/capability contract fails; workload nonzero exit
   *     alone is not such a failure
   */
  public ExecutionResult run(ContainerRequest request, CaptureOptions options)
      throws InterruptedException {
    return awaitOwned(runAsync(request, options));
  }

  /**
   * Admits a bounded asynchronous run operation. Cancellation before publication prevents ownership
   * transfer; cancellation after terminal publication returns ALREADY_COMPLETED. Uses explicit
   * options. The pinned Bubblewrap/LXC engine accepts and ignores a supplied ui block (models.rs
   * ui_specified documentation). Java deliberately rejects every present ui object, including {},
   * with POLICY_VALIDATION and nativeDetail empty before native entry. Structural
   * authoring/ExactRequest may retain the field; invocation cannot pretend it is enforced. The
   * caller owns Mxc. It tracks accepted operations, child processes and active native-query leases
   * until actual cleanup. close initiates idempotent cleanup and observes it only within the
   * configured budget; timeout or interruption never permits early free. MxcCleanupException
   * preserves the live cleanup stage. Pending native work retains its resources until quiescence.
   * The facade is thread-safe. Per-native-handle calls are serialized by the private control owner.
   * No user continuation runs under the control lock.
   *
   * @param request Immutable complete stable Linux request.
   * @param options Explicit bounded invocation options.
   * @return the observed result described above
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws MxcException if the native/runtime/capability contract fails; workload nonzero exit
   *     alone is not such a failure
   */
  public MxcOperation<ExecutionResult> runAsync(ContainerRequest request, CaptureOptions options) {
    return engine.run(Objects.requireNonNull(request), Objects.requireNonNull(options));
  }

  /**
   * Spawns a caller-owned process; successful native spawn may still be followed by launcher
   * failure and does not certify initialized isolation. Uses PIPE stdio. On InterruptedException,
   * the synchronous convenience requests cancellation of its still-owned operation before
   * returning; the client retains cleanup tracking. The pinned Bubblewrap/LXC engine accepts and
   * ignores a supplied ui block (models.rs ui_specified documentation). Java deliberately rejects
   * every present ui object, including {}, with POLICY_VALIDATION and nativeDetail empty before
   * native entry. Structural authoring/ExactRequest may retain the field; invocation cannot pretend
   * it is enforced. The caller owns Mxc. It tracks accepted operations, child processes and active
   * native-query leases until actual cleanup. close initiates idempotent cleanup and observes it
   * only within the configured budget; timeout or interruption never permits early free.
   * MxcCleanupException preserves the live cleanup stage. Pending native work retains its resources
   * until quiescence. The facade is thread-safe. Per-native-handle calls are serialized by the
   * private control owner. No user continuation runs under the control lock.
   *
   * @param request Immutable complete stable Linux request.
   * @return the observed result described above
   * @throws InterruptedException if this waiting observer is interrupted; the operation-specific
   *     cancellation rule still applies
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws MxcException if the native/runtime/capability contract fails; workload nonzero exit
   *     alone is not such a failure
   */
  public MxcProcess spawn(ContainerRequest request) throws InterruptedException {
    return spawn(request, SpawnOptions.defaults());
  }

  /**
   * Admits a bounded asynchronous spawn operation. Cancellation before publication prevents
   * ownership transfer; cancellation after terminal publication returns ALREADY_COMPLETED. Uses
   * PIPE stdio. The pinned Bubblewrap/LXC engine accepts and ignores a supplied ui block (models.rs
   * ui_specified documentation). Java deliberately rejects every present ui object, including {},
   * with POLICY_VALIDATION and nativeDetail empty before native entry. Structural
   * authoring/ExactRequest may retain the field; invocation cannot pretend it is enforced. The
   * caller owns Mxc. It tracks accepted operations, child processes and active native-query leases
   * until actual cleanup. close initiates idempotent cleanup and observes it only within the
   * configured budget; timeout or interruption never permits early free. MxcCleanupException
   * preserves the live cleanup stage. Pending native work retains its resources until quiescence.
   * The facade is thread-safe. Per-native-handle calls are serialized by the private control owner.
   * No user continuation runs under the control lock.
   *
   * @param request Immutable complete stable Linux request.
   * @return the observed result described above
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws MxcException if the native/runtime/capability contract fails; workload nonzero exit
   *     alone is not such a failure
   */
  public MxcOperation<MxcProcess> spawnAsync(ContainerRequest request) {
    return spawnAsync(request, SpawnOptions.defaults());
  }

  /**
   * Spawns a caller-owned process; successful native spawn may still be followed by launcher
   * failure and does not certify initialized isolation. On InterruptedException, the synchronous
   * convenience requests cancellation of its still-owned operation before returning; the client
   * retains cleanup tracking. The pinned Bubblewrap/LXC engine accepts and ignores a supplied ui
   * block (models.rs ui_specified documentation). Java deliberately rejects every present ui
   * object, including {}, with POLICY_VALIDATION and nativeDetail empty before native entry.
   * Structural authoring/ExactRequest may retain the field; invocation cannot pretend it is
   * enforced. The caller owns Mxc. It tracks accepted operations, child processes and active
   * native-query leases until actual cleanup. close initiates idempotent cleanup and observes it
   * only within the configured budget; timeout or interruption never permits early free.
   * MxcCleanupException preserves the live cleanup stage. Pending native work retains its resources
   * until quiescence. The facade is thread-safe. Per-native-handle calls are serialized by the
   * private control owner. No user continuation runs under the control lock.
   *
   * @param request Immutable complete stable Linux request.
   * @param options Explicit bounded invocation options.
   * @return the observed result described above
   * @throws InterruptedException if this waiting observer is interrupted; the operation-specific
   *     cancellation rule still applies
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws MxcException if the native/runtime/capability contract fails; workload nonzero exit
   *     alone is not such a failure
   */
  public MxcProcess spawn(ContainerRequest request, SpawnOptions options)
      throws InterruptedException {
    return awaitOwned(spawnAsync(request, options));
  }

  /**
   * Admits a bounded asynchronous spawn operation. Cancellation before publication prevents
   * ownership transfer; cancellation after terminal publication returns ALREADY_COMPLETED. Uses
   * explicit options. The pinned Bubblewrap/LXC engine accepts and ignores a supplied ui block
   * (models.rs ui_specified documentation). Java deliberately rejects every present ui object,
   * including {}, with POLICY_VALIDATION and nativeDetail empty before native entry. Structural
   * authoring/ExactRequest may retain the field; invocation cannot pretend it is enforced. The
   * caller owns Mxc. It tracks accepted operations, child processes and active native-query leases
   * until actual cleanup. close initiates idempotent cleanup and observes it only within the
   * configured budget; timeout or interruption never permits early free. MxcCleanupException
   * preserves the live cleanup stage. Pending native work retains its resources until quiescence.
   * The facade is thread-safe. Per-native-handle calls are serialized by the private control owner.
   * No user continuation runs under the control lock.
   *
   * @param request Immutable complete stable Linux request.
   * @param options Explicit bounded invocation options.
   * @return the observed result described above
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws MxcException if the native/runtime/capability contract fails; workload nonzero exit
   *     alone is not such a failure
   */
  public MxcOperation<MxcProcess> spawnAsync(ContainerRequest request, SpawnOptions options) {
    return engine.spawn(Objects.requireNonNull(request), Objects.requireNonNull(options));
  }

  /**
   * Spawns an explicit caller-owned merged-output PTY without an implicit terminal for ordinary
   * spawn. Cancellation before successful publication owns cleanup; the synchronous form requests
   * cancellation on interruption. The pinned Bubblewrap/LXC engine accepts and ignores a supplied
   * ui block (models.rs ui_specified documentation). Java deliberately rejects every present ui
   * object, including {}, with POLICY_VALIDATION and nativeDetail empty before native entry.
   * Structural authoring/ExactRequest may retain the field; invocation cannot pretend it is
   * enforced. The caller owns Mxc. It tracks accepted operations, child processes and active
   * native-query leases until actual cleanup. close initiates idempotent cleanup and observes it
   * only within the configured budget; timeout or interruption never permits early free.
   * MxcCleanupException preserves the live cleanup stage. Pending native work retains its resources
   * until quiescence. The facade is thread-safe. Per-native-handle calls are serialized by the
   * private control owner. No user continuation runs under the control lock.
   *
   * @param request Stable Linux request.
   * @param size Explicit initial terminal dimensions.
   * @return the observed result described above
   * @throws InterruptedException if this waiting observer is interrupted; the operation-specific
   *     cancellation rule still applies
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws MxcException if the native/runtime/capability contract fails; workload nonzero exit
   *     alone is not such a failure
   */
  public MxcPtyProcess spawnPty(ContainerRequest request, PtySize size)
      throws InterruptedException {
    return awaitOwned(spawnPtyAsync(request, size));
  }

  /**
   * Spawns an explicit caller-owned merged-output PTY without an implicit terminal for ordinary
   * spawn. Cancellation before successful publication owns cleanup; the synchronous form requests
   * cancellation on interruption. The pinned Bubblewrap/LXC engine accepts and ignores a supplied
   * ui block (models.rs ui_specified documentation). Java deliberately rejects every present ui
   * object, including {}, with POLICY_VALIDATION and nativeDetail empty before native entry.
   * Structural authoring/ExactRequest may retain the field; invocation cannot pretend it is
   * enforced. The caller owns Mxc. It tracks accepted operations, child processes and active
   * native-query leases until actual cleanup. close initiates idempotent cleanup and observes it
   * only within the configured budget; timeout or interruption never permits early free.
   * MxcCleanupException preserves the live cleanup stage. Pending native work retains its resources
   * until quiescence. The facade is thread-safe. Per-native-handle calls are serialized by the
   * private control owner. No user continuation runs under the control lock.
   *
   * @param request Stable Linux request.
   * @param size Explicit initial terminal dimensions.
   * @return the observed result described above
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws MxcException if the native/runtime/capability contract fails; workload nonzero exit
   *     alone is not such a failure
   */
  public MxcOperation<MxcPtyProcess> spawnPtyAsync(ContainerRequest request, PtySize size) {
    return engine.spawnPty(Objects.requireNonNull(request), Objects.requireNonNull(size));
  }

  /**
   * Atomically closes admission, requests closure of owned pending/live resources, and completes
   * only at actual safe cleanup. Calls are idempotent and expose one semantic read-only completion.
   * The caller owns Mxc. It tracks accepted operations, child processes and active native-query
   * leases until actual cleanup. close initiates idempotent cleanup and observes it only within the
   * configured budget; timeout or interruption never permits early free. MxcCleanupException
   * preserves the live cleanup stage. Pending native work retains its resources until quiescence.
   * The facade is thread-safe. Per-native-handle calls are serialized by the private control owner.
   * No user continuation runs under the control lock.
   *
   * @return the observed result described above
   * @throws MxcException if the native/runtime/capability contract fails; workload nonzero exit
   *     alone is not such a failure
   */
  public CompletionStage<CleanupReport> closeAsync() {
    return engine.closeAsync();
  }

  /**
   * Initiates asynchronous close and observes it for ClientOptions.closeTimeout. Deadline expiry
   * throws MxcCleanupException with CLEANUP_TIMEOUT. Interruption restores the current thread
   * interrupt flag and throws MxcCleanupException with CANCELLED and InterruptedException cause.
   * Completed cleanup failures throw with the first failure code. Every case retains actual cleanup
   * observation and never frees resources still accessible by native work. The caller owns Mxc. It
   * tracks accepted operations, child processes and active native-query leases until actual
   * cleanup. close initiates idempotent cleanup and observes it only within the configured budget;
   * timeout or interruption never permits early free. MxcCleanupException preserves the live
   * cleanup stage. Pending native work retains its resources until quiescence. The facade is
   * thread-safe. Per-native-handle calls are serialized by the private control owner. No user
   * continuation runs under the control lock.
   *
   * @throws MxcException if the native/runtime/capability contract fails; workload nonzero exit
   *     alone is not such a failure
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

  private Mxc(ClientOptions options) {
    this.options = options;
    this.engine = io.github.izuloom.korda.mxc.internal.container.ClientEngineImpl.open(options);
    this.telemetry = new Telemetry(engine.telemetry());
  }

  private CaptureOptions captureDefaults() {
    return CaptureOptions.defaults().withDrainTimeout(options.drainTimeout());
  }

  private static <T> T awaitOwned(MxcOperation<T> operation) throws InterruptedException {
    try {
      return operation.await();
    } catch (InterruptedException failure) {
      operation.cancel();
      throw failure;
    }
  }
}
