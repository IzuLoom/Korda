package korda

import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.Manifest
import java.util.zip.ZipInputStream

/** Per-class inspection observation produced by [inspectJarFloor]. */
internal data class SelectedClassVersion(
    val logicalPath: String,
    val archiveEntry: String,
    val selectedRelease: Int?,
    val minorVersion: Int,
    val majorVersion: Int,
)

/** Summary of a verified JAR bytecode floor check at a specific target Java release. */
internal data class FloorInspectionReport(
    val jarPath: Path,
    val floor: Int,
    val multiRelease: Boolean,
    val archiveSha256: String,
    val classes: Map<String, SelectedClassVersion>,
)

private val versionEntryRegex = Regex("^META-INF/versions/([^/]+)/(.+)$")
private val canonicalVersionRegex = Regex("^[1-9][0-9]*$")

/**
 * Inspects a JAR archive against consumer bytecode floor [floor] without mutating the file.
 *
 * Rejects duplicate raw or logical entries, unsafe paths, truncated (<8-byte) class headers,
 * invalid 0xCAFEBABE magic, preview minor version 65535, and unsigned major versions exceeding
 * `floor + 44`. Multi-release overrides under `META-INF/versions/<n>/` apply only when the
 * manifest declares `Multi-Release: true`.
 */
internal fun inspectJarFloor(jarPath: Path, floor: Int): FloorInspectionReport {
    require(floor >= 9) { "Unsupported Java release floor: $floor" }
    val (_, shaBefore) = streamHashRegularFile(jarPath)
    val maxMajor = floor + 44
    try {
        val rawEntries = linkedMapOf<String, ByteArray>()
        ZipInputStream(Files.newInputStream(jarPath).buffered()).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val name = entry.name
                require(isSafeArchiveEntryName(name)) { "Unsafe archive entry path in $jarPath: $name" }
                require(name !in rawEntries) { "Duplicate archive entry '$name' in $jarPath" }
                rawEntries[name] = if (entry.isDirectory) ByteArray(0) else zis.readAllBytes()
                zis.closeEntry()
            }
        }

        val manifestBytes = rawEntries["META-INF/MANIFEST.MF"]
        val multiRelease = if (manifestBytes != null) {
            val manifest = Manifest(ByteArrayInputStream(manifestBytes))
            manifest.mainAttributes.getValue("Multi-Release")?.trim()?.equals("true", ignoreCase = true) == true
        } else {
            false
        }

        // Map (logicalPath -> (releaseVersionOrNull -> Pair(rawEntryName, bytes)))
        val grouped = linkedMapOf<String, MutableMap<Int?, Pair<String, ByteArray>>>()
        for ((name, bytes) in rawEntries) {
            if (name.endsWith('/')) continue
            val match = versionEntryRegex.matchEntire(name)
            if (match != null) {
                val rawVersion = match.groupValues[1]
                val logical = match.groupValues[2]
                if (!multiRelease) continue
                val numeric = rawVersion.toIntOrNull()
                    ?: throw IllegalArgumentException("Non-numeric multi-release directory '$rawVersion' in $jarPath ($name)")
                require(numeric >= 9) { "Multi-release version must be >= 9 in $jarPath ($name)" }
                require(canonicalVersionRegex.matches(rawVersion)) {
                    "Non-canonical or aliased multi-release version directory '$rawVersion' in $jarPath ($name)"
                }
                val versions = grouped.getOrPut(logical) { linkedMapOf() }
                require(numeric !in versions) {
                    "Duplicate multi-release logical path '$logical' at release $numeric in $jarPath"
                }
                versions[numeric] = name to bytes
            } else {
                val versions = grouped.getOrPut(name) { linkedMapOf() }
                require(null !in versions) { "Duplicate base logical path '$name' in $jarPath" }
                versions[null] = name to bytes
            }
        }

        val selected = linkedMapOf<String, SelectedClassVersion>()
        for ((logicalPath, variants) in grouped.entries.sortedBy { it.key }) {
            if (!logicalPath.endsWith(".class")) continue
            val chosenRelease: Int? = if (multiRelease) {
                variants.keys.filterNotNull().filter { it in 9..floor }.maxOrNull()
            } else {
                null
            }
            val (archiveEntry, bytes) = if (chosenRelease != null) {
                variants.getValue(chosenRelease)
            } else {
                variants[null] ?: continue
            }
            val parsed = parseClassHeader(bytes, "$jarPath!$archiveEntry")
            require(parsed.minorVersion != 65535) {
                "Preview classfile (minor 65535) forbidden in $jarPath!$archiveEntry for floor $floor"
            }
            require(parsed.majorVersion in 45..maxMajor) {
                "Classfile major ${parsed.majorVersion} exceeds floor $floor (max $maxMajor) in $jarPath!$archiveEntry"
            }
            selected[logicalPath] = SelectedClassVersion(
                logicalPath = logicalPath,
                archiveEntry = archiveEntry,
                selectedRelease = chosenRelease,
                minorVersion = parsed.minorVersion,
                majorVersion = parsed.majorVersion,
            )
        }

        return FloorInspectionReport(
            jarPath = jarPath,
            floor = floor,
            multiRelease = multiRelease,
            archiveSha256 = shaBefore,
            classes = selected,
        )
    } finally {
        val (_, shaAfter) = streamHashRegularFile(jarPath)
        check(shaAfter == shaBefore) { "JAR bytes mutated during floor inspection: $jarPath" }
    }
}

/** Parsed JVM classfile header magic, minor and major versions. */
internal data class ClassHeader(val minorVersion: Int, val majorVersion: Int)

/** Bounds-checks the 8-byte JVM classfile header before decoding magic, unsigned minor and unsigned major. */
internal fun parseClassHeader(bytes: ByteArray, label: String): ClassHeader {
    require(bytes.size >= 8) {
        "Truncated classfile header (${bytes.size} bytes < 8) in $label"
    }
    val magic = ((bytes[0].toInt() and 0xFF) shl 24) or
        ((bytes[1].toInt() and 0xFF) shl 16) or
        ((bytes[2].toInt() and 0xFF) shl 8) or
        (bytes[3].toInt() and 0xFF)
    require(magic == 0xCAFEBABE.toInt()) {
        "Invalid classfile magic 0x${magic.toUInt().toString(16).padStart(8, '0')} in $label"
    }
    val minor = ((bytes[4].toInt() and 0xFF) shl 8) or (bytes[5].toInt() and 0xFF)
    val major = ((bytes[6].toInt() and 0xFF) shl 8) or (bytes[7].toInt() and 0xFF)
    return ClassHeader(minorVersion = minor, majorVersion = major)
}

/** Validates that a ZIP/JAR entry path contains no traversal, drive/scheme colons, or backslashes. */
internal fun isSafeArchiveEntryName(name: String): Boolean {
    if (name.isEmpty() || name.startsWith('/') || '\\' in name || ':' in name) return false
    val trimmed = name.removeSuffix("/")
    if (trimmed.isEmpty()) return false
    return trimmed.split('/').none { it.isEmpty() || it == "." || it == ".." }
}
