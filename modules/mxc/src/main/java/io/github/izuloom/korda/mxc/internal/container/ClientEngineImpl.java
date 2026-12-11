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
        return captured(launch(request, StdioMode.PIPE, NativeLaunch.Route.PIPE, Optional.empty()), capture);
    }
    @Override public MxcOperation<MxcProcess> spawn(ExactInvocation request, SpawnOptions spawn) {
        StdioMode stdio = Objects.requireNonNull(spawn).stdio();
        NativeLaunch.Route route = stdio == StdioMode.INHERIT ? NativeLaunch.Route.INHERIT : NativeLaunch.Route.PIPE;
        return spawned(launch(request, stdio, route, Optional.empty()));
    }
    @Override public MxcOperation<MxcPtyProcess> spawnPty(ExactInvocation request, PtySize size) {
        return terminal(launch(request, StdioMode.PIPE, NativeLaunch.Route.PTY, Optional.of(size)));
    }
    @Override public MxcOperation<ExecutionResult> runInContainer(ExactInvocation request, CaptureOptions capture) {
        return captured(launch(request, StdioMode.PIPE, NativeLaunch.Route.CONTAINER_CAPTURE, Optional.empty()), capture);
    }
    @Override public MxcOperation<MxcProcess> spawnInContainer(ExactInvocation request) {
        return spawned(launch(request, StdioMode.PIPE, NativeLaunch.Route.CONTAINER_PIPE, Optional.empty()));
    }
    @Override public MxcOperation<MxcPtyProcess> spawnPtyInContainer(ExactInvocation request, PtySize size) {
        return terminal(launch(request, StdioMode.PIPE, NativeLaunch.Route.CONTAINER_PTY, Optional.of(size)));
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

    private MxcOperation<ExecutionResult> captured(NativeLaunch launch, CaptureOptions capture) {
        ProcessOwner<MxcProcess> owner = new ProcessOwner<>(lifetime, options, launch);
        MxcOperation<ExecutionResult> operation = owner.captureBeforeStart(Objects.requireNonNull(capture));
        owner.startOwner();
        return operation;
    }
    private MxcOperation<MxcProcess> spawned(NativeLaunch launch) {
        ProcessOwner<MxcProcess> owner = new ProcessOwner<>(lifetime, options, launch);
        owner.startOwner();
        return owner.startOperation();
    }
    private MxcOperation<MxcPtyProcess> terminal(NativeLaunch launch) {
        PtyProcess owner = new PtyProcess(lifetime, options, launch);
        owner.startOwner();
        return owner.startOperation();
    }
    private NativeLaunch launch(ExactInvocation request, StdioMode stdio, NativeLaunch.Route route, Optional<PtySize> size) {
        JsonValue.ObjectValue parsed = requestObject(request);
        ExecutionPreflight.check(parsed, stdio);
        return new NativeLaunch(request.json(), request.experimental(), route, size, pollingTimeoutNanos(parsed, route));
    }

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

    private JsonValue.ObjectValue requestObject(ExactInvocation request) {
        checkOpen();
        JsonValue parsed = JsonSupport.parseRequest(Objects.requireNonNull(request).json());
        if (!(parsed instanceof JsonValue.ObjectValue object)) throw new IllegalArgumentException("An MXC request must be an object");
        return object;
    }
}
