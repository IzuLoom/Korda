package korda

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Path
import java.util.Locale
import kotlin.io.path.readBytes

/** Reports the inspected executable format, C runtime requirements and linked libraries. */
internal data class NativeBinary(val details: NativeJson, val libc: NativeJson, val dependencies: List<NativeJson>)

private val elfSystemLibraries = setOf(
    "libssl.so.3", "libcrypto.so.3", "libgcc_s.so.1", "libc.so.6", "libm.so.6",
    "libpthread.so.0", "libdl.so.2", "librt.so.1", "libatomic.so.1", "ld-linux-x86-64.so.2",
)
private val darwinSystemLibraries = setOf(
    "/usr/lib/libSystem.B.dylib", "/usr/lib/libsandbox.1.dylib", "/usr/lib/libiconv.2.dylib",
    "/System/Library/Frameworks/CoreFoundation.framework/Versions/A/CoreFoundation",
    "/System/Library/Frameworks/Security.framework/Versions/A/Security",
)
private val windowsSystemLibraries = setOf(
    "advapi32.dll", "api-ms-win-core-apiquery-l2-1-0.dll", "api-ms-win-core-console-l1-1-0.dll",
    "api-ms-win-core-errorhandling-l1-1-0.dll", "api-ms-win-core-file-l1-1-0.dll",
    "api-ms-win-core-file-l1-2-0.dll", "api-ms-win-core-handle-l1-1-0.dll", "api-ms-win-core-heap-l1-1-0.dll",
    "api-ms-win-core-interlocked-l1-1-0.dll", "api-ms-win-core-libraryloader-l1-2-1.dll",
    "api-ms-win-core-processenvironment-l1-1-0.dll", "api-ms-win-core-processthreads-l1-1-0.dll",
    "api-ms-win-core-profile-l1-1-0.dll", "api-ms-win-core-string-l1-1-0.dll",
    "api-ms-win-core-string-obsolete-l1-1-0.dll", "api-ms-win-core-synch-l1-1-0.dll",
    "api-ms-win-core-synch-l1-2-0.dll", "api-ms-win-core-sysinfo-l1-1-0.dll",
    "api-ms-win-core-sysinfo-l1-2-0.dll", "api-ms-win-security-base-l1-2-2.dll", "bcrypt.dll",
    "bcryptprimitives.dll", "combase.dll", "crypt32.dll", "kernel32.dll", "ntdll.dll", "oleaut32.dll",
    "secur32.dll", "shell32.dll", "tdh.dll", "userenv.dll", "ws2_32.dll",
)
private val windowsExports = setOf("mxc_probe_request_json", "mxc_probe_request_json_with_error")

/** Extracts the reviewed ABI exports and verifies the expected symbol count for the target. */
internal fun expectedNativeExports(abi: NativeJson, runtime: NativeRuntime): List<String> =
    nativeArray(abi["entries"]).map(::nativeObject)
        .filter { it["kind"] == "function" && (it["required_in_linux_runtime"] == true ||
            (runtime == NativeRuntime.WINDOWS && it["id"] in windowsExports)) }
        .map { nativeText(it["id"]) }.sorted()
        .also { check(it.size == if (runtime == NativeRuntime.WINDOWS) 50 else 48) }

/** Reads little-endian fields and strings from a native binary with explicit range checks. */
private class BinaryBytes(private val data: ByteArray) {
    private val bytes = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
    val size = data.size
    /** Reads an unsigned byte at the supplied file offset. */
    fun byte(offset: Int): Int = data[offset].toInt() and 255
    /** Reads an unsigned 16-bit field using the binary's byte order. */
    fun u16(offset: Int): Int = bytes.getShort(offset).toInt() and 65535
    /** Reads a signed 32-bit field using the binary's byte order. */
    fun i32(offset: Int): Int = bytes.getInt(offset)
    /** Reads an unsigned 32-bit field without sign extension. */
    fun u32(offset: Int): Long = i32(offset).toLong() and 0xffffffffL
    /** Reads a signed 64-bit field using the binary's byte order. */
    fun i64(offset: Int): Long = bytes.getLong(offset)
    /** Reads a 32-bit unsigned offset that fits inside the verifier's addressable range. */
    fun offset(offset: Int): Int = u32(offset).also { require(it <= Int.MAX_VALUE) }.toInt()
    /** Reads a nonnegative 64-bit offset that fits inside the verifier's addressable range. */
    fun wideOffset(offset: Int): Int = i64(offset).also { require(it in 0..Int.MAX_VALUE.toLong()) }.toInt()
    /** Checks region bounds without overflowing when adding the requested length. */
    fun region(start: Int, length: Int, limit: Int = size): Boolean =
        start >= 0 && length >= 0 && limit in 0..size && start <= limit - length
    /**
     * Decodes a bounded native string and rejects missing terminators, invalid UTF-8 and nonprintable
     * bytes.
     */
    fun terminated(start: Int, limit: Int): String {
        require(region(start, 1, limit)) { "Native string starts outside its section" }
        val end = (start until limit).firstOrNull { data[it] == 0.toByte() }
            ?: error("Unterminated native string")
        require(end > start) { "Empty native string" }
        val value = data.copyOfRange(start, end).decodeToString(throwOnInvalidSequence = true)
        require(value.none { it.code !in 32..126 }) { "Unexpected non-ASCII byte in native identifier" }
        return value
    }
}

/** Records one native dependency, its minimum requirement and the probe that validates it. */
private fun dependency(backend: String, component: String, requirement: String, probe: String): NativeJson =
    mapOf("backend" to backend, "component" to component, "requirement" to requirement, "probe" to probe)

/** Records a requirement for the packaged runtime's own library dependencies. */
private fun libraryDependency(component: String, requirement: String, probe: String) =
    dependency("runtime", component, requirement, probe)

/** Locates an ELF section and the table that supplies its linked records. */
private data class ElfSection(
    val type: Int, val offset: Int, val length: Int, val link: Int, val info: Int, val entrySize: Int,
) {
    /** Returns the first byte beyond this section. */
    val end: Int get() = offset + length
}

/** Collects dynamic dependencies, required symbol versions and exported functions. */
private data class ElfDynamic(val needed: List<String>, val requirements: Map<String, List<String>>, val exports: List<String>)

/** Read the dynamic ELF sections from bytes so aggregate package checking is portable. */
private fun elfDynamic(bytes: BinaryBytes): ElfDynamic {
    val start = bytes.wideOffset(40)
    val count = bytes.u16(60)
    require(start >= 64 && bytes.u16(58) == 64 && count > 0 && bytes.region(start, count * 64)) {
        "Invalid ELF section table"
    }
    val sections = List(count) { index ->
        val base = start + index * 64
        ElfSection(bytes.i32(base + 4), bytes.wideOffset(base + 24), bytes.wideOffset(base + 32),
            bytes.offset(base + 40), bytes.offset(base + 44), bytes.wideOffset(base + 56))
    }
    /** Locates a unique ELF section of the supplied type and checks its file bounds. */
    fun section(type: Int) = sections.single { it.type == type }.also {
        require(bytes.region(it.offset, it.length) && it.length > 0)
    }
    /** Creates a string lookup restricted to the ELF section's linked string table. */
    fun reader(owner: ElfSection): (Int) -> String {
        val strings = sections[owner.link]
        require(strings.type == 3 && bytes.region(strings.offset, strings.length))
        return { index ->
            require(index in 1 until strings.length)
            bytes.terminated(strings.offset + index, strings.end)
        }
    }
    val dynamic = section(6)
    require(dynamic.entrySize == 16 && dynamic.length % 16 == 0)
    val dynamicString = reader(dynamic)
    val needed = mutableListOf<String>()
    var terminated = false
    for (cursor in dynamic.offset until dynamic.end step 16) {
        val tag = bytes.i64(cursor)
        require(!terminated || tag == 0L) { "ELF has additional dynamic commands after DT_NULL" }
        when (tag) {
            0L -> terminated = true
            1L -> needed.add(dynamicString(bytes.wideOffset(cursor + 8)))
            15L, 29L -> error("Unexpected ELF RPATH or RUNPATH")
        }
    }
    require(terminated && needed.size == needed.toSet().size && needed.all { it in elfSystemLibraries }) {
        "Unexpected ELF dependencies: $needed"
    }
    val versions = section(0x6ffffffe)
    val versionString = reader(versions)
    val observed = needed.associateWith { emptyList<String>() }.toMutableMap()
    val seen = mutableSetOf<String>()
    val ranges = mutableSetOf<Int>()
    /** Reserves an aligned version record and rejects out-of-range or overlapping records. */
    fun mark(offset: Int) {
        require((offset - versions.offset) % 4 == 0 && bytes.region(offset, 16, versions.end)) {
            "Invalid ELF version record bounds"
        }
        require((offset until offset + 16 step 4).all(ranges::add)) { "Overlapping ELF version records" }
    }
    var version = versions.offset
    require(versions.info in 1..needed.size)
    repeat(versions.info) { index ->
        mark(version)
        require(bytes.u16(version) == 1)
        val requiredCount = bytes.u16(version + 2)
        val library = versionString(bytes.offset(version + 4))
        val auxiliaryDelta = bytes.offset(version + 8)
        val next = bytes.offset(version + 12)
        if (next != 0) require(next >= 16 && bytes.region(version, next, versions.end))
        require((index == versions.info - 1) == (next == 0) && library in observed && seen.add(library) &&
            auxiliaryDelta in 16..versions.end - version - 16 &&
            requiredCount in 1..(versions.end - version - auxiliaryDelta) / 16)
        var auxiliary = version + auxiliaryDelta
        val names = mutableSetOf<String>()
        repeat(requiredCount) { number ->
            mark(auxiliary)
            val name = versionString(bytes.offset(auxiliary + 8))
            val step = bytes.offset(auxiliary + 12)
            require(names.add(name) && if (number == requiredCount - 1) step == 0
                else step >= 16 && bytes.region(auxiliary, step, versions.end))
            auxiliary += step
        }
        observed[library] = names.sorted()
        version += next
    }
    val symbols = section(11)
    val symbolString = reader(symbols)
    require(symbols.entrySize == 24 && symbols.length % 24 == 0)
    val exports = (symbols.offset until symbols.end step 24).mapNotNull { cursor ->
        val offset = bytes.offset(cursor)
        if (offset == 0 || bytes.u16(cursor + 6) == 0) return@mapNotNull null
        val name = symbolString(offset)
        if (!name.startsWith("mxc_")) return@mapNotNull null
        val kind = bytes.byte(cursor + 4)
        val visibility = bytes.byte(cursor + 5) and 3
        require(kind and 15 == 2 && (kind shr 4) in 1..2 && visibility in setOf(0, 3)) { "Invalid ELF MXC export: $name" }
        name
    }.sorted()
    return ElfDynamic(needed.sorted(), observed.toSortedMap(), exports)
}

/** Verifies the Linux x64 shared object, its imports and exports, and records its runtime requirements. */
private fun inspectElf(library: Path, bytes: BinaryBytes, abi: NativeJson): NativeBinary {
    val runtime = NativeRuntime.LINUX
    require(bytes.size >= 64 && bytes.i32(0) == 0x464c457f && bytes.byte(4) == 2 &&
        bytes.byte(5) == 1 && bytes.byte(6) == 1 && bytes.u16(16) == 3 && bytes.u16(18) == 62) {
        "Expected an x86_64 little-endian ELF64 shared object"
    }
    val (needed, requirements, exports) = elfDynamic(bytes)
    val versionPattern = Regex("""GLIBC_(\d+\.\d+(?:\.\d+)?)""")
    val floor = requirements.values.flatten().mapNotNull { versionPattern.matchEntire(it)?.groupValues?.get(1) }
        .maxWithOrNull(compareBy { value ->
            val numbers = value.split('.').map(String::toLong) + 0L
            numbers[0] * 1000000 + numbers[1] * 1000 + numbers[2]
        }) ?: error("Missing GNU libc symbol-version floor")
    require(exports == expectedNativeExports(abi, runtime)) { "Native ELF production exports differ from the ABI lock" }
    val dependencies = mutableListOf(libraryDependency("GNU libc", ">=$floor", "runtime.glibc"))
    for (name in needed) {
        val versions = requirements.getValue(name)
        val constraint = if (versions.isEmpty()) " (no versioned symbol requirements)"
            else " with symbol versions " + versions.joinToString(", ")
        val probe = if (name in setOf("libssl.so.3", "libcrypto.so.3")) "runtime.openssl" else "runtime.elf"
        dependencies.add(libraryDependency(name, "Host ELF shared object $name$constraint", probe))
    }
    dependencies.addAll(listOf(
        dependency("bubblewrap", "bubblewrap", "bwrap executable and upstream-supported flags", "bubblewrap.executable"),
        dependency("bubblewrap", "user namespaces", "Kernel support and host policy permitting user namespaces", "bubblewrap.userns"),
        dependency("bubblewrap", "network namespaces", "Kernel support and host policy permitting network namespaces", "bubblewrap.netns"),
        dependency("bubblewrap", "seccomp", "Kernel seccomp filters permitted for the selected isolation policy", "bubblewrap.seccomp"),
        dependency("bubblewrap", "network helpers",
            "slirp4netns and relay tools when required by the selected network policy", "bubblewrap.network_helpers"),
        dependency("lxc", "LXC tools", "Upstream-required LXC executables discoverable", "lxc.executable"),
        dependency("lxc", "unprivileged LXC", "Configured subordinate IDs, user namespaces and LXC access", "lxc.unprivileged"),
        dependency("lxc", "privileged LXC", "Host LXC privileges and services for the selected policy", "lxc.privileged"),
    ))
    return NativeBinary(mapOf("runtimeId" to runtime.id, "elfMachine" to 62, "requiredGlibc" to floor,
        "needed" to needed, "versionRequirements" to requirements, "exports" to exports, "sha256" to nativeDigest(library)),
        mapOf("family" to "glibc", "minimumVersion" to floor), dependencies)
}

/** Locates the Mach-O symbol array and its associated string table. */
private data class MachSymbols(val offset: Int, val count: Int, val stringOffset: Int, val stringLength: Int)

/** Verifies the macOS arm64 dylib layout, load commands, dependencies and exported ABI. */
private fun inspectMachO(library: Path, bytes: BinaryBytes, abi: NativeJson): NativeBinary {
    val runtime = NativeRuntime.MACOS
    require(bytes.size >= 32 && bytes.u32(0) == 0xfeedfacfL && bytes.i32(4) == 0x0100000c && bytes.i32(12) == 6) {
        "Expected a thin arm64 Mach-O dylib"
    }
    val count = bytes.offset(16)
    val commandBytes = bytes.offset(20)
    require(bytes.region(32, commandBytes) && count <= commandBytes / 8)
    val limit = 32 + commandBytes
    var position = 32
    var installName: String? = null
    var floor: String? = null
    var symbols: MachSymbols? = null
    var definitions: Pair<Int, Int>? = null
    var uuid = false
    val needed = mutableSetOf<String>()
    repeat(count) {
        require(bytes.region(position, 8, limit)) { "Missing Mach-O load command" }
        val command = bytes.u32(position)
        val length = bytes.offset(position + 4)
        require(length >= 8 && length % 8 == 0 && bytes.region(position, length, limit)) {
            "Invalid Mach-O load command length"
        }
        val end = position + length
        when (command) {
            0xcL, 0xdL -> {
                require(length >= 24)
                val start = bytes.offset(position + 8)
                require(start in 24 until length)
                val name = bytes.terminated(position + start, end)
                if (command == 0xdL) {
                    require(installName == null)
                    installName = name
                } else require(name in darwinSystemLibraries && needed.add(name)) { "Unexpected Mach-O dependency $name" }
            }
            0x80000018L, 0x8000001cL, 0x8000001fL, 0x20L, 0x80000023L, 0x27L ->
                error("Unexpected Mach-O runtime search path or dynamic library command")
            0x1bL -> {
                require(length == 24 && !uuid && (position + 8 until end).any { bytes.byte(it) != 0 })
                uuid = true
            }
            0x32L -> {
                require(length >= 24 && floor == null && bytes.i32(position + 8) == 1)
                val version = bytes.offset(position + 12)
                require(version >= 11 shl 16)
                floor = "${version shr 16}.${version shr 8 and 255}" +
                    (if (version and 255 != 0) ".${version and 255}" else "")
            }
            0x2L -> {
                require(length == 24 && symbols == null)
                symbols = MachSymbols(bytes.offset(position + 8), bytes.offset(position + 12),
                    bytes.offset(position + 16), bytes.offset(position + 20))
            }
            0xbL -> {
                require(length == 80 && definitions == null)
                definitions = bytes.offset(position + 16) to bytes.offset(position + 20)
            }
        }
        position = end
    }
    require(position == limit && installName == "@rpath/libmxc_ffi.dylib" &&
        floor != null && uuid && "/usr/lib/libSystem.B.dylib" in needed) { "Incomplete Mach-O identity" }
    val table = requireNotNull(symbols)
    val (start, externalCount) = requireNotNull(definitions)
    require(start <= table.count - externalCount && table.count <= bytes.size / 16 &&
        bytes.region(table.offset, table.count * 16) && bytes.region(table.stringOffset, table.stringLength)) {
        "Invalid Mach-O symbol table bounds"
    }
    val exports = (start until start + externalCount).map { index ->
        val symbol = table.offset + index * 16
        val name = bytes.offset(symbol)
        val kind = bytes.byte(symbol + 4)
        require(kind and 1 != 0 && kind and 0xe == 0xe && name < table.stringLength)
        bytes.terminated(table.stringOffset + name, table.stringOffset + table.stringLength).removePrefix("_")
    }.sorted()
    require(exports == expectedNativeExports(abi, runtime)) { "Mach-O production exports differ from the ABI lock" }
    return NativeBinary(mapOf("runtimeId" to runtime.id, "minimumMacOS" to floor, "installName" to installName,
        "needed" to needed.sorted(), "exports" to exports, "sha256" to nativeDigest(library)),
        mapOf("family" to "libSystem", "minimumVersion" to floor),
        listOf(libraryDependency("macOS", ">=$floor", "runtime.dyld")) + needed.sorted().map {
            libraryDependency(it, "Apple system library $it", "runtime.dyld")
        })
}

/** Maps a PE virtual address range to its file offset and section characteristics. */
private data class PeSection(val rva: Long, val length: Long, val raw: Int, val flags: Int)

/** Verifies the Windows x64 DLL format, imports and usable ABI exports. */
private fun inspectPe(library: Path, bytes: BinaryBytes, abi: NativeJson): NativeBinary {
    val runtime = NativeRuntime.WINDOWS
    require(bytes.size >= 64 && bytes.u16(0) == 0x5a4d) { "Expected an AMD64 PE32+ DLL" }
    val pe = bytes.offset(60)
    require(pe >= 64 && bytes.region(pe, 26) && bytes.i32(pe) == 0x4550 && bytes.u16(pe + 4) == 0x8664 &&
        bytes.u16(pe + 22) and 0x2002 == 0x2002 && bytes.u16(pe + 24) == 0x20b) {
        "Expected an AMD64 PE32+ DLL"
    }
    val count = bytes.u16(pe + 6)
    val optional = pe + 24
    val optionalSize = bytes.u16(pe + 20)
    require(optionalSize >= 240 && bytes.region(optional, optionalSize) &&
        count in 1..96 && bytes.region(optional + optionalSize, count * 40)) { "Invalid PE section bounds" }
    require(bytes.u32(optional + 108) in 16L..((optionalSize - 112) / 8).toLong())
    val directories = List(16) { bytes.u32(optional + 112 + it * 8) to bytes.offset(optional + 116 + it * 8) }
    require(directories[13] == (0L to 0)) { "Unexpected PE delayed imports" }
    require(bytes.u16(optional + 40) == 10 && bytes.u16(optional + 42) == 0 &&
        bytes.u16(optional + 48) == 10 && bytes.u16(optional + 50) == 0) { "Unexpected PE deployment minimum" }
    val sections = List(count) { index ->
        val offset = optional + optionalSize + 40 * index
        val length = bytes.offset(offset + 16)
        val raw = bytes.offset(offset + 20)
        require(bytes.region(raw, length)) { "Invalid PE section data" }
        PeSection(bytes.u32(offset + 12), minOf(bytes.u32(offset + 8), length.toLong()), raw, bytes.i32(offset + 36))
    }
    /**
     * Maps a relative virtual address to a bounded raw file region and checks its executable flag when
     * needed.
     */
    fun locate(rva: Long, size: Int, executable: Boolean = false): Pair<Int, Int> {
        val section = sections.singleOrNull { rva >= it.rva && rva < it.rva + it.length && rva + size <= it.rva + it.length }
            ?: error("PE data address has no unique section")
        require(!executable || section.flags and 0x20000000 != 0)
        return (section.raw + (rva - section.rva).toInt()) to (section.raw + section.length.toInt())
    }
    /** Reads a bounded PE import or export name within its containing section. */
    fun name(rva: Long): String {
        val (offset, end) = locate(rva, 1)
        return bytes.terminated(offset, minOf(end, offset + 257))
    }
    val (debugRva, debugSize) = directories[6]
    require(debugSize > 0 && debugSize % 28 == 0)
    val debug = locate(debugRva, debugSize).first
    val debugTypes = (debug until debug + debugSize step 28).map { bytes.i32(it + 12) }.sorted()
    require(debugTypes == listOf(16) || debugTypes == listOf(13, 16)) { "Missing reproducible PE marker or found a PDB path" }
    val (exportRva, exportSize) = directories[0]
    require(exportSize >= 40)
    val exports = locate(exportRva, exportSize).first
    val expected = expectedNativeExports(abi, runtime)
    require(name(bytes.u32(exports + 12)).equals("mxc_ffi.dll", true) &&
        bytes.offset(exports + 20) == expected.size && bytes.offset(exports + 24) == expected.size) {
        "Unexpected PE export module or size"
    }
    val targets = locate(bytes.u32(exports + 28), expected.size * 4).first
    val names = locate(bytes.u32(exports + 32), expected.size * 4).first
    val ordinals = locate(bytes.u32(exports + 36), expected.size * 2).first
    for (index in expected.indices) {
        val rva = bytes.u32(targets + index * 4)
        require(rva !in exportRva until exportRva + exportSize) { "Unexpected forwarded PE export" }
        locate(rva, 1, executable = true)
        require(name(bytes.u32(names + index * 4)) == expected[index]) { "PE export differs from the ABI lock" }
    }
    require(expected.indices.map { bytes.u16(ordinals + it * 2) }.sorted() == expected.indices.toList())
    val (importRva, importSize) = directories[1]
    require(importSize > 0 && importSize % 20 == 0)
    val imports = locate(importRva, importSize).first
    val exact = mutableSetOf<String>()
    for (offset in imports until imports + importSize step 20) {
        if (offset == imports + importSize - 20) {
            require((0..16 step 4).all { bytes.i32(offset + it) == 0 }) { "Missing PE import terminator" }
        } else {
            val imported = name(bytes.u32(offset + 12))
            require(imported.lowercase(Locale.ROOT) in windowsSystemLibraries && exact.add(imported)) {
                "Unexpected or duplicate PE dependency $imported"
            }
        }
    }
    val needed = exact.map { it.lowercase(Locale.ROOT) }.distinct().sorted()
    require("kernel32.dll" in needed)
    return NativeBinary(mapOf("runtimeId" to runtime.id, "minimumWindows" to "10.0", "needed" to needed,
        "exports" to expected, "sha256" to nativeDigest(library)), mapOf("family" to "win32", "minimumVersion" to "10.0"),
        listOf(libraryDependency("Windows", ">=10.0", "runtime.pe")) + needed.map {
            libraryDependency(it, "Windows system library $it", "runtime.pe")
        })
}

/** Inspect a native library without executing it, including PE and Mach-O on the assembly host. */
internal fun inspectNativeBinary(library: Path, runtime: NativeRuntime, abi: NativeJson): NativeBinary {
    val binary = BinaryBytes(library.readBytes())
    return when (runtime) {
        NativeRuntime.LINUX -> inspectElf(library, binary, abi)
        NativeRuntime.MACOS -> inspectMachO(library, binary, abi)
        NativeRuntime.WINDOWS -> inspectPe(library, binary, abi)
    }
}
