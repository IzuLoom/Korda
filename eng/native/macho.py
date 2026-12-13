"""Verify a thin arm64 macOS dylib on either a Darwin or Linux packaging host."""
from pathlib import Path
import struct

from source import sha256


SYSTEM_LIBRARIES = {
    "/usr/lib/libSystem.B.dylib",
    "/usr/lib/libsandbox.1.dylib",
    "/usr/lib/libiconv.2.dylib",
    "/System/Library/Frameworks/CoreFoundation.framework/Versions/A/CoreFoundation",
    "/System/Library/Frameworks/Security.framework/Versions/A/Security",
}


def arm64_dylib(data):
    # mach_header_64: little-endian MH_MAGIC_64, CPU_TYPE_ARM64, MH_DYLIB.
    return len(data) >= 32 and struct.unpack_from("<II", data) == (0xfeedfacf, 0x0100000c) and (
        struct.unpack_from("<I", data, 12)[0] == 6)


def inspect_macho(library: Path, abi: dict) -> dict:
    data = library.read_bytes()
    if not arm64_dylib(data):
        raise RuntimeError("Expected a thin arm64 Mach-O dylib")
    count, size = struct.unpack_from("<II", data, 16)
    offset, limit = 32, 32 + size
    if limit > len(data):
        raise RuntimeError("Truncated Mach-O load commands")
    needed = []
    install_name = minimum = symbols = definitions = uuid = None
    for _ in range(count):
        if offset + 8 > limit:
            raise RuntimeError("Missing Mach-O load command")
        command, length = struct.unpack_from("<II", data, offset)
        if length < 8 or length % 8 or offset + length > limit:
            raise RuntimeError("Invalid Mach-O load command length")
        entry = data[offset:offset + length]
        offset += length
        if command in {0xc, 0xd}:  # LC_LOAD_DYLIB, LC_ID_DYLIB
            if length < 24:
                raise RuntimeError("Truncated Mach-O dylib command")
            start = struct.unpack_from("<I", entry, 8)[0]
            end = entry.find(b"\0", start)
            if start < 24 or end == -1:
                raise RuntimeError("Invalid Mach-O dylib name")
            name = entry[start:end].decode("utf-8", "strict")
            if command == 0xd:
                if install_name is not None:
                    raise RuntimeError("Duplicate Mach-O install name")
                install_name = name
            elif name not in SYSTEM_LIBRARIES or name in needed:
                raise RuntimeError("Unreviewed or duplicate linked Mach-O dependency: " + name)
            else:
                needed.append(name)
        elif command in {0x80000018, 0x8000001c, 0x8000001f, 0x20, 0x80000023, 0x27}:
            raise RuntimeError("Unexpected Mach-O runtime search path or dynamic library command")
        elif command == 0x1b:  # LC_UUID (required by dyld on current arm64 macOS)
            if length != 24 or uuid is not None or not any(entry[8:]):
                raise RuntimeError("Invalid Mach-O UUID")
            uuid = entry[8:]
        elif command == 0x32:  # LC_BUILD_VERSION
            if length < 24 or minimum is not None:
                raise RuntimeError("Duplicate or truncated Mach-O build version")
            platform, version = struct.unpack_from("<II", entry, 8)
            if platform != 1 or version < (11 << 16):
                raise RuntimeError("Invalid arm64 macOS build version")
            minimum = f"{version >> 16}.{(version >> 8) & 255}"
            if version & 255:
                minimum += f".{version & 255}"
        elif command == 0x2:  # LC_SYMTAB
            if length != 24 or symbols is not None:
                raise RuntimeError("Duplicate or malformed Mach-O symbol table")
            symbols = struct.unpack_from("<IIII", entry, 8)
        elif command == 0xb:  # LC_DYSYMTAB: externally defined symbols in LC_SYMTAB
            if length != 80 or definitions is not None:
                raise RuntimeError("Duplicate or malformed Mach-O dynamic symbol table")
            definitions = struct.unpack_from("<II", entry, 16)
    if (offset != limit or minimum is None or symbols is None or definitions is None or uuid is None
            or install_name != "@rpath/libmxc_ffi.dylib" or "/usr/lib/libSystem.B.dylib" not in needed):
        raise RuntimeError("Incomplete or incorrect Mach-O dylib identity")
    symoff, nsyms, stroff, strsize = symbols
    start, count = definitions
    if start + count > nsyms or symoff + 16 * nsyms > len(data) or stroff + strsize > len(data):
        raise RuntimeError("Invalid Mach-O symbol table bounds")
    exports = []
    for index in range(start, start + count):
        name_offset, kind = struct.unpack_from("<IB", data, symoff + index * 16)
        if not kind & 1 or kind & 0xe != 0xe or name_offset >= strsize:
            raise RuntimeError("Invalid external Mach-O definition")
        start_name = stroff + name_offset
        end = data.find(b"\0", start_name, stroff + strsize)
        if end == -1:
            raise RuntimeError("Unterminated Mach-O symbol name")
        name = data[start_name:end].decode("utf-8", "strict")
        exports.append(name.removeprefix("_"))
    expected = sorted(row["id"] for row in abi["entries"]
                      if row["kind"] == "function" and row["required_in_linux_runtime"])
    if len(expected) != 48 or sorted(exports) != expected:
        raise RuntimeError("Mach-O production exports differ from the reviewed 48-function ABI")
    return {"runtimeId": "macos-aarch64", "minimumMacOS": minimum, "installName": install_name,
            "needed": sorted(needed), "exports": expected, "sha256": sha256(library)}
