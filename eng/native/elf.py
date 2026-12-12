"""ELF validation for the exact Linux MXC production cohort."""
from __future__ import annotations

from pathlib import Path
import re
import struct

from source import command, sha256

MACHINES = {"linux-x86_64": 62}
ALLOWED_DSOS = {
    "libssl.so.3", "libcrypto.so.3", "libgcc_s.so.1", "libc.so.6", "libm.so.6",
    "libpthread.so.0", "libdl.so.2", "librt.so.1", "libatomic.so.1",
    "ld-linux-x86-64.so.2",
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
