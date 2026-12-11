"""ELF validation for the exact Linux MXC production cohort."""
from __future__ import annotations

import ctypes
import json
from pathlib import Path
import re
import struct

from source import PINS, command, sha256

MACHINES = {"linux-x86_64": 62, "linux-aarch64": 183}
ALLOWED_DSOS = {
    "libssl.so.3", "libcrypto.so.3", "libgcc_s.so.1", "libc.so.6", "libm.so.6",
    "libpthread.so.0", "libdl.so.2", "librt.so.1", "libatomic.so.1",
    "ld-linux-x86-64.so.2", "ld-linux-aarch64.so.1",
}


def version_tuple(value: str) -> tuple[int, ...]:
    return tuple(int(part) for part in value.split("."))


def version_requirements(text: str, needed: list[str]) -> dict[str, list[str]]:
    """Retain all required symbol versions under the DSO that supplies them."""
    result = {name: [] for name in needed}
    active = False
    current = None
    remaining = 0
    seen = set()
    for line in text.splitlines():
        if line.startswith("Version needs section "):
            active = True
            continue
        if not active:
            continue
        if line.startswith("Version "):
            break
        library = re.search(r"\bFile:\s+(\S+)\s+Cnt:\s+(\d+)\b", line)
        if library:
            if remaining:
                raise RuntimeError("Incomplete ELF dependency version inventory")
            current, count = library.groups()
            if current not in result or current in seen:
                raise RuntimeError("ELF version dependency is undeclared or duplicated: " + current)
            seen.add(current)
            remaining = int(count)
            continue
        version = re.search(r"\bName:\s+(\S+)\s+Flags:", line)
        if version:
            if current is None or remaining <= 0 or version.group(1) in result[current]:
                raise RuntimeError("Malformed ELF dependency symbol-version entry")
            result[current].append(version.group(1))
            remaining -= 1
    if not active or remaining:
        raise RuntimeError("Missing or incomplete ELF dependency version requirements")
    return {name: sorted(versions) for name, versions in result.items()}


def inspect_elf(library: Path, runtime_id: str, abi: dict) -> dict:
    header = library.read_bytes()[:64]
    if len(header) != 64 or header[:4] != b"\x7fELF" or header[4:7] != b"\x02\x01\x01":
        raise RuntimeError("Native payload is not a little-endian ELF64 object")
    if struct.unpack_from("<HH", header, 16) != (3, MACHINES[runtime_id]):
        raise RuntimeError("Native ELF machine/type does not match " + runtime_id)
    dynamic = command(["readelf", "--dynamic", "--wide", str(library)])
    if re.search(r"\((?:RPATH|RUNPATH)\)", dynamic):
        raise RuntimeError("Native ELF contains an unexpected RPATH/RUNPATH")
    needed = sorted(set(re.findall(r"\(NEEDED\).*\[([^]]+)\]", dynamic)))
    unexpected = set(needed) - ALLOWED_DSOS
    if unexpected:
        raise RuntimeError("Unreviewed native ELF dependency: " + ", ".join(sorted(unexpected)))
    versions = command(["readelf", "--version-info", "--wide", str(library)])
    requirements = version_requirements(versions, needed)
    glibc = [match.group(1) for names in requirements.values() for name in names
             if (match := re.fullmatch(r"GLIBC_(\d+\.\d+(?:\.\d+)?)", name))]
    if not glibc:
        raise RuntimeError("Missing GNU libc symbol-version requirements")
    required_glibc = max(glibc, key=version_tuple)
    symbols = command(["nm", "--dynamic", "--defined-only", "--format=posix", str(library)])
    exports = {line.split()[0].split("@")[0] for line in symbols.splitlines() if line.strip()}
    expected = {entry["id"] for entry in abi["entries"]
                if entry["kind"] == "function" and entry["required_in_linux_runtime"]}
    actual = {symbol for symbol in exports if symbol.startswith("mxc_")}
    if actual != expected:
        raise RuntimeError(f"MXC ELF export drift: missing={sorted(expected-actual)}, extra={sorted(actual-expected)}")
    if len(expected) != 48:
        raise RuntimeError("Reviewed ABI must contain exactly 48 Linux production exports")
    return {"runtimeId": runtime_id, "elfMachine": MACHINES[runtime_id],
            "requiredGlibc": required_glibc, "needed": needed, "versionRequirements": requirements,
            "exports": sorted(actual), "sha256": sha256(library)}


class ErrorDetail(ctypes.Structure):
    _fields_ = [(name, ctypes.c_void_p) for name in
                ("message_utf8", "operation_utf8", "native_code_utf8", "remediation_utf8")]


def smoke(library: Path, openssl: bool = True) -> dict:
    """Run real version, discovery and malformed-request cleanup, without a backend."""
    native = ctypes.CDLL(str(library.resolve()))
    native.mxc_version.argtypes = []
    native.mxc_version.restype = ctypes.c_char_p
    version = native.mxc_version().decode("utf-8", "strict")
    if version != PINS["nativeVersion"]:
        raise RuntimeError("Unexpected native mxc_version(): " + version)
    runtime = {}
    if openssl:
        openssl_version = native.OpenSSL_version
        openssl_version.argtypes = [ctypes.c_int]
        openssl_version.restype = ctypes.c_char_p
        openssl_number = native.OpenSSL_version_num
        openssl_number.argtypes = []
        openssl_number.restype = ctypes.c_ulong
        runtime["opensslRuntime"] = {
            "versionText": openssl_version(0).decode("utf-8", "strict"),
            "versionNumber": format(openssl_number(), "x"),
            "source": "OpenSSL symbols resolved from the loaded MXC library dependency scope",
        }
    native.mxc_string_free.argtypes = [ctypes.c_void_p]
    native.mxc_string_free.restype = None
    observations = {}
    for symbol in ("mxc_available_backends_json", "mxc_platform_support_json"):
        function = getattr(native, symbol)
        function.argtypes = []
        function.restype = ctypes.c_void_p
        pointer = function()
        if not pointer:
            raise RuntimeError(symbol + " returned a null owned result")
        try:
            observations[symbol] = json.loads(ctypes.string_at(pointer).decode("utf-8", "strict"))
        finally:
            native.mxc_string_free(pointer)
    native.mxc_spawn_json.argtypes = [ctypes.c_char_p, ctypes.c_int32,
                                     ctypes.POINTER(ctypes.c_void_p), ctypes.POINTER(ErrorDetail)]
    native.mxc_spawn_json.restype = ctypes.c_int32
    native.mxc_error_detail_free.argtypes = [ctypes.POINTER(ErrorDetail)]
    native.mxc_error_detail_free.restype = None
    native.mxc_sandbox_free.argtypes = [ctypes.c_void_p]
    native.mxc_sandbox_free.restype = None
    for _ in range(64):
        handle = ctypes.c_void_p()
        error = ErrorDetail()
        try:
            status = native.mxc_spawn_json(b"{}", 0, ctypes.byref(handle), ctypes.byref(error))
            if status != 1 or handle.value or not error.message_utf8:
                raise RuntimeError("Real malformed spawn did not preserve status/null-handle/error")
            ctypes.string_at(error.message_utf8).decode("utf-8", "strict")
        finally:
            if handle.value:
                native.mxc_sandbox_free(handle)
            native.mxc_error_detail_free(ctypes.byref(error))
        if any(getattr(error, name) for name, _ in error._fields_):
            raise RuntimeError("Error destruction did not clear every owned string")
    return {"version": version, **runtime,
            "malformedSpawnIterations": 64, "discovery": observations}
