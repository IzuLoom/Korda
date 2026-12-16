import java.io.File
import java.nio.file.Files
import java.nio.file.Path

pluginManagement {
    includeBuild("build-logic")
    repositories {
        // Resolve the included plugin's libraries directly. Portal redirects bypass the Central mirror.
        mavenCentral { content { excludeGroupAndSubgroups("org.gradle.toolchains") } }
        gradlePluginPortal()
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

/** Strict UTF-8 JSON parser for settings-time registries that rejects duplicate keys, BOMs and trailing tokens. */
class StrictSettingsJson(private val text: String) {
    private var pos = 0

    fun parseRootObject(): Map<String, Any?> {
        require(!text.startsWith("\uFEFF")) { "JSON registry must not contain a UTF-8 BOM" }
        val root = parseValue() as? Map<*, *> ?: error("Expected a JSON object")
        skipWs()
        require(pos == text.length) { "Unexpected trailing JSON content at offset $pos" }
        @Suppress("UNCHECKED_CAST")
        return root as Map<String, Any?>
    }

    private fun skipWs() {
        while (pos < text.length && text[pos] in " \t\r\n") pos++
    }

    private fun parseValue(): Any? {
        skipWs()
        require(pos < text.length) { "Unexpected end of JSON input" }
        return when (text[pos]) {
            '{' -> parseObject()
            '[' -> parseArray()
            '"' -> parseString()
            't' -> expectLiteral("true", true)
            'f' -> expectLiteral("false", false)
            'n' -> expectLiteral("null", null)
            else -> parseNumber()
        }
    }

    private fun expectLiteral(literal: String, value: Any?): Any? {
        require(text.startsWith(literal, pos)) { "Invalid JSON literal at offset $pos" }
        pos += literal.length
        return value
    }

    private fun parseObject(): Map<String, Any?> {
        pos++
        val map = linkedMapOf<String, Any?>()
        skipWs()
        if (pos < text.length && text[pos] == '}') {
            pos++
            return map
        }
        while (true) {
            skipWs()
            require(pos < text.length && text[pos] == '"') { "Expected JSON property name at offset $pos" }
            val key = parseString()
            require(key !in map) { "Duplicate JSON property '$key'" }
            skipWs()
            require(pos < text.length && text[pos] == ':') { "Expected ':' after '$key' at offset $pos" }
            pos++
            map[key] = parseValue()
            skipWs()
            require(pos < text.length) { "Unterminated JSON object" }
            when (text[pos]) {
                ',' -> pos++
                '}' -> {
                    pos++
                    return map
                }
                else -> error("Expected ',' or '}' at offset $pos")
            }
        }
    }

    private fun parseArray(): List<Any?> {
        pos++
        val list = mutableListOf<Any?>()
        skipWs()
        if (pos < text.length && text[pos] == ']') {
            pos++
            return list
        }
        while (true) {
            list += parseValue()
            skipWs()
            require(pos < text.length) { "Unterminated JSON array" }
            when (text[pos]) {
                ',' -> pos++
                ']' -> {
                    pos++
                    return list
                }
                else -> error("Expected ',' or ']' at offset $pos")
            }
        }
    }

    private fun parseString(): String {
        pos++
        val out = StringBuilder()
        while (pos < text.length) {
            val ch = text[pos++]
            when (ch) {
                '"' -> return out.toString()
                '\\' -> {
                    require(pos < text.length) { "Unterminated string escape" }
                    when (val esc = text[pos++]) {
                        '"', '\\', '/' -> out.append(esc)
                        'b' -> out.append('\b')
                        'f' -> out.append('\u000C')
                        'n' -> out.append('\n')
                        'r' -> out.append('\r')
                        't' -> out.append('\t')
                        'u' -> {
                            require(pos + 4 <= text.length) { "Truncated unicode escape" }
                            out.append(text.substring(pos, pos + 4).toInt(16).toChar())
                            pos += 4
                        }
                        else -> error("Invalid JSON escape '\\$esc'")
                    }
                }
                else -> {
                    require(ch.code >= 0x20) { "Unescaped control character in JSON string" }
                    out.append(ch)
                }
            }
        }
        error("Unterminated JSON string")
    }

    private fun parseNumber(): Long {
        val start = pos
        if (text[pos] == '-') pos++
        require(pos < text.length && text[pos].isDigit()) { "Invalid JSON number at offset $start" }
        if (text[pos] == '0') pos++ else while (pos < text.length && text[pos].isDigit()) pos++
        require(pos == text.length || text[pos] !in ".eE") { "Expected integer JSON number at offset $start" }
        return text.substring(start, pos).toLong()
    }
}

fun readStrictJsonObject(path: Path): Map<String, Any?> {
    require(Files.isRegularFile(path) && !Files.isSymbolicLink(path)) { "Missing or symbolic registry file: $path" }
    return StrictSettingsJson(Files.readString(path, Charsets.UTF_8)).parseRootObject()
}

val catalogJson = readStrictJsonObject(rootDir.toPath().resolve("gradle/korda-library-catalog.json"))
val catalogGroup = catalogJson["group"] as? String ?: error("Missing catalog group")
val catalogIds = (catalogJson["artifacts"] as? List<*> ?: error("Missing catalog artifacts")).map { entry ->
    val map = entry as? Map<*, *> ?: error("Invalid catalog artifact entry")
    map["id"] as? String ?: error("Missing catalog artifact id")
}.toSet()
val publicInventoryJson = readStrictJsonObject(rootDir.toPath().resolve("gradle/korda-public-inventory.json"))
val publicInventoryIds = (publicInventoryJson["artifacts"] as? List<*> ?: error("Missing public inventory artifacts"))
    .map { ((it as Map<*, *>)["id"] as String) }.toSet()

val localUpstreamRepoProp = providers.gradleProperty("localUpstreamRepo").orNull
val localUpstreamInventoryProp = providers.gradleProperty("localUpstreamInventory").orNull
require((localUpstreamRepoProp == null) == (localUpstreamInventoryProp == null)) {
    "localUpstreamRepo and localUpstreamInventory must be provided together"
}

val localUpstreamIds: Set<String> = if (localUpstreamInventoryProp != null) {
    val invPath = Path.of(localUpstreamInventoryProp)
    require(invPath.isAbsolute && invPath.toRealPath() == invPath.normalize()) {
        "localUpstreamInventory must be an absolute canonical path: $localUpstreamInventoryProp"
    }
    val inv = readStrictJsonObject(invPath)
    require(inv["schema"] == 1L) { "Unsupported localUpstreamInventory schema" }
    val artifacts = inv["artifacts"] as? List<*> ?: error("Missing localUpstreamInventory artifacts")
    val ids = linkedSetOf<String>()
    for (item in artifacts) {
        val row = item as? Map<*, *> ?: error("Invalid localUpstreamInventory entry")
        val id = row["id"] as? String ?: error("Missing artifact id in localUpstreamInventory")
        require(id in catalogIds) { "Unknown catalog artifact '$id' in localUpstreamInventory" }
        require(id !in publicInventoryIds) { "Local upstream '$id' conflicts with public inventory" }
        require(ids.add(id)) { "Duplicate artifact '$id' in localUpstreamInventory" }
    }
    ids
} else {
    emptySet()
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        if (localUpstreamRepoProp != null) {
            val repoPath = Path.of(localUpstreamRepoProp)
            require(repoPath.isAbsolute && Files.isDirectory(repoPath) && !Files.isSymbolicLink(repoPath)) {
                "localUpstreamRepo must be an existing absolute non-symlink directory: $localUpstreamRepoProp"
            }
            exclusiveContent {
                forRepository {
                    maven {
                        name = "LocalUpstream"
                        url = repoPath.toUri()
                    }
                }
                filter {
                    for (id in localUpstreamIds) {
                        includeModule(catalogGroup, id)
                        if (id == "release-gradle-plugin") {
                            includeModule(
                                "io.github.izuloom.korda.release-verification",
                                "io.github.izuloom.korda.release-verification.gradle.plugin"
                            )
                        }
                    }
                }
            }
        }
        mavenCentral()
    }
}

rootProject.name = "korda"
include(":mxc")
project(":mxc").projectDir = file("modules/mxc")

val registry = readStrictJsonObject(rootDir.toPath().resolve("gradle/korda-libraries.json"))
require(registry.keys == setOf("schema", "enabled")) {
    "gradle/korda-libraries.json must contain exactly 'schema' and 'enabled'"
}
require(registry["schema"] == 1L) { "gradle/korda-libraries.json schema must equal 1" }
val enabledRaw = registry["enabled"] as? List<*> ?: error("gradle/korda-libraries.json 'enabled' must be an array")
val enabledIds = enabledRaw.map { id ->
    require(id is String && id.matches(Regex("[a-z0-9-]+"))) {
        "Invalid library ID in gradle/korda-libraries.json: $id"
    }
    require(id in catalogIds) { "Library ID '$id' is not registered in gradle/korda-library-catalog.json" }
    id
}
for (i in 1 until enabledIds.size) {
    require(enabledIds[i - 1] < enabledIds[i]) {
        "gradle/korda-libraries.json 'enabled' must be strictly increasing in ASCII order"
    }
}
for (id in enabledIds) {
    val dir = File(rootDir, "modules/$id")
    require(File(dir, "build.gradle.kts").isFile) {
        "Enabled library '$id' is missing modules/$id/build.gradle.kts"
    }
    include(":$id")
    project(":$id").projectDir = dir
}
