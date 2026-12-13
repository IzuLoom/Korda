#!/usr/bin/env python3
"""Observe the pinned C ABI and ProcessContainer on a Windows x64 host."""
from __future__ import annotations

import argparse
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack, contextmanager
import ctypes
from ctypes import wintypes
import hashlib
import json
import os
from pathlib import Path
import platform
import re
import subprocess
import sys
import tempfile
import time

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "tests/integration/parity"))
from upstream import Detail, Reference, StateAwareResult, Stdio
from abi_contract import check_public_contract

STATUS_SUCCESS = 0
STATUS_MALFORMED_REQUEST = 1
STATUS_UNSUPPORTED_CONTAINMENT = 2
STATUS_BACKEND_UNAVAILABLE = 4
BACKEND = "processcontainer"
SESSION_NETWORK = {"egress": {"default": "allow"}, "ingress": {"default": "allow", "hostLoopback": "allow"}}
WORKER_TIMEOUT = 45
PAYLOAD = bytes(range(256)) * 512
MARKER = b"mxc-windows-policy-control\r\n"
SCENARIOS = ("separate", "binary", "timeout", "timeout-exact", "read-allowed", "read-denied")
PTR = ctypes.c_void_p
INT = ctypes.c_int32
STRING = ctypes.c_char_p
OUT_PTR = ctypes.POINTER(PTR)
CONSENT_PRESENTER = ctypes.CFUNCTYPE(INT, STRING, PTR)


def require(condition, description):
    if not condition:
        raise AssertionError(description)


def argument_parser(description):
    parser = argparse.ArgumentParser(description=description)
    parser.add_argument("--output", type=Path, default=ROOT / "target/windows-qualification")
    parser.add_argument("--require-processcontainer", action="store_true",
                        help="Require a usable Windows ProcessContainer runtime")
    return parser


def verify_host():
    require(platform.system() == "Windows" and platform.machine().lower() in {"amd64", "x86_64"}
            and ctypes.sizeof(PTR) == 8, "This check requires a native Windows x64 process")


def host_version():
    import winreg

    with winreg.OpenKey(winreg.HKEY_LOCAL_MACHINE, r"SOFTWARE\Microsoft\Windows NT\CurrentVersion") as key:
        revision, _ = winreg.QueryValueEx(key, "UBR")
    return platform.version() + "." + str(revision)


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def write_evidence(path, evidence):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(evidence, indent=2, sort_keys=True) + "\n", encoding="utf-8")


class Workload:
    def __init__(self, directory):
        self.exe = directory / "mxc workload.exe"
        self.marker = directory / "policy marker 界.bin"

    def build(self):
        subprocess.run(["cl.exe", "/nologo", "/W4", "/WX", "/MT", "/std:c11",
                        "/Fe:" + str(self.exe), Path(__file__).with_name("workload.c")],
                       cwd=self.exe.parent, check=True, timeout=45)
        self.marker.write_bytes(MARKER)

    def case(self, name):
        files = {"readonlyPaths": [str(self.exe)]}
        timeout = 10_000
        backend = BACKEND if name == "separate" else "process"
        if name.startswith("read-"):
            command = subprocess.list2cmdline([str(self.exe), "read", str(self.marker)])
            if name == "read-allowed":
                files["readonlyPaths"].append(str(self.marker))
            else:
                files["deniedPaths"] = [str(self.marker)]
        else:
            timed = name in {"timeout", "timeout-exact"}
            command = subprocess.list2cmdline([str(self.exe), "sleep" if timed else name])
            if timed:
                timeout = 500
        return {"version": "1.0.0", "containment": backend, "filesystem": files,
                "process": {"commandLine": command, "timeout": timeout}}


def encode(document):
    return json.dumps(document).encode("utf-8")


def error_values(detail):
    return {name: ctypes.string_at(getattr(detail, name)).decode("utf-8") for name, _ in Detail._fields_
            if getattr(detail, name)}


class WindowsReference(Reference):
    def __init__(self, library):
        super().__init__(library)
        signatures = {
            "mxc_string_free": (None, [PTR]),
            "mxc_platform_support_json": (PTR, []),
            "mxc_available_backends_json": (PTR, []),
            "mxc_probe_request_json": (PTR, [STRING]),
            "mxc_probe_request_json_with_error": (INT, [STRING, OUT_PTR, ctypes.POINTER(Detail)]),
            "mxc_telemetry_get_policy": (INT, [OUT_PTR]),
            "mxc_telemetry_get_consent": (INT, [OUT_PTR]),
            "mxc_telemetry_get_consent_status": (INT, [OUT_PTR]),
            "mxc_telemetry_needs_consent_prompt": (INT, [ctypes.POINTER(INT)]),
            "mxc_telemetry_request_consent": (INT, [STRING, CONSENT_PRESENTER, PTR, OUT_PTR]),
            "mxc_sandbox_kill_for_timeout": (INT, [PTR]),
        }
        for name, (restype, argtypes) in signatures.items():
            method = getattr(self.native, name)
            method.restype, method.argtypes = restype, argtypes
        kernel = ctypes.WinDLL("kernel32", use_last_error=True)
        self.handle_information = kernel.GetHandleInformation
        self.handle_information.restype = wintypes.BOOL
        self.handle_information.argtypes = [wintypes.HANDLE, ctypes.POINTER(wintypes.DWORD)]

    def owned(self, pointer):
        require(pointer, "Expected an owned UTF-8 result")
        try:
            return ctypes.string_at(pointer).decode("utf-8")
        finally:
            self.native.mxc_string_free(pointer)

    def out_string(self, method):
        result = PTR()
        require(method(ctypes.byref(result)) == STATUS_SUCCESS, "Owned-string operation failed")
        return self.owned(result)

    def probe(self, document, expected=STATUS_SUCCESS):
        output, detail = PTR(), Detail()
        try:
            status = self.native.mxc_probe_request_json_with_error(document, ctypes.byref(output), ctypes.byref(detail))
            require(status == expected, f"Request probe returned {status}, expected {expected}: {error_values(detail)}")
            if status:
                require(not output.value and detail.message, "Probe failure must return an owned structured error")
                require(not self.native.mxc_probe_request_json(document), "Compatibility probe must return null")
                return error_values(detail)
            require(not error_values(detail), "Successful probe returned error detail")
            value = json.loads(self.owned(output))
            require(isinstance(value["probes"], dict) and isinstance(value["warnings"], list), value)
            return value
        finally:
            self.native.mxc_error_detail_free(ctypes.byref(detail))
            require(not error_values(detail), "Probe error free must clear owned pointers")

    def discovery(self, document):
        support = json.loads(self.owned(self.native.mxc_platform_support_json()))
        backends = json.loads(self.owned(self.native.mxc_available_backends_json()))
        default = self.probe(None)
        exact = self.probe(encode(document))
        self.probe(b"{}", STATUS_MALFORMED_REQUEST)
        self.probe(encode(document | {"containment": "bubblewrap"}), STATUS_UNSUPPORTED_CONTAINMENT)
        require(json.loads(self.owned(self.native.mxc_probe_request_json(None))) == default,
                "Default and compatibility probe results differ")
        require(type(support["isSupported"]) is bool and isinstance(support["availableMethods"], list), support)
        process = next((entry for entry in backends if entry["backend"] == BACKEND), None)
        require((BACKEND in support["availableMethods"]) == bool(process), (support, backends))
        if exact.get("tier"):
            require(process and support["isSupported"], "A usable tier must be present in discovery")
        return support, backends, exact

    def telemetry(self):
        consent = self.out_string(self.native.mxc_telemetry_get_consent)
        policy = self.out_string(self.native.mxc_telemetry_get_policy)
        snapshot = json.loads(self.out_string(self.native.mxc_telemetry_get_consent_status))
        prompt = INT(-1)
        require(consent in {"granted", "denied", "undetermined"} and consent == snapshot["effectiveState"],
                "The Windows effective telemetry consent must match its snapshot")
        require(policy in {"allowed", "blocked", "unrestricted"} and policy == snapshot["policy"],
                "The Windows administrative policy must match its snapshot")
        require(self.native.mxc_telemetry_needs_consent_prompt(ctypes.byref(prompt)) == STATUS_SUCCESS
                and prompt.value in {0, 1}, "The native prompt-needed query must return a boolean")
        presentations = []
        context = ctypes.pointer(prompt)

        @CONSENT_PRESENTER
        def dismiss(document, cookie):
            presentations.append((document, cookie))
            return 2  # MXC_TELEMETRY_CONSENT_DECISION_DISMISSED

        response = PTR()
        status = self.native.mxc_telemetry_request_consent(b"en-US", dismiss, context, ctypes.byref(response))
        require(status == STATUS_SUCCESS, f"Consent request failed with status {status}")
        outcome = json.loads(self.owned(response))
        action = outcome.pop("result")
        expected = "policyBlocked" if policy == "blocked" else "alreadyGranted" if consent == "granted" else "dismissed"
        require(action == expected and outcome == snapshot and len(presentations) == int(action == "dismissed"),
                "Dismissed consent must preserve the native state and only use the presenter when eligible")
        for document, cookie in presentations:
            observed = json.loads(document)
            require(cookie == ctypes.addressof(prompt) and observed["locale"] == "en-US" and observed["title"]["text"],
                    "Telemetry presenter did not receive its borrowed prompt and original context")
        return {"consent": consent, "policy": policy, "needsPrompt": bool(prompt.value),
                "requestResult": action, "presentations": len(presentations)}

    @contextmanager
    def spawn(self, document, *, expected=STATUS_SUCCESS, pty=False, experimental=False):
        sandbox, detail = PTR(), Detail()
        try:
            if pty:
                status = self.native.mxc_spawn_pty_json(document, 0, 24, 80, ctypes.byref(sandbox), ctypes.byref(detail))
            else:
                status = self.native.mxc_spawn_json(document, int(experimental),
                                                    ctypes.byref(sandbox), ctypes.byref(detail))
            error = error_values(detail)
            require(status == expected, f"Expected spawn status {expected}, received {status}: {error}")
            if status:
                require(not sandbox.value and detail.message, "Failed spawn returned a handle or omitted its error")
                yield error
            else:
                require(sandbox.value and not error, "Successful spawn omitted its handle or returned error detail")
                yield sandbox
        except BaseException:
            if sandbox.value:
                self.native.mxc_sandbox_kill(sandbox)
            raise
        finally:
            self.native.mxc_error_detail_free(ctypes.byref(detail))
            if sandbox.value:
                self.native.mxc_sandbox_free(sandbox)

    def close_pipe(self, handle):
        self.native.mxc_native_pipe_close(handle)
        if handle:
            flags = wintypes.DWORD()
            require(not self.handle_information(handle, ctypes.byref(flags)) and ctypes.get_last_error() == 6,
                    "mxc_native_pipe_close left a transferred HANDLE open")

    def pipes(self, sandbox, pty, stack, has_input):
        import msvcrt

        handles = Stdio(-1, -1, -1)
        status = self.native.mxc_sandbox_take_native_stdio(sandbox, ctypes.byref(handles))
        require(status == STATUS_SUCCESS, f"Unable to take native pipe HANDLEs: {status}")
        pending = {h for h in (handles.stdin, handles.stdout, handles.stderr) if h}
        try:
            require(handles.stdin and handles.stdout and bool(handles.stderr) != pty
                    and -1 not in pending and len(pending) == (2 if pty else 3), "Invalid native pipe HANDLEs")
            again = Stdio(-1, -1, -1)
            require(self.native.mxc_sandbox_take_native_stdio(sandbox, ctypes.byref(again))
                    == STATUS_BACKEND_UNAVAILABLE and (again.stdin, again.stdout, again.stderr) == (0, 0, 0),
                    "Second take must fail and reset every Windows output slot to the absent sentinel")
            streams = []
            for index, handle in enumerate((handles.stdin, handles.stdout, handles.stderr)):
                if not handle or (index == 0 and not has_input):
                    self.close_pipe(handle)
                    pending.discard(handle)
                    streams.append(None)
                    continue
                mode = "wb" if index == 0 else "rb"
                fd = msvcrt.open_osfhandle(handle, os.O_BINARY | getattr(os, "O_NOINHERIT", 0))
                pending.remove(handle)
                streams.append(stack.enter_context(os.fdopen(fd, mode, buffering=0)))
            return streams
        finally:
            for handle in pending:
                self.close_pipe(handle)

    def result(self, sandbox):
        exit_code, timed_out = INT(), INT()
        status = self.native.mxc_sandbox_wait(sandbox, ctypes.byref(exit_code), ctypes.byref(timed_out))
        require(status == STATUS_SUCCESS and timed_out.value in {0, 1}, f"Invalid wait result: {status}")
        return exit_code.value, bool(timed_out.value)

    def run_case(self, document, name):
        with self.spawn(encode(document)) as sandbox, ExitStack() as stack:
            stdin, stdout, stderr = self.pipes(sandbox, False, stack, name == "binary")
            # Drain both outputs concurrently while the child may be blocked on stdin or stdout.
            with ThreadPoolExecutor(max_workers=2) as workers:
                out_read = workers.submit(stdout.read)
                err_read = workers.submit(stderr.read)
                try:
                    if stdin is not None:
                        with stdin:
                            pending = memoryview(PAYLOAD)
                            while pending:
                                written = stdin.write(pending)
                                require(written, "Failed to write the binary input payload")
                                pending = pending[written:]
                    exit_code, timed = self.result(sandbox)
                    out = out_read.result(timeout=WORKER_TIMEOUT)
                    err = err_read.result(timeout=WORKER_TIMEOUT)
                except BaseException:
                    self.native.mxc_sandbox_kill(sandbox)
                    raise
        expected = {
            "separate": (7, False, b"out\r\n", b"err\r\n"),
            "binary": (0, False, PAYLOAD, b""),
            "timeout": (-1, True, b"", b""),
            "timeout-exact": (-1, True, b"", b""),
            "read-allowed": (0, False, MARKER, b""),
            "read-denied": (5, False, b"", b"open failed\r\n"),
        }
        require((exit_code, timed, out, err) == expected[name],
                f"{name}: exit {exit_code}, timed out {timed}, stdout {out[:60]!r}, stderr {err[:60]!r}")
        return {"exitCode": exit_code, "timedOut": timed, "stdoutSha256": sha256(out), "stderrSha256": sha256(err)}


def polled_timeout_contract(reference, workload):
    with reference.spawn(encode(workload.case("timeout"))) as sandbox:
        # Blocking wait applies the configured timeout, while ProcessContainer polling does not.
        time.sleep(0.75)
        exit_code, running, timed_out = INT(), INT(), INT()
        status = reference.native.mxc_sandbox_try_wait(sandbox, ctypes.byref(exit_code), ctypes.byref(running),
                                                       ctypes.byref(timed_out))
        require((status, running.value, timed_out.value) == (STATUS_SUCCESS, 1, 0),
                "The pinned ProcessContainer poll should still observe the live child")
        require(reference.native.mxc_sandbox_kill_for_timeout(sandbox) == STATUS_SUCCESS,
                "The native caller timeout could not terminate the child")
        require(reference.result(sandbox) == (-1, True), "Wait did not preserve caller-triggered timeout")
    return {"stillRunningPastTimeoutWhenPolled": True, "killForTimeout": {"exitCode": -1, "timedOut": True}}


def isolation_session_dry_run(reference, available):
    request = {"version": "1.0.0", "phase": "provision", "containment": "isolation_session",
               "network": SESSION_NETWORK}
    outcome = StateAwareResult()
    try:
        status = reference.native.mxc_run_state_aware_json(encode(request), 1, 0, ctypes.byref(outcome))
        expected = STATUS_SUCCESS if available else STATUS_BACKEND_UNAVAILABLE
        require(status == outcome.status == expected,
                f"IsolationSession dry-run returned {status}/{outcome.status}, expected {expected}")
        if status:
            require(outcome.error.message and not outcome.response,
                    "Unavailable IsolationSession dry-run must return structured owned error")
            return {"dryRunStatus": status, "dryRunDetail": error_values(outcome.error)}
        require(outcome.response and not error_values(outcome.error), "Expected an owned dry-run response")
        response = json.loads(ctypes.string_at(outcome.response))
        require(response == {"result": {}}, "Expected the empty IsolationSession dry-run envelope")
        return {"dryRunStatus": status, "dryRunResponse": response}
    finally:
        reference.native.mxc_state_aware_result_free(ctypes.byref(outcome))
        require(not outcome.response and not error_values(outcome.error), "Dry-run result free must clear owned pointers")


def optional_backends(reference, backends, observe_optional):
    """Observe release-binary features using only a local System32 command."""
    available = {entry["backend"] for entry in backends}
    session_available = "isolation_session" in available
    records = {"isolation_session": isolation_session_dry_run(reference, session_available)}
    if not observe_optional:
        return records
    cmd = subprocess.list2cmdline([str(Path(os.environ["SystemRoot"]) / "System32/cmd.exe")])
    request = {"version": "1.0.0", "process": {"commandLine": cmd + " /d /c exit 0", "timeout": 10_000}}
    if session_available:
        session = request | {"containment": "isolation_session", "network": SESSION_NETWORK}
        with reference.spawn(encode(session)) as sandbox:
            require(reference.result(sandbox) == (0, False), "IsolationSession pipe process did not exit zero")
        console_command = cmd + (
            ' /d /s /c "mode con & echo MXC-INITIAL & set /p token= & mode con & echo MXC-RESIZED 1>&2"')
        session = session | {"process": {"commandLine": console_command, "timeout": 10_000}}
        with reference.spawn(encode(session), pty=True) as sandbox, ExitStack() as stack:
            stdin, stdout, _ = reference.pipes(sandbox, True, stack, True)
            before = bytearray()
            while b"MXC-INITIAL" not in before:
                byte = stdout.read(1)
                require(byte, f"IsolationSession PTY exited without its initial marker: {before!r}")
                before.extend(byte)
            require(reference.native.mxc_sandbox_pty_resize(sandbox, 37, 92) == STATUS_SUCCESS, "ConPTY resize failed")
            stdin.write(b"x\r")
            after = stdout.read()
            require(reference.result(sandbox) == (0, False), "IsolationSession PTY did not exit zero")
        console = re.compile(br"\x1b\[[0-?]*[ -/]*[@-~]")
        require(re.search(br"\s24\r\n[^\r\n]+:\s+80(?:\r\n|$)", console.sub(b"", before)),
                "The initial IsolationSession dimensions differ from 80x24")
        require(b"MXC-RESIZED" in after
                and re.search(br"\s37\r\n[^\r\n]+:\s+92(?:\r\n|$)", console.sub(b"", after)),
                "The resized IsolationSession dimensions differ from 92x37 or stderr was omitted")
        records["isolation_session"].update(pipeExitCode=0, ptyExitCode=0, ptyMerged=True,
                                            terminalSizes=[[80, 24], [92, 37]])
    if "hyperlight" in available:
        hyperlight = request | {"version": "1.1.0-alpha", "containment": "hyperlight"}
        with reference.spawn(encode(hyperlight), expected=STATUS_UNSUPPORTED_CONTAINMENT,
                             experimental=True) as error:
            records["hyperlight"] = {"streamingStatus": STATUS_UNSUPPORTED_CONTAINMENT, "detail": error}
    return records


def qualification(library, workload, strict, observe_optional):
    reference = WindowsReference(library)
    control = workload.case("separate")
    support, backends, probe = reference.discovery(control)
    records = {}
    telemetry = reference.telemetry()
    rejections = {}
    with reference.spawn(b"{}", expected=STATUS_MALFORMED_REQUEST) as error:
        rejections["malformed"] = {"status": STATUS_MALFORMED_REQUEST, "detail": error}
    with reference.spawn(encode(control | {"containment": "bubblewrap"}),
                         expected=STATUS_UNSUPPORTED_CONTAINMENT) as error:
        rejections["foreignBackend"] = {"status": STATUS_UNSUPPORTED_CONTAINMENT, "detail": error}
    process = next((entry for entry in backends if entry["backend"] == BACKEND), {})
    if probe.get("tier"):
        for name in SCENARIOS:
            if name == "read-denied" and "filesystemDeniedPaths" not in process.get("capabilities", []):
                continue
            records[name] = reference.run_case(workload.case(name), name)
        with reference.spawn(encode(control), pty=True,
                             expected=STATUS_UNSUPPORTED_CONTAINMENT) as error:
            records["pty-unsupported"] = error
    else:
        require(probe.get("error"), "A missing ProcessContainer tier must have a native reason")
        with reference.spawn(encode(control), expected=STATUS_BACKEND_UNAVAILABLE) as error:
            records["backend-unavailable"] = error
        require(not strict, f"ProcessContainer requires a host with a usable native tier: {probe['error']}")
    contract = check_public_contract(reference, workload, process_available=bool(probe.get("tier")))
    if probe.get("tier"):
        contract["polledTimeout"] = polled_timeout_contract(reference, workload)
    optional = optional_backends(reference, backends, observe_optional)
    return {"host": host_version(), "nativeVersion": "1.1.0", "librarySha256": sha256(library.read_bytes()),
            "platformSupport": support, "backends": backends, "requestProbe": probe,
            "telemetry": telemetry, "observations": records, "rejections": rejections,
            "abiContract": contract, "optionalBackends": optional}


def main():
    parser = argument_parser(__doc__)
    parser.add_argument("--library", required=True, type=Path)
    parser.add_argument("--fixture-dir", type=Path, help=argparse.SUPPRESS)
    parser.add_argument("--evidence", type=Path)
    parser.add_argument("--observe-optional-backends", action="store_true",
                        help="Attempt applicable optional routes reported by the official release")
    args = parser.parse_args()
    verify_host()
    library = args.library.resolve(strict=True)
    output = args.output.resolve()
    output.mkdir(parents=True, exist_ok=True)
    with ExitStack() as stack:
        work = args.fixture_dir
        if work is None:
            work = Path(stack.enter_context(tempfile.TemporaryDirectory(prefix="native-", dir=output)))
            workload = Workload(work)
            workload.build()
        else:
            workload = Workload(work.resolve(strict=True))
        evidence = qualification(library, workload, args.require_processcontainer, args.observe_optional_backends)
    if args.evidence:
        write_evidence(args.evidence, evidence)
    print(f"Windows {evidence['host']} x64 MXC C ABI 1.1.0 SHA-256 {evidence['librarySha256']}. "
          f"ProcessContainer observations: {', '.join(evidence['observations'])}")


if __name__ == "__main__":
    main()
