"""Identify the actual host when checking independently installed runtime bytes."""

import os
from pathlib import Path
import platform


def host_runtime():
    cpu = platform.machine().lower()
    cpu = {"amd64": "x86_64", "arm64": "aarch64"}.get(cpu, cpu)
    system = platform.system()
    if system == "Linux" and cpu in {"x86_64", "aarch64"}:
        return "linux-" + cpu, "native/libmxc_ffi.so"
    if system == "Darwin" and cpu == "aarch64":
        return "macos-aarch64", "native/libmxc_ffi.dylib"
    raise RuntimeError("Unsupported package consumer host: " + system + " " + cpu)


def private_temp_root():
    # On shared runners, the checkout's ancestor permissions may preclude
    # extracting native libraries. Allow an explicitly private workspace root.
    return Path(os.environ.get("MXC_PRIVATE_TMPDIR", Path.home())).resolve(strict=True)
