"""Native resource cohorts for matching-host qualification and product assembly."""
import platform

from source import PINS

MACOS = "macos-aarch64"
LINUX = "linux-x86_64"
WINDOWS = "windows-x86_64"
WINDOWS_ONLY_EXPORTS = frozenset({"mxc_probe_request_json", "mxc_probe_request_json_with_error"})
RUNTIME_SETS = {
    "linux": (LINUX,),
    "macos": (MACOS,),
    "windows": (WINDOWS,),
    "all": tuple(PINS["targets"]),
}


def host_runtime():
    return {
        ("Linux", "x86_64"): LINUX,
        ("Darwin", "arm64"): MACOS,
        ("Windows", "amd64"): WINDOWS,
        ("Windows", "x86_64"): WINDOWS,
    }.get((platform.system(), platform.machine().lower()))


def host_runtime_set():
    runtime = host_runtime()
    if runtime is None:
        raise RuntimeError("MXC packages require a supported build host")
    return runtime.split("-", 1)[0]


def library_name(runtime_id):
    if runtime_id not in PINS["targets"]:
        raise ValueError("Unknown MXC runtime: " + runtime_id)
    return {LINUX: "libmxc_ffi.so", MACOS: "libmxc_ffi.dylib", WINDOWS: "mxc_ffi.dll"}[runtime_id]
