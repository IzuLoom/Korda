package korda

import org.gradle.api.Project
import java.nio.file.Files
import java.nio.file.Path

private val platformMinimum = mapOf(
    "linux-x86_64" to ("glibc" to Regex("2\\.[0-9]+(?:\\.[0-9]+)?")),
    "macos-aarch64" to ("libSystem" to Regex("[0-9]+\\.[0-9]+(?:\\.[0-9]+)?")),
    "windows-x86_64" to ("win32" to Regex("[0-9]+\\.[0-9]+")),
)
private val linuxProbes = setOf(
    "runtime.glibc", "runtime.openssl", "runtime.elf", "bubblewrap.executable",
    "bubblewrap.userns", "bubblewrap.netns", "bubblewrap.seccomp", "bubblewrap.network_helpers",
    "lxc.executable", "lxc.unprivileged", "lxc.privileged",
)
private val pathSegment = Regex("[A-Za-z0-9][A-Za-z0-9._-]*")

/** Bounds strings read from producer manifests. */
private fun manifestText(value: Any?, maximum: Int = 256): String = generatorText(value).also {
    require(it.isNotEmpty() && it.length <= maximum && '\u0000' !in it) { "Invalid runtime manifest string" }
}

/** Accepts only portable relative paths within a runtime bundle. */
private fun manifestPath(value: Any?): String = manifestText(value, 512).also { path ->
    require(path.split('/').all(pathSegment::matches)) { "Unsafe runtime resource path: $path" }
}

/** Verifies that producer metadata has only the reviewed fields and points at real bundle entries. */
private fun validateRuntime(
    manifest: Map<String, Any?>,
    runtime: String,
    version: String,
    upstream: String,
    nativeVersion: String,
    targets: Map<String, Any?>,
): Map<String, Map<String, Any?>> {
    val identity = mapOf(
        "schemaVersion" to 1, "sdkVersion" to version, "nativeVersion" to nativeVersion,
        "upstreamCommit" to upstream, "runtimeId" to runtime, "targetTriple" to targets.getValue(runtime),
        "abiManifestSha256" to ABI_HASH, "nativeFeatures" to emptyList<String>(),
    )
    require(manifest.keys == identity.keys + listOf("libc", "files", "systemDependencies", "licenses")) {
        "Unexpected runtime manifest fields"
    }
    for ((key, expected) in identity) require(manifest[key] == expected) { "Runtime identity mismatch: $runtime $key" }
    val (family, pattern) = platformMinimum.getValue(runtime)
    val libc = generatorObject(manifest["libc"])
    require(libc.keys == setOf("family", "minimumVersion") && libc["family"] == family &&
        pattern.matches(manifestText(libc["minimumVersion"]))) { "Invalid native platform minimum for $runtime" }
    val files = generatorArray(manifest["files"]).map(::generatorObject).associateBy { row ->
        require(row.keys == setOf("path", "role", "sha256", "executable")) { "Unexpected runtime file fields" }
        require(manifestText(row["sha256"]).matches(Regex("[0-9a-f]{64}"))) { "Invalid runtime content digest" }
        require(row["role"] in listOf("shared-library", "notice") && row["executable"] == false) {
            "Unknown or executable runtime file"
        }
        manifestPath(row["path"]).also { require(it != "runtime.json") { "Reserved runtime file name" } }
    }
    require(files.size == generatorArray(manifest["files"]).size) { "Duplicate runtime files" }
    require(files.filterValues { it["role"] == "shared-library" }.keys == setOf("native/" + nativeLibraries.getValue(runtime))) {
        "Expected exactly one matching native shared library for $runtime"
    }
    val allowedBackends = if (runtime == "linux-x86_64") setOf("runtime", "bubblewrap", "lxc") else setOf("runtime")
    val allowedProbes = when (runtime) {
        "macos-aarch64" -> setOf("runtime.dyld")
        "windows-x86_64" -> setOf("runtime.pe")
        else -> linuxProbes
    }
    val dependencies = generatorArray(manifest["systemDependencies"]).map(::generatorObject)
    require(dependencies.size == dependencies.toSet().size) { "Duplicate runtime dependencies" }
    for (row in dependencies) {
        require(row.keys == setOf("backend", "component", "requirement", "probe") &&
            row["backend"] in allowedBackends && row["probe"] in allowedProbes) { "Unknown dependency or probe" }
        manifestText(row["component"])
        manifestText(row["requirement"], 1024)
    }
    val licenses = generatorArray(manifest["licenses"]).map(::generatorObject)
    require(licenses.isNotEmpty() && licenses.size == licenses.toSet().size) { "Missing or duplicate runtime licenses" }
    for (row in licenses) {
        require(row.keys == setOf("component", "version", "licenseExpression", "noticePath", "sourceUrl")) {
            "Unexpected runtime license fields"
        }
        for (field in listOf("component", "version", "licenseExpression")) manifestText(row[field])
        require(files[manifestPath(row["noticePath"])]?.get("role") == "notice") { "License refers to an absent notice" }
        require(manifestText(row["sourceUrl"], 2048).startsWith("https://")) { "License source must use HTTPS" }
    }
    return files
}

/** Returns true when all three release runtimes, or one matching host runtime, are present. */
private fun validRuntimeSet(runtimes: Set<String>): Boolean =
    runtimes == nativeLibraries.keys || (runtimes.size == 1 && runtimes.single() in nativeLibraries)

/** Copies only independently verified native bytes and compiles manifest digests into the loader. */
internal fun Project.generateRuntime(
    abiInputs: Path,
    pins: Path,
    upstream: Path,
    nativeRoot: Path,
    runtimeIds: List<String>,
    version: String,
    sources: Path,
    resources: Path,
) {
    require(version.length <= 256 && pathSegment.matches(version)) { "Unsafe effective SDK version" }
    require(validRuntimeSet(runtimeIds.toSet()) && runtimeIds.size == runtimeIds.toSet().size) {
        "Unknown or incomplete native runtime cohort"
    }
    val settings = nativeSettings()
    val lock = generatorJson(pins)
    val upstreamCommit = generatorText(lock["upstreamCommit"])
    val nativeVersion = generatorText(lock["nativeVersion"])
    val targets = generatorObject(lock["targets"])
    val abi = checkedAbi(abiInputs, pins)
    val required = abiRuntimeFunctions(abi, includeWindows = false).keys.sorted()
    val excluded = abiRows(abi).filter { it["kind"] == "function" && generatorText(it["id"]).startsWith("mxc_test_") }
        .map { generatorText(it["id"]) }.sorted()
    require(required.size == 48 && excluded.size == 5) { "Unexpected native runtime or test export inventory" }
    val schemaHash = schemaIdentity(upstream)
    generatorReset(sources)
    generatorReset(resources)
    val manifests = linkedMapOf<String, String>()
    for (id in runtimeIds) {
        val source = nativeRoot.resolve(id)
        val manifestPath = source.resolve("runtime.json")
        require(Files.size(manifestPath) <= 65536) { "Runtime manifest exceeds 64 KiB" }
        val original = Files.readAllBytes(manifestPath)
        val decoded = generatorJson(original)
        val manifest = settings.verifyRuntime(source, id)
        require(manifest == decoded) { "Runtime manifest changed during verification" }
        val files = validateRuntime(manifest, id, version, upstreamCommit, nativeVersion, targets)
        val target = resources.resolve("META-INF/korda-mxc/$id")
        for ((name, entry) in files) {
            val destination = target.resolve(name)
            Files.createDirectories(destination.parent)
            Files.copy(source.resolve(name), destination)
            require(generatorHash(destination) == entry["sha256"]) { "Runtime bytes changed during copying: $name" }
        }
        require(Files.readAllBytes(manifestPath).contentEquals(original)) { "Runtime manifest changed during copying" }
        Files.write(target.resolve("runtime.json"), original)
        manifests[id] = generatorHash(original)
    }
    val audit = mapOf(
        "schemaVersion" to 1, "sdkVersion" to version, "nativeVersion" to nativeVersion,
        "upstreamCommit" to upstreamCommit, "abiManifestSha256" to ABI_HASH,
        "runtimes" to manifests.mapValues { mapOf("manifestSha256" to it.value) },
    )
    generatorWriteJson(resources.resolve("META-INF/korda-mxc/expected-runtimes.json"), audit)
    generatorWrite(
        sources.resolve(MXC_MODULE.replace('.', '/') + "/internal/loading/RuntimeExpectations.java"),
        runtimeExpectations(version, nativeVersion, upstreamCommit, schemaHash, manifests, required, excluded),
    )
}

/** Emits the loader's compiled release and manifest identity constants. */
private fun runtimeExpectations(
    version: String,
    nativeVersion: String,
    upstream: String,
    schemaHash: String,
    manifests: Map<String, String>,
    required: List<String>,
    excluded: List<String>,
): String = buildString {
    appendLine("package $MXC_MODULE.internal.loading;")
    appendLine()
    appendLine("import java.util.Map;")
    appendLine("import java.util.List;")
    appendLine()
    appendLine("/** Generated from verified final native manifests; never edit. */")
    appendLine("final class RuntimeExpectations {")
    appendLine("    private RuntimeExpectations() {}")
    for ((key, value) in mapOf("SDK_VERSION" to version, "NATIVE_VERSION" to nativeVersion, "UPSTREAM_COMMIT" to upstream,
        "ABI_SHA256" to ABI_HASH, "SCHEMA_SHA256" to schemaHash)) {
        appendLine("    static final String $key = ${generatorCanonical(value)};")
    }
    appendLine("    static final Map<String, String> MANIFEST_SHA256 = Map.of(")
    appendLine(manifests.entries.joinToString(",\n") { (id, hash) ->
        "        ${generatorCanonical(id)}, ${generatorCanonical(hash)}"
    } + ");")
    for ((field, names) in mapOf("REQUIRED_SYMBOLS" to required, "WINDOWS_REQUIRED_SYMBOLS" to WINDOWS_EXPORTS.sorted(),
        "TEST_SYMBOLS" to excluded)) {
        appendLine("    static final List<String> $field = List.of(")
        appendLine(names.joinToString(",\n") { "        ${generatorCanonical(it)}" } + ");")
    }
    appendLine("}")
}

/** Collects the native payload and notices, honoring the same Git-file exclusion as processResources. */
internal fun nativeImageResourcePaths(vararg roots: Path): Set<String> {
    val files = sortedSetOf<String>()
    for (root in roots) {
        Files.walk(root).use { paths ->
            paths.filter { it.fileName.toString() != ".gitattributes" && Files.isRegularFile(it) && !Files.isSymbolicLink(it) }
                .forEach { path ->
                    val name = root.relativize(path).joinToString("/")
                    if (name.startsWith("META-INF/korda-mxc/") || name.startsWith("META-INF/licenses/") ||
                        name == "META-INF/LICENSE" || name == "META-INF/NOTICE") files.add(name)
                }
        }
    }
    return files
}

/** Generates classpath and JPMS resource registrations and the verified portable FFM descriptors. */
internal fun generateNativeImage(abiInputs: Path, pins: Path, abiOutput: Path, resources: Path, sourceResources: Path, output: Path) {
    val expected = abiDescriptors(checkedAbi(abiInputs, pins), abiInputs)
    val inventory = generatorJson(abiOutput.resolve("descriptors.json"))
    require(inventory["abiManifestSha256"] == ABI_HASH) { "AOT ABI fingerprint differs from the binding cohort" }
    for ((key, value) in expected) {
        require(generatorCanonical(inventory[key]) == generatorCanonical(value)) {
            "AOT input differs from generated ABI declarations: $key"
        }
    }
    val callback = generatorObject(inventory["consentCallback"])
    require(callback == mapOf("returnType" to "int", "parameterTypes" to listOf("void*", "void*"))) {
        "Unexpected native consent callback signature"
    }
    val downcalls = generatorArray(generatorObject(inventory["foreign"])["downcalls"])
        .associateBy(::generatorCanonical).toSortedMap().values.toList()
    val upcalls = listOf(callback + mapOf("class" to "$MXC_MODULE.internal.diagnostics.TelemetryAdapter", "method" to "present"))
    val files = nativeImageResourcePaths(resources, sourceResources)
    val index = "META-INF/korda-mxc/expected-runtimes.json"
    require("META-INF/LICENSE" in files && "META-INF/NOTICE" in files) { "Missing SDK license or notice" }
    require(index in files) { "Runtime trust audit resource is missing" }
    val runtimes = generatorObject(generatorJson(resources.resolve(index))["runtimes"]).keys
    require(validRuntimeSet(runtimes)) { "Incomplete or unknown native runtime cohort" }
    for (runtime in runtimes) {
        val prefix = "META-INF/korda-mxc/$runtime/"
        require("${prefix}runtime.json" in files &&
            "${prefix}native/${nativeLibraries.getValue(runtime)}" in files) { "Incomplete native resources for $runtime" }
    }
    val entries = files.flatMap { listOf(mapOf("glob" to it), mapOf("module" to MXC_MODULE, "glob" to it)) }
    generatorReset(output)
    val destination = output.resolve("META-INF/native-image/io.github.izuloom.korda/mxc")
    generatorWriteJson(destination.resolve("reachability-metadata.json"), mapOf(
        "foreign" to mapOf("downcalls" to downcalls, "directUpcalls" to upcalls), "resources" to entries,
    ))
    val packages = listOf("ffi.generated", "loading", "lifetime", "async", "process", "io", "pty", "container", "diagnostics")
    generatorWrite(destination.resolve("native-image.properties"),
        "Args = --initialize-at-run-time=" + packages.joinToString(",") { "$MXC_MODULE.internal.$it" } + "\n")
}
