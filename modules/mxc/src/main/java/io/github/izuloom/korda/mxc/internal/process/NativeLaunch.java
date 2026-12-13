package io.github.izuloom.korda.mxc.internal.process;

import io.github.izuloom.korda.mxc.PtySize;
import io.github.izuloom.korda.mxc.internal.errors.NativeErrorReader;
import io.github.izuloom.korda.mxc.internal.errors.NativeStrings;
import io.github.izuloom.korda.mxc.internal.errors.NativeCleanup;
import io.github.izuloom.korda.mxc.internal.ffi.generated.NativeGateway;
import io.github.izuloom.korda.mxc.internal.lifetime.OwnedSandbox;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Objects;
import java.util.Optional;

/** Exact C ABI route selection without command rewriting or fallback. */
public record NativeLaunch(String json, boolean experimental, Route route, Optional<PtySize> size,
                           long pollingTimeoutNanos) {
    /** Identifies the native launch entry point and the stdio ownership route. */
    public enum Route {
        /** Launches a new sandbox with piped standard streams. */
        PIPE,
        /** Launches a new sandbox inheriting the parent's standard streams. */
        INHERIT,
        /** Launches a new sandbox attached to a pseudoterminal. */
        PTY,
        /** Starts a process with pipes in an existing native container. */
        CONTAINER_PIPE,
        /** Starts a process with captured output in an existing native container. */
        CONTAINER_CAPTURE,
        /** Starts a process with a pseudoterminal in an existing native container. */
        CONTAINER_PTY
    }
    /** Validates required launch inputs before dispatch. */
    public NativeLaunch {
        Objects.requireNonNull(json);
        Objects.requireNonNull(route);
        Objects.requireNonNull(size);
    }

    /**
     * Invokes the selected native entry point and transfers a successful sandbox handle to the current
     * owner.
     */
    public OwnedSandbox invoke(Arena arena) {
        MemorySegment request = NativeStrings.input(arena, json);
        MemorySegment out = arena.allocate(ValueLayout.ADDRESS).fill((byte) 0);
        MemorySegment error = NativeErrorReader.allocate(arena);
        OwnedSandbox[] acquired = new OwnedSandbox[1];
        try {
            return NativeCleanup.withRelease(error, () -> {
            int enabled = experimental ? 1 : 0;
            int status = switch (route) {
                case PIPE -> NativeGateway.mxc_spawn_json(request, enabled, out, error);
                case INHERIT -> NativeGateway.mxc_spawn_extended_json(request, enabled, 1, out, error);
                case PTY -> NativeGateway.mxc_spawn_pty_json(request, enabled,
                        (short) size.orElseThrow().rows(), (short) size.orElseThrow().columns(), out, error);
                case CONTAINER_PIPE -> NativeGateway.mxc_exec_state_aware_json(request, enabled, out, error);
                case CONTAINER_CAPTURE -> NativeGateway.mxc_exec_state_aware_capture_json(request, enabled, out, error);
                case CONTAINER_PTY -> NativeGateway.mxc_state_aware_exec_pty(request, enabled,
                        (short) size.orElseThrow().rows(), (short) size.orElseThrow().columns(), out, error);
            };
            if (status != 0) throw NativeErrorReader.exception(status, error);
            MemorySegment handle = out.get(ValueLayout.ADDRESS, 0);
            if (handle.address() == 0) throw NativeStrings.protocol("Native spawn succeeded without a handle");
            acquired[0] = new OwnedSandbox(handle);
            return acquired[0];
            }, NativeGateway::mxc_error_detail_free);
        } catch (Throwable failure) {
            try {
                if (acquired[0] != null) acquired[0].close();
                else {
                    MemorySegment handle = out.get(ValueLayout.ADDRESS, 0);
                    if (handle.address() != 0) NativeCleanup.release(handle, NativeGateway::mxc_sandbox_free);
                }
            } catch (Throwable cleanup) { throw NativeCleanup.combine(failure, cleanup); }
            throw failure;
        }
    }
    /** Reports whether this route connects standard IO through a PTY. */
    public boolean pty() { return route == Route.PTY || route == Route.CONTAINER_PTY; }
    /** Reports whether this route leaves standard IO inherited from the parent. */
    public boolean inherited() { return route == Route.INHERIT; }
}
