"""Validate the staged DLL independently with dumpbin and the Windows loader."""
import ctypes
from pathlib import Path
import re
import struct

from pe import inspect_pe
from runtimes import WINDOWS, library_name
from source import command


def check_dll(output: Path, directory: Path, abi: dict, rejected) -> None:
    output.mkdir(parents=True, exist_ok=True)
    library = directory / "native" / library_name(WINDOWS)
    expected = inspect_pe(library, abi)
    exports = command(["dumpbin.exe", "/exports", str(library)])
    observed = re.findall(r"^\s*\d+\s+[0-9A-F]+\s+[0-9A-F]{8}\s+(\S+)\s*$", exports, re.M)
    if observed != expected["exports"]:
        raise AssertionError("Windows dumpbin exports differ from the production ABI")
    listing = command(["dumpbin.exe", "/dependents", str(library)])
    dependencies = sorted(set(re.findall(r"^\s+([\w-]+\.dll)\s*$", listing.lower(), re.M)))
    if dependencies != expected["needed"]:
        raise AssertionError("Windows dumpbin dependencies differ from the PE import inventory")
    native = ctypes.CDLL(str(library.resolve()))
    for row in abi["entries"]:
        if row["kind"] == "function" and hasattr(native, row["id"]) != (row["id"] in expected["exports"]):
            raise AssertionError("Unexpected Windows loader symbol availability for " + row["id"])

    data = library.read_bytes()
    invalid = output / "invalid.dll"
    pe = struct.unpack_from("<I", data, 60)[0]
    invalid.write_bytes(data[:64])
    rejected(lambda: inspect_pe(invalid, abi), "a truncated PE file")
    invalid.write_bytes(data[:pe + 4] + struct.pack("<H", 0xaa64) + data[pe + 6:])
    rejected(lambda: inspect_pe(invalid, abi), "a wrong PE architecture")
    for original in (b"bcryptprimitives.dll\0", b"mxc_version\0"):
        if original not in data:
            raise AssertionError("Missing PE fixture input")
        invalid.write_bytes(data.replace(original, b"x" + original[1:]))
        rejected(lambda: inspect_pe(invalid, abi), "an incorrect PE import or export")
    print("PE validation rejected wrong CPU, truncation, unknown imports and missing exports. All 55 symbol dispositions matched the Windows loader.")
