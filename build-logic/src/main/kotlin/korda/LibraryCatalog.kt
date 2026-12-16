package korda

import tools.jackson.core.JsonParser
import tools.jackson.core.JsonToken
import tools.jackson.core.ObjectReadContext
import tools.jackson.core.StreamReadConstraints
import tools.jackson.core.StreamReadFeature
import tools.jackson.core.json.JsonFactory
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

internal val sha256Pattern = Regex("[0-9a-f]{64}")
internal val commitShaPattern = Regex("[0-9a-f]{40}")
internal val semverPattern = Regex("(0|[1-9]\\d*)\\.(0|[1-9]\\d*)\\.(0|[1-9]\\d*)")
internal val artifactIdPattern = Regex("[a-z][a-z0-9-]*")

private val strictJsonFactory: JsonFactory = JsonFactory.builder()
    .streamReadConstraints(
        StreamReadConstraints.builder()
            .maxNestingDepth(64)
            .maxStringLength(4 * 1024 * 1024)
            .maxNameLength(65536)
            .maxNumberLength(256)
            .build()
    )
    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
    .build()

/** API summary pinned from Design docs/api/index.json for a Java artifact. */
internal data class LibraryApiSpec(
    val revision: Int,
    val topLevel: List<String>,
    val classCount: Int,
    val publicMemberCount: Int,
    val abiSha256: String,
)

/** One artifact entry in gradle/korda-library-catalog.json. */
internal data class LibraryArtifactSpec(
    val id: String,
    val publicDeps: List<String>,
    val acceptAlso: List<String>,
    val profile: String,
    val release: Int?,
    val activation: String,
    val api: LibraryApiSpec?,
)

/** Frozen H1 catalog snapshot used by build conventions and boundary checks. */
internal data class LibraryCatalog(
    val schema: Int,
    val designPin: String,
    val memberInventorySha256: String,
    val group: String,
    val existing: Map<String, String>,
    val artifacts: Map<String, LibraryArtifactSpec>,
)

/** One file entry inside Inventory Schema v1 (ENG-01). */
internal data class InventoryFile(
    val path: String,
    val bytes: Long,
    val sha256: String,
)

/** One artifact entry inside Inventory Schema v1 (ENG-01). */
internal data class InventoryArtifact(
    val id: String,
    val version: String,
    val abiSha256: String,
    val files: List<InventoryFile>,
)

/** Parsed Inventory Schema v1 document covering either public Central or verified local upstream artifacts. */
internal data class ArtifactInventory(
    val schema: Int,
    val source: String,
    val artifacts: Map<String, InventoryArtifact>,
)

/** Enabled library registry parsed from gradle/korda-libraries.json. */
internal data class LibraryRegistry(
    val schema: Int,
    val enabled: List<String>,
)

/** Computes the lowercase hex SHA-256 of raw bytes. */
internal fun librarySha256(bytes: ByteArray): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

/** Streams a regular non-symlink file in 64 KiB blocks and returns exact byte count and SHA-256. */
internal fun streamHashRegularFile(path: Path): Pair<Long, String> {
    require(!Files.isSymbolicLink(path) && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
        "Expected regular non-symlink file: $path"
    }
    val digest = MessageDigest.getInstance("SHA-256")
    var total = 0L
    Files.newInputStream(path).use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
            total += read
        }
    }
    val actualSize = Files.size(path)
    require(total == actualSize) { "File size changed while streaming $path (read=$total, size=$actualSize)" }
    return total to HexFormat.of().formatHex(digest.digest())
}

/** Parses one strict UTF-8 JSON document, rejecting BOMs, duplicate keys, unpaired surrogates and trailing tokens. */
internal fun parseStrictJson(bytes: ByteArray): Any? {
    require(bytes.isNotEmpty()) { "JSON input is empty" }
    require(!(bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte())) {
        "UTF-8 BOM is forbidden in JSON input"
    }
    val text = String(bytes, StandardCharsets.UTF_8)
    require(text.toByteArray(StandardCharsets.UTF_8).contentEquals(bytes)) { "Invalid UTF-8 byte sequence in JSON" }
    strictJsonFactory.createParser(ObjectReadContext.empty(), bytes).use { parser ->
        val token = parser.nextToken() ?: error("Empty JSON document")
        val value = readJsonValue(parser, token)
        require(parser.nextToken() == null) { "Unexpected trailing JSON token after root value" }
        return value
    }
}

/** Reads a strict JSON object from a non-symlink regular file. */
@Suppress("UNCHECKED_CAST")
internal fun readStrictJsonFile(path: Path): Map<String, Any?> {
    require(!Files.isSymbolicLink(path) && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
        "Missing or symbolic JSON file: $path"
    }
    return parseStrictJson(Files.readAllBytes(path)) as? Map<String, Any?>
        ?: error("Expected top-level JSON object in $path")
}

private fun readJsonValue(parser: JsonParser, token: JsonToken): Any? = when (token) {
    JsonToken.START_OBJECT -> {
        val map = linkedMapOf<String, Any?>()
        while (true) {
            val next = parser.nextToken() ?: error("Unterminated JSON object")
            if (next == JsonToken.END_OBJECT) break
            require(next == JsonToken.PROPERTY_NAME) { "Expected JSON property name" }
            val name = parser.currentName()
            require(name !in map) { "Duplicate JSON key '$name'" }
            val valueToken = parser.nextToken() ?: error("Missing value for key '$name'")
            map[name] = readJsonValue(parser, valueToken)
        }
        map
    }
    JsonToken.START_ARRAY -> {
        val list = mutableListOf<Any?>()
        while (true) {
            val next = parser.nextToken() ?: error("Unterminated JSON array")
            if (next == JsonToken.END_ARRAY) break
            list += readJsonValue(parser, next)
        }
        list
    }
    JsonToken.VALUE_STRING -> parser.valueAsString
    JsonToken.VALUE_NUMBER_INT -> parser.longValue
    JsonToken.VALUE_NUMBER_FLOAT -> error("Floating-point numbers are disallowed in strict Korda metadata")
    JsonToken.VALUE_TRUE -> true
    JsonToken.VALUE_FALSE -> false
    JsonToken.VALUE_NULL -> null
    else -> error("Unexpected JSON token $token")
}

/**
 * Encodes canonical compact UTF-8 JSON per REL-1.3 (no BOM, no trailing newline, lowercase \u00xx controls).
 * Map keys are emitted in insertion order when [sortMapKeys] is false (record field order) or sorted by
 * unsigned UTF-8 bytes when [sortMapKeys] is true.
 */
internal fun encodeCanonicalJson(value: Any?, sortMapKeys: Boolean = false): ByteArray {
    val out = ByteArrayOutputStream()
    writeCanonicalValue(out, value, sortMapKeys)
    return out.toByteArray()
}

private fun writeCanonicalValue(out: ByteArrayOutputStream, value: Any?, sortMapKeys: Boolean) {
    when (value) {
        null -> out.write("null".toByteArray(StandardCharsets.US_ASCII))
        is Boolean -> out.write((if (value) "true" else "false").toByteArray(StandardCharsets.US_ASCII))
        is Int, is Long -> out.write(value.toString().toByteArray(StandardCharsets.US_ASCII))
        is String -> writeCanonicalString(out, value)
        is List<*> -> {
            out.write('['.code)
            value.forEachIndexed { index, item ->
                if (index > 0) out.write(','.code)
                writeCanonicalValue(out, item, sortMapKeys)
            }
            out.write(']'.code)
        }
        is Map<*, *> -> {
            out.write('{'.code)
            val entries = value.entries.map { (k, v) ->
                require(k is String) { "JSON object keys must be strings" }
                k to v
            }
            val ordered = if (sortMapKeys) {
                entries.sortedWith { a, b -> compareUnsignedUtf8(a.first, b.first) }
            } else {
                entries
            }
            ordered.forEachIndexed { index, (k, v) ->
                if (index > 0) out.write(','.code)
                writeCanonicalString(out, k)
                out.write(':'.code)
                writeCanonicalValue(out, v, sortMapKeys)
            }
            out.write('}'.code)
        }
        else -> error("Unsupported canonical JSON value type: ${value::class.java.name}")
    }
}

private fun writeCanonicalString(out: ByteArrayOutputStream, value: String) {
    out.write('"'.code)
    var i = 0
    while (i < value.length) {
        val ch = value[i]
        require(!Character.isHighSurrogate(ch) || (i + 1 < value.length && Character.isLowSurrogate(value[i + 1]))) {
            "Unpaired high surrogate in canonical JSON string"
        }
        require(!Character.isLowSurrogate(ch)) { "Unpaired low surrogate in canonical JSON string" }
        when {
            ch == '"' -> out.write("\\\"".toByteArray(StandardCharsets.US_ASCII))
            ch == '\\' -> out.write("\\\\".toByteArray(StandardCharsets.US_ASCII))
            ch.code < 0x20 -> {
                val hex = ch.code.toString(16).padStart(4, '0')
                out.write("\\u$hex".toByteArray(StandardCharsets.US_ASCII))
            }
            Character.isHighSurrogate(ch) -> {
                out.write(value.substring(i, i + 2).toByteArray(StandardCharsets.UTF_8))
                i++
            }
            else -> out.write(ch.toString().toByteArray(StandardCharsets.UTF_8))
        }
        i++
    }
    out.write('"'.code)
}

internal fun compareUnsignedUtf8(a: String, b: String): Int {
    val ab = a.toByteArray(StandardCharsets.UTF_8)
    val bb = b.toByteArray(StandardCharsets.UTF_8)
    val len = minOf(ab.size, bb.size)
    for (i in 0 until len) {
        val diff = (ab[i].toInt() and 0xFF) - (bb[i].toInt() and 0xFF)
        if (diff != 0) return diff
    }
    return ab.size - bb.size
}

/** Loads and validates gradle/korda-library-catalog.json. */
internal fun loadLibraryCatalog(path: Path): LibraryCatalog {
    val root = readStrictJsonFile(path)
    val schema = (root["schema"] as? Long)?.toInt() ?: error("Missing catalog schema")
    require(schema == 1) { "Unsupported catalog schema $schema" }
    val designPin = root["designPin"] as? String ?: error("Missing designPin")
    require(commitShaPattern.matches(designPin)) { "Invalid catalog designPin: $designPin" }
    val memberInventorySha = root["memberInventorySha256"] as? String ?: error("Missing memberInventorySha256")
    require(sha256Pattern.matches(memberInventorySha)) { "Invalid memberInventorySha256" }
    val group = root["group"] as? String ?: error("Missing catalog group")
    val existingRaw = root["existing"] as? Map<*, *> ?: error("Missing existing artifacts map")
    val existing = existingRaw.entries.associate { (k, v) ->
        require(k is String && v is String && semverPattern.matches(v)) { "Invalid existing entry $k=$v" }
        k to v
    }
    val artifactsRaw = root["artifacts"] as? List<*> ?: error("Missing catalog artifacts")
    val artifacts = linkedMapOf<String, LibraryArtifactSpec>()
    for (entry in artifactsRaw) {
        val obj = entry as? Map<*, *> ?: error("Invalid artifact entry")
        val id = obj["id"] as? String ?: error("Missing artifact id")
        require(artifactIdPattern.matches(id)) { "Invalid artifact id: $id" }
        require(id !in artifacts) { "Duplicate catalog artifact id: $id" }
        val publicDeps = (obj["public"] as? List<*> ?: error("$id: missing public")).map { it as String }
        val acceptAlso = (obj["acceptAlso"] as? List<*> ?: error("$id: missing acceptAlso")).map { it as String }
        val profile = obj["profile"] as? String ?: error("$id: missing profile")
        val release = (obj["release"] as? Long)?.toInt()
        val activation = obj["activation"] as? String ?: error("$id: missing activation")
        val apiRaw = obj["api"] as? Map<*, *>
        val api = apiRaw?.let {
            LibraryApiSpec(
                revision = (it["revision"] as Long).toInt(),
                topLevel = (it["topLevel"] as List<*>).map { t -> t as String },
                classCount = (it["classCount"] as Long).toInt(),
                publicMemberCount = (it["publicMemberCount"] as Long).toInt(),
                abiSha256 = it["abiSha256"] as String,
            )
        }
        artifacts[id] = LibraryArtifactSpec(id, publicDeps, acceptAlso, profile, release, activation, api)
    }
    return LibraryCatalog(schema, designPin, memberInventorySha, group, existing, artifacts)
}

/** Loads and strictly validates gradle/korda-libraries.json (exact keys: schema=1 and strictly increasing enabled). */
internal fun loadLibraryRegistry(path: Path, catalog: LibraryCatalog): LibraryRegistry {
    val root = readStrictJsonFile(path)
    require(root.keys == setOf("schema", "enabled")) {
        "korda-libraries.json must contain exactly 'schema' and 'enabled', saw ${root.keys}"
    }
    val schema = (root["schema"] as? Long)?.toInt() ?: error("Missing registry schema")
    require(schema == 1) { "Unsupported registry schema $schema" }
    val enabled = (root["enabled"] as? List<*> ?: error("Missing enabled list")).map { item ->
        val id = item as? String ?: error("Non-string library id")
        require(artifactIdPattern.matches(id) && id in catalog.artifacts) { "Unknown library id '$id'" }
        id
    }
    for (i in 1 until enabled.size) {
        require(enabled[i - 1] < enabled[i]) { "korda-libraries.json 'enabled' must be strictly increasing" }
    }
    return LibraryRegistry(schema, enabled)
}

/** Loads and validates an Inventory Schema v1 document (ENG-01). */
internal fun loadArtifactInventory(path: Path, group: String = "io.github.izuloom.korda"): ArtifactInventory {
    val root = readStrictJsonFile(path)
    require(root.keys == setOf("schema", "source", "artifacts")) {
        "Inventory v1 must have exact keys [schema, source, artifacts], saw ${root.keys}"
    }
    val schema = (root["schema"] as? Long)?.toInt() ?: error("Missing inventory schema")
    require(schema == 1) { "Unsupported inventory schema $schema" }
    val source = root["source"] as? String ?: error("Missing inventory source")
    require(commitShaPattern.matches(source)) { "Invalid inventory source commit SHA: $source" }
    val rows = root["artifacts"] as? List<*> ?: error("Missing inventory artifacts")
    val artifacts = linkedMapOf<String, InventoryArtifact>()
    var previousId: String? = null
    val groupPrefix = group.replace('.', '/')
    for (row in rows) {
        val obj = row as? Map<*, *> ?: error("Invalid inventory artifact entry")
        require(obj.keys == setOf("id", "version", "abiSha256", "files")) {
            "Inventory artifact entry must have exact keys [id, version, abiSha256, files], saw ${obj.keys}"
        }
        val id = obj["id"] as String
        require(artifactIdPattern.matches(id)) { "Invalid inventory artifact id: $id" }
        require(previousId == null || previousId < id) { "Inventory artifacts must be sorted strictly by id ($previousId vs $id)" }
        previousId = id
        val version = obj["version"] as String
        require(semverPattern.matches(version)) { "Inventory artifact $id must have an immutable semver version: $version" }
        val abiSha = obj["abiSha256"] as String
        require(abiSha.isEmpty() || sha256Pattern.matches(abiSha)) { "Invalid abiSha256 for $id" }
        val filesRaw = obj["files"] as? List<*> ?: error("Missing files for $id")
        require(filesRaw.isNotEmpty()) { "Inventory artifact $id must declare at least one file" }
        var previousPath: String? = null
        val files = filesRaw.map { item ->
            val f = item as? Map<*, *> ?: error("Invalid file entry in $id")
            require(f.keys == setOf("path", "bytes", "sha256")) {
                "Inventory file entry must have exact keys [path, bytes, sha256]"
            }
            val filePath = f["path"] as String
            require(isSafeAsciiMavenPath(filePath)) { "Unsafe or non-ASCII Maven path: $filePath" }
            val expectedPrefix = "$groupPrefix/$id/$version/"
            val isMarker = id == "release-gradle-plugin" &&
                filePath.startsWith("io/github/izuloom/korda/release-verification/io.github.izuloom.korda.release-verification.gradle.plugin/$version/")
            require(filePath.startsWith(expectedPrefix) || isMarker) {
                "Inventory file $filePath does not match expected coordinate prefix $expectedPrefix"
            }
            require(previousPath == null || previousPath < filePath) {
                "Inventory files for $id must be sorted strictly by ASCII path ($previousPath vs $filePath)"
            }
            previousPath = filePath
            val size = f["bytes"] as Long
            require(size >= 0L) { "Negative byte length for $filePath" }
            val sha = f["sha256"] as String
            require(sha256Pattern.matches(sha)) { "Invalid sha256 for $filePath" }
            InventoryFile(filePath, size, sha)
        }
        artifacts[id] = InventoryArtifact(id, version, abiSha, files)
    }
    return ArtifactInventory(schema, source, artifacts)
}

/** Validates a relative POSIX ASCII Maven repository path without traversal or escaped segments. */
internal fun isSafeAsciiMavenPath(path: String): Boolean {
    if (path.isEmpty() || path.startsWith('/') || path.endsWith('/')) return false
    if (path.any { it.code < 0x21 || it.code > 0x7E || it == '\\' || it == ':' || it == '%' }) return false
    return path.split('/').none { it.isEmpty() || it == "." || it == ".." }
}
