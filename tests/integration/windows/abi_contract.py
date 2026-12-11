"""Exercise owned C results and opaque streams on the Windows MXC library."""
from contextlib import ExitStack
import ctypes as c
import json

from upstream import Detail, StateAwareResult


class RunResult(c.Structure):
    _fields_ = [("status", c.c_int32), ("exit_code", c.c_int32), ("timed_out", c.c_int32),
                ("stdout", c.c_void_p), ("stderr", c.c_void_p), ("error", Detail),
                ("metadata", c.c_void_p), ("warnings", c.c_void_p)]


class ExecOutcome(c.Structure):
    _fields_ = [("timed_out", c.c_int32), ("exit_code", c.c_int32)]


def bind(library, name, result_type, *arguments):
    function = library[name]
    function.argtypes, function.restype = arguments, result_type
    return function


def require(condition, message):
    if not condition:
        raise AssertionError(message)


def captured(native, name, document, expected_status):
    run = bind(native, name, c.c_int32, c.c_char_p, c.c_int32, c.POINTER(RunResult))
    release = bind(native, "mxc_run_result_free", None, c.POINTER(RunResult))
    result = RunResult()
    try:
        status = run(document, 0, c.byref(result))
        require(status == result.status == expected_status, f"{name} returned {status}/{result.status}")
        if expected_status:
            require(result.error.message and not result.stdout and not result.stderr, name)
        else:
            require(not result.error.message and (result.exit_code, result.timed_out) == (7, 0), name)
            require(result.stdout and result.stderr and
                    (c.string_at(result.stdout), c.string_at(result.stderr)) == (b"out\r\n", b"err\r\n"), name)
    finally:
        release(c.byref(result))
    require(not any((result.stdout, result.stderr, result.metadata, result.warnings)) and
            not any(getattr(result.error, name) for name, _ in Detail._fields_), "Run result release")


def state_aware_errors(reference):
    native = reference.native
    outcome, detail = ExecOutcome(), Detail()
    # A missing version cannot select any lifecycle backend or launch a process.
    request = b"{}"
    result = StateAwareResult()
    try:
        status = native.mxc_run_state_aware_json(request, 1, 0, c.byref(result))
        require(status == result.status == 1 and result.error.message and not result.response,
                f"Lifecycle dry run returned {status}/{result.status}")
    finally:
        native.mxc_state_aware_result_free(c.byref(result))
    captured(native, "mxc_run_state_aware_exec_json", request, 1)
    for name in ("mxc_exec_state_aware_json", "mxc_exec_state_aware_capture_json",
                 "mxc_exec_state_aware_for_run_json", "mxc_state_aware_exec_pty",
                 "mxc_exec_state_aware_attached_json"):
        sandbox = c.c_void_p()
        attached = name == "mxc_exec_state_aware_attached_json"
        output = outcome if attached else sandbox
        size = (24, 80) if name == "mxc_state_aware_exec_pty" else ()
        execute = bind(native, name, c.c_int32, c.c_char_p, c.c_int32, *([c.c_uint16] * len(size)),
                       c.POINTER(type(output)), c.POINTER(Detail))
        try:
            status = execute(request, 0, *size, c.byref(output), c.byref(detail))
            require(status == 1 and detail.message and not sandbox.value, f"{name} returned {status}")
        finally:
            native.mxc_error_detail_free(c.byref(detail))
            if sandbox.value:
                native.mxc_sandbox_free(sandbox)


def opaque_streams(reference, document):
    native, ptr, integer, size = reference.native, c.c_void_p, c.c_int32, c.c_size_t
    read = bind(native, "mxc_stream_read", integer, ptr, ptr, size, c.POINTER(size))
    write = bind(native, "mxc_stream_write", integer, ptr, ptr, size, c.POINTER(size))
    flush = bind(native, "mxc_stream_flush", integer, ptr)
    payload = bytes(range(256))
    with reference.spawn(document) as sandbox, ExitStack() as owned:
        require(bind(native, "mxc_sandbox_id", c.c_uint32, ptr)(sandbox) > 0, "Missing process ID")
        def take(direction, stack, destructor):
            transfer = bind(native, "mxc_sandbox_take_" + direction, ptr, ptr)
            stream = transfer(sandbox)
            require(stream, "Missing " + direction + " stream")
            stack.callback(bind(native, destructor, None, ptr), stream)
            require(not transfer(sandbox), "Stream transferred twice: " + direction)
            return stream

        closers = []
        for direction in ("stdout", "stderr"):
            closer = bind(native, f"mxc_sandbox_{direction}_closer", ptr, ptr)(sandbox)
            if closer:
                owned.callback(bind(native, "mxc_stream_closer_free", None, ptr), closer)
                closers.append(closer)
        stdout = take("stdout", owned, "mxc_read_stream_free")
        stderr = take("stderr", owned, "mxc_read_stream_free")
        count = size()
        with ExitStack() as writer:
            stdin = take("stdin", writer, "mxc_write_stream_free")
            offset = 0
            while offset < len(payload):
                remaining = payload[offset:]
                require(write(stdin, remaining, len(remaining), c.byref(count)) == 0
                        and 0 < count.value <= len(remaining), "Write to opaque stream")
                offset += count.value
            require(flush(stdin) == 0, "Flush opaque stream")
        buffer = c.create_string_buffer(len(payload))
        for stream, expected in ((stdout, payload), (stderr, b"")):
            received = bytearray()
            while True:
                require(read(stream, buffer, len(buffer), c.byref(count)) == 0, "Read from opaque stream")
                if count.value == 0:
                    break
                received.extend(buffer.raw[:count.value])
                require(len(received) <= len(expected), "Unexpected opaque stream output")
            require(received == expected, "Opaque stream contents differ")
        require(reference.result(sandbox) == (0, False), "Opaque stream child failed")
        for closer in closers:
            close = bind(native, "mxc_stream_closer_close", integer, ptr)
            require(close(closer) == close(closer) == 0, "Stream closer must be idempotent")
        exit_code, running, timed_out = integer(), integer(), integer()
        require(native.mxc_sandbox_try_wait(sandbox, c.byref(exit_code), c.byref(running), c.byref(timed_out)) == 0
                and (exit_code.value, running.value, timed_out.value) == (0, 0, 0), "Poll after wait")
        for name, shape in (("mxc_sandbox_output_metadata_json", dict), ("mxc_sandbox_warnings_json", list)):
            output = ptr()
            query = bind(native, name, integer, ptr, c.POINTER(ptr))
            require(query(sandbox, c.byref(output)) == 0, name)
            if output:
                require(isinstance(json.loads(reference.owned(output)), shape), name)


def check_public_contract(reference, workload, *, process_available):
    state_aware_errors(reference)
    captured(reference.native, "mxc_run_json", b"{}", 1)
    evidence = {"stateAwareMalformedRequest": 1, "capturedMalformedRequest": 1}
    if process_available:
        captured(reference.native, "mxc_run_json", json.dumps(workload.case("separate")).encode(), 0)
        opaque_streams(reference, json.dumps(workload.case("binary")).encode())
        evidence.update(capturedExitCode=7, opaqueStreamRoundTripBytes=256)
    return evidence
