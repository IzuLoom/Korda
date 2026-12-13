"""Identify the actual host when checking independently installed runtime bytes."""

import os
from pathlib import Path
import platform


def host_runtime():
    cpu = platform.machine().lower()
    cpu = {"amd64": "x86_64", "arm64": "aarch64"}.get(cpu, cpu)
    system = platform.system()
    if system == "Linux" and cpu == "x86_64":
        return "linux-x86_64", "native/libmxc_ffi.so"
    if system == "Darwin" and cpu == "aarch64":
        return "macos-aarch64", "native/libmxc_ffi.dylib"
    if system == "Windows" and cpu == "x86_64":
        return "windows-x86_64", "native/mxc_ffi.dll"
    raise RuntimeError("Unsupported package consumer host: " + system + " " + cpu)


def private_temp_root():
    # On shared runners, the checkout's ancestor permissions may preclude
    # extracting native libraries. Allow an explicitly private workspace root.
    default = os.environ.get("LOCALAPPDATA") if os.name == "nt" else None
    return Path(os.environ.get("MXC_PRIVATE_TMPDIR", default or Path.home())).resolve(strict=True)


def windows_process_container(stdout):
    prefix = "WINDOWS_PROCESS_CONTAINER "
    values = [line.removeprefix(prefix) for line in stdout.splitlines() if line.startswith(prefix)]
    if values not in (["executed"], ["unavailable"]):
        raise AssertionError("Expected a single Windows ProcessContainer observation")
    return values[0]


def windows_consent(stdout):
    prefix = "WINDOWS_CONSENT_CALLBACK "
    values = [line.removeprefix(prefix) for line in stdout.splitlines() if line.startswith(prefix)]
    if values not in (["dismissed"], ["unavailable"]):
        raise AssertionError("Expected a single Windows consent callback observation")
    return values[0]
