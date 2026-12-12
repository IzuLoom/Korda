"""Independent, serialized C-ABI reference over the exact candidate's MXC engine."""
from __future__ import annotations

import ctypes
import hashlib
import os
from pathlib import Path
import selectors
import time


class Detail(ctypes.Structure):
    _fields_ = [(name, ctypes.c_void_p) for name in ("message", "operation", "nativeCode", "remediation")]


class Stdio(ctypes.Structure):
    _fields_ = [(name, ctypes.c_ssize_t) for name in ("stdin", "stdout", "stderr")]


class StateAwareResult(ctypes.Structure):
    _fields_ = [("status", ctypes.c_int32), ("response", ctypes.c_void_p), ("error", Detail)]


def initial_size_line(output, *, eof=False):
    """Match the complete dimensions printed by pty-size before the SDK requests a resize."""
    # With ONLCR on both nested LXC terminals, each newline has two carriage returns.
    expected_lines = (b"24 80\n", b"24 80\r\n", b"24 80\r\r\n")
    if output.startswith(expected_lines):
        return True
    if any(line.startswith(output) for line in expected_lines):
        if eof:
            raise AssertionError(f"Native resize saw a truncated initial PTY size line: {bytes(output)!r}")
        return False
    raise AssertionError(f"Native resize saw an incorrect initial PTY size line: {bytes(output[:24])!r}")


class Reference:
    """No SDK adapter or fallback process is used by this reference path."""
    def __init__(self, library: Path):
        self.native = ctypes.CDLL(str(library.resolve()))
        ptr, integer = ctypes.c_void_p, ctypes.c_int32
        signatures = {
            "mxc_version": (ctypes.c_char_p, []),
            "mxc_spawn_json": (integer, [ctypes.c_char_p, integer, ctypes.POINTER(ptr), ctypes.POINTER(Detail)]),
            "mxc_spawn_extended_json": (integer, [ctypes.c_char_p, integer, integer, ctypes.POINTER(ptr), ctypes.POINTER(Detail)]),
            "mxc_spawn_pty_json": (integer, [ctypes.c_char_p, integer, ctypes.c_uint16, ctypes.c_uint16, ctypes.POINTER(ptr), ctypes.POINTER(Detail)]),
            "mxc_sandbox_take_native_stdio": (integer, [ptr, ctypes.POINTER(Stdio)]),
            "mxc_sandbox_try_wait": (integer, [ptr, ctypes.POINTER(integer), ctypes.POINTER(integer), ctypes.POINTER(integer)]),
            "mxc_sandbox_wait": (integer, [ptr, ctypes.POINTER(integer), ctypes.POINTER(integer)]),
            "mxc_sandbox_kill": (integer, [ptr]),
            "mxc_sandbox_pty_resize": (integer, [ptr, ctypes.c_uint16, ctypes.c_uint16]),
            "mxc_sandbox_free": (None, [ptr]),
            "mxc_native_pipe_close": (None, [ctypes.c_ssize_t]),
            "mxc_error_detail_free": (None, [ctypes.POINTER(Detail)]),
            "mxc_run_state_aware_json": (integer, [ctypes.c_char_p, integer, integer, ctypes.POINTER(StateAwareResult)]),
            "mxc_state_aware_result_free": (None, [ctypes.POINTER(StateAwareResult)]),
        }
        for name, (result, arguments) in signatures.items():
            function = getattr(self.native, name)
            function.restype, function.argtypes = result, arguments
        if self.native.mxc_version() != b"1.1.0":
            raise RuntimeError("Reference engine version differs from the candidate cohort")

    def lifecycle(self, request, dry_run):
        result = StateAwareResult()
        try:
            status = self.native.mxc_run_state_aware_json(request.encode(), int(dry_run), 0, ctypes.byref(result))
            if status != result.status:
                raise AssertionError("Native lifecycle outer and embedded statuses disagree")
            return status
        finally:
            self.native.mxc_state_aware_result_free(ctypes.byref(result))

    def run(self, request: str, *, input_length=0, input_bytes=None, pty=False, inherited=False,
            read_delay_ms=0, kill_after_ms=None, kill_after_output=None, resize=None, wait_prefix=None, timeout=45, retain=True,
            round_trip_bytes=0, on_started=None, on_io_ready=None, io_idle_timeout=None, first_reply_timeout=None):
        if resize and (not pty or not retain):
            raise ValueError("A parity resize needs the retained initial dimensions of a PTY")
        if kill_after_output is not None and (not retain or kill_after_ms is not None
                or set(kill_after_output) != {"stdout", "stderr"} or not all(kill_after_output.values())):
            raise ValueError("Output-triggered termination needs a marker on each retained pipe")
        start = time.monotonic_ns()
        handle, detail = ctypes.c_void_p(), Detail()
        descriptors = Stdio(-1, -1, -1)
        selector = selectors.DefaultSelector()
        owned = set()
        hashes = {name: hashlib.sha256() for name in ("stdout", "stderr")}
        lengths = {name: 0 for name in hashes}
        captured = {name: bytearray() for name in hashes}
        out_exit, running, timed_out = ctypes.c_int32(), ctypes.c_int32(1), ctypes.c_int32()
        terminal = killed = resized = False
        written = 0
        waiting_for_echo = False
        block = bytes(range(256)) * 256
        def release(fd):
            if fd not in owned:
                return
            try:
                selector.unregister(fd)
            except KeyError:
                pass
            self.native.mxc_native_pipe_close(fd)
            owned.remove(fd)
        try:
            encoded = request.encode("utf-8")
            if pty:
                status = self.native.mxc_spawn_pty_json(encoded, 0, 24, 80, ctypes.byref(handle), ctypes.byref(detail))
            elif inherited:
                status = self.native.mxc_spawn_extended_json(encoded, 0, 1, ctypes.byref(handle), ctypes.byref(detail))
            else:
                status = self.native.mxc_spawn_json(encoded, 0, ctypes.byref(handle), ctypes.byref(detail))
            error = {name: ctypes.string_at(getattr(detail, name)).decode("utf-8", "strict")
                     if getattr(detail, name) else None for name, _ in Detail._fields_}
            self.native.mxc_error_detail_free(ctypes.byref(detail))
            if status:
                return {"status": status, "nativeDetail": error, "elapsedNanos": time.monotonic_ns() - start}
            if not handle.value:
                raise AssertionError("Reference spawn succeeded with no native handle")
            if not inherited:
                status = self.native.mxc_sandbox_take_native_stdio(handle, ctypes.byref(descriptors))
                transferred = [getattr(descriptors, name) for name, _ in Stdio._fields_]
                owned.update(fd for fd in transferred if 0 <= fd <= 2147483647)
                if any(fd < -1 or fd > 2147483647 for fd in transferred) or len(owned) != sum(fd >= 0 for fd in transferred):
                    raise AssertionError("Reference received an invalid or duplicated owned fd")
                if status:
                    raise RuntimeError("Reference stdio transfer failed: " + str(status))
                if pty and descriptors.stderr != -1:
                    raise AssertionError("Reference PTY unexpectedly has separate stderr")
            if on_started is not None:
                on_started()
            if not inherited:
                for name, _ in Stdio._fields_:
                    fd = getattr(descriptors, name)
                    if fd < 0:
                        continue
                    os.set_blocking(fd, False)
                    if name == "stdin":
                        if input_bytes is not None:
                            input_length = len(input_bytes)
                        if input_length == 0:
                            release(fd)
                        else:
                            selector.register(fd, selectors.EVENT_WRITE, name)
                    else:
                        selector.register(fd, selectors.EVENT_READ, name)
            if on_io_ready is not None:
                on_io_ready()
            reader_ready = time.monotonic_ns()
            first_read = None
            last_progress = reader_ready
            first_delivery = None
            while not terminal or owned:
                now = time.monotonic_ns()
                elapsed = (now - start) / 1_000_000
                if (first_reply_timeout is not None and first_delivery is not None and
                        lengths["stdout"] < min(round_trip_bytes, input_length) and
                        now - first_delivery > first_reply_timeout * 1_000_000_000):
                    raise TimeoutError(f"PING_REPLY_REQUIRED_BEFORE_EOF (delivered={written}, "
                                       f"replyBytes={lengths['stdout']}, afterDelivery={now - first_delivery}ns)")
                expired = (elapsed > timeout * 1000 if io_idle_timeout is None else
                           now - last_progress > io_idle_timeout * 1_000_000_000)
                if expired:
                    reason = "Reference IO made no progress after reader readiness"
                    if io_idle_timeout is None:
                        reason = ("PING_REPLY_REQUIRED_BEFORE_EOF" if waiting_for_echo else
                                  "Reference process or output drain exceeded its explicit deadline")
                    budget = timeout if io_idle_timeout is None else io_idle_timeout
                    progress = "" if io_idle_timeout is None else f", sinceLastProgress={now - last_progress}ns"
                    raise TimeoutError(f"{reason} (budget={budget}s, beforeReaderReady={reader_ready - start}ns, "
                                       f"afterReaderReady={now - reader_ready}ns, inputBytes={written}, "
                                       f"stdoutBytes={lengths['stdout']}, stderrBytes={lengths['stderr']}, "
                                       f"terminalObserved={terminal}, openEndpoints={len(owned)}{progress})")
                trigger = kill_after_ms is not None and elapsed >= kill_after_ms
                if kill_after_output is not None:
                    trigger = all(captured[name].startswith(prefix) for name, prefix in kill_after_output.items())
                if trigger and not killed and not terminal:
                    if self.native.mxc_sandbox_kill(handle) != 0:
                        raise RuntimeError("Reference forced termination failed")
                    killed = True
                for key, _ in selector.select(0.02):
                    fd, name = key.fd, key.data
                    if name == "stdin":
                        if resize and not resized:
                            continue
                        if wait_prefix and not captured["stdout"].startswith(wait_prefix):
                            continue
                        if input_bytes is None:
                            piece = memoryview(block)[written % len(block):]
                            piece = piece[:min(len(piece), input_length - written)]
                        else:
                            piece = memoryview(input_bytes)[written:written + 65536]
                        if round_trip_bytes:
                            piece = piece[:round_trip_bytes - written % round_trip_bytes]
                        try:
                            count = os.write(fd, piece)
                        except (BlockingIOError, InterruptedError):
                            continue
                        except BrokenPipeError:
                            release(fd)
                            raise AssertionError("Reference input was not completely delivered")
                        written += count
                        if count and io_idle_timeout is not None:
                            last_progress = time.monotonic_ns()
                        if round_trip_bytes and (written % round_trip_bytes == 0 or written == input_length):
                            selector.unregister(fd)
                            waiting_for_echo = True
                            if first_reply_timeout is not None and first_delivery is None:
                                first_delivery = time.monotonic_ns()
                        elif written == input_length:
                            release(fd)
                    else:
                        read_started = time.monotonic_ns()
                        if read_started - reader_ready < read_delay_ms * 1_000_000:
                            continue
                        if first_read is None:
                            first_read = read_started
                        try:
                            data = os.read(fd, 65536)
                        except (BlockingIOError, InterruptedError):
                            continue
                        if not data:
                            if resize and not resized and name == "stdout":
                                initial_size_line(captured[name], eof=True)
                            release(fd)
                            if io_idle_timeout is not None:
                                last_progress = time.monotonic_ns()
                            continue
                        if round_trip_bytes and name == "stdout":
                            offset = lengths[name]
                            expected = bytes((offset + i) % 256 for i in range(len(data)))
                            if offset + len(data) > written or data != expected:
                                raise AssertionError("Incorrect interactive reply or unrequested bytes")
                        hashes[name].update(data)
                        lengths[name] += len(data)
                        if io_idle_timeout is not None:
                            last_progress = time.monotonic_ns()
                        if waiting_for_echo and name == "stdout" and lengths[name] == written:
                            waiting_for_echo = False
                            if written == input_length:
                                release(descriptors.stdin)
                            else:
                                selector.register(descriptors.stdin, selectors.EVENT_WRITE, "stdin")
                        if retain:
                            captured[name].extend(data)
                        if resize and not resized and name == "stdout" and initial_size_line(captured[name]):
                            if self.native.mxc_sandbox_pty_resize(handle, *resize) != 0:
                                raise RuntimeError("Reference PTY resize failed")
                            resized = True
                if not terminal:
                    status = self.native.mxc_sandbox_try_wait(handle, ctypes.byref(out_exit), ctypes.byref(running), ctypes.byref(timed_out))
                    if status:
                        raise RuntimeError("Reference native poll failed: " + str(status))
                    terminal = not running.value
                    if terminal and io_idle_timeout is not None:
                        last_progress = time.monotonic_ns()
            if kill_after_output is not None and not killed:
                raise AssertionError("Child terminated before both output markers triggered the native kill")
            # PTY wait/free runs only after natural output EOF in the reference.
            status = self.native.mxc_sandbox_wait(handle, ctypes.byref(out_exit), ctypes.byref(timed_out))
            if status:
                raise RuntimeError("Reference native finalization failed: " + str(status))
            result = {"status": 0, "exitCode": out_exit.value, "timedOut": bool(timed_out.value),
                      "elapsedNanos": time.monotonic_ns() - start, "inputBytes": written}
            if read_delay_ms:
                if first_read is None or first_read - reader_ready < read_delay_ms * 1_000_000:
                    raise AssertionError("The native reader did not hold the requested post-admission delay")
                result["postAdmissionReadHoldNanos"] = first_read - reader_ready
            for name in hashes:
                result[name + "Bytes"] = lengths[name]
                result[name + "Sha256"] = hashes[name].hexdigest()
                if retain:
                    result[name] = bytes(captured[name])
            return result
        finally:
            for fd in tuple(owned):
                release(fd)
            selector.close()
            self.native.mxc_error_detail_free(ctypes.byref(detail))
            if handle.value:
                if not terminal:
                    self.native.mxc_sandbox_kill(handle)
                self.native.mxc_sandbox_free(handle)
