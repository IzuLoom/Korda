package acceptance.aot;

import io.github.izuloom.korda.mxc.Mxc;
import io.github.izuloom.korda.mxc.internal.ffi.generated.NativeGateway;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;

/** Package-internal ABI acceptance via the real runtime and its automatic metadata. */
public final class AbiFamilies {
    /** Prevents construction of the standalone native ABI probe. */
    private AbiFamilies() {}

    /** Requires the expected ABI result before reporting the exercised symbol. */
    private static void record(String function, boolean correct) {
        if (!correct) throw new AssertionError("Unexpected MXC result from " + function);
        System.out.println(function);
    }

    /** Exercises representative generated native descriptors and checks their return conventions. */
    public static void main(String[] arguments) {
        // The pinned ABI defines these absent pointers and native pipe sentinel. No
        // process or host descriptor is acquired by this signature probe.
        MemorySegment absent = MemorySegment.NULL;
        int missing = NativeGateway.constant("MXC_STATUS_NULL_ARGUMENT");
        record("mxc_version", !NativeGateway.mxc_version().equals(absent));
        NativeGateway.mxc_string_free(absent);
        System.out.println("mxc_string_free");
        NativeGateway.mxc_native_pipe_close(-1);
        System.out.println("mxc_native_pipe_close");
        record("mxc_sandbox_id", NativeGateway.mxc_sandbox_id(absent) == 0);
        record("mxc_sandbox_take_stdin", NativeGateway.mxc_sandbox_take_stdin(absent).equals(absent));
        record("mxc_sandbox_try_wait", NativeGateway.mxc_sandbox_try_wait(absent, absent, absent, absent) == missing);
        record("mxc_sandbox_wait", NativeGateway.mxc_sandbox_wait(absent, absent, absent) == missing);
        record("mxc_sandbox_take_native_stdio", NativeGateway.mxc_sandbox_take_native_stdio(absent, absent) == missing);
        record("mxc_sandbox_pty_resize", NativeGateway.mxc_sandbox_pty_resize(absent, (short) 1, (short) 1) == missing);
        record("mxc_run_json", NativeGateway.mxc_run_json(absent, 0, absent) == missing);
        record("mxc_run_state_aware_json", NativeGateway.mxc_run_state_aware_json(absent, 0, 0, absent) == missing);
        record("mxc_spawn_json", NativeGateway.mxc_spawn_json(absent, 0, absent, absent) == missing);
        record("mxc_spawn_extended_json", NativeGateway.mxc_spawn_extended_json(absent, 0, 0, absent, absent) == missing);
        record("mxc_spawn_pty_json", NativeGateway.mxc_spawn_pty_json(absent, 0, (short) 1, (short) 1, absent, absent) == missing);
        record("mxc_stream_read", NativeGateway.mxc_stream_read(absent, absent, 0L, absent) == missing);
        try (Mxc client = Mxc.create()) {
            if (client.runtimeInfo().runtimeId().equals("windows-x86_64")) {
                try (Arena arena = Arena.ofConfined()) {
                    var malformed = arena.allocateFrom("{");
                    var response = NativeGateway.mxc_probe_request_json(malformed);
                    try {
                        record("mxc_probe_request_json", response.equals(absent));
                    } finally {
                        NativeGateway.mxc_string_free(response);
                    }
                }
                record("mxc_probe_request_json_with_error",
                       NativeGateway.mxc_probe_request_json_with_error(absent, absent, absent) == missing);
            }
        }
    }
}
