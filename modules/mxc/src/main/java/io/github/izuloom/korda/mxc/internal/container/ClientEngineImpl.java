package io.github.izuloom.korda.mxc.internal.container;

import io.github.izuloom.korda.mxc.AvailableBackend;
import io.github.izuloom.korda.mxc.CaptureOptions;
import io.github.izuloom.korda.mxc.CleanupReport;
import io.github.izuloom.korda.mxc.ClientOptions;
import io.github.izuloom.korda.mxc.ExecutionResult;
import io.github.izuloom.korda.mxc.MxcOperation;
import io.github.izuloom.korda.mxc.MxcProcess;
import io.github.izuloom.korda.mxc.MxcPtyProcess;
import io.github.izuloom.korda.mxc.PlatformSupport;
import io.github.izuloom.korda.mxc.PtySize;
import io.github.izuloom.korda.mxc.RuntimeInfo;
import io.github.izuloom.korda.mxc.SpawnOptions;
import io.github.izuloom.korda.mxc.StdioMode;
import io.github.izuloom.korda.mxc.config.ContainerRequest;
import io.github.izuloom.korda.mxc.config.JsonValue;
import io.github.izuloom.korda.mxc.internal.async.HandlelessCall;
import io.github.izuloom.korda.mxc.internal.diagnostics.TelemetryAdapter;
import io.github.izuloom.korda.mxc.internal.errors.NativeErrorReader;
import io.github.izuloom.korda.mxc.internal.errors.NativeStrings;
import io.github.izuloom.korda.mxc.internal.errors.NativeCleanup;
import io.github.izuloom.korda.mxc.internal.ffi.generated.NativeGateway;
import io.github.izuloom.korda.mxc.internal.json.JsonSupport;
import io.github.izuloom.korda.mxc.internal.lifetime.ClientLifetime;
import io.github.izuloom.korda.mxc.internal.lifetime.CloseSupport;
import io.github.izuloom.korda.mxc.internal.loading.NativeLibrary;
import io.github.izuloom.korda.mxc.internal.loading.RuntimeTarget;
import io.github.izuloom.korda.mxc.internal.platform.JsonFields;
import io.github.izuloom.korda.mxc.internal.platform.PlatformQueries;
import io.github.izuloom.korda.mxc.internal.policy.ExecutionPreflight;
import io.github.izuloom.korda.mxc.internal.process.NativeLaunch;
import io.github.izuloom.korda.mxc.internal.process.ProcessOwner;
import io.github.izuloom.korda.mxc.internal.pty.PtyProcess;
import io.github.izuloom.korda.mxc.internal.spi.ClientEngine;
import io.github.izuloom.korda.mxc.internal.spi.ExactInvocation;
import io.github.izuloom.korda.mxc.internal.spi.TelemetryAccess;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;

/** Same-module implementation shared by the Stable and explicitly selected Dev facades. */
public final class ClientEngineImpl implements ClientEngine {
    private final ClientOptions options;
    private final RuntimeInfo runtime;
    private final ClientLifetime lifetime;
    private final PlatformQueries platform;
    private final TelemetryAdapter telemetry;

    /** Initializes the native runtime and client services from the requested options. */
    private ClientEngineImpl(ClientOptions options) {
        this.options = Objects.requireNonNull(options);
        runtime = NativeLibrary.initialize(options.runtimeDirectory());
        lifetime = new ClientLifetime(options.maxActiveProcesses());
        platform = new PlatformQueries(lifetime);
        telemetry = new TelemetryAdapter(lifetime);
    }
    /** Opens a client engine configured with the supplied options. */
    public static ClientEngine open(ClientOptions options) { return new ClientEngineImpl(options); }
    /** Returns the initialized runtime identity. */
    @Override public RuntimeInfo runtimeInfo() { return runtime; }
    /** Requires the client's lifetime to remain open. */
    @Override public void checkOpen() { lifetime.checkOpen(); }
    /** Queries platform support through the client's query lease. */
    @Override public PlatformSupport platformSupport() { return platform.platformSupport(); }
    /** Discovers native backends through the client's query lease. */
    @Override public List<AvailableBackend> availableBackends() { return platform.availableBackends(); }
    /** Returns the client's telemetry adapter after checking that the client remains open. */
    @Override public TelemetryAccess telemetry() { checkOpen(); return telemetry; }
    /** Applies the client's drain timeout to the default output capture configuration. */
    @Override public CaptureOptions defaultCaptureOptions() { return CaptureOptions.defaults().withDrainTimeout(options.drainTimeout()); }
    /** Requests shutdown of the client and its registered owners. */
    @Override public CompletionStage<CleanupReport> closeAsync() { return lifetime.closeAsync(); }
    /** Requests shutdown and waits up to the configured close timeout. */
    @Override public void close() { CloseSupport.await(closeAsync(), options.closeTimeout()); }

    /** Encodes a stable typed request and observes its captured execution. */
    @Override public MxcOperation<ExecutionResult> run(ContainerRequest request, CaptureOptions capture) {
        return run(new ExactInvocation(Objects.requireNonNull(request).toJson(), false), capture);
    }
    /** Encodes a stable typed request and observes the transferred process owner. */
    @Override public MxcOperation<MxcProcess> spawn(ContainerRequest request, SpawnOptions spawn) {
        return spawn(new ExactInvocation(Objects.requireNonNull(request).toJson(), false), spawn);
    }
    /** Encodes a stable typed request and observes the transferred PTY owner. */
    @Override public MxcOperation<MxcPtyProcess> spawnPty(ContainerRequest request, PtySize size) {
        return spawnPty(new ExactInvocation(Objects.requireNonNull(request).toJson(), false), size);
    }

    /** Starts an exact request with piped IO reserved for capture. */
    @Override public MxcOperation<ExecutionResult> run(ExactInvocation request, CaptureOptions capture) {
        return captured(launch(request, StdioMode.PIPE, NativeLaunch.Route.PIPE, Optional.empty()), capture);
    }
    /** Selects the pipe or inherited stdio entry point and observes the started process. */
    @Override public MxcOperation<MxcProcess> spawn(ExactInvocation request, SpawnOptions spawn) {
        StdioMode stdio = Objects.requireNonNull(spawn).stdio();
        NativeLaunch.Route route = stdio == StdioMode.INHERIT ? NativeLaunch.Route.INHERIT : NativeLaunch.Route.PIPE;
        return spawned(launch(request, stdio, route, Optional.empty()));
    }
    /** Selects the PTY entry point with the supplied initial dimensions. */
    @Override public MxcOperation<MxcPtyProcess> spawnPty(ExactInvocation request, PtySize size) {
        return terminal(launch(request, StdioMode.PIPE, NativeLaunch.Route.PTY, Optional.of(size)));
    }
    /** Starts an exact request in an existing container using the bounded capture route. */
    @Override public MxcOperation<ExecutionResult> runInContainer(ExactInvocation request, CaptureOptions capture) {
        return captured(launch(request, StdioMode.PIPE, NativeLaunch.Route.CONTAINER_CAPTURE, Optional.empty()), capture);
    }
    /** Starts an exact request in an existing container with piped stdio. */
    @Override public MxcOperation<MxcProcess> spawnInContainer(ExactInvocation request) {
        return spawned(launch(request, StdioMode.PIPE, NativeLaunch.Route.CONTAINER_PIPE, Optional.empty()));
    }
    /** Starts an exact request in an existing container with a PTY at the supplied size. */
    @Override public MxcOperation<MxcPtyProcess> spawnPtyInContainer(ExactInvocation request, PtySize size) {
        return terminal(launch(request, StdioMode.PIPE, NativeLaunch.Route.CONTAINER_PTY, Optional.of(size)));
    }

    /** Checks the requested lifecycle phase and dispatches an isolated native execution or dry run. */
    @Override public MxcOperation<JsonValue.ObjectValue> lifecycle(ExactInvocation request, String expectedPhase, boolean dryRun) {
        Objects.requireNonNull(expectedPhase);
        JsonValue.ObjectValue parsed = requestObject(request);
        if (!expectedPhase.equals(JsonFields.string(parsed.values().get("phase"))))
            throw new IllegalArgumentException("The request phase does not match the selected lifecycle entrypoint");
        ExecutionPreflight.check(parsed, StdioMode.PIPE);
        HandlelessCall<JsonValue.ObjectValue> call = new HandlelessCall<>(lifetime, arena -> {
            MemorySegment input = NativeStrings.input(arena, request.json());
            MemorySegment result = arena.allocate(NativeGateway.layout("MxcStateAwareResult")).fill((byte) 0);
            return NativeCleanup.withRelease(result, () -> {
                int status = NativeGateway.mxc_run_state_aware_json(input, dryRun ? 1 : 0, request.experimental() ? 1 : 0, result);
                int embedded = result.get(ValueLayout.JAVA_INT, NativeGateway.offset("MxcStateAwareResult", "status"));
                MemorySegment detail = result.asSlice(NativeGateway.offset("MxcStateAwareResult", "error"),
                        NativeGateway.layout("MxcErrorDetail").byteSize());
                if (status != embedded) throw NativeStrings.protocol("Native lifecycle statuses disagree");
                if (status != 0) throw NativeErrorReader.exception(status, detail);
                MemorySegment response = result.get(ValueLayout.ADDRESS, NativeGateway.offset("MxcStateAwareResult", "response_json_utf8"));
                JsonValue decoded = PlatformQueries.parse(NativeStrings.copy(response, NativeStrings.MAX_RESULT_BYTES));
                if (!(decoded instanceof JsonValue.ObjectValue object)) throw NativeStrings.protocol("Native lifecycle response must be an object");
                return object;
            }, NativeGateway::mxc_state_aware_result_free);
        });
        call.start();
        return call.operation();
    }

    /**
     * Registers capture before admitting the process owner so it has exclusive ownership of its streams.
     */
    private MxcOperation<ExecutionResult> captured(NativeLaunch launch, CaptureOptions capture) {
        ProcessOwner<MxcProcess> owner = new ProcessOwner<>(lifetime, options, launch);
        MxcOperation<ExecutionResult> operation = owner.captureBeforeStart(Objects.requireNonNull(capture));
        owner.startOwner();
        return operation;
    }
    /** Starts the control owner and returns the operation that transfers the process after startup. */
    private MxcOperation<MxcProcess> spawned(NativeLaunch launch) {
        ProcessOwner<MxcProcess> owner = new ProcessOwner<>(lifetime, options, launch);
        owner.startOwner();
        return owner.startOperation();
    }
    /**
     * Starts the PTY control owner and returns the operation that transfers the terminal after startup.
     */
    private MxcOperation<MxcPtyProcess> terminal(NativeLaunch launch) {
        PtyProcess owner = new PtyProcess(lifetime, options, launch);
        owner.startOwner();
        return owner.startOperation();
    }
    /** Validates the request for the selected stdio mode and constructs its native launch. */
    private NativeLaunch launch(ExactInvocation request, StdioMode stdio, NativeLaunch.Route route, Optional<PtySize> size) {
        JsonValue.ObjectValue parsed = requestObject(request);
        ExecutionPreflight.check(parsed, stdio);
        return new NativeLaunch(request.json(), request.experimental(), route, size, pollingTimeoutNanos(parsed, route));
    }

    /**
     * Derives the SDK enforced polling deadline for eligible Windows requests, or zero when native timing
     * applies.
     */
    private static long pollingTimeoutNanos(JsonValue.ObjectValue request, NativeLaunch.Route route) {
        if (!RuntimeTarget.isWindows() || (route != NativeLaunch.Route.PIPE && route != NativeLaunch.Route.INHERIT)) return 0;
        JsonValue containment = request.values().get("containment");
        if (containment instanceof JsonValue.StringValue backend
                && !backend.value().equals("process") && !backend.value().equals("processcontainer")) return 0;
        if (!(request.values().get("process") instanceof JsonValue.ObjectValue process)
                || !(process.values().get("timeout") instanceof JsonValue.NumberValue timeout)) return 0;
        // Windows ProcessContainer applies this budget in blocking wait only.
        long millis = timeout.value().longValueExact();
        return millis == 0xffff_ffffL ? 0 : TimeUnit.MILLISECONDS.toNanos(millis);
    }

    /** Requires an open client and validates that exact request text encodes a JSON object. */
    private JsonValue.ObjectValue requestObject(ExactInvocation request) {
        checkOpen();
        JsonValue parsed = JsonSupport.parseRequest(Objects.requireNonNull(request).json());
        if (!(parsed instanceof JsonValue.ObjectValue object)) throw new IllegalArgumentException("An MXC request must be an object");
        return object;
    }
}
