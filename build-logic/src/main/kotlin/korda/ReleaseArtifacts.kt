package korda

import groovy.json.JsonOutput
import org.gradle.api.Project
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Instant
import java.util.zip.ZipFile
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.io.path.copyTo
import kotlin.io.path.createDirectories
import kotlin.io.path.isRegularFile
import kotlin.io.path.readText
import kotlin.io.path.writeText

private const val propertiesPath = "META-INF/korda-mxc/"
private val releaseLibraries = mapOf(
    "linux-x86_64" to "libmxc_ffi.so",
    "macos-aarch64" to "libmxc_ffi.dylib",
    "windows-x86_64" to "mxc_ffi.dll"
)

/** Bind one product's Maven publications to the exact repository layout tested by its consumers. */
internal class ReleaseArtifacts(
    val repository: Path, private val group: String, val module: String, val version: String,
    private val companionModules: Set<String> = emptySet(), private val gradleMetadata: Boolean = false
) {
    val groupPath: String = group.replace('.', '/')
    val prefix: String = "$groupPath/$module/$version/"
    val paths: List<String> = (setOf(module) + companionModules).flatMap { artifact ->
        val base = "$groupPath/$artifact/$version/$artifact-$version"
        listOf("$base.jar", "$base.pom", "$base-sources.jar", "$base-javadoc.jar") +
            (if (gradleMetadata) listOf("$base.module") else emptyList())
    }.sorted()
    val names: Set<String> = paths.map { it.substringAfterLast('/') }.toSet()

    /** Locates the binary JAR in the staged repository for this version. */
    val mainJar: Path get() = repository.resolve("$prefix$module-$version.jar")

    /** Check the complete Maven inventory before computing the unique filename hashes used by receipts. */
    fun fingerprints(): Map<String, String> {
        require(names.size == paths.size && releaseInventory(repository) == paths.toSet()) {
            "Expected exactly ${paths.size} Maven candidate files for $module"
        }
        return paths.associate { it.substringAfterLast('/') to releaseHash(repository.resolve(it)) }
    }

    /** Hash compact UTF-8 JSON ordered by repository-relative path, including every module in the release. */
    fun digest(): String {
        val hashes = fingerprints()
        val manifest = paths.associateWith { hashes.getValue(it.substringAfterLast('/')) }
        return releaseHash(JsonOutput.toJson(manifest).byteInputStream())
    }

    /** Preserve the product's complete inventory when extracting a bundle or reading it back from Central. */
    fun at(target: Path): ReleaseArtifacts =
        ReleaseArtifacts(target, group, module, version, companionModules, gradleMetadata)

    /** Copy only the tested files to a new staging repository. */
    fun copyTo(target: Path): ReleaseArtifacts {
        val before = fingerprints()
        for (name in paths) {
            val path = target.resolve(name)
            path.parent.createDirectories()
            repository.resolve(name).copyTo(path)
        }
        val copy = at(target)
        require(copy.fingerprints() == before && fingerprints() == before) { "Maven artifacts changed during copy" }
        return copy
    }
}

/** Hash a path using an approved digest algorithm. */
internal fun releaseHash(path: Path, algorithm: String = "SHA-256"): String =
    Files.newInputStream(path).use { releaseHash(it, algorithm) }

/** Compute a digest without materializing the input in memory. */
internal fun releaseHash(input: InputStream, algorithm: String = "SHA-256"): String {
    val hash = MessageDigest.getInstance(algorithm)
    val bytes = ByteArray(65536)
    var read = input.read(bytes)
    while (read != -1) {
        hash.update(bytes, 0, read)
        read = input.read(bytes)
    }
    return java.util.HexFormat.of().formatHex(hash.digest())
}

/** List the evidence and reject links or special files. */
internal fun releaseInventory(directory: Path): Set<String> {
    require(Files.isDirectory(directory) && !Files.isSymbolicLink(directory)) { "Expected release directory $directory" }
    return Files.walk(directory).use { paths ->
        paths.filter { path ->
            require(!Files.isSymbolicLink(path) && (path.isRegularFile() || Files.isDirectory(path))) {
                "Unexpected release entry $path"
            }
            path.isRegularFile()
        }.map { directory.relativize(it).joinToString("/") }.toList().toSet()
    }
}

/** List archive files, rejecting duplicates and unsafe paths before extraction. */
internal fun releaseZipFiles(zip: ZipFile): Set<String> {
    val entries = zip.entries().toList()
    val names = entries.map { it.name }
    require(names.size == names.distinct().size && names.all { name ->
        name.removeSuffix("/").split('/').none { it.isEmpty() || it in setOf(".", "..") } &&
            '\\' !in name && ':' !in name
    }) { "Unsafe or duplicate release archive path" }
    return entries.filterNot { it.isDirectory }.map { it.name }.toSet()
}

/** Read the generated publication descriptor without external XML entities. */
private fun pomRoot(path: Path): org.w3c.dom.Element {
    val factory = DocumentBuilderFactory.newInstance()
    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
    factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
    factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
    return factory.newDocumentBuilder().parse(path.toFile()).documentElement
}

/** Get direct nested elements of the descriptor with a specific name. */
private fun org.w3c.dom.Element.elements(name: String): List<org.w3c.dom.Element> =
    (0 until childNodes.length).map { childNodes.item(it) }.filterIsInstance<org.w3c.dom.Element>()
        .filter { it.tagName == name }

/** Read a direct descriptor field. */
private fun org.w3c.dom.Element.value(name: String): String? = elements(name).singleOrNull()?.textContent?.trim()

/** Check the parent-free Maven publication coordinates. */
private fun verifyPom(artifacts: ReleaseArtifacts) {
    val pom = pomRoot(artifacts.mainJar.resolveSibling("${artifacts.module}-${artifacts.version}.pom"))
    require(pom.tagName == "project" && pom.elements("parent").isEmpty()
        && pom.value("groupId") == artifacts.groupPath.replace('/', '.')
        && pom.value("artifactId") == artifacts.module && pom.value("version") == artifacts.version
        && pom.value("packaging") in setOf(null, "jar")) { "Unexpected Maven publication coordinates" }
    require(pom.elements("dependencies").flatMap { it.elements("dependency") }.none {
        it.value("scope") in setOf("system", "test") || it.value("version")?.contains("${'$'}{") != false
    }) { "Non-portable dependency in the Maven POM" }
}

/** Validate the Maven SBOM's publication identity and source timestamp. */
private fun verifyMavenBom(project: Project, settings: NativeSettings, path: Path, commit: String, version: String) {
    val epoch = releaseEpoch(project, commit)
    val bom = nativeObject(path)
    val metadata = bom["metadata"] as? Map<*, *> ?: error("Missing Maven SBOM metadata")
    val subject = metadata["component"] as? Map<*, *> ?: error("Missing Maven SBOM product")
    require(bom["bomFormat"] == "CycloneDX" && bom["specVersion"] == "1.6" && "serialNumber" !in bom
        && Instant.parse(metadata["timestamp"].toString()).epochSecond == epoch
        && subject["group"] == project.group.toString() && subject["name"] == project.name
        && subject["version"] == version) { "The Maven SBOM differs from the selected source and version" }
    settings.validateCycloneDx(bom)
}

/** Use the immutable source commit time in each published evidence record. */
private fun releaseEpoch(project: Project, commit: String): Long =
    releaseCommand(project.rootProject.projectDir.toPath(), listOf("git", "show", "-s", "--format=%ct", commit)).toLong()

/** Verify the native binary and check that its producer used the release commit's timestamp. */
private fun verifyReleaseNative(settings: NativeSettings, runtime: Path, evidence: Path, id: String, commit: String, epoch: Long) {
    require(releaseInventory(evidence) == setOf("provenance.json", "production-metadata.json", "native-$id.cdx.json")) {
        "Expected exactly the native evidence files for $id"
    }
    val provenance = nativeObject(evidence.resolve("provenance.json"))
    require((provenance["sourceDateEpoch"] as? Number)?.toLong() == epoch) {
        "Native producer timestamp differs from the selected revision for $id"
    }
    settings.verifyEvidence(runtime, evidence, id, commit)
}

/** Select immutable native verification inputs from the approved source without executing its build logic. */
private fun releaseNativeSettings(project: Project, commit: String): NativeSettings {
    val current = project.nativeSettings()
    val root = project.rootProject.projectDir.toPath()
    val settings = if (releaseHead(root) == commit) current else {
        require(validateLiveReleaseTag(project).commit == commit) { "Release verification requires the approved tagged source" }
        val source = Path.of(System.getenv("KORDA_RELEASE_SOURCE_DIR") ?: error("Missing validated source worktree"))
        require(releaseHead(source) == commit) { "Native verification inputs must come from the approved revision" }
        val modulePath = "modules/${project.name}"
        releaseCommand(source, listOf("git", "diff", "--quiet", commit, "--", "$modulePath/src/native",
            "$modulePath/src/generator/abi"))
        val module = source.resolve(modulePath)
        val pins = NativePins(nativeObject(module.resolve("src/native/pins.json")))
        current.copy(module = module, pins = pins,
            source = if (pins.upstreamCommit == current.pins.upstreamCommit) current.source
            else current.source.resolveSibling("mxc-${pins.upstreamCommit.take(12)}"))
    }
    settings.prepareSource()
    return settings
}

/** Load and verify the embedded runtime manifests, resources and native library identities. */
private fun inspectReleaseJar(artifacts: ReleaseArtifacts, output: Path): Map<String, Map<String, String>> {
    val nativeHashes = linkedMapOf<String, Map<String, String>>()
    ZipFile(artifacts.mainJar.toFile()).use { jar ->
        val names = releaseZipFiles(jar)
        require(setOf("META-INF/LICENSE", "META-INF/NOTICE", "module-info.class").all(names::contains)) {
            "The main JAR is missing its license, notices or module descriptor"
        }
        val auditFile = propertiesPath + "expected-runtimes.json"
        val audit = releaseJson(jar.getInputStream(requireNotNull(jar.getEntry(auditFile))).bufferedReader().use { it.readText() })
        val declared = audit["runtimes"] as? Map<*, *> ?: error("Missing expected runtime inventory")
        require(declared.keys == releaseLibraries.keys && audit["sdkVersion"] == artifacts.version) {
            "Aggregate JAR must declare exactly the three release targets"
        }
        val expected = mutableSetOf(auditFile)
        for ((runtime, library) in releaseLibraries) {
            val prefix = "$propertiesPath$runtime/"
            val manifestName = prefix + "runtime.json"
            val runtimeFiles = names.filter { it.startsWith(prefix) }
            require(manifestName in runtimeFiles && "${prefix}native/$library" in runtimeFiles) {
                "The aggregate JAR is missing $runtime resources"
            }
            val runtimeDirectory = output.resolve(runtime)
            runtimeFiles.forEach { name ->
                val entry = runtimeDirectory.resolve(name.removePrefix(prefix))
                entry.parent.createDirectories()
                jar.getInputStream(jar.getEntry(name)).use { Files.copy(it, entry) }
            }
            val manifest = runtimeDirectory.resolve("runtime.json")
            val digest = releaseHash(manifest)
            val identity = declared[runtime] as? Map<*, *> ?: error("Missing runtime manifest identity")
            require(digest == identity["manifestSha256"]) { "Embedded manifest hash differs for $runtime" }
            nativeHashes[runtime] = mapOf(
                "manifestSha256" to digest, "nativeSha256" to releaseHash(runtimeDirectory.resolve("native/$library"))
            )
            expected += runtimeFiles
        }
        require(names.filter(::nativeReleaseEntry).toSet() == expected) { "Unexpected native file in the aggregate JAR" }
    }
    for (suffix in listOf("-sources.jar", "-javadoc.jar")) {
        val jar = artifacts.mainJar.resolveSibling("${artifacts.module}-${artifacts.version}$suffix")
        ZipFile(jar.toFile()).use {
            require(releaseZipFiles(it).none { name -> nativeReleaseEntry(name) || name.startsWith("META-INF/native-image/") }) {
                "Native resources belong in the main release JAR"
            }
        }
    }
    return nativeHashes
}

/** Recognize the published runtime namespace and native library suffixes. */
private fun nativeReleaseEntry(name: String): Boolean =
    name.startsWith(propertiesPath) || name.substringAfterLast('.').lowercase() in setOf("so", "dll", "dylib")

/** Capture the verified Maven repository, native evidence and resolved Java SBOM for downstream jobs. */
internal fun prepareReleaseCandidate(project: Project, version: String, commit: String, nativeRoot: Path, output: Path) {
    val settings = releaseNativeSettings(project, commit)
    val stage = project.layout.buildDirectory.dir("repository").get().asFile.toPath()
    val artifact = ReleaseArtifacts(stage, project.group.toString(), project.name, version)
    val originalFiles = artifact.fingerprints()
    val root = project.rootProject.projectDir.toPath()
    require(releaseHead(root) == commit) { "Candidate assembly must run on the selected revision" }
    val epoch = releaseEpoch(project, commit)
    require(releaseLibraries.keys.all { Files.isDirectory(nativeRoot.resolve(it)) }) { "Missing native producer tree" }
    val evidence = output.resolve("evidence").createDirectories()
    val snapshot = artifact.copyTo(output.resolve("candidate"))
    val temporary = Files.createTempDirectory(output, "runtime-check-")
    try {
        val hashes = inspectReleaseJar(snapshot, temporary)
        for ((runtime, _) in releaseLibraries) {
            val producer = nativeRoot.resolve(runtime)
            val embedded = temporary.resolve(runtime)
            val files = releaseInventory(producer)
            require(files == releaseInventory(embedded) && files.all {
                releaseHash(producer.resolve(it)) == releaseHash(embedded.resolve(it))
            }) { "Assembly changed the native producer bytes for $runtime" }
            val receipt = nativeRoot.resolve("evidence/$runtime")
            verifyReleaseNative(settings, embedded, receipt, runtime, commit, epoch)
            releaseInventory(receipt).forEach {
                val path = evidence.resolve("native/$runtime/$it")
                path.parent.createDirectories()
                receipt.resolve(it).copyTo(path)
            }
        }
        val bom = evidence.resolve("maven-product.cdx.json")
        project.layout.buildDirectory.file("evidence/maven-product.cdx.json").get().asFile.toPath().copyTo(bom)
        verifyMavenBom(project, settings, bom, commit, version)
        val record = mapOf(
            "sourceCommit" to commit, "version" to version, "files" to originalFiles, "runtimes" to hashes,
            "evidence" to releaseInventory(evidence).sorted().associateWith { releaseHash(evidence.resolve(it)) }
        )
        evidence.resolve("assembly.json").writeText(JsonOutput.prettyPrint(JsonOutput.toJson(record)) + "\n")
        verifyPom(snapshot)
        require(snapshot.fingerprints() == originalFiles && artifact.fingerprints() == originalFiles) {
            "Maven bytes changed during release assembly"
        }
    } finally {
        temporary.toFile().deleteRecursively()
    }
}

/** Verify the exact assembly, native evidence and matching-host Maven and AOT receipts. */
internal fun verifyReleaseCandidate(
    project: Project, version: String, commit: String, root: Path, receipts: Path, expectedDigest: String?
): ReleaseArtifacts {
    val artifacts = ReleaseArtifacts(root.resolve("candidate"), project.group.toString(), project.name, version)
    val evidence = root.resolve("evidence")
    val assembly = releaseJson(evidence.resolve("assembly.json").readText())
    val files = artifacts.fingerprints()
    val digest = artifacts.digest()
    require(assembly["sourceCommit"] == commit && assembly["version"] == version && assembly["files"] == files
        && (expectedDigest == null || expectedDigest == digest)) { "The candidate differs from the approved assembly" }
    val recorded = assembly["evidence"] as? Map<*, *> ?: error("Missing native provenance and Java SBOM digests")
    require(releaseInventory(evidence) == recorded.keys + "assembly.json" && recorded.all { (name, hash) ->
        name is String && releaseHash(evidence.resolve(name)) == hash
    }) { "Release evidence changed after assembly" }
    verifyPom(artifacts)
    val settings = releaseNativeSettings(project, commit)
    val epoch = releaseEpoch(project, commit)
    verifyMavenBom(project, settings, evidence.resolve("maven-product.cdx.json"), commit, version)
    val temporary = Files.createTempDirectory(project.layout.buildDirectory.get().asFile.toPath().createDirectories(), "release-runtime-")
    try {
        val hashes = inspectReleaseJar(artifacts, temporary)
        require(hashes == assembly["runtimes"] && releaseInventory(receipts) == releaseLibraries.keys.map { "$it.json" }.toSet()) {
            "Expected one matching-host receipt per runtime in the aggregate JAR"
        }
        for ((runtime, identity) in hashes) {
            verifyReleaseNative(settings, temporary.resolve(runtime), evidence.resolve("native/$runtime"), runtime, commit, epoch)
            val receipt = nativeObject(receipts.resolve("$runtime.json"))
            verifyReleaseReceipt(artifacts, files, runtime, identity, receipt)
        }
        require(artifacts.digest() == digest) { "The Maven artifacts changed during verification" }
        return artifacts
    } finally {
        temporary.toFile().deleteRecursively()
    }
}

/** Bind an independent consumer receipt to the exact release artifact hashes and embedded native runtime. */
internal fun verifyReleaseReceipt(
    artifacts: ReleaseArtifacts, files: Map<String, String>, runtime: String,
    identity: Map<String, String>, receipt: Map<*, *>,
) {
    val jar = files.getValue(artifacts.mainJar.fileName.toString())
    val native = identity.getValue("nativeSha256")
    val manifest = identity.getValue("manifestSha256")
    require(runtime in releaseLibraries && files.keys == artifacts.names && files.values.all(releaseDigest::matches)
        && releaseDigest.matches(native) && releaseDigest.matches(manifest)) { "Missing verified release identity" }
    val parity = receipt["platformParity"] as? Map<*, *>
    require(runtime == "linux-x86_64" || (parity?.get("runtime") == runtime
        && parity["jarSha256"] == jar && parity["librarySha256"] == native)) {
        "The release is missing exact-candidate native parity observations for $runtime"
    }
    /** Require one classpath result and one JPMS result in the receipt for this execution kind. */
    fun matchesModes(field: String): Boolean {
        val modes = receipt[field] as? List<*> ?: return false
        return modes.size == 2 && modes.toSet() == setOf("classpath", "JPMS")
    }
    require(receipt["runtimeId"] == runtime && receipt["version"] == artifacts.version && receipt["files"] == files
        && matchesModes("javaModes") && matchesModes("nativeImageModes") && receipt["kotlinExecuted"] == true
        && receipt["gradleExecuted"] == true && receipt["runtimeManifestSha256"] == manifest
        && receipt["loadedNativeSha256"] == native) {
        "Consumer receipt does not verify the exact Maven artifact and runtime on $runtime"
    }
}
