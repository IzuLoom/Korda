package io.github.izuloom.korda.mxc.internal.ffi.generated;

import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import io.github.izuloom.korda.mxc.internal.loading.NativeLibrary;

/** Narrow internal access to the package-private generated ABI. */
public final class NativeGateway {
    /** Prevents construction of the static native ABI gateway. */
    private NativeGateway() {}

    static {
        NativeLibrary.lookup();
    }

    /**
     * Executes a JSON request synchronously and writes the native run result to caller allocated storage.
     */
    public static int mxc_run_json(MemorySegment request_json_utf8, int experimental, MemorySegment out) {
        return MxcAbi.mxc_run_json(request_json_utf8, experimental, out);
    }

    /**
     * Releases the native allocations held by a run result without releasing its caller owned structure.
     */
    public static void mxc_run_result_free(MemorySegment r) {
        MxcAbi.mxc_run_result_free(r);
    }

    /** Frees a string previously transferred from the native ABI. */
    public static void mxc_string_free(MemorySegment s) {
        MxcAbi.mxc_string_free(s);
    }

    /** Returns an allocated JSON list of available backends for the caller to free. */
    public static MemorySegment mxc_available_backends_json() {
        return MxcAbi.mxc_available_backends_json();
    }

    /** Returns allocated native platform support JSON for the caller to free. */
    public static MemorySegment mxc_platform_support_json() {
        return MxcAbi.mxc_platform_support_json();
    }

    /** Probes a request on Windows, returning allocated JSON on success or a null pointer on failure. */
    public static MemorySegment mxc_probe_request_json(MemorySegment requestJson) {
        return MxcAbi.mxc_probe_request_json(requestJson);
    }

    /**
     * Probes a Windows request and fills caller supplied JSON or detailed error output according to the
     * status.
     */
    public static int mxc_probe_request_json_with_error(MemorySegment requestJson, MemorySegment output, MemorySegment error) {
        return MxcAbi.mxc_probe_request_json_with_error(requestJson, output, error);
    }

    /**
     * Registers a runtime directory for a native backend and fills the caller's error structure on
     * failure.
     */
    public static int mxc_register_runtime_directory(MemorySegment backend_utf8, MemorySegment directory_utf8, MemorySegment out_error) {
        return MxcAbi.mxc_register_runtime_directory(backend_utf8, directory_utf8, out_error);
    }

    /** Returns the borrowed native runtime version string. */
    public static MemorySegment mxc_version() {
        return MxcAbi.mxc_version();
    }

    /** Writes the native telemetry consent string through the output pointer and returns its status. */
    public static int mxc_telemetry_get_consent(MemorySegment out_utf8) {
        return MxcAbi.mxc_telemetry_get_consent(out_utf8);
    }

    /** Calls the native consent flow with a presenter, opaque context and optional locale. */
    public static int mxc_telemetry_request_consent(MemorySegment locale_utf8, MemorySegment presenter, MemorySegment context, MemorySegment out_utf8) {
        return MxcAbi.mxc_telemetry_request_consent(locale_utf8, presenter, context, out_utf8);
    }

    /** Requests withdrawal and writes the resulting native consent action through the output pointer. */
    public static int mxc_telemetry_withdraw_consent(MemorySegment out_utf8) {
        return MxcAbi.mxc_telemetry_withdraw_consent(out_utf8);
    }

    /** Writes native JSON describing the current consent state and availability. */
    public static int mxc_telemetry_get_consent_status(MemorySegment out_utf8) {
        return MxcAbi.mxc_telemetry_get_consent_status(out_utf8);
    }

    /** Writes the native consent prompt requirement as an integer flag. */
    public static int mxc_telemetry_needs_consent_prompt(MemorySegment out_needs_prompt) {
        return MxcAbi.mxc_telemetry_needs_consent_prompt(out_needs_prompt);
    }

    /** Writes the current native telemetry policy string through the output pointer. */
    public static int mxc_telemetry_get_policy(MemorySegment out_utf8) {
        return MxcAbi.mxc_telemetry_get_policy(out_utf8);
    }

    /** Releases native strings owned by a caller allocated error structure. */
    public static void mxc_error_detail_free(MemorySegment detail) {
        MxcAbi.mxc_error_detail_free(detail);
    }

    /** Starts a JSON request with an initial PTY size and returns a handle or detailed error. */
    public static int mxc_spawn_pty_json(MemorySegment request_json_utf8, int experimental, short rows, short cols, MemorySegment out_handle, MemorySegment out_error) {
        return MxcAbi.mxc_spawn_pty_json(request_json_utf8, experimental, rows, cols, out_handle, out_error);
    }

    /** Requests a terminal resize for the supplied native sandbox and returns its status. */
    public static int mxc_sandbox_pty_resize(MemorySegment handle, short rows, short cols) {
        return MxcAbi.mxc_sandbox_pty_resize(handle, rows, cols);
    }

    /** Starts a JSON request with piped stdio and returns a handle or detailed error. */
    public static int mxc_spawn_json(MemorySegment request_json_utf8, int experimental, MemorySegment out_handle, MemorySegment out_error) {
        return MxcAbi.mxc_spawn_json(request_json_utf8, experimental, out_handle, out_error);
    }

    /**
     * Starts a JSON request using the ABI's explicit stdio selector and returns a handle or detailed
     * error.
     */
    public static int mxc_spawn_extended_json(MemorySegment request_json_utf8, int experimental, int stdio, MemorySegment out_handle, MemorySegment out_error) {
        return MxcAbi.mxc_spawn_extended_json(request_json_utf8, experimental, stdio, out_handle, out_error);
    }

    /** Transfers the opaque stdin stream from a native sandbox to the caller. */
    public static MemorySegment mxc_sandbox_take_stdin(MemorySegment handle) {
        return MxcAbi.mxc_sandbox_take_stdin(handle);
    }

    /** Transfers the opaque stdout stream from a native sandbox to the caller. */
    public static MemorySegment mxc_sandbox_take_stdout(MemorySegment handle) {
        return MxcAbi.mxc_sandbox_take_stdout(handle);
    }

    /** Transfers the opaque stderr stream from a native sandbox to the caller. */
    public static MemorySegment mxc_sandbox_take_stderr(MemorySegment handle) {
        return MxcAbi.mxc_sandbox_take_stderr(handle);
    }

    /** Transfers the available OS pipe endpoints to the caller's native stdio structure. */
    public static int mxc_sandbox_take_native_stdio(MemorySegment handle, MemorySegment out_stdio) {
        return MxcAbi.mxc_sandbox_take_native_stdio(handle, out_stdio);
    }

    /** Closes a single transferred native file descriptor or Windows handle. */
    public static void mxc_native_pipe_close(long handle) {
        MxcAbi.mxc_native_pipe_close(handle);
    }

    /** Obtains an opaque closer for the sandbox's stdout stream. */
    public static MemorySegment mxc_sandbox_stdout_closer(MemorySegment handle) {
        return MxcAbi.mxc_sandbox_stdout_closer(handle);
    }

    /** Obtains an opaque closer for the sandbox's stderr stream. */
    public static MemorySegment mxc_sandbox_stderr_closer(MemorySegment handle) {
        return MxcAbi.mxc_sandbox_stderr_closer(handle);
    }

    /** Reads up to the provided byte capacity from an opaque native stream and writes the read count. */
    public static int mxc_stream_read(MemorySegment stream, MemorySegment buf, long cap, MemorySegment out_read) {
        return MxcAbi.mxc_stream_read(stream, buf, cap, out_read);
    }

    /** Writes bytes to an opaque native stream and reports the transferred count. */
    public static int mxc_stream_write(MemorySegment stream, MemorySegment buf, long len, MemorySegment out_written) {
        return MxcAbi.mxc_stream_write(stream, buf, len, out_written);
    }

    /** Flushes an opaque native writer and returns the native status. */
    public static int mxc_stream_flush(MemorySegment stream) {
        return MxcAbi.mxc_stream_flush(stream);
    }

    /** Requests closure of the stream associated with this opaque closer. */
    public static int mxc_stream_closer_close(MemorySegment closer) {
        return MxcAbi.mxc_stream_closer_close(closer);
    }

    /** Returns the native sandbox's unsigned process identifier as an integer carrier. */
    public static int mxc_sandbox_id(MemorySegment handle) {
        return MxcAbi.mxc_sandbox_id(handle);
    }

    /** Requests output metadata for a sandbox and writes the allocated JSON through the output pointer. */
    public static int mxc_sandbox_output_metadata_json(MemorySegment handle, MemorySegment out_json_utf8) {
        return MxcAbi.mxc_sandbox_output_metadata_json(handle, out_json_utf8);
    }

    /** Requests warnings for a sandbox and writes the allocated JSON through the output pointer. */
    public static int mxc_sandbox_warnings_json(MemorySegment handle, MemorySegment out_json_utf8) {
        return MxcAbi.mxc_sandbox_warnings_json(handle, out_json_utf8);
    }

    /** Checks native sandbox state without blocking and writes exit, running and timeout fields. */
    public static int mxc_sandbox_try_wait(MemorySegment handle, MemorySegment out_exit, MemorySegment out_running, MemorySegment out_timed_out) {
        return MxcAbi.mxc_sandbox_try_wait(handle, out_exit, out_running, out_timed_out);
    }

    /** Waits for native sandbox termination and writes exit status and timeout fields. */
    public static int mxc_sandbox_wait(MemorySegment handle, MemorySegment out_exit, MemorySegment out_timed_out) {
        return MxcAbi.mxc_sandbox_wait(handle, out_exit, out_timed_out);
    }

    /** Requests termination of the child associated with the sandbox handle. */
    public static int mxc_sandbox_kill(MemorySegment handle) {
        return MxcAbi.mxc_sandbox_kill(handle);
    }

    /** Requests termination with native execution timeout semantics. */
    public static int mxc_sandbox_kill_for_timeout(MemorySegment handle) {
        return MxcAbi.mxc_sandbox_kill_for_timeout(handle);
    }

    /** Destroys an owned native sandbox handle. */
    public static void mxc_sandbox_free(MemorySegment handle) {
        MxcAbi.mxc_sandbox_free(handle);
    }

    /** Releases an opaque native read stream. */
    public static void mxc_read_stream_free(MemorySegment stream) {
        MxcAbi.mxc_read_stream_free(stream);
    }

    /** Releases an opaque native write stream. */
    public static void mxc_write_stream_free(MemorySegment stream) {
        MxcAbi.mxc_write_stream_free(stream);
    }

    /** Releases the opaque stream closer. */
    public static void mxc_stream_closer_free(MemorySegment closer) {
        MxcAbi.mxc_stream_closer_free(closer);
    }

    /** Runs or previews a lifecycle phase and writes its native state aware result to caller storage. */
    public static int mxc_run_state_aware_json(MemorySegment request_json_utf8, int dry_run, int experimental, MemorySegment out) {
        return MxcAbi.mxc_run_state_aware_json(request_json_utf8, dry_run, experimental, out);
    }

    /** Releases native allocations owned by a state aware result. */
    public static void mxc_state_aware_result_free(MemorySegment r) {
        MxcAbi.mxc_state_aware_result_free(r);
    }

    /** Starts a process in an existing container and returns its piped sandbox handle. */
    public static int mxc_exec_state_aware_json(MemorySegment request_json_utf8, int experimental, MemorySegment out_handle, MemorySegment out_error) {
        return MxcAbi.mxc_exec_state_aware_json(request_json_utf8, experimental, out_handle, out_error);
    }

    /** Starts a capture oriented process in an existing container and returns its sandbox handle. */
    public static int mxc_exec_state_aware_capture_json(MemorySegment request_json_utf8, int experimental, MemorySegment out_handle, MemorySegment out_error) {
        return MxcAbi.mxc_exec_state_aware_capture_json(request_json_utf8, experimental, out_handle, out_error);
    }

    /** Starts a process through the state aware run path and returns the native sandbox handle. */
    public static int mxc_exec_state_aware_for_run_json(MemorySegment request_json_utf8, int experimental, MemorySegment out_handle, MemorySegment out_error) {
        return MxcAbi.mxc_exec_state_aware_for_run_json(request_json_utf8, experimental, out_handle, out_error);
    }

    /** Executes the state aware run request synchronously and writes the result to caller storage. */
    public static int mxc_run_state_aware_exec_json(MemorySegment request_json_utf8, int experimental, MemorySegment out) {
        return MxcAbi.mxc_run_state_aware_exec_json(request_json_utf8, experimental, out);
    }

    /** Starts a process in an existing container with the requested PTY dimensions. */
    public static int mxc_state_aware_exec_pty(MemorySegment request_json_utf8, int experimental, short rows, short cols, MemorySegment out_handle, MemorySegment out_error) {
        return MxcAbi.mxc_state_aware_exec_pty(request_json_utf8, experimental, rows, cols, out_handle, out_error);
    }

    /** Executes an attached state aware request and writes the native outcome or error. */
    public static int mxc_exec_state_aware_attached_json(MemorySegment request_json_utf8, int experimental, MemorySegment out_outcome, MemorySegment out_error) {
        return MxcAbi.mxc_exec_state_aware_attached_json(request_json_utf8, experimental, out_outcome, out_error);
    }

    /** Returns the generated downcall handle for a supported native symbol. */
    public static MethodHandle handle(String symbol) {
        return switch (symbol) {
            case "mxc_run_json" -> MxcAbi.mxc_run_json$handle();
            case "mxc_run_result_free" -> MxcAbi.mxc_run_result_free$handle();
            case "mxc_string_free" -> MxcAbi.mxc_string_free$handle();
            case "mxc_available_backends_json" -> MxcAbi.mxc_available_backends_json$handle();
            case "mxc_platform_support_json" -> MxcAbi.mxc_platform_support_json$handle();
            case "mxc_probe_request_json" -> MxcAbi.mxc_probe_request_json$handle();
            case "mxc_probe_request_json_with_error" -> MxcAbi.mxc_probe_request_json_with_error$handle();
            case "mxc_register_runtime_directory" -> MxcAbi.mxc_register_runtime_directory$handle();
            case "mxc_version" -> MxcAbi.mxc_version$handle();
            case "mxc_telemetry_get_consent" -> MxcAbi.mxc_telemetry_get_consent$handle();
            case "mxc_telemetry_request_consent" -> MxcAbi.mxc_telemetry_request_consent$handle();
            case "mxc_telemetry_withdraw_consent" -> MxcAbi.mxc_telemetry_withdraw_consent$handle();
            case "mxc_telemetry_get_consent_status" -> MxcAbi.mxc_telemetry_get_consent_status$handle();
            case "mxc_telemetry_needs_consent_prompt" -> MxcAbi.mxc_telemetry_needs_consent_prompt$handle();
            case "mxc_telemetry_get_policy" -> MxcAbi.mxc_telemetry_get_policy$handle();
            case "mxc_error_detail_free" -> MxcAbi.mxc_error_detail_free$handle();
            case "mxc_spawn_pty_json" -> MxcAbi.mxc_spawn_pty_json$handle();
            case "mxc_sandbox_pty_resize" -> MxcAbi.mxc_sandbox_pty_resize$handle();
            case "mxc_spawn_json" -> MxcAbi.mxc_spawn_json$handle();
            case "mxc_spawn_extended_json" -> MxcAbi.mxc_spawn_extended_json$handle();
            case "mxc_sandbox_take_stdin" -> MxcAbi.mxc_sandbox_take_stdin$handle();
            case "mxc_sandbox_take_stdout" -> MxcAbi.mxc_sandbox_take_stdout$handle();
            case "mxc_sandbox_take_stderr" -> MxcAbi.mxc_sandbox_take_stderr$handle();
            case "mxc_sandbox_take_native_stdio" -> MxcAbi.mxc_sandbox_take_native_stdio$handle();
            case "mxc_native_pipe_close" -> MxcAbi.mxc_native_pipe_close$handle();
            case "mxc_sandbox_stdout_closer" -> MxcAbi.mxc_sandbox_stdout_closer$handle();
            case "mxc_sandbox_stderr_closer" -> MxcAbi.mxc_sandbox_stderr_closer$handle();
            case "mxc_stream_read" -> MxcAbi.mxc_stream_read$handle();
            case "mxc_stream_write" -> MxcAbi.mxc_stream_write$handle();
            case "mxc_stream_flush" -> MxcAbi.mxc_stream_flush$handle();
            case "mxc_stream_closer_close" -> MxcAbi.mxc_stream_closer_close$handle();
            case "mxc_sandbox_id" -> MxcAbi.mxc_sandbox_id$handle();
            case "mxc_sandbox_output_metadata_json" -> MxcAbi.mxc_sandbox_output_metadata_json$handle();
            case "mxc_sandbox_warnings_json" -> MxcAbi.mxc_sandbox_warnings_json$handle();
            case "mxc_sandbox_try_wait" -> MxcAbi.mxc_sandbox_try_wait$handle();
            case "mxc_sandbox_wait" -> MxcAbi.mxc_sandbox_wait$handle();
            case "mxc_sandbox_kill" -> MxcAbi.mxc_sandbox_kill$handle();
            case "mxc_sandbox_kill_for_timeout" -> MxcAbi.mxc_sandbox_kill_for_timeout$handle();
            case "mxc_sandbox_free" -> MxcAbi.mxc_sandbox_free$handle();
            case "mxc_read_stream_free" -> MxcAbi.mxc_read_stream_free$handle();
            case "mxc_write_stream_free" -> MxcAbi.mxc_write_stream_free$handle();
            case "mxc_stream_closer_free" -> MxcAbi.mxc_stream_closer_free$handle();
            case "mxc_run_state_aware_json" -> MxcAbi.mxc_run_state_aware_json$handle();
            case "mxc_state_aware_result_free" -> MxcAbi.mxc_state_aware_result_free$handle();
            case "mxc_exec_state_aware_json" -> MxcAbi.mxc_exec_state_aware_json$handle();
            case "mxc_exec_state_aware_capture_json" -> MxcAbi.mxc_exec_state_aware_capture_json$handle();
            case "mxc_exec_state_aware_for_run_json" -> MxcAbi.mxc_exec_state_aware_for_run_json$handle();
            case "mxc_run_state_aware_exec_json" -> MxcAbi.mxc_run_state_aware_exec_json$handle();
            case "mxc_state_aware_exec_pty" -> MxcAbi.mxc_state_aware_exec_pty$handle();
            case "mxc_exec_state_aware_attached_json" -> MxcAbi.mxc_exec_state_aware_attached_json$handle();
            default -> throw new IllegalArgumentException("Unknown Linux MXC symbol: " + symbol);
        };
    }

    /** Returns the exact generated calling signature for a supported native symbol. */
    public static FunctionDescriptor descriptor(String symbol) {
        return switch (symbol) {
            case "mxc_run_json" -> MxcAbi.mxc_run_json$descriptor();
            case "mxc_run_result_free" -> MxcAbi.mxc_run_result_free$descriptor();
            case "mxc_string_free" -> MxcAbi.mxc_string_free$descriptor();
            case "mxc_available_backends_json" -> MxcAbi.mxc_available_backends_json$descriptor();
            case "mxc_platform_support_json" -> MxcAbi.mxc_platform_support_json$descriptor();
            case "mxc_probe_request_json" -> MxcAbi.mxc_probe_request_json$descriptor();
            case "mxc_probe_request_json_with_error" -> MxcAbi.mxc_probe_request_json_with_error$descriptor();
            case "mxc_register_runtime_directory" -> MxcAbi.mxc_register_runtime_directory$descriptor();
            case "mxc_version" -> MxcAbi.mxc_version$descriptor();
            case "mxc_telemetry_get_consent" -> MxcAbi.mxc_telemetry_get_consent$descriptor();
            case "mxc_telemetry_request_consent" -> MxcAbi.mxc_telemetry_request_consent$descriptor();
            case "mxc_telemetry_withdraw_consent" -> MxcAbi.mxc_telemetry_withdraw_consent$descriptor();
            case "mxc_telemetry_get_consent_status" -> MxcAbi.mxc_telemetry_get_consent_status$descriptor();
            case "mxc_telemetry_needs_consent_prompt" -> MxcAbi.mxc_telemetry_needs_consent_prompt$descriptor();
            case "mxc_telemetry_get_policy" -> MxcAbi.mxc_telemetry_get_policy$descriptor();
            case "mxc_error_detail_free" -> MxcAbi.mxc_error_detail_free$descriptor();
            case "mxc_spawn_pty_json" -> MxcAbi.mxc_spawn_pty_json$descriptor();
            case "mxc_sandbox_pty_resize" -> MxcAbi.mxc_sandbox_pty_resize$descriptor();
            case "mxc_spawn_json" -> MxcAbi.mxc_spawn_json$descriptor();
            case "mxc_spawn_extended_json" -> MxcAbi.mxc_spawn_extended_json$descriptor();
            case "mxc_sandbox_take_stdin" -> MxcAbi.mxc_sandbox_take_stdin$descriptor();
            case "mxc_sandbox_take_stdout" -> MxcAbi.mxc_sandbox_take_stdout$descriptor();
            case "mxc_sandbox_take_stderr" -> MxcAbi.mxc_sandbox_take_stderr$descriptor();
            case "mxc_sandbox_take_native_stdio" -> MxcAbi.mxc_sandbox_take_native_stdio$descriptor();
            case "mxc_native_pipe_close" -> MxcAbi.mxc_native_pipe_close$descriptor();
            case "mxc_sandbox_stdout_closer" -> MxcAbi.mxc_sandbox_stdout_closer$descriptor();
            case "mxc_sandbox_stderr_closer" -> MxcAbi.mxc_sandbox_stderr_closer$descriptor();
            case "mxc_stream_read" -> MxcAbi.mxc_stream_read$descriptor();
            case "mxc_stream_write" -> MxcAbi.mxc_stream_write$descriptor();
            case "mxc_stream_flush" -> MxcAbi.mxc_stream_flush$descriptor();
            case "mxc_stream_closer_close" -> MxcAbi.mxc_stream_closer_close$descriptor();
            case "mxc_sandbox_id" -> MxcAbi.mxc_sandbox_id$descriptor();
            case "mxc_sandbox_output_metadata_json" -> MxcAbi.mxc_sandbox_output_metadata_json$descriptor();
            case "mxc_sandbox_warnings_json" -> MxcAbi.mxc_sandbox_warnings_json$descriptor();
            case "mxc_sandbox_try_wait" -> MxcAbi.mxc_sandbox_try_wait$descriptor();
            case "mxc_sandbox_wait" -> MxcAbi.mxc_sandbox_wait$descriptor();
            case "mxc_sandbox_kill" -> MxcAbi.mxc_sandbox_kill$descriptor();
            case "mxc_sandbox_kill_for_timeout" -> MxcAbi.mxc_sandbox_kill_for_timeout$descriptor();
            case "mxc_sandbox_free" -> MxcAbi.mxc_sandbox_free$descriptor();
            case "mxc_read_stream_free" -> MxcAbi.mxc_read_stream_free$descriptor();
            case "mxc_write_stream_free" -> MxcAbi.mxc_write_stream_free$descriptor();
            case "mxc_stream_closer_free" -> MxcAbi.mxc_stream_closer_free$descriptor();
            case "mxc_run_state_aware_json" -> MxcAbi.mxc_run_state_aware_json$descriptor();
            case "mxc_state_aware_result_free" -> MxcAbi.mxc_state_aware_result_free$descriptor();
            case "mxc_exec_state_aware_json" -> MxcAbi.mxc_exec_state_aware_json$descriptor();
            case "mxc_exec_state_aware_capture_json" -> MxcAbi.mxc_exec_state_aware_capture_json$descriptor();
            case "mxc_exec_state_aware_for_run_json" -> MxcAbi.mxc_exec_state_aware_for_run_json$descriptor();
            case "mxc_run_state_aware_exec_json" -> MxcAbi.mxc_run_state_aware_exec_json$descriptor();
            case "mxc_state_aware_exec_pty" -> MxcAbi.mxc_state_aware_exec_pty$descriptor();
            case "mxc_exec_state_aware_attached_json" -> MxcAbi.mxc_exec_state_aware_attached_json$descriptor();
            default -> throw new IllegalArgumentException("Unknown Linux MXC symbol: " + symbol);
        };
    }

    /** Returns the generated memory layout of the named ABI structure. */
    public static MemoryLayout layout(String name) {
        return switch (name) {
            case "MxcErrorDetail" -> MxcErrorDetail.layout();
            case "MxcRunResult" -> MxcRunResult.layout();
            case "MxcStateAwareResult" -> MxcStateAwareResult.layout();
            case "MxcNativeStdio" -> MxcNativeStdio.layout();
            case "MxcExecOutcome" -> MxcExecOutcome.layout();
            default -> throw new IllegalArgumentException("Unknown MXC layout: " + name);
        };
    }

    /** Returns a field's byte offset within the named native structure. */
    public static long offset(String structure, String field) {
        return layout(structure).byteOffset(MemoryLayout.PathElement.groupElement(field));
    }

    /** Returns the value of a supported ABI constant. */
    public static int constant(String name) {
        return switch (name) {
            case "MXC_TELEMETRY_CONSENT_DECISION_NO" -> MxcAbi.MXC_TELEMETRY_CONSENT_DECISION_NO();
            case "MXC_TELEMETRY_CONSENT_DECISION_YES" -> MxcAbi.MXC_TELEMETRY_CONSENT_DECISION_YES();
            case "MXC_TELEMETRY_CONSENT_DECISION_DISMISSED" -> MxcAbi.MXC_TELEMETRY_CONSENT_DECISION_DISMISSED();
            case "MXC_TELEMETRY_CONSENT_PRESENTER_ERROR" -> MxcAbi.MXC_TELEMETRY_CONSENT_PRESENTER_ERROR();
            case "MXC_STATUS_SUCCESS" -> MxcAbi.MXC_STATUS_SUCCESS();
            case "MXC_STATUS_MALFORMED_REQUEST" -> MxcAbi.MXC_STATUS_MALFORMED_REQUEST();
            case "MXC_STATUS_UNSUPPORTED_CONTAINMENT" -> MxcAbi.MXC_STATUS_UNSUPPORTED_CONTAINMENT();
            case "MXC_STATUS_UNSUPPORTED_PHASE" -> MxcAbi.MXC_STATUS_UNSUPPORTED_PHASE();
            case "MXC_STATUS_BACKEND_UNAVAILABLE" -> MxcAbi.MXC_STATUS_BACKEND_UNAVAILABLE();
            case "MXC_STATUS_MALFORMED_ID" -> MxcAbi.MXC_STATUS_MALFORMED_ID();
            case "MXC_STATUS_STALE_ID" -> MxcAbi.MXC_STATUS_STALE_ID();
            case "MXC_STATUS_NOT_PROVISIONED" -> MxcAbi.MXC_STATUS_NOT_PROVISIONED();
            case "MXC_STATUS_NOT_STARTED" -> MxcAbi.MXC_STATUS_NOT_STARTED();
            case "MXC_STATUS_ALREADY_STARTED" -> MxcAbi.MXC_STATUS_ALREADY_STARTED();
            case "MXC_STATUS_ALREADY_STOPPED" -> MxcAbi.MXC_STATUS_ALREADY_STOPPED();
            case "MXC_STATUS_POLICY_VALIDATION" -> MxcAbi.MXC_STATUS_POLICY_VALIDATION();
            case "MXC_STATUS_BACKEND_ERROR" -> MxcAbi.MXC_STATUS_BACKEND_ERROR();
            case "MXC_STATUS_NULL_ARGUMENT" -> MxcAbi.MXC_STATUS_NULL_ARGUMENT();
            case "MXC_STATUS_INVALID_UTF8" -> MxcAbi.MXC_STATUS_INVALID_UTF8();
            case "MXC_STATUS_PANIC" -> MxcAbi.MXC_STATUS_PANIC();
            case "MXC_STATUS_CONSENT_WRITE_FAILED" -> MxcAbi.MXC_STATUS_CONSENT_WRITE_FAILED();
            case "MXC_SPAWN_STDIO_PIPES" -> MxcAbi.MXC_SPAWN_STDIO_PIPES();
            case "MXC_SPAWN_STDIO_INHERIT" -> MxcAbi.MXC_SPAWN_STDIO_INHERIT();
            default -> throw new IllegalArgumentException("Unknown MXC constant: " + name);
        };
    }

    /** Returns the generated upcall descriptor for the telemetry consent presenter. */
    public static FunctionDescriptor consentDescriptor() {
        return MxcAbi.CONSENT_DESCRIPTOR;
    }
}
