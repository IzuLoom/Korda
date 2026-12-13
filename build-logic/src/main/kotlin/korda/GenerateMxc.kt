package korda

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import groovy.json.JsonOutput
import org.gradle.api.Project
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

internal const val MXC_MODULE = "io.github.izuloom.korda.mxc"
internal const val ABI_HASH = "6894db95891ff6f12013d855ddefadecbc75071828a2e6af99c97a99e7e87862"
internal val WINDOWS_EXPORTS = setOf("mxc_probe_request_json", "mxc_probe_request_json_with_error")

internal val nativeLibraries = linkedMapOf(
    "linux-x86_64" to "libmxc_ffi.so",
    "macos-aarch64" to "libmxc_ffi.dylib",
    "windows-x86_64" to "mxc_ffi.dll",
)

private val generatorJsonReader = ObjectMapper()
    .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
    .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
    .readerFor(object : TypeReference<Map<String, Any?>>() {})

/** Reads pinned declarations in source order and rejects duplicate keys. */
internal fun generatorJson(file: Path): Map<String, Any?> =
    Files.newBufferedReader(file).use { generatorJsonReader.readValue(it) }

/** Reads external runtime declarations before their values are trusted. */
internal fun generatorJson(bytes: ByteArray): Map<String, Any?> =
    generatorJsonReader.readValue(Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString())

/** Reads a JSON object and checks its keys. */
internal fun generatorObject(value: Any?): Map<String, Any?> {
    require(value is Map<*, *> && value.keys.all { it is String }) { "Expected a JSON object" }
    @Suppress("UNCHECKED_CAST")
    return value as Map<String, Any?>
}

/** Reads a JSON array. */
internal fun generatorArray(value: Any?): List<Any?> = value as? List<*> ?: error("Expected a JSON array")

/** Reads a JSON string. */
internal fun generatorText(value: Any?): String = value as? String ?: error("Expected a JSON string")

/** Serializes JSON in the version-independent form used for native and schema identities. */
internal fun generatorCanonical(value: Any?): String = when (value) {
    is Map<*, *> -> value.entries.sortedBy { generatorText(it.key) }.joinToString(",", "{", "}") {
        generatorCanonical(it.key) + ":" + generatorCanonical(it.value)
    }
    is List<*> -> value.joinToString(",", "[", "]", transform = ::generatorCanonical)
    is String -> buildString {
        append('"')
        for (character in value) {
            append(when (character) {
                '"' -> "\\\""
                '\\' -> "\\\\"
                '\b' -> "\\b"
                '\u000C' -> "\\f"
                '\n' -> "\\n"
                '\r' -> "\\r"
                '\t' -> "\\t"
                in ' '..'~' -> character.toString()
                else -> "\\u" + character.code.toString(16).padStart(4, '0')
            })
        }
        append('"')
    }
    is Boolean, is Number -> value.toString()
    null -> "null"
    else -> error("Expected a JSON value")
}

/** Computes the identity of the given bytes. */
internal fun generatorHash(data: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

/** Hashes a generator input without retaining it in memory. */
internal fun generatorHash(file: Path): String {
    val digest = MessageDigest.getInstance("SHA-256")
    Files.newInputStream(file).use { stream ->
        val buffer = ByteArray(65536)
        while (true) {
            val length = stream.read(buffer)
            if (length < 0) break
            digest.update(buffer, 0, length)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

/** Writes generated text with UTF-8 and creates its destination directory. */
internal fun generatorWrite(file: Path, content: String) {
    Files.createDirectories(file.parent)
    Files.writeString(file, content)
}

/** Writes readable JSON with stable key order. */
internal fun generatorWriteJson(file: Path, value: Any?) =
    generatorWrite(file, JsonOutput.prettyPrint(generatorCanonical(value)) + "\n")

/** Cleans one generated task output directory before replacing its contents. */
internal fun generatorReset(directory: Path) {
    if (Files.exists(directory)) {
        Files.walk(directory).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.delete(it) } }
    }
    Files.createDirectories(directory)
}

/** Runs a pinned compiler tool and returns its output upon success. */
internal fun Project.generatorCommand(
    directory: Path,
    environment: Map<String, String>,
    vararg arguments: String,
): String {
    try {
        return nativeRun(arguments.toList(), directory, environment.ifEmpty { System.getenv() }).stdout
    } catch (failure: java.io.IOException) {
        throw IllegalStateException("Cannot run ${arguments.first()}: ${failure.message}", failure)
    }
}

/** Registers the four generators and each independent output consumed by the SDK. */
fun Project.configureGenerators() {
    val inputsRoot = layout.projectDirectory.dir("src/generator").asFile.toPath()
    val pins = layout.projectDirectory.file("src/native/pins.json").asFile.toPath()
    val sourcePath = providers.gradleProperty("mxcSourceDir").orElse(providers.environmentVariable("MXC_SOURCE_DIR"))
        .map { rootProject.file(it).toPath().toAbsolutePath().normalize() }
        .orElse(rootProject.layout.buildDirectory.dir("upstream/mxc").map { it.asFile.toPath() })
    val artifactRoot = providers.gradleProperty("nativeRoot").map { file(it).toPath() }
        .orElse(layout.buildDirectory.dir("native").map { it.asFile.toPath() })
    val ffiSources = layout.buildDirectory.dir("generated/sources/ffi")
    val abiOutput = layout.buildDirectory.dir("generated/abi")
    val schemaSources = layout.buildDirectory.dir("generated/sources/schema")
    val schemaReceipt = layout.buildDirectory.file("generated/schema-generation.json")
    val runtimeSources = layout.buildDirectory.dir("generated/sources/runtime")
    val runtimeResources = layout.buildDirectory.dir("generated/resources/runtime")
    val nativeImageResources = layout.buildDirectory.dir("generated/resources/nativeImage")
    val prepared = "prepareMxcSource"
    val abiLock = inputsRoot.resolve("abi")
    val schemaLock = inputsRoot.resolve("schema")
    val mainResources = layout.projectDirectory.dir("src/main/resources").asFile.toPath()
    val sdkVersion = provider { version.toString() }
    val runtimeIds = provider {
        if (providers.gradleProperty("nativeRoot").isPresent) nativeLibraries.keys.toList()
        else listOf(NativeRuntime.host().id)
    }

    val bindings = tasks.register("generateBindings") {
        description = "Generate portable FFM declarations from the pinned native C ABI."
        dependsOn(prepared)
        inputs.dir(abiLock)
        inputs.file(pins)
        inputs.property("runtime", provider { NativeRuntime.host().id })
        outputs.dir(ffiSources)
        outputs.dir(abiOutput)
        doLast {
            generateBindings(
                abiLock, pins, sourcePath.get(), ffiSources.get().asFile.toPath(), abiOutput.get().asFile.toPath(),
            )
        }
    }
    val schema = tasks.register("generateSchema") {
        description = "Generate stable and exact Draft 7 validators from the pinned schemas."
        dependsOn(prepared)
        inputs.dir(schemaLock)
        inputs.file(pins)
        inputs.files(sourcePath.map { schemaPaths(it).values })
        outputs.dir(schemaSources)
        outputs.file(schemaReceipt)
        doLast {
            generateSchema(
                schemaLock, pins, sourcePath.get(), schemaSources.get().asFile.toPath(),
                schemaReceipt.get().asFile.toPath(),
            )
        }
    }
    val runtime = tasks.register("generateRuntime") {
        description = "Expose verified native bundles and compile their manifest identities."
        dependsOn(prepared)
        if (!providers.gradleProperty("nativeRoot").isPresent) dependsOn("buildNative")
        inputs.file(pins)
        inputs.file(abiLock.resolve("native-abi.json"))
        inputs.files(sourcePath.map { schemaPaths(it).values })
        inputs.files(artifactRoot.map { root -> runtimeIds.get().map { root.resolve(it) } })
        inputs.property("sdkVersion", sdkVersion)
        inputs.property("runtimeIds", runtimeIds)
        outputs.dir(runtimeSources)
        outputs.dir(runtimeResources)
        doLast {
            generateRuntime(
                abiLock, pins, sourcePath.get(), artifactRoot.get(), runtimeIds.get(), sdkVersion.get(),
                runtimeSources.get().asFile.toPath(), runtimeResources.get().asFile.toPath(),
            )
        }
    }
    val nativeImage = tasks.register("generateNativeImage") {
        description = "Generate finite Foreign Function and Memory and resource metadata for Native Image."
        dependsOn(bindings, runtime)
        inputs.dir(abiLock)
        inputs.file(pins)
        inputs.dir(abiOutput)
        inputs.dir(runtimeResources)
        inputs.dir(mainResources)
        outputs.dir(nativeImageResources)
        doLast {
            generateNativeImage(
                abiLock, pins, abiOutput.get().asFile.toPath(), runtimeResources.get().asFile.toPath(),
                mainResources, nativeImageResources.get().asFile.toPath(),
            )
        }
    }
    tasks.register("generateMxc") {
        description = "Generate all SDK sources and resources."
        dependsOn(bindings, schema, runtime, nativeImage)
    }
}
