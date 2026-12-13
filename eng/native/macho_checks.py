"""Matching-host positive and negative checks against the actual staged dylib."""
import ctypes
from pathlib import Path
import re

from macho import inspect_macho
from source import command


def check_dylib(output: Path, directory: Path, abi: dict, rejected) -> None:
    output.mkdir(parents=True, exist_ok=True)
    library = directory / "native/libmxc_ffi.dylib"
    # dyld_info reads the export trie independently of the cross-host symbol-table reader.
    listing = command(["xcrun", "dyld_info", "-exports", str(library)])
    observed = re.findall(r"^\s*0x[0-9A-Fa-f]+\s+_(\S+)", listing, re.M)
    expected = sorted(row["id"] for row in abi["entries"] if row.get("required_in_linux_runtime"))
    if sorted(observed) != expected:
        raise AssertionError("Mach-O dyld exports differ from the production ABI")
    native = ctypes.CDLL(str(library.resolve()))
    for row in abi["entries"]:
        if row["kind"] == "function":
            if hasattr(native, row["id"]) != row["required_in_linux_runtime"]:
                raise AssertionError("Unexpected dyld symbol availability for " + row["id"])
    data = library.read_bytes()
    invalid = output / "invalid.dylib"
    for original, replacement in (
            (b"/usr/lib/libSystem.B.dylib", b"/tmp/bad/libSystem.B.dylib"),
            (b"@rpath/libmxc_ffi.dylib", b"/build/libmxc_ffi.dylib"),
            (b"_mxc_version\0", b"_bad_version\0")):
        if original not in data:
            raise AssertionError("Missing Mach-O fixture input")
        invalid.write_bytes(data.replace(original, replacement))
        rejected(lambda: inspect_macho(invalid, abi), "wrong Mach-O dependency, identity or symbol")
    invalid.write_bytes(data[:32])
    rejected(lambda: inspect_macho(invalid, abi), "a truncated Mach-O file")
    invalid.write_bytes(data[:4] + b"\x07\x00\x00\x01" + data[8:])
    rejected(lambda: inspect_macho(invalid, abi), "a wrong Mach-O CPU")
    print("Mach-O validation rejected changed dependency, identity, export, size and CPU; all 55 symbol dispositions matched dyld")
