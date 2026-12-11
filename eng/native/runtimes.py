"""Native resource cohorts for matching-host qualification and product assembly."""
import platform

from source import PINS

MACOS = "macos-aarch64"
RUNTIME_SETS = {
    "linux": ("linux-x86_64", "linux-aarch64"),
    "macos": (MACOS,),
    "all": tuple(PINS["targets"]),
}


def host_runtime():
    machine = platform.machine()
    if platform.system() == "Darwin" and machine == "arm64":
        return MACOS
    if platform.system() == "Linux":
        return {"x86_64": "linux-x86_64", "aarch64": "linux-aarch64"}.get(machine)
    return None


def host_runtime_set():
    return "macos" if host_runtime() == MACOS else "linux"


def library_name(runtime_id):
    if runtime_id not in PINS["targets"]:
        raise ValueError("Unknown MXC runtime: " + runtime_id)
    return "libmxc_ffi.dylib" if runtime_id == MACOS else "libmxc_ffi.so"
