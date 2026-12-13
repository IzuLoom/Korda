package korda

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Instant
import kotlin.io.path.*

/** Identifies reviewed license text by source revision, path and content digest. */
private data class RetainedLicense(val commit: String, val path: String, val digest: String)

private val retainedLicenses = mapOf(
    ("flatbuffers" to "25.12.19") to RetainedLicense(
        "7e163021e59cca4f8e1e35a7c828b5c6b7915953", "flatbuffers-25.12.19/LICENSE",
        "cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30"),
    ("tracelogging" to "1.2.4") to RetainedLicense(
        "bdd914bd827ff6b9d6d65972d622834fdf04518a", "tracelogging/LICENSE",
        "7dc541691bf807a74bf7c1090662712af131571f9be8fb8a6f6c1e6dbfbe2fbb"),
    ("tracelogging_macros" to "1.2.3") to RetainedLicense(
        "4d3c8b02da568d34daf977db7052a819ab4b18ec", "tracelogging/LICENSE",
        "7dc541691bf807a74bf7c1090662712af131571f9be8fb8a6f6c1e6dbfbe2fbb"),
)
private val componentIdentifier = Regex("[A-Za-z0-9_.+-]+")

/**
 * Loads the reviewed ABI manifest and hashes its canonical JSON after checking the pinned source commit.
 */
internal fun NativeSettings.abiLock(): Pair<NativeJson, String> {
    val abi = nativeObject(abiPath)
    require(nativeObject(abi["upstream"])["commit"] == pins.upstreamCommit) {
        "ABI manifest was not reviewed against the locked MXC source"
    }
    return abi to nativeDigest(nativeJson(abi).toByteArray(Charsets.UTF_8))
}

/** Extracts and validates the package name and version used to identify a Cargo component. */
private fun nativePackageKey(value: NativeJson): Pair<String, String> {
    val key = nativeText(value["name"]) to nativeText(value["version"])
    require(key.first.matches(componentIdentifier) && key.second.matches(componentIdentifier)) {
        "Malformed Cargo package identity"
    }
    return key
}

/** Reads registry package checksums from the upstream Cargo lockfile by name and version. */
internal fun lockedChecksums(source: Path): Map<Pair<String, String>, String> {
    val fields = Regex("""(?m)^(name|version|checksum)\s*=\s*"([^"\r\n]+)"\s*$""")
    val rows = source.resolve("src/Cargo.lock").readText().split("[[package]]").drop(1)
    return buildMap {
        for (row in rows) {
            val packageFields = fields.findAll(row.substringBefore("[[")).associate { it.groupValues[1] to it.groupValues[2] }
            val name = packageFields.getValue("name")
            val version = packageFields.getValue("version")
            val id = name to version
            val checksum = packageFields["checksum"].orEmpty()
            require(id !in this && (checksum.isEmpty() || checksum.matches(Regex("[a-f0-9]{64}")))) {
                "Ambiguous or malformed Cargo lock ID $id"
            }
            put(id, checksum)
        }
    }
}

/** Obtain the exact normal dependency closure selected by Cargo for the production target. */
internal fun NativeSettings.productionGraph(
    host: NativeRuntime,
    toolchain: NativeToolchain,
    env: Map<String, String>,
): NativeJson {
    val ffi = source.resolve("src/ffi/mxc_ffi/Cargo.toml")
    /** Runs a Cargo graph query against the pinned FFI crate with network access disabled. */
    fun cargo(command: String, vararg args: String): String = nativeRun(
        listOf(toolchain.cargo.toString(), command, "--manifest-path", ffi.toString(), "--locked", "--offline") + args,
        source, env).stdout
    val metadata = nativeObject(JsonSlurperSupport.parse(cargo("metadata", "--format-version", "1",
        "--filter-platform", host.triple)))
    val packages = nativeArray(metadata["packages"]).map(::nativeObject).associateBy(::nativePackageKey)
    require(packages.size == nativeArray(metadata["packages"]).size) { "Cargo package identity is ambiguous" }
    val tree = cargo("tree", "--target", host.triple, "--prefix", "depth", "--edges", "normal",
        "--format", "{p}|{f}", "--no-dedupe")
    val row = Regex("""(\d+)([A-Za-z0-9_-]+) v([^ |]+)(?: [^|]*)?\|(.*)""")
    val stack = mutableListOf<String>()
    val active = linkedSetOf<String>()
    val edges = mutableMapOf<String, MutableSet<String>>()
    val features = mutableMapOf<String, MutableSet<String>>()
    for (line in tree.lineSequence().filter(String::isNotEmpty)) {
        val (depthText, name, version, flags) = (row.matchEntire(line) ?: error("Unexpected Cargo tree row: $line")).destructured
        val depth = depthText.toInt()
        val identity = nativeText(packages.getValue(name to version)["id"])
        require(depth <= stack.size && (depth != 0 || active.isEmpty()))
        active.add(identity)
        edges.getOrPut(identity, ::linkedSetOf)
        features.getOrPut(identity, ::linkedSetOf).addAll(flags.split(',').filter(String::isNotEmpty))
        if (depth > 0) edges.getValue(stack[depth - 1]).add(identity)
        stack.subList(depth, stack.size).clear()
        stack.add(identity)
    }
    val ffiId = nativeText(packages.getValue("mxc_ffi" to pins.nativeVersion)["id"])
    require(active.first() == ffiId)
    val localPackages = packages.values.filter { it["id"] in active }
    val replacements = localPackages.filter { it["source"] == null }.associate {
        val manifest = Path.of(nativeText(it["manifest_path"])).normalize()
        require(manifest.startsWith(source))
        nativeText(it["id"]) to "path+file:///mxc/${source.relativize(manifest.parent).nativeSlashes()}#${it["version"]}"
    }
    /** Maps local Cargo identifiers to stable dependency graph identifiers. */
    fun identity(id: Any?): String = nativeText(id).let { replacements[it] ?: it }
    val nodes = nativeArray(nativeObject(metadata["resolve"])["nodes"]).map(::nativeObject)
        .filter { it["id"] in active }
        .map { node ->
            val id = nativeText(node["id"])
            val selectedEdges = edges.getValue(id)
            val available = nativeArray(node["deps"]).map(::nativeObject)
            require(available.map { it["pkg"] }.containsAll(selectedEdges))
            val direct = available.filter { it["pkg"] in selectedEdges }.map { dependency ->
                val kinds = nativeArray(dependency["dep_kinds"]).map(::nativeObject).filter { it["kind"] == null }
                require(kinds.isNotEmpty()) { "Production edge has no normal Cargo dependency type" }
                dependency + ("pkg" to identity(dependency["pkg"])) + ("dep_kinds" to kinds)
            }
            node + ("id" to identity(id)) + ("dependencies" to selectedEdges.map(::identity).sorted()) +
                ("deps" to direct) + ("features" to features.getValue(id).sorted())
        }.sortedBy { nativeText(it["id"]) }
    require(nodes.size == active.size)
    val lock = lockedChecksums(source)
    val selected = localPackages.map { value ->
        value + ("id" to identity(value["id"])) + ("checksum" to lock.getValue(nativePackageKey(value)))
    }.sortedBy { nativeText(it["id"]) }
    return mapOf("packages" to selected, "resolve" to mapOf("nodes" to nodes, "root" to identity(ffiId)),
        "targetTriple" to host.triple)
}

internal object JsonSlurperSupport {
    /** Decodes JSON emitted by native build tools before checking individual records. */
    fun parse(value: String): Any? = groovy.json.JsonSlurper().parseText(value)
}

/** Normalizes a Cargo license expression and rejects a missing license. */
private fun packageLicense(value: NativeJson): String =
    nativeText(value["license"]).replace("/", " OR ").also { require(it.isNotBlank()) }

private val noticeName = Regex("""(?i)^(license|licence|copying|notice)([._-].*)?$""")

/** Collects and stages license notices for every package in the production dependency graph. */
private fun NativeSettings.stageNotices(directory: Path, graph: NativeJson): Pair<List<NativeJson>, List<NativeJson>> {
    val files = mutableListOf<NativeJson>()
    val licenses = mutableListOf<NativeJson>()
    val packages = nativeArray(graph["packages"]).map(::nativeObject).sortedWith(compareBy({ it["name"].toString() }, { it["version"].toString() }))
    for (value in packages) {
        val (name, version) = nativePackageKey(value)
        val packageDirectory = Path.of(nativeText(value["manifest_path"])).parent
        val retained = retainedLicenses[name to version]
        val notices = when {
            name == "mxc_ffi" || name == "mxc-sdk" -> listOf(source.resolve("LICENSE.md"))
            retained != null -> {
                val vcs = nativeObject(packageDirectory.resolve(".cargo_vcs_info.json"))
                require(nativeObject(vcs["git"])["sha1"] == retained.commit) { "Retained notice source changed: $name" }
                val notice = nativeInputs.resolve("notices").resolve(retained.path)
                require(nativeDigest(notice) == retained.digest) { "Retained notice hash changed: $name" }
                listOf(notice)
            }
            else -> {
                val direct = packageDirectory.listDirectoryEntries().filter { it.isRegularFile() && it.name.matches(noticeName) }
                val declared = (value["license_file"] as? String)?.let {
                    packageDirectory.resolve(it).normalize().also { notice -> require(notice.startsWith(packageDirectory)) }
                }
                (direct + listOfNotNull(declared)).distinct()
            }
        }
        require(notices.isNotEmpty()) { "Cargo package has no license notice: $name $version" }
        val relative = "licenses/$name-$version.txt"
        val destination = directory.resolve(relative)
        destination.parent.createDirectories()
        destination.writeText(notices.sorted().joinToString("\n\n") {
            "--- ${it.name} ---\n" + it.readText(Charsets.UTF_8).replace("\r\n", "\n").replace('\r', '\n')
        } + "\n", Charsets.UTF_8)
        files.add(mapOf("path" to relative, "role" to "notice", "sha256" to nativeDigest(destination), "executable" to false))
        val url = (value["repository"] as? String ?: "https://crates.io/crates/$name/$version")
            .let { if (it.startsWith("http://")) "https://" + it.removePrefix("http://") else it }
        require(url.startsWith("https://"))
        licenses.add(mapOf("component" to name, "version" to version, "licenseExpression" to packageLicense(value),
            "noticePath" to relative, "sourceUrl" to url))
    }
    return files to licenses
}

/** Ensure no symlinks or hidden input files enter the published runtime tree. */
internal fun nativeInventory(directory: Path): Map<String, String> {
    require(directory.isDirectory(LinkOption.NOFOLLOW_LINKS)) { "Missing native runtime tree: $directory" }
    return Files.walk(directory).use { paths ->
        paths.toList().filter { it != directory }.sorted().mapNotNull {
            require(!it.isSymbolicLink()) { "Symbolic link in native runtime tree: $it" }
            if (it.isDirectory()) null else {
                require(it.isRegularFile(LinkOption.NOFOLLOW_LINKS))
                directory.relativize(it).nativeSlashes() to nativeDigest(it)
            }
        }.toMap()
    }
}

/** Verifies the native binary and stages its manifest, library and notices as one runtime bundle. */
internal fun NativeSettings.stageRuntime(
    library: Path, host: NativeRuntime, graph: NativeJson, outputRoot: Path
): Pair<NativeJson, NativeBinary> {
    val (abi, digest) = abiLock()
    val binary = inspectNativeBinary(library, host, abi)
    outputRoot.createDirectories()
    val staged = Files.createTempDirectory(outputRoot, ".runtime-")
    try {
        val relative = "native/${host.library}"
        val output = staged.resolve(relative)
        output.parent.createDirectories()
        Files.copy(library, output)
        val (notices, licenses) = stageNotices(staged, graph)
        val files = listOf(mapOf("path" to relative, "role" to "shared-library", "sha256" to binary.details["sha256"],
            "executable" to false)) + notices
        val manifest = mapOf("schemaVersion" to 1, "sdkVersion" to version, "nativeVersion" to pins.nativeVersion,
            "upstreamCommit" to pins.upstreamCommit, "runtimeId" to host.id, "targetTriple" to host.triple,
            "libc" to binary.libc, "abiManifestSha256" to digest, "nativeFeatures" to pins.features, "files" to files,
            "systemDependencies" to binary.dependencies, "licenses" to licenses)
        writeNativeJson(staged.resolve("runtime.json"), manifest)
        verifyRuntime(staged, host.id)
        val destination = outputRoot.resolve(host.id)
        nativeDeleteTree(destination)
        Files.move(staged, destination, StandardCopyOption.ATOMIC_MOVE)
        return manifest to binary
    } finally {
        nativeDeleteTree(staged)
    }
}

/** Verify the package inventory and independently measure the transferred library on the assembly host. */
internal fun NativeSettings.verifyRuntime(directory: Path, runtimeId: String): NativeJson {
    val host = NativeRuntime.fromId(runtimeId)
    val inventory = nativeInventory(directory)
    val path = directory.resolve("runtime.json")
    require(path.isRegularFile() && path.fileSize() in 1..65536)
    val manifest = nativeObject(path)
    val (abi, digest) = abiLock()
    val expected = mapOf("schemaVersion" to 1, "sdkVersion" to version, "nativeVersion" to pins.nativeVersion,
        "upstreamCommit" to pins.upstreamCommit, "runtimeId" to runtimeId, "targetTriple" to host.triple,
        "abiManifestSha256" to digest, "nativeFeatures" to pins.features)
    require(expected.all { (key, value) -> manifest[key] == value }) { "Native runtime pin mismatch: $runtimeId" }
    val entries = nativeArray(manifest["files"]).map(::nativeObject)
    val files = entries.associate { entry ->
        val name = nativeText(entry["path"])
        require(name.matches(Regex("""(native|licenses)/[A-Za-z0-9_.+-]+""")) &&
            entry["executable"] == false && entry["role"] == if (name.startsWith("native/")) "shared-library" else "notice") {
            "Unexpected native inventory entry: $name"
        }
        name to nativeText(entry["sha256"])
    }
    val relative = "native/${host.library}"
    require(files.size == entries.size && files == inventory - "runtime.json" &&
        files.keys.filter { it.startsWith("native/") } == listOf(relative)) {
        "Native runtime hashes or file inventory differ: $runtimeId"
    }
    val licenses = nativeArray(manifest["licenses"]).map(::nativeObject)
    val retained = licenses.map {
        val id = nativeText(it["component"]) + "-" + nativeText(it["version"])
        val notice = nativeText(it["noticePath"])
        require(notice == "licenses/$id.txt" && nativeText(it["licenseExpression"]).isNotBlank() &&
            nativeText(it["sourceUrl"]).startsWith("https://"))
        notice
    }
    require(retained.distinct().size == retained.size && retained.toSet() == files.keys - relative)
    val binary = inspectNativeBinary(directory.resolve(relative), host, abi)
    require(manifest["libc"] == binary.libc && manifest["systemDependencies"] == binary.dependencies) {
        "Runtime manifest differs from measured native platform requirements: $runtimeId"
    }
    return manifest
}

/** Generates a CycloneDX inventory of the runtime's real Cargo graph and locked registry checksums. */
internal fun NativeSettings.nativeBom(graph: NativeJson, runtime: NativeRuntime, epoch: Long): NativeJson {
    val packages = nativeArray(graph["packages"]).map(::nativeObject)
    val nodes = nativeObject(graph["resolve"])
    val subject = nativeText(nodes["root"])
    val components = packages.associate { value ->
        val id = nativeText(value["id"])
        val (name, version) = nativePackageKey(value)
        val checksum = nativeText(value["checksum"])
        val fields = mapOf("bom-ref" to id, "type" to "library", "name" to name, "version" to version,
            "purl" to "pkg:cargo/$name@${version.replace("+", "%2B")}",
            "licenses" to listOf(mapOf("expression" to packageLicense(value))))
        id to if (checksum.isEmpty()) fields else fields + ("hashes" to listOf(mapOf("alg" to "SHA-256", "content" to checksum)))
    }
    require(components.size == packages.size && components.getValue(subject)["name"] == "mxc_ffi" &&
        components.getValue(subject)["version"] == pins.nativeVersion)
    val graphNodes = nativeArray(nodes["nodes"]).map(::nativeObject)
    val edges = graphNodes.map {
        val id = nativeText(it["id"])
        val dependencies = nativeArray(it["dependencies"]).map(::nativeText)
        require(id in components && dependencies.all { dependency -> dependency in components } &&
            dependencies.size == dependencies.toSet().size)
        mapOf("ref" to id, "dependsOn" to dependencies.sorted())
    }.sortedBy { nativeText(it["ref"]) }
    require(edges.size == components.size && edges.map { it["ref"] }.toSet() == components.keys)
    val metadata = mapOf("timestamp" to Instant.ofEpochSecond(epoch).toString(), "component" to components.getValue(subject),
        "tools" to listOf(mapOf("vendor" to "Korda", "name" to "Gradle native BOM", "version" to "1")),
        "properties" to listOf(mapOf("name" to "cdx:rustc:sbom:target:triple", "value" to runtime.triple)))
    return mapOf("\$schema" to "http://cyclonedx.org/schema/bom-1.6.schema.json",
        "bomFormat" to "CycloneDX", "specVersion" to pins.sbomVersion, "version" to 1,
        "metadata" to metadata, "components" to (components - subject).values.toList(), "dependencies" to edges)
}
