"""Verify the Windows AMD64 DLL without loading it on the packaging host."""
from pathlib import Path
import struct

from runtimes import WINDOWS, WINDOWS_ONLY_EXPORTS
from source import sha256


SYSTEM_LIBRARIES = frozenset({
    "advapi32.dll", "api-ms-win-core-apiquery-l2-1-0.dll", "api-ms-win-core-console-l1-1-0.dll",
    "api-ms-win-core-errorhandling-l1-1-0.dll", "api-ms-win-core-file-l1-1-0.dll",
    "api-ms-win-core-file-l1-2-0.dll", "api-ms-win-core-handle-l1-1-0.dll", "api-ms-win-core-heap-l1-1-0.dll",
    "api-ms-win-core-interlocked-l1-1-0.dll", "api-ms-win-core-libraryloader-l1-2-1.dll",
    "api-ms-win-core-processenvironment-l1-1-0.dll", "api-ms-win-core-processthreads-l1-1-0.dll",
    "api-ms-win-core-profile-l1-1-0.dll", "api-ms-win-core-string-l1-1-0.dll",
    "api-ms-win-core-string-obsolete-l1-1-0.dll", "api-ms-win-core-synch-l1-1-0.dll",
    "api-ms-win-core-synch-l1-2-0.dll", "api-ms-win-core-sysinfo-l1-1-0.dll",
    "api-ms-win-core-sysinfo-l1-2-0.dll", "api-ms-win-security-base-l1-2-2.dll", "bcrypt.dll",
    "bcryptprimitives.dll", "combase.dll", "crypt32.dll", "kernel32.dll", "ntdll.dll",
    "oleaut32.dll", "secur32.dll", "shell32.dll", "tdh.dll", "userenv.dll", "ws2_32.dll",
})


def amd64_dll(data: bytes) -> bool:
    if len(data) < 64 or data[:2] != b"MZ":
        return False
    pe = struct.unpack_from("<I", data, 60)[0]
    if pe < 64 or pe + 26 > len(data) or data[pe:pe + 4] != b"PE\0\0":
        return False
    machine = struct.unpack_from("<H", data, pe + 4)[0]
    characteristics, format_ = struct.unpack_from("<HH", data, pe + 22)
    return machine == 0x8664 and characteristics & 0x2002 == 0x2002 and format_ == 0x20b


def expected_exports(abi: dict) -> list[str]:
    return sorted(row["id"] for row in abi["entries"] if row["kind"] == "function"
                  and (row["required_in_linux_runtime"] or row["id"] in WINDOWS_ONLY_EXPORTS))


def inspect_pe(library: Path, abi: dict) -> dict:
    data = library.read_bytes()
    if not amd64_dll(data):
        raise RuntimeError("Expected an AMD64 PE32+ DLL")
    pe = struct.unpack_from("<I", data, 60)[0]
    count = struct.unpack_from("<H", data, pe + 6)[0]
    optional_size = struct.unpack_from("<H", data, pe + 20)[0]
    optional = pe + 24
    start_sections = optional + optional_size
    if optional_size < 240 or not 1 <= count <= 96 or start_sections + 40 * count > len(data):
        raise RuntimeError("Invalid PE optional header or section bounds")
    directory_count = struct.unpack_from("<I", data, optional + 108)[0]
    if not 16 <= directory_count <= (optional_size - 112) // 8:
        raise RuntimeError("Invalid PE data directory count")
    directories = [struct.unpack_from("<II", data, optional + 112 + 8 * index) for index in range(16)]
    if directories[13] != (0, 0):
        raise RuntimeError("Unexpected PE delayed imports")
    minimum = struct.unpack_from("<HH", data, optional + 40)
    subsystem_minimum = struct.unpack_from("<HH", data, optional + 48)
    if minimum != (10, 0) or subsystem_minimum != minimum:
        raise RuntimeError("Unexpected PE Windows deployment minimum")

    sections = []
    for index in range(count):
        offset = start_sections + 40 * index
        virtual_size, rva, raw_size, raw = struct.unpack_from("<IIII", data, offset + 8)
        flags = struct.unpack_from("<I", data, offset + 36)[0]
        if raw + raw_size > len(data):
            raise RuntimeError("PE section extends beyond the file")
        sections.append((rva, min(virtual_size, raw_size), raw, flags))

    def locate(rva: int, size: int, *, executable: bool = False) -> tuple[int, int]:
        matches = [(start, length, raw, flags) for start, length, raw, flags in sections
                   if start <= rva < start + length and rva + size <= start + length]
        if len(matches) != 1 or executable and not matches[0][3] & 0x20000000:
            raise RuntimeError("PE data address has no unique section of the required type")
        start, length, raw, _ = matches[0]
        return raw + rva - start, raw + length

    def read_name(rva: int) -> str:
        offset, limit = locate(rva, 1)
        end = data.find(b"\0", offset, min(limit, offset + 257))
        if end <= offset:
            raise RuntimeError("Missing or unterminated PE name")
        return data[offset:end].decode("ascii", "strict")

    def read_table(rva: int, count: int, type_: str) -> tuple:
        format_ = f"<{count}{type_}"
        return struct.unpack_from(format_, data, locate(rva, struct.calcsize(format_))[0])

    debug_rva, debug_size = directories[6]
    if not debug_size or debug_size % 28:
        raise RuntimeError("Invalid PE debug directory")
    debug = locate(debug_rva, debug_size)[0]
    debug_types = [struct.unpack_from("<I", data, entry + 12)[0] for entry in range(debug, debug + debug_size, 28)]
    # LINK may add COFF group information alongside its reproducible build marker.
    if sorted(debug_types) not in ([16], [13, 16]):
        raise RuntimeError("Expected reproducible PE build records without a PDB path")

    export_rva, export_size = directories[0]
    if export_size < 40:
        raise RuntimeError("Missing PE export directory")
    definition = locate(export_rva, export_size)[0]
    module, _, functions, names, addresses, name_table, ordinal_table = struct.unpack_from("<7I", data, definition + 12)
    expected = expected_exports(abi)
    if read_name(module).lower() != "mxc_ffi.dll" or functions != names or names != len(expected) or names != 50:
        raise RuntimeError("Unexpected PE export module or ordinal count")
    targets = read_table(addresses, functions, "I")
    for rva in targets:
        if export_rva <= rva < export_rva + export_size:
            raise RuntimeError("Unexpected forwarded PE export")
        locate(rva, 1, executable=True)
    ordinals = read_table(ordinal_table, names, "H")
    exports = [read_name(rva) for rva in read_table(name_table, names, "I")]
    if sorted(ordinals) != list(range(functions)) or exports != expected:
        raise RuntimeError("PE production exports differ from the reviewed 50-function ABI")

    import_rva, import_size = directories[1]
    if not import_size or import_size % 20:
        raise RuntimeError("Invalid PE import directory size")
    imports = locate(import_rva, import_size)[0]
    imports_by_name = set()
    for offset in range(imports, imports + import_size, 20):
        entry = struct.unpack_from("<5I", data, offset)
        if offset == imports + import_size - 20:
            if any(entry):
                raise RuntimeError("Missing PE import directory terminator")
            break
        name = read_name(entry[3])
        if name.lower() not in SYSTEM_LIBRARIES or name in imports_by_name:
            raise RuntimeError("Unreviewed or duplicate linked PE dependency: " + name)
        imports_by_name.add(name)
    # MSVC may retain separate import descriptors for different spellings of
    # the same case-insensitive Windows system DLL.
    needed = sorted({name.lower() for name in imports_by_name})
    if "kernel32.dll" not in needed:
        raise RuntimeError("Missing Windows kernel import")
    return {"runtimeId": WINDOWS, "minimumWindows": f"{minimum[0]}.{minimum[1]}",
            "needed": needed, "exports": exports, "sha256": sha256(library)}
