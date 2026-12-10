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
 * lifecycle. Validation: Non-null and immutable-value rules apply. MxcDev borrows Mxc and never
 * owns or closes it. Its operations and processes belong to that same client resource tree. The Dev
 * view is thread-safe; exact request values are immutable. It shares the stable loader and
 * operation protocol.
 */
public final class MxcDev {
  /**
   * Creates a borrowed Dev view. It cannot outlive or independently close the client, and never
   * loads a second runtime. MxcDev borrows Mxc and never owns or closes it. Its operations and
   * processes belong to that same client resource tree. The Dev view is thread-safe; exact request
   * values are immutable. It shares the stable loader and operation protocol.
   *
   * @param client Open owning stable client.
   * @return the observed result described above
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws IllegalArgumentException if a documented scalar, range or structural invariant is
   *     violated
   * @throws MxcException if the native/runtime/capability contract fails; workload nonzero exit
   *     alone is not such a failure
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
   * interruption. Linux invocation preflight applies even to dryRun: After
   * structural/expected-phase validation and before UI validation or any native execution/dryRun,
   * reject explicit non-Linux containment; sandboxId whose exact substring before the first colon
   * is iso, microvm, wsb, wslc or w365; and any present backend-specific top-level block
   * appContainer, macos_sandbox, processContainer, seatbelt, wslc, hyperlight, microvm,
   * windowsSandbox, isolationSession or w365Agents. Throw UNSUPPORTED_CONTAINMENT with nativeDetail
   * empty and make no native call. A Linux containment selection does not make an external-platform
   * policy block acceptable. The fixed native dispatcher includes a Linux-compiled remote W365
   * route, so native rejection alone is insufficient. Unknown prefixes or identifiers without a
   * colon remain subject to native malformed/unsupported validation; do not reimplement opaque
   * identifier parsing. The pinned Bubblewrap/LXC engine accepts and ignores a supplied ui block
   * (models.rs ui_specified documentation). Java deliberately rejects every present ui object,
   * including {}, with POLICY_VALIDATION and nativeDetail empty before native entry. Structural
   * authoring/ExactRequest may retain the field; invocation cannot pretend it is enforced. MxcDev
   * borrows Mxc and never owns or closes it. Its operations and processes belong to that same
   * client resource tree. The Dev view is thread-safe; exact request values are immutable. It
   * shares the stable loader and operation protocol.
   *
   * @param request Complete exact one-shot request.
   * @param options Separate experimental authorization.
   * @param capture Bounded byte-preserving capture and stdin payload.
   * @return the observed result described above
   * @throws InterruptedException if this waiting observer is interrupted; the operation-specific
   *     cancellation rule still applies
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws MxcException if the native/runtime/capability contract fails; workload nonzero exit
   *     alone is not such a failure
   */
  public ExecutionResult run(ExactRequest request, JsonOptions options, CaptureOptions capture)
      throws InterruptedException {
    return awaitOwned(runAsync(request, options, capture));
  }

  /**
   * Runs one-shot exact JSON through the same owned capture/cleanup protocol. Nonzero exit stays
   * result data. Cancellation follows the same operation protocol; an in-flight blocking lifecycle
   * call is not falsely reported preempted. Linux invocation preflight applies even to dryRun:
   * After structural/expected-phase validation and before UI validation or any native
   * execution/dryRun, reject explicit non-Linux containment; sandboxId whose exact substring before
   * the first colon is iso, microvm, wsb, wslc or w365; and any present backend-specific top-level
   * block appContainer, macos_sandbox, processContainer, seatbelt, wslc, hyperlight, microvm,
   * windowsSandbox, isolationSession or w365Agents. Throw UNSUPPORTED_CONTAINMENT with nativeDetail
   * empty and make no native call. A Linux containment selection does not make an external-platform
   * policy block acceptable. The fixed native dispatcher includes a Linux-compiled remote W365
   * route, so native rejection alone is insufficient. Unknown prefixes or identifiers without a
   * colon remain subject to native malformed/unsupported validation; do not reimplement opaque
   * identifier parsing. The pinned Bubblewrap/LXC engine accepts and ignores a supplied ui block
   * (models.rs ui_specified documentation). Java deliberately rejects every present ui object,
   * including {}, with POLICY_VALIDATION and nativeDetail empty before native entry. Structural
   * authoring/ExactRequest may retain the field; invocation cannot pretend it is enforced. MxcDev
   * borrows Mxc and never owns or closes it. Its operations and processes belong to that same
   * client resource tree. The Dev view is thread-safe; exact request values are immutable. It
   * shares the stable loader and operation protocol.
   *
   * @param request Complete exact one-shot request.
   * @param options Separate experimental authorization.
   * @param capture Bounded byte-preserving capture and stdin payload.
   * @return the observed result described above
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws MxcException if the native/runtime/capability contract fails; workload nonzero exit
   *     alone is not such a failure
   */
  public MxcOperation<ExecutionResult> runAsync(
      ExactRequest request, JsonOptions options, CaptureOptions capture) {
    return gateway.run(
        invocation(request, options, Optional.empty()), Objects.requireNonNull(capture));
  }

  /**
   * Spawns exact one-shot JSON, transferring process ownership only after successful publication.
   * The synchronous convenience requests cancellation of still-owned work on interruption. Linux
   * invocation preflight applies even to dryRun: After structural/expected-phase validation and
   * before UI validation or any native execution/dryRun, reject explicit non-Linux containment;
   * sandboxId whose exact substring before the first colon is iso, microvm, wsb, wslc or w365; and
   * any present backend-specific top-level block appContainer, macos_sandbox, processContainer,
   * seatbelt, wslc, hyperlight, microvm, windowsSandbox, isolationSession or w365Agents. Throw
   * UNSUPPORTED_CONTAINMENT with nativeDetail empty and make no native call. A Linux containment
   * selection does not make an external-platform policy block acceptable. The fixed native
   * dispatcher includes a Linux-compiled remote W365 route, so native rejection alone is
   * insufficient. Unknown prefixes or identifiers without a colon remain subject to native
   * malformed/unsupported validation; do not reimplement opaque identifier parsing. The pinned
   * Bubblewrap/LXC engine accepts and ignores a supplied ui block (models.rs ui_specified
   * documentation). Java deliberately rejects every present ui object, including {}, with
   * POLICY_VALIDATION and nativeDetail empty before native entry. Structural authoring/ExactRequest
   * may retain the field; invocation cannot pretend it is enforced. MxcDev borrows Mxc and never
   * owns or closes it. Its operations and processes belong to that same client resource tree. The
   * Dev view is thread-safe; exact request values are immutable. It shares the stable loader and
   * operation protocol.
   *
   * @param request Complete exact one-shot request.
   * @param options Separate experimental authorization.
   * @param spawn Explicit pipe or inherited stdio.
   * @return the observed result described above
   * @throws InterruptedException if this waiting observer is interrupted; the operation-specific
   *     cancellation rule still applies
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws MxcException if the native/runtime/capability contract fails; workload nonzero exit
   *     alone is not such a failure
   */
  public MxcProcess spawn(ExactRequest request, JsonOptions options, SpawnOptions spawn)
      throws InterruptedException {
    return awaitOwned(spawnAsync(request, options, spawn));
  }

  /**
   * Spawns exact one-shot JSON, transferring process ownership only after successful publication.
   * Cancellation follows the same operation protocol; an in-flight blocking lifecycle call is not
   * falsely reported preempted. Linux invocation preflight applies even to dryRun: After
   * structural/expected-phase validation and before UI validation or any native execution/dryRun,
   * reject explicit non-Linux containment; sandboxId whose exact substring before the first colon
   * is iso, microvm, wsb, wslc or w365; and any present backend-specific top-level block
   * appContainer, macos_sandbox, processContainer, seatbelt, wslc, hyperlight, microvm,
   * windowsSandbox, isolationSession or w365Agents. Throw UNSUPPORTED_CONTAINMENT with nativeDetail
   * empty and make no native call. A Linux containment selection does not make an external-platform
   * policy block acceptable. The fixed native dispatcher includes a Linux-compiled remote W365
   * route, so native rejection alone is insufficient. Unknown prefixes or identifiers without a
   * colon remain subject to native malformed/unsupported validation; do not reimplement opaque
   * identifier parsing. The pinned Bubblewrap/LXC engine accepts and ignores a supplied ui block
   * (models.rs ui_specified documentation). Java deliberately rejects every present ui object,
   * including {}, with POLICY_VALIDATION and nativeDetail empty before native entry. Structural
   * authoring/ExactRequest may retain the field; invocation cannot pretend it is enforced. MxcDev
   * borrows Mxc and never owns or closes it. Its operations and processes belong to that same
   * client resource tree. The Dev view is thread-safe; exact request values are immutable. It
   * shares the stable loader and operation protocol.
   *
   * @param request Complete exact one-shot request.
   * @param options Separate experimental authorization.
   * @param spawn Explicit pipe or inherited stdio.
   * @return the observed result described above
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws MxcException if the native/runtime/capability contract fails; workload nonzero exit
   *     alone is not such a failure
   */
  public MxcOperation<MxcProcess> spawnAsync(
      ExactRequest request, JsonOptions options, SpawnOptions spawn) {
    return gateway.spawn(
        invocation(request, options, Optional.empty()), Objects.requireNonNull(spawn));
  }

  /**
   * Spawns exact one-shot JSON with an explicit merged-output PTY. The synchronous convenience
   * requests cancellation of still-owned work on interruption. Linux invocation preflight applies
   * even to dryRun: After structural/expected-phase validation and before UI validation or any
   * native execution/dryRun, reject explicit non-Linux containment; sandboxId whose exact substring
   * before the first colon is iso, microvm, wsb, wslc or w365; and any present backend-specific
   * top-level block appContainer, macos_sandbox, processContainer, seatbelt, wslc, hyperlight,
   * microvm, windowsSandbox, isolationSession or w365Agents. Throw UNSUPPORTED_CONTAINMENT with
   * nativeDetail empty and make no native call. A Linux containment selection does not make an
   * external-platform policy block acceptable. The fixed native dispatcher includes a
   * Linux-compiled remote W365 route, so native rejection alone is insufficient. Unknown prefixes
   * or identifiers without a colon remain subject to native malformed/unsupported validation; do
   * not reimplement opaque identifier parsing. The pinned Bubblewrap/LXC engine accepts and ignores
   * a supplied ui block (models.rs ui_specified documentation). Java deliberately rejects every
   * present ui object, including {}, with POLICY_VALIDATION and nativeDetail empty before native
   * entry. Structural authoring/ExactRequest may retain the field; invocation cannot pretend it is
   * enforced. MxcDev borrows Mxc and never owns or closes it. Its operations and processes belong
   * to that same client resource tree. The Dev view is thread-safe; exact request values are
   * immutable. It shares the stable loader and operation protocol.
   *
   * @param request Complete exact one-shot request.
   * @param options Separate experimental authorization.
   * @param size Explicit terminal dimensions.
   * @return the observed result described above
   * @throws InterruptedException if this waiting observer is interrupted; the operation-specific
   *     cancellation rule still applies
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws MxcException if the native/runtime/capability contract fails; workload nonzero exit
   *     alone is not such a failure
   */
  public MxcPtyProcess spawnPty(ExactRequest request, JsonOptions options, PtySize size)
      throws InterruptedException {
    return awaitOwned(spawnPtyAsync(request, options, size));
  }

  /**
   * Spawns exact one-shot JSON with an explicit merged-output PTY. Cancellation follows the same
   * operation protocol; an in-flight blocking lifecycle call is not falsely reported preempted.
   * Linux invocation preflight applies even to dryRun: After structural/expected-phase validation
   * and before UI validation or any native execution/dryRun, reject explicit non-Linux containment;
   * sandboxId whose exact substring before the first colon is iso, microvm, wsb, wslc or w365; and
   * any present backend-specific top-level block appContainer, macos_sandbox, processContainer,
   * seatbelt, wslc, hyperlight, microvm, windowsSandbox, isolationSession or w365Agents. Throw
   * UNSUPPORTED_CONTAINMENT with nativeDetail empty and make no native call. A Linux containment
   * selection does not make an external-platform policy block acceptable. The fixed native
   * dispatcher includes a Linux-compiled remote W365 route, so native rejection alone is
   * insufficient. Unknown prefixes or identifiers without a colon remain subject to native
   * malformed/unsupported validation; do not reimplement opaque identifier parsing. The pinned
   * Bubblewrap/LXC engine accepts and ignores a supplied ui block (models.rs ui_specified
   * documentation). Java deliberately rejects every present ui object, including {}, with
   * POLICY_VALIDATION and nativeDetail empty before native entry. Structural authoring/ExactRequest
   * may retain the field; invocation cannot pretend it is enforced. MxcDev borrows Mxc and never
   * owns or closes it. Its operations and processes belong to that same client resource tree. The
   * Dev view is thread-safe; exact request values are immutable. It shares the stable loader and
   * operation protocol.
   *
   * @param request Complete exact one-shot request.
   * @param options Separate experimental authorization.
   * @param size Explicit terminal dimensions.
   * @return the observed result described above
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws MxcException if the native/runtime/capability contract fails; workload nonzero exit
   *     alone is not such a failure
   */
  public MxcOperation<MxcPtyProcess> spawnPtyAsync(
      ExactRequest request, JsonOptions options, PtySize size) {
    return gateway.spawnPty(
        invocation(request, options, Optional.empty()), Objects.requireNonNull(size));
  }

  /**
   * Validates the exact phase and invokes the corresponding native lifecycle entrypoint.
   * Bubblewrap/LXC return unsupported_phase. Non-Linux/remote Windows execution routes are outside
   * this product scope and fail closed; no CLI or remote provisioning fallback is introduced. An
   * envelope-only call reserves the same bounded client admission slot and uses one platform owner
   * with confined input/result storage, without an IO owner. Cancellation before dispatch skips the
   * native call; after dispatch it cancels observation without killing, preempting or rolling back
   * the handle-free native operation. When the call returns, the owner copies or discards the
   * response, frees every populated result field, and releases admission only after cleanup. Client
   * close tracks that pending cleanup. Interruption of this synchronous facade requests that
   * cancellation and propagates InterruptedException. Linux invocation preflight applies even to
   * dryRun: After structural/expected-phase validation and before UI validation or any native
   * execution/dryRun, reject explicit non-Linux containment; sandboxId whose exact substring before
   * the first colon is iso, microvm, wsb, wslc or w365; and any present backend-specific top-level
   * block appContainer, macos_sandbox, processContainer, seatbelt, wslc, hyperlight, microvm,
   * windowsSandbox, isolationSession or w365Agents. Throw UNSUPPORTED_CONTAINMENT with nativeDetail
   * empty and make no native call. A Linux containment selection does not make an external-platform
   * policy block acceptable. The fixed native dispatcher includes a Linux-compiled remote W365
   * route, so native rejection alone is insufficient. Unknown prefixes or identifiers without a
   * colon remain subject to native malformed/unsupported validation; do not reimplement opaque
   * identifier parsing. The pinned Bubblewrap/LXC engine accepts and ignores a supplied ui block
   * (models.rs ui_specified documentation). Java deliberately rejects every present ui object,
   * including {}, with POLICY_VALIDATION and nativeDetail empty before native entry. Structural
   * authoring/ExactRequest may retain the field; invocation cannot pretend it is enforced. MxcDev
   * borrows Mxc and never owns or closes it. Its operations and processes belong to that same
   * client resource tree. The Dev view is thread-safe; exact request values are immutable. It
   * shares the stable loader and operation protocol.
   *
   * @param request Complete exact lifecycle request.
   * @param expectedPhase Required matching phase in the document.
   * @param dryRun Native validation-only mode; false is invalid for EXEC on this lifecycle
   *     entrypoint.
   * @param options Separate experimental authorization.
   * @return the observed result described above
   * @throws InterruptedException if this waiting observer is interrupted; the operation-specific
   *     cancellation rule still applies
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws MxcException if the native/runtime/capability contract fails; workload nonzero exit
   *     alone is not such a failure
   */
  public LifecycleResponse lifecycleJson(
      ExactRequest request, LifecyclePhase expectedPhase, boolean dryRun, JsonOptions options)
      throws InterruptedException {
    return awaitOwned(lifecycleJsonAsync(request, expectedPhase, dryRun, options));
  }

  /**
   * Validates the exact phase and invokes the corresponding native lifecycle entrypoint.
   * Bubblewrap/LXC return unsupported_phase. Non-Linux/remote Windows execution routes are outside
   * this product scope and fail closed; no CLI or remote provisioning fallback is introduced. An
   * envelope-only call reserves the same bounded client admission slot and uses one platform owner
   * with confined input/result storage, without an IO owner. Cancellation before dispatch skips the
   * native call; after dispatch it cancels observation without killing, preempting or rolling back
   * the handle-free native operation. When the call returns, the owner copies or discards the
   * response, frees every populated result field, and releases admission only after cleanup. Client
   * close tracks that pending cleanup. An accepted cancellation completes the observer with
   * CancellationException while cleanup remains pending until native return. Linux invocation
   * preflight applies even to dryRun: After structural/expected-phase validation and before UI
   * validation or any native execution/dryRun, reject explicit non-Linux containment; sandboxId
   * whose exact substring before the first colon is iso, microvm, wsb, wslc or w365; and any
   * present backend-specific top-level block appContainer, macos_sandbox, processContainer,
   * seatbelt, wslc, hyperlight, microvm, windowsSandbox, isolationSession or w365Agents. Throw
   * UNSUPPORTED_CONTAINMENT with nativeDetail empty and make no native call. A Linux containment
   * selection does not make an external-platform policy block acceptable. The fixed native
   * dispatcher includes a Linux-compiled remote W365 route, so native rejection alone is
   * insufficient. Unknown prefixes or identifiers without a colon remain subject to native
   * malformed/unsupported validation; do not reimplement opaque identifier parsing. The pinned
   * Bubblewrap/LXC engine accepts and ignores a supplied ui block (models.rs ui_specified
   * documentation). Java deliberately rejects every present ui object, including {}, with
   * POLICY_VALIDATION and nativeDetail empty before native entry. Structural authoring/ExactRequest
   * may retain the field; invocation cannot pretend it is enforced. MxcDev borrows Mxc and never
   * owns or closes it. Its operations and processes belong to that same client resource tree. The
   * Dev view is thread-safe; exact request values are immutable. It shares the stable loader and
   * operation protocol.
   *
   * @param request Complete exact lifecycle request.
   * @param expectedPhase Required matching phase in the document.
   * @param dryRun Native validation-only mode; false is invalid for EXEC on this lifecycle
   *     entrypoint.
   * @param options Separate experimental authorization.
   * @return the observed result described above
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws MxcException if the native/runtime/capability contract fails; workload nonzero exit
   *     alone is not such a failure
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
   * Requires phase exec and captures without taking ownership of a persistent container. This
   * pinned Linux-local baseline has no supported phase backend and preserves its unsupported error.
   * The synchronous convenience requests cancellation of still-owned work on interruption. Linux
   * invocation preflight applies even to dryRun: After structural/expected-phase validation and
   * before UI validation or any native execution/dryRun, reject explicit non-Linux containment;
   * sandboxId whose exact substring before the first colon is iso, microvm, wsb, wslc or w365; and
   * any present backend-specific top-level block appContainer, macos_sandbox, processContainer,
   * seatbelt, wslc, hyperlight, microvm, windowsSandbox, isolationSession or w365Agents. Throw
   * UNSUPPORTED_CONTAINMENT with nativeDetail empty and make no native call. A Linux containment
   * selection does not make an external-platform policy block acceptable. The fixed native
   * dispatcher includes a Linux-compiled remote W365 route, so native rejection alone is
   * insufficient. Unknown prefixes or identifiers without a colon remain subject to native
   * malformed/unsupported validation; do not reimplement opaque identifier parsing. The pinned
   * Bubblewrap/LXC engine accepts and ignores a supplied ui block (models.rs ui_specified
   * documentation). Java deliberately rejects every present ui object, including {}, with
   * POLICY_VALIDATION and nativeDetail empty before native entry. Structural authoring/ExactRequest
   * may retain the field; invocation cannot pretend it is enforced. MxcDev borrows Mxc and never
   * owns or closes it. Its operations and processes belong to that same client resource tree. The
   * Dev view is thread-safe; exact request values are immutable. It shares the stable loader and
   * operation protocol.
   *
   * @param request Exact phase exec document identifying an existing container.
   * @param options Separate experimental authorization.
   * @param capture Bounded byte capture and input.
   * @return the observed result described above
   * @throws InterruptedException if this waiting observer is interrupted; the operation-specific
   *     cancellation rule still applies
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws MxcException if the native/runtime/capability contract fails; workload nonzero exit
   *     alone is not such a failure
   */
  public ExecutionResult runInContainer(
      ExactRequest request, JsonOptions options, CaptureOptions capture)
      throws InterruptedException {
    return awaitOwned(runInContainerAsync(request, options, capture));
  }

  /**
   * Requires phase exec and captures without taking ownership of a persistent container. This
   * pinned Linux-local baseline has no supported phase backend and preserves its unsupported error.
   * Cancellation follows the same operation protocol; an in-flight blocking lifecycle call is not
   * falsely reported preempted. Linux invocation preflight applies even to dryRun: After
   * structural/expected-phase validation and before UI validation or any native execution/dryRun,
   * reject explicit non-Linux containment; sandboxId whose exact substring before the first colon
   * is iso, microvm, wsb, wslc or w365; and any present backend-specific top-level block
   * appContainer, macos_sandbox, processContainer, seatbelt, wslc, hyperlight, microvm,
   * windowsSandbox, isolationSession or w365Agents. Throw UNSUPPORTED_CONTAINMENT with nativeDetail
   * empty and make no native call. A Linux containment selection does not make an external-platform
   * policy block acceptable. The fixed native dispatcher includes a Linux-compiled remote W365
   * route, so native rejection alone is insufficient. Unknown prefixes or identifiers without a
   * colon remain subject to native malformed/unsupported validation; do not reimplement opaque
   * identifier parsing. The pinned Bubblewrap/LXC engine accepts and ignores a supplied ui block
   * (models.rs ui_specified documentation). Java deliberately rejects every present ui object,
   * including {}, with POLICY_VALIDATION and nativeDetail empty before native entry. Structural
   * authoring/ExactRequest may retain the field; invocation cannot pretend it is enforced. MxcDev
   * borrows Mxc and never owns or closes it. Its operations and processes belong to that same
   * client resource tree. The Dev view is thread-safe; exact request values are immutable. It
   * shares the stable loader and operation protocol.
   *
   * @param request Exact phase exec document identifying an existing container.
   * @param options Separate experimental authorization.
   * @param capture Bounded byte capture and input.
   * @return the observed result described above
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws MxcException if the native/runtime/capability contract fails; workload nonzero exit
   *     alone is not such a failure
   */
  public MxcOperation<ExecutionResult> runInContainerAsync(
      ExactRequest request, JsonOptions options, CaptureOptions capture) {
    return gateway.runInContainer(
        invocation(request, options, Optional.of("exec")), Objects.requireNonNull(capture));
  }

  /**
   * Requires phase exec and requests live pipes without owning the container. Linux-local backend
   * restrictions remain explicit. The synchronous convenience requests cancellation of still-owned
   * work on interruption. Linux invocation preflight applies even to dryRun: After
   * structural/expected-phase validation and before UI validation or any native execution/dryRun,
   * reject explicit non-Linux containment; sandboxId whose exact substring before the first colon
   * is iso, microvm, wsb, wslc or w365; and any present backend-specific top-level block
   * appContainer, macos_sandbox, processContainer, seatbelt, wslc, hyperlight, microvm,
   * windowsSandbox, isolationSession or w365Agents. Throw UNSUPPORTED_CONTAINMENT with nativeDetail
   * empty and make no native call. A Linux containment selection does not make an external-platform
   * policy block acceptable. The fixed native dispatcher includes a Linux-compiled remote W365
   * route, so native rejection alone is insufficient. Unknown prefixes or identifiers without a
   * colon remain subject to native malformed/unsupported validation; do not reimplement opaque
   * identifier parsing. The pinned Bubblewrap/LXC engine accepts and ignores a supplied ui block
   * (models.rs ui_specified documentation). Java deliberately rejects every present ui object,
   * including {}, with POLICY_VALIDATION and nativeDetail empty before native entry. Structural
   * authoring/ExactRequest may retain the field; invocation cannot pretend it is enforced. MxcDev
   * borrows Mxc and never owns or closes it. Its operations and processes belong to that same
   * client resource tree. The Dev view is thread-safe; exact request values are immutable. It
   * shares the stable loader and operation protocol.
   *
   * @param request Exact phase exec document.
   * @param options Separate experimental authorization.
   * @return the observed result described above
   * @throws InterruptedException if this waiting observer is interrupted; the operation-specific
   *     cancellation rule still applies
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws MxcException if the native/runtime/capability contract fails; workload nonzero exit
   *     alone is not such a failure
   */
  public MxcProcess spawnInContainer(ExactRequest request, JsonOptions options)
      throws InterruptedException {
    return awaitOwned(spawnInContainerAsync(request, options));
  }

  /**
   * Requires phase exec and requests live pipes without owning the container. Linux-local backend
   * restrictions remain explicit. Cancellation follows the same operation protocol; an in-flight
   * blocking lifecycle call is not falsely reported preempted. Linux invocation preflight applies
   * even to dryRun: After structural/expected-phase validation and before UI validation or any
   * native execution/dryRun, reject explicit non-Linux containment; sandboxId whose exact substring
   * before the first colon is iso, microvm, wsb, wslc or w365; and any present backend-specific
   * top-level block appContainer, macos_sandbox, processContainer, seatbelt, wslc, hyperlight,
   * microvm, windowsSandbox, isolationSession or w365Agents. Throw UNSUPPORTED_CONTAINMENT with
   * nativeDetail empty and make no native call. A Linux containment selection does not make an
   * external-platform policy block acceptable. The fixed native dispatcher includes a
   * Linux-compiled remote W365 route, so native rejection alone is insufficient. Unknown prefixes
   * or identifiers without a colon remain subject to native malformed/unsupported validation; do
   * not reimplement opaque identifier parsing. The pinned Bubblewrap/LXC engine accepts and ignores
   * a supplied ui block (models.rs ui_specified documentation). Java deliberately rejects every
   * present ui object, including {}, with POLICY_VALIDATION and nativeDetail empty before native
   * entry. Structural authoring/ExactRequest may retain the field; invocation cannot pretend it is
   * enforced. MxcDev borrows Mxc and never owns or closes it. Its operations and processes belong
   * to that same client resource tree. The Dev view is thread-safe; exact request values are
   * immutable. It shares the stable loader and operation protocol.
   *
   * @param request Exact phase exec document.
   * @param options Separate experimental authorization.
   * @return the observed result described above
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws MxcException if the native/runtime/capability contract fails; workload nonzero exit
   *     alone is not such a failure
   */
  public MxcOperation<MxcProcess> spawnInContainerAsync(ExactRequest request, JsonOptions options) {
    return gateway.spawnInContainer(invocation(request, options, Optional.of("exec")));
  }

  /**
   * Requires phase exec and requests a PTY without owning the persistent container. Linux-local
   * unsupported behavior is retained. The synchronous convenience requests cancellation of
   * still-owned work on interruption. Linux invocation preflight applies even to dryRun: After
   * structural/expected-phase validation and before UI validation or any native execution/dryRun,
   * reject explicit non-Linux containment; sandboxId whose exact substring before the first colon
   * is iso, microvm, wsb, wslc or w365; and any present backend-specific top-level block
   * appContainer, macos_sandbox, processContainer, seatbelt, wslc, hyperlight, microvm,
   * windowsSandbox, isolationSession or w365Agents. Throw UNSUPPORTED_CONTAINMENT with nativeDetail
   * empty and make no native call. A Linux containment selection does not make an external-platform
   * policy block acceptable. The fixed native dispatcher includes a Linux-compiled remote W365
   * route, so native rejection alone is insufficient. Unknown prefixes or identifiers without a
   * colon remain subject to native malformed/unsupported validation; do not reimplement opaque
   * identifier parsing. The pinned Bubblewrap/LXC engine accepts and ignores a supplied ui block
   * (models.rs ui_specified documentation). Java deliberately rejects every present ui object,
   * including {}, with POLICY_VALIDATION and nativeDetail empty before native entry. Structural
   * authoring/ExactRequest may retain the field; invocation cannot pretend it is enforced. MxcDev
   * borrows Mxc and never owns or closes it. Its operations and processes belong to that same
   * client resource tree. The Dev view is thread-safe; exact request values are immutable. It
   * shares the stable loader and operation protocol.
   *
   * @param request Exact phase exec document.
   * @param options Separate experimental authorization.
   * @param size Explicit terminal dimensions.
   * @return the observed result described above
   * @throws InterruptedException if this waiting observer is interrupted; the operation-specific
   *     cancellation rule still applies
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws MxcException if the native/runtime/capability contract fails; workload nonzero exit
   *     alone is not such a failure
   */
  public MxcPtyProcess spawnPtyInContainer(ExactRequest request, JsonOptions options, PtySize size)
      throws InterruptedException {
    return awaitOwned(spawnPtyInContainerAsync(request, options, size));
  }

  /**
   * Requires phase exec and requests a PTY without owning the persistent container. Linux-local
   * unsupported behavior is retained. Cancellation follows the same operation protocol; an
   * in-flight blocking lifecycle call is not falsely reported preempted. Linux invocation preflight
   * applies even to dryRun: After structural/expected-phase validation and before UI validation or
   * any native execution/dryRun, reject explicit non-Linux containment; sandboxId whose exact
   * substring before the first colon is iso, microvm, wsb, wslc or w365; and any present
   * backend-specific top-level block appContainer, macos_sandbox, processContainer, seatbelt, wslc,
   * hyperlight, microvm, windowsSandbox, isolationSession or w365Agents. Throw
   * UNSUPPORTED_CONTAINMENT with nativeDetail empty and make no native call. A Linux containment
   * selection does not make an external-platform policy block acceptable. The fixed native
   * dispatcher includes a Linux-compiled remote W365 route, so native rejection alone is
   * insufficient. Unknown prefixes or identifiers without a colon remain subject to native
   * malformed/unsupported validation; do not reimplement opaque identifier parsing. The pinned
   * Bubblewrap/LXC engine accepts and ignores a supplied ui block (models.rs ui_specified
   * documentation). Java deliberately rejects every present ui object, including {}, with
   * POLICY_VALIDATION and nativeDetail empty before native entry. Structural authoring/ExactRequest
   * may retain the field; invocation cannot pretend it is enforced. MxcDev borrows Mxc and never
   * owns or closes it. Its operations and processes belong to that same client resource tree. The
   * Dev view is thread-safe; exact request values are immutable. It shares the stable loader and
   * operation protocol.
   *
   * @param request Exact phase exec document.
   * @param options Separate experimental authorization.
   * @param size Explicit terminal dimensions.
   * @return the observed result described above
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws MxcException if the native/runtime/capability contract fails; workload nonzero exit
   *     alone is not such a failure
   */
  public MxcOperation<MxcPtyProcess> spawnPtyInContainerAsync(
      ExactRequest request, JsonOptions options, PtySize size) {
    return gateway.spawnPtyInContainer(
        invocation(request, options, Optional.of("exec")), Objects.requireNonNull(size));
  }

  /**
   * Uses exact version 1.1.0-alpha, JsonOptions.defaults() and client-default capture budgets.
   * Experimental permission remains false unless the explicit exact overload is used. Linux
   * invocation preflight applies even to dryRun: After structural/expected-phase validation and
   * before UI validation or any native execution/dryRun, reject explicit non-Linux containment;
   * sandboxId whose exact substring before the first colon is iso, microvm, wsb, wslc or w365; and
   * any present backend-specific top-level block appContainer, macos_sandbox, processContainer,
   * seatbelt, wslc, hyperlight, microvm, windowsSandbox, isolationSession or w365Agents. Throw
   * UNSUPPORTED_CONTAINMENT with nativeDetail empty and make no native call. A Linux containment
   * selection does not make an external-platform policy block acceptable. The fixed native
   * dispatcher includes a Linux-compiled remote W365 route, so native rejection alone is
   * insufficient. Unknown prefixes or identifiers without a colon remain subject to native
   * malformed/unsupported validation; do not reimplement opaque identifier parsing. The pinned
   * Bubblewrap/LXC engine accepts and ignores a supplied ui block (models.rs ui_specified
   * documentation). Java deliberately rejects every present ui object, including {}, with
   * POLICY_VALIDATION and nativeDetail empty before native entry. Structural authoring/ExactRequest
   * may retain the field; invocation cannot pretend it is enforced. MxcDev borrows Mxc and never
   * owns or closes it. Its operations and processes belong to that same client resource tree. The
   * Dev view is thread-safe; exact request values are immutable. It shares the stable loader and
   * operation protocol.
   *
   * @param request Typed common Dev request.
   * @return the observed result described above
   * @throws InterruptedException if this waiting observer is interrupted; the operation-specific
   *     cancellation rule still applies
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws MxcException if the native/runtime/capability contract fails; workload nonzero exit
   *     alone is not such a failure
   */
  public ExecutionResult run(DevContainerRequest request) throws InterruptedException {
    return awaitOwned(runAsync(request));
  }

  /**
   * Uses exact version 1.1.0-alpha, JsonOptions.defaults() and client-default capture budgets.
   * Experimental permission remains false unless the explicit exact overload is used. Linux
   * invocation preflight applies even to dryRun: After structural/expected-phase validation and
   * before UI validation or any native execution/dryRun, reject explicit non-Linux containment;
   * sandboxId whose exact substring before the first colon is iso, microvm, wsb, wslc or w365; and
   * any present backend-specific top-level block appContainer, macos_sandbox, processContainer,
   * seatbelt, wslc, hyperlight, microvm, windowsSandbox, isolationSession or w365Agents. Throw
   * UNSUPPORTED_CONTAINMENT with nativeDetail empty and make no native call. A Linux containment
   * selection does not make an external-platform policy block acceptable. The fixed native
   * dispatcher includes a Linux-compiled remote W365 route, so native rejection alone is
   * insufficient. Unknown prefixes or identifiers without a colon remain subject to native
   * malformed/unsupported validation; do not reimplement opaque identifier parsing. The pinned
   * Bubblewrap/LXC engine accepts and ignores a supplied ui block (models.rs ui_specified
   * documentation). Java deliberately rejects every present ui object, including {}, with
   * POLICY_VALIDATION and nativeDetail empty before native entry. Structural authoring/ExactRequest
   * may retain the field; invocation cannot pretend it is enforced. MxcDev borrows Mxc and never
   * owns or closes it. Its operations and processes belong to that same client resource tree. The
   * Dev view is thread-safe; exact request values are immutable. It shares the stable loader and
   * operation protocol.
   *
   * @param request Typed common Dev request.
   * @return the observed result described above
   * @throws NullPointerException if a non-null argument or collection element is null
   * @throws MxcException if the native/runtime/capability contract fails; workload nonzero exit
   *     alone is not such a failure
   */
  public MxcOperation<ExecutionResult> runAsync(DevContainerRequest request) {
    return runAsync(
        Objects.requireNonNull(request).toExactRequest(),
        JsonOptions.defaults(),
        defaultCapture);
  }

  private final io.github.izuloom.korda.mxc.internal.spi.DevGateway gateway;

  private final CaptureOptions defaultCapture;

  MxcDev(io.github.izuloom.korda.mxc.internal.spi.DevGateway gateway, CaptureOptions defaultCapture) {
    this.gateway = Objects.requireNonNull(gateway);
    this.defaultCapture = Objects.requireNonNull(defaultCapture);
  }

  private static <T> T awaitOwned(MxcOperation<T> operation) throws InterruptedException {
    try {
      return operation.await();
    } catch (InterruptedException failure) {
      operation.cancel();
      throw failure;
    }
  }

  private io.github.izuloom.korda.mxc.internal.spi.ExactInvocation invocation(
      ExactRequest request, JsonOptions options, Optional<String> phase) {
    Objects.requireNonNull(request);
    Objects.requireNonNull(options);
    io.github.izuloom.korda.mxc.dev.internal.Preflight.check(request, phase);
    return new io.github.izuloom.korda.mxc.internal.spi.ExactInvocation(
        request.json(), options.experimental());
  }
}
