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

/** Same-module implementation shared by the Stable and explicitly selected Dev facades. */
public final class ClientEngineImpl implements ClientEngine {
    private final ClientOptions options;
    private final RuntimeInfo runtime;
    private final ClientLifetime lifetime;
    private final PlatformQueries platform;
    private final TelemetryAdapter telemetry;

    private ClientEngineImpl(ClientOptions options) {
        this.options = Objects.requireNonNull(options);
        runtime = NativeLibrary.initialize(options.runtimeDirectory());
        lifetime = new ClientLifetime(options.maxActiveProcesses());
        platform = new PlatformQueries(lifetime);
        telemetry = new TelemetryAdapter(lifetime);
    }
    public static ClientEngine open(ClientOptions options) { return new ClientEngineImpl(options); }
    @Override public RuntimeInfo runtimeInfo() { return runtime; }
    @Override public void checkOpen() { lifetime.checkOpen(); }
    @Override public PlatformSupport platformSupport() { return platform.platformSupport(); }
    @Override public List<AvailableBackend> availableBackends() { return platform.availableBackends(); }
    @Override public TelemetryAccess telemetry() { checkOpen(); return telemetry; }
    @Override public CaptureOptions defaultCaptureOptions() { return CaptureOptions.defaults().withDrainTimeout(options.drainTimeout()); }
    @Override public CompletionStage<CleanupReport> closeAsync() { return lifetime.closeAsync(); }
    @Override public void close() { CloseSupport.await(closeAsync(), options.closeTimeout()); }

    @Override public MxcOperation<ExecutionResult> run(ContainerRequest request, CaptureOptions capture) {
        return run(new ExactInvocation(Objects.requireNonNull(request).toJson(), false), capture);
    }
    @Override public MxcOperation<MxcProcess> spawn(ContainerRequest request, SpawnOptions spawn) {
        return spawn(new ExactInvocation(Objects.requireNonNull(request).toJson(), false), spawn);
    }
    @Override public MxcOperation<MxcPtyProcess> spawnPty(ContainerRequest request, PtySize size) {
        return spawnPty(new ExactInvocation(Objects.requireNonNull(request).toJson(), false), size);
    }

    @Override public MxcOperation<ExecutionResult> run(ExactInvocation request, CaptureOptions capture) {
        preflight(request, StdioMode.PIPE);
        return captured(request, capture, NativeLaunch.Route.PIPE);
    }
    @Override public MxcOperation<MxcProcess> spawn(ExactInvocation request, SpawnOptions spawn) {
        Objects.requireNonNull(spawn);
        preflight(request, spawn.stdio());
        return spawned(request, spawn.stdio() == StdioMode.INHERIT ? NativeLaunch.Route.INHERIT : NativeLaunch.Route.PIPE);
    }
    @Override public MxcOperation<MxcPtyProcess> spawnPty(ExactInvocation request, PtySize size) {
        preflight(request, StdioMode.PIPE);
        return terminal(request, size, NativeLaunch.Route.PTY);
    }
    @Override public MxcOperation<ExecutionResult> runInContainer(ExactInvocation request, CaptureOptions capture) {
        preflight(request, StdioMode.PIPE);
        return captured(request, capture, NativeLaunch.Route.CONTAINER_CAPTURE);
    }
    @Override public MxcOperation<MxcProcess> spawnInContainer(ExactInvocation request) {
        preflight(request, StdioMode.PIPE);
        return spawned(request, NativeLaunch.Route.CONTAINER_PIPE);
    }
    @Override public MxcOperation<MxcPtyProcess> spawnPtyInContainer(ExactInvocation request, PtySize size) {
        preflight(request, StdioMode.PIPE);
        return terminal(request, size, NativeLaunch.Route.CONTAINER_PTY);
    }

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

    private MxcOperation<ExecutionResult> captured(ExactInvocation request, CaptureOptions capture, NativeLaunch.Route route) {
        ProcessOwner<MxcProcess> owner = new ProcessOwner<>(lifetime, options,
                new NativeLaunch(request.json(), request.experimental(), route, Optional.empty()));
        MxcOperation<ExecutionResult> operation = owner.captureBeforeStart(Objects.requireNonNull(capture));
        owner.startOwner();
        return operation;
    }
    private MxcOperation<MxcProcess> spawned(ExactInvocation request, NativeLaunch.Route route) {
        ProcessOwner<MxcProcess> owner = new ProcessOwner<>(lifetime, options,
                new NativeLaunch(request.json(), request.experimental(), route, Optional.empty()));
        owner.startOwner();
        return owner.startOperation();
    }
    private MxcOperation<MxcPtyProcess> terminal(ExactInvocation request, PtySize size, NativeLaunch.Route route) {
        PtyProcess owner = new PtyProcess(lifetime, options,
                new NativeLaunch(request.json(), request.experimental(), route, Optional.of(Objects.requireNonNull(size))));
        owner.startOwner();
        return owner.startOperation();
    }
    private void preflight(ExactInvocation request, StdioMode stdio) { ExecutionPreflight.check(requestObject(request), stdio); }
    private JsonValue.ObjectValue requestObject(ExactInvocation request) {
        checkOpen();
        JsonValue parsed = JsonSupport.parseRequest(Objects.requireNonNull(request).json());
        if (!(parsed instanceof JsonValue.ObjectValue object)) throw new IllegalArgumentException("An MXC request must be an object");
        return object;
    }
}
