package io.github.izuloom.korda.mxc.internal.ffi.generated;

import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import io.github.izuloom.korda.mxc.internal.loading.NativeLibrary;

/** Narrow internal access to the package-private generated ABI. */
public final class NativeGateway {
    private NativeGateway() {}

    static {
        NativeLibrary.lookup();
    }

    public static int mxc_run_json(MemorySegment request_json_utf8, int experimental, MemorySegment out) {
        return MxcAbi.mxc_run_json(request_json_utf8, experimental, out);
    }

    public static void mxc_run_result_free(MemorySegment r) {
        MxcAbi.mxc_run_result_free(r);
    }

    public static void mxc_string_free(MemorySegment s) {
        MxcAbi.mxc_string_free(s);
    }

    public static MemorySegment mxc_available_backends_json() {
        return MxcAbi.mxc_available_backends_json();
    }

    public static MemorySegment mxc_platform_support_json() {
        return MxcAbi.mxc_platform_support_json();
    }

    public static MemorySegment mxc_probe_request_json(MemorySegment requestJson) {
        return MxcAbi.mxc_probe_request_json(requestJson);
    }

    public static int mxc_probe_request_json_with_error(MemorySegment requestJson, MemorySegment output, MemorySegment error) {
        return MxcAbi.mxc_probe_request_json_with_error(requestJson, output, error);
    }

    public static int mxc_register_runtime_directory(MemorySegment backend_utf8, MemorySegment directory_utf8, MemorySegment out_error) {
        return MxcAbi.mxc_register_runtime_directory(backend_utf8, directory_utf8, out_error);
    }

    public static MemorySegment mxc_version() {
        return MxcAbi.mxc_version();
    }

    public static int mxc_telemetry_get_consent(MemorySegment out_utf8) {
        return MxcAbi.mxc_telemetry_get_consent(out_utf8);
    }

    public static int mxc_telemetry_request_consent(MemorySegment locale_utf8, MemorySegment presenter, MemorySegment context, MemorySegment out_utf8) {
        return MxcAbi.mxc_telemetry_request_consent(locale_utf8, presenter, context, out_utf8);
    }

    public static int mxc_telemetry_withdraw_consent(MemorySegment out_utf8) {
        return MxcAbi.mxc_telemetry_withdraw_consent(out_utf8);
    }

    public static int mxc_telemetry_get_consent_status(MemorySegment out_utf8) {
        return MxcAbi.mxc_telemetry_get_consent_status(out_utf8);
    }

    public static int mxc_telemetry_needs_consent_prompt(MemorySegment out_needs_prompt) {
        return MxcAbi.mxc_telemetry_needs_consent_prompt(out_needs_prompt);
    }

    public static int mxc_telemetry_get_policy(MemorySegment out_utf8) {
        return MxcAbi.mxc_telemetry_get_policy(out_utf8);
    }

    public static void mxc_error_detail_free(MemorySegment detail) {
        MxcAbi.mxc_error_detail_free(detail);
    }

    public static int mxc_spawn_pty_json(MemorySegment request_json_utf8, int experimental, short rows, short cols, MemorySegment out_handle, MemorySegment out_error) {
        return MxcAbi.mxc_spawn_pty_json(request_json_utf8, experimental, rows, cols, out_handle, out_error);
    }

    public static int mxc_sandbox_pty_resize(MemorySegment handle, short rows, short cols) {
        return MxcAbi.mxc_sandbox_pty_resize(handle, rows, cols);
    }

    public static int mxc_spawn_json(MemorySegment request_json_utf8, int experimental, MemorySegment out_handle, MemorySegment out_error) {
        return MxcAbi.mxc_spawn_json(request_json_utf8, experimental, out_handle, out_error);
    }

    public static int mxc_spawn_extended_json(MemorySegment request_json_utf8, int experimental, int stdio, MemorySegment out_handle, MemorySegment out_error) {
        return MxcAbi.mxc_spawn_extended_json(request_json_utf8, experimental, stdio, out_handle, out_error);
    }

    public static MemorySegment mxc_sandbox_take_stdin(MemorySegment handle) {
        return MxcAbi.mxc_sandbox_take_stdin(handle);
    }

    public static MemorySegment mxc_sandbox_take_stdout(MemorySegment handle) {
        return MxcAbi.mxc_sandbox_take_stdout(handle);
    }

    public static MemorySegment mxc_sandbox_take_stderr(MemorySegment handle) {
        return MxcAbi.mxc_sandbox_take_stderr(handle);
    }

    public static int mxc_sandbox_take_native_stdio(MemorySegment handle, MemorySegment out_stdio) {
        return MxcAbi.mxc_sandbox_take_native_stdio(handle, out_stdio);
    }

    public static void mxc_native_pipe_close(long handle) {
        MxcAbi.mxc_native_pipe_close(handle);
    }

    public static MemorySegment mxc_sandbox_stdout_closer(MemorySegment handle) {
        return MxcAbi.mxc_sandbox_stdout_closer(handle);
    }

    public static MemorySegment mxc_sandbox_stderr_closer(MemorySegment handle) {
        return MxcAbi.mxc_sandbox_stderr_closer(handle);
    }

    public static int mxc_stream_read(MemorySegment stream, MemorySegment buf, long cap, MemorySegment out_read) {
        return MxcAbi.mxc_stream_read(stream, buf, cap, out_read);
    }

    public static int mxc_stream_write(MemorySegment stream, MemorySegment buf, long len, MemorySegment out_written) {
        return MxcAbi.mxc_stream_write(stream, buf, len, out_written);
    }

    public static int mxc_stream_flush(MemorySegment stream) {
        return MxcAbi.mxc_stream_flush(stream);
    }

    public static int mxc_stream_closer_close(MemorySegment closer) {
        return MxcAbi.mxc_stream_closer_close(closer);
    }

    public static int mxc_sandbox_id(MemorySegment handle) {
        return MxcAbi.mxc_sandbox_id(handle);
    }

    public static int mxc_sandbox_output_metadata_json(MemorySegment handle, MemorySegment out_json_utf8) {
        return MxcAbi.mxc_sandbox_output_metadata_json(handle, out_json_utf8);
    }

    public static int mxc_sandbox_warnings_json(MemorySegment handle, MemorySegment out_json_utf8) {
        return MxcAbi.mxc_sandbox_warnings_json(handle, out_json_utf8);
    }

    public static int mxc_sandbox_try_wait(MemorySegment handle, MemorySegment out_exit, MemorySegment out_running, MemorySegment out_timed_out) {
        return MxcAbi.mxc_sandbox_try_wait(handle, out_exit, out_running, out_timed_out);
    }

    public static int mxc_sandbox_wait(MemorySegment handle, MemorySegment out_exit, MemorySegment out_timed_out) {
        return MxcAbi.mxc_sandbox_wait(handle, out_exit, out_timed_out);
    }

    public static int mxc_sandbox_kill(MemorySegment handle) {
        return MxcAbi.mxc_sandbox_kill(handle);
    }

    public static int mxc_sandbox_kill_for_timeout(MemorySegment handle) {
        return MxcAbi.mxc_sandbox_kill_for_timeout(handle);
    }

    public static void mxc_sandbox_free(MemorySegment handle) {
        MxcAbi.mxc_sandbox_free(handle);
    }

    public static void mxc_read_stream_free(MemorySegment stream) {
        MxcAbi.mxc_read_stream_free(stream);
    }

    public static void mxc_write_stream_free(MemorySegment stream) {
        MxcAbi.mxc_write_stream_free(stream);
    }

    public static void mxc_stream_closer_free(MemorySegment closer) {
        MxcAbi.mxc_stream_closer_free(closer);
    }

    public static int mxc_run_state_aware_json(MemorySegment request_json_utf8, int dry_run, int experimental, MemorySegment out) {
        return MxcAbi.mxc_run_state_aware_json(request_json_utf8, dry_run, experimental, out);
    }

    public static void mxc_state_aware_result_free(MemorySegment r) {
        MxcAbi.mxc_state_aware_result_free(r);
    }

    public static int mxc_exec_state_aware_json(MemorySegment request_json_utf8, int experimental, MemorySegment out_handle, MemorySegment out_error) {
        return MxcAbi.mxc_exec_state_aware_json(request_json_utf8, experimental, out_handle, out_error);
    }

    public static int mxc_exec_state_aware_capture_json(MemorySegment request_json_utf8, int experimental, MemorySegment out_handle, MemorySegment out_error) {
        return MxcAbi.mxc_exec_state_aware_capture_json(request_json_utf8, experimental, out_handle, out_error);
    }

    public static int mxc_exec_state_aware_for_run_json(MemorySegment request_json_utf8, int experimental, MemorySegment out_handle, MemorySegment out_error) {
        return MxcAbi.mxc_exec_state_aware_for_run_json(request_json_utf8, experimental, out_handle, out_error);
    }

    public static int mxc_run_state_aware_exec_json(MemorySegment request_json_utf8, int experimental, MemorySegment out) {
        return MxcAbi.mxc_run_state_aware_exec_json(request_json_utf8, experimental, out);
    }

    public static int mxc_state_aware_exec_pty(MemorySegment request_json_utf8, int experimental, short rows, short cols, MemorySegment out_handle, MemorySegment out_error) {
        return MxcAbi.mxc_state_aware_exec_pty(request_json_utf8, experimental, rows, cols, out_handle, out_error);
    }

    public static int mxc_exec_state_aware_attached_json(MemorySegment request_json_utf8, int experimental, MemorySegment out_outcome, MemorySegment out_error) {
        return MxcAbi.mxc_exec_state_aware_attached_json(request_json_utf8, experimental, out_outcome, out_error);
    }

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

    public static long offset(String structure, String field) {
        return layout(structure).byteOffset(MemoryLayout.PathElement.groupElement(field));
    }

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

    public static FunctionDescriptor consentDescriptor() {
        return MxcAbi.CONSENT_DESCRIPTOR;
    }
}
