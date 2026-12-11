#!/usr/bin/env python3
"""Exercise the pinned MXC C ABI and Seatbelt on an Apple Silicon host."""
import argparse
import ctypes
import hashlib
import json
from pathlib import Path
import platform
import shlex
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "tests/integration/parity"))
from upstream import Reference


def require(condition, description):
    if not condition:
        raise AssertionError(description)


def request(containment, command, timeout=10_000):
    return json.dumps({"version": "1.0.0", "containment": containment,
                       "process": {"commandLine": command, "timeout": timeout}})


def discovery(native):
    ptr = ctypes.c_void_p
    native.mxc_string_free.argtypes = [ptr]
    native.mxc_string_free.restype = None

    def owned(pointer):
        require(pointer, "Expected an owned native string")
        try:
            return ctypes.string_at(pointer).decode("utf-8")
        finally:
            native.mxc_string_free(pointer)

    def query(name):
        method = getattr(native, name)
        method.argtypes, method.restype = [], ptr
        return json.loads(owned(method()))

    support = query("mxc_platform_support_json")
    require(support["isSupported"] is True and "seatbelt" in support["availableMethods"], support)
    backends = query("mxc_available_backends_json")
    require(any(backend["backend"] == "seatbelt" for backend in backends), backends)

    def out_string(name, arguments=(), types=()):
        method = getattr(native, name)
        method.argtypes, method.restype = [*types, ctypes.POINTER(ptr)], ctypes.c_int32
        result = ptr()
        require(method(*arguments, ctypes.byref(result)) == 0, name)
        return owned(result)

    for name in ("mxc_telemetry_get_consent", "mxc_telemetry_get_policy"):
        require(out_string(name) == "not-applicable", name)
    status = json.loads(out_string("mxc_telemetry_get_consent_status"))
    require(status["effectiveState"] == status["policy"] == "not-applicable", status)
    presenter = ctypes.CFUNCTYPE(ctypes.c_int32, ctypes.c_char_p, ptr)
    calls = []

    @presenter
    def present(prompt, context):
        calls.append(True)
        return -1

    consent = json.loads(out_string("mxc_telemetry_request_consent", (None, present, None),
                                    (ctypes.c_char_p, presenter, ptr)))
    require(consent["result"] == "notApplicable" and not calls, consent)
    withdraw = json.loads(out_string("mxc_telemetry_withdraw_consent"))
    require(withdraw["result"] == "notApplicable", withdraw)
    native.mxc_telemetry_needs_consent_prompt.argtypes = [ctypes.POINTER(ctypes.c_int32)]
    native.mxc_telemetry_needs_consent_prompt.restype = ctypes.c_int32
    needs_prompt = ctypes.c_int32(-1)
    require(native.mxc_telemetry_needs_consent_prompt(ctypes.byref(needs_prompt)) == 0
            and needs_prompt.value == 0, "macOS telemetry prompt")


def observation(result):
    return (str(result["exitCode"]), str(result["timedOut"]).lower(), result["stdoutSha256"], result["stderrSha256"])


def seatbelt(reference, marker):
    observed = {}
    result = reference.run(request("seatbelt", '/bin/sh -c "echo out; echo err >&2; exit 7"'))
    require(result["status"] == 0 and result["exitCode"] == 7 and not result["timedOut"]
            and result["stdout"] == b"out\n" and result["stderr"] == b"err\n", "Separate streams and exit status")

    observed["separate"] = observation(result)
    payload = bytes(range(256)) * 512
    result = reference.run(request("process", "/bin/cat"), input_bytes=payload)
    require(result["status"] == 0 and result["exitCode"] == 0 and not result["timedOut"]
            and result["stdout"] == payload and result["stderr"] == b"", "Host process route and binary pipe round trip")

    observed["binary"] = observation(result)
    # Wait for the child's initial dimensions before sending input so it can observe the resize.
    result = reference.run(request("seatbelt", "/bin/stty -echo; /bin/stty size; read line; /bin/stty size"),
                           pty=True, input_bytes=b"x\n", resize=(37, 92))
    require(result["status"] == 0 and result["exitCode"] == 0 and not result["timedOut"]
            and b"37 92" in result["stdout"].splitlines() and result["stderr"] == b"", "PTY resize")

    observed["pty"] = observation(result)
    result = reference.run(request("seatbelt", "/bin/sleep 10", timeout=200))
    require(result["status"] == 0 and result["timedOut"] and result["exitCode"] == -1, "Seatbelt timeout")
    observed["timeout"] = observation(result)
    for document, status in (("{}", 1), (request("bubblewrap", "/usr/bin/true"), 2)):
        result = reference.run(document)
        require(result["status"] == status and result["nativeDetail"]["message"], "Native configuration/backend error")
    for policy, name in (("readonlyPaths", "read-allowed"), ("deniedPaths", "read-denied")):
        document = json.loads(request("process", "/bin/cat " + shlex.quote(str(marker))))
        document["filesystem"] = {policy: [str(marker)]}
        result = reference.run(json.dumps(document))
        require(result["status"] == 0 and not result["timedOut"], name)
        if name == "read-allowed":
            require(result["exitCode"] == 0 and result["stdout"] == marker.read_bytes(), name)
        else:
            require(result["exitCode"] != 0 and not result["stdout"] and result["stderr"], name)
        observed[name] = observation(result)
    return observed


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--library", required=True, type=Path)
    library = parser.parse_args().library.resolve(strict=True)
    if platform.system() != "Darwin" or platform.machine() != "arm64":
        raise SystemExit("This check requires an Apple Silicon macOS host")
    subprocess.run(["cc", "-std=c11", "-Wall", "-Wextra", "-Werror", "-fsyntax-only",
                    ROOT / "tests/io/posix_probe.c"], check=True)
    abi = json.loads((ROOT / "eng/native/native-abi.json").read_text())
    expected = {entry["id"] for entry in abi["entries"] if entry.get("required_in_linux_runtime")}
    symbols = subprocess.check_output(["nm", "-gUj", library], text=True)
    exported = {symbol[1:] for symbol in symbols.splitlines() if symbol.startswith("_mxc_")}
    require(exported == expected, f"Missing {sorted(expected - exported)}, extra {sorted(exported - expected)}")
    reference = Reference(library)
    discovery(reference.native)
    with tempfile.TemporaryDirectory() as work:
        marker = Path(work).resolve() / "policy-marker"
        marker.write_bytes(b"seatbelt-policy-control\n")
        seatbelt(reference, marker)
    print(f"Passed macOS {platform.mac_ver()[0]} {platform.machine()} MXC 1.1.0, {len(exported)} exports; "
          f"discovery, telemetry, Seatbelt pipes, exit, PTY resize, timeout, file allow/deny and errors; "
          f"dylib SHA-256 {hashlib.sha256(library.read_bytes()).hexdigest()}")


if __name__ == "__main__":
    main()
