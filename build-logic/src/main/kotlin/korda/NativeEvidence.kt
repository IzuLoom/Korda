package korda

import com.networknt.schema.InputFormat
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SchemaLocation
import com.networknt.schema.SchemaValidatorsConfig
import com.networknt.schema.SpecVersion
import com.networknt.schema.resource.InputStreamSource
import java.nio.file.Path
import kotlin.io.path.*

private val cyclonedxSchemaDigests = mapOf(
    "bom-1.6.schema.json" to "3e92dddbc30cf7f6a02b80f0942b1a4cfd4fb1c26f1dfc4310afa9d613cafb93",
    "spdx.schema.json" to "baa9d3bd1ed57b6751b0887edead6b5063ff53ff7429cf85d476c6c94af0166e",
    "jsf-0.82.schema.json" to "8bae002c25e723db7ee1f26afde680ae1a2b1a8f6b4b4b0fd65dc3becb090aae",
)

/** Check both native and Maven BOMs against local official, pinned schema resources. */
internal fun NativeSettings.validateCycloneDx(bom: NativeJson) {
    val schemas = cyclonedxSchemaDigests.map { (name, digest) ->
        val path = nativeInputs.resolve("schemas/$name")
        require(nativeDigest(path) == digest) { "Official CycloneDX schema changed: $name" }
        nativeText(nativeObject(path)["\$id"]) to path
    }.toMap()
    val factory = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V7) { builder ->
        builder.schemaLoaders { loaders ->
            loaders.add { iri ->
                val key = iri.toString().substringBefore('#').replaceFirst("https://cyclonedx.org/", "http://cyclonedx.org/")
                val path = schemas[key] ?: error("Unpinned CycloneDX schema reference: $iri")
                InputStreamSource { path.inputStream() }
            }
        }
    }
    val configuration = SchemaValidatorsConfig.builder().formatAssertionsEnabled(true).build()
    val schema = factory.getSchema(SchemaLocation.of("http://cyclonedx.org/schema/bom-1.6.schema.json"), configuration)
    val errors = schema.validate(nativeJson(bom), InputFormat.JSON)
    require(errors.isEmpty()) { "CycloneDX 1.6 validation failed: ${errors.joinToString().take(4000)}" }
}

/** Selects the provenance field for the runtime's executable format. */
internal fun nativeEvidenceKey(host: NativeRuntime): String = when (host) {
    NativeRuntime.LINUX -> "elf"
    NativeRuntime.MACOS -> "machO"
    NativeRuntime.WINDOWS -> "pe"
}

/** Bind the release sidecars to the exact runtime, source, target, version and matching-host observations. */
internal fun NativeSettings.verifyEvidence(
    runtimeDirectory: Path, evidenceDirectory: Path, runtimeId: String, expectedCommit: String? = null
): NativeJson {
    val host = NativeRuntime.fromId(runtimeId)
    val manifest = verifyRuntime(runtimeDirectory, runtimeId)
    val inventory = nativeInventory(runtimeDirectory)
    val manifestDigest = inventory.getValue("runtime.json")
    val library = runtimeDirectory.resolve("native/${host.library}")
    val abi = abiLock().first
    val provenanceFile = evidenceDirectory.resolve("provenance.json")
    val metadataFile = evidenceDirectory.resolve("production-metadata.json")
    val bomFile = evidenceDirectory.resolve("native-$runtimeId.cdx.json")
    require(evidenceDirectory.isDirectory(java.nio.file.LinkOption.NOFOLLOW_LINKS) &&
        listOf(provenanceFile, metadataFile, bomFile).all { it.isRegularFile(java.nio.file.LinkOption.NOFOLLOW_LINKS) })
    val provenance = nativeObject(provenanceFile)
    val graph = nativeObject(metadataFile)
    val bom = nativeObject(bomFile)
    val epoch = (provenance["sourceDateEpoch"] as? Number)?.toLong() ?: error("Missing native producer timestamp")
    val sourceIdentity = checkSource()
    val expected = sourceIdentity + mapOf("runtimeId" to runtimeId, "targetTriple" to host.triple,
        "sdkVersion" to version, "nativeFeatures" to pins.features, "manifestSha256" to manifestDigest,
        "matchingCpuExecution" to true, "productionPackages" to nativeArray(graph["packages"]).size)
    require(expected.all { (key, value) -> provenance[key] == value } && epoch >= 0) {
        "Native evidence does not match the source, target or package version"
    }
    val commit = nativeText(provenance["productCommit"])
    require(commit.matches(Regex("[a-f0-9]{40}")) && (expectedCommit == null || commit == expectedCommit)) {
        "Producer built a different product commit: $commit"
    }
    if (expectedCommit != null) {
        val expectedEpoch = nativeGit(root, "show", "-s", "--format=%ct", expectedCommit).trim().toLong()
        require(epoch == expectedEpoch) { "Producer timestamp differs from the selected product commit" }
    }
    val actualHost = nativeObject(provenance["host"])
    val machine = nativeText(actualHost["machine"])
    val system = nativeText(actualHost["system"])
    require(when (host) {
        NativeRuntime.LINUX -> system == "Linux" && machine in setOf("amd64", "x86_64")
        NativeRuntime.MACOS -> system == "Darwin" && machine in setOf("aarch64", "arm64")
        NativeRuntime.WINDOWS -> system == "Windows" && machine in setOf("amd64", "x86_64")
    }) { "Producer receipt names an incompatible host: $system $machine" }
    val smoke = nativeObject(provenance["nativeSmoke"])
    val discovery = nativeObject(smoke["discovery"])
    val layout = nativeObject(provenance["nativeLayout"])
    val measured = inspectNativeBinary(library, host, abi)
    val nativeSha256 = measured.details.getValue("sha256")
    require(provenance[nativeEvidenceKey(host)] == measured.details && smoke["version"] == pins.nativeVersion &&
        smoke["malformedSpawnIterations"] == 64 && smoke["symbolsChecked"] == 55 &&
        discovery.keys == setOf("mxc_available_backends_json", "mxc_platform_support_json") &&
        layout["structures"] == 5 && layout["offsets"] == 20 && layout["nativeLibrarySha256"] == nativeSha256) {
        "Native producer evidence is missing binary or ABI observations"
    }
    val compiler = nativeText(provenance["rustc"])
    require(compiler.startsWith("rustc ${pins.rustVersion} ") && "host: ${host.triple}" in compiler.lineSequence())
    val reproduction = nativeObject(provenance["reproducibility"])
    val rounds = nativeArray(reproduction["rounds"]).map(::nativeObject)
    require(reproduction["status"] == "passed" && reproduction["runtimeId"] == runtimeId &&
        reproduction["upstreamCommit"] == pins.upstreamCommit && (reproduction["sourceDateEpoch"] as Number).toLong() == epoch &&
        reproduction["comparedFiles"] == inventory.size && reproduction["referenceInventory"] == inventory &&
        rounds.size == 2 && rounds.all { it["inventory"] == inventory && it["physicalPathsAbsent"] == true }) {
        "Fresh native builds do not reproduce the packaged bytes"
    }
    val lock = lockedChecksums(source)
    val packages = nativeArray(graph["packages"]).map(::nativeObject)
    val licenses = nativeArray(manifest["licenses"]).map(::nativeObject)
    require(graph["targetTriple"] == host.triple && packages.map {
        val name = nativeText(it["name"])
        val version = nativeText(it["version"])
        require(it["checksum"] == lock.getValue(name to version)) { "Native BOM checksum differs from Cargo.lock: $name $version" }
        Triple(name, version, nativeText(it["license"]).replace("/", " OR "))
    }.toSet() == licenses.map {
        Triple(nativeText(it["component"]), nativeText(it["version"]), nativeText(it["licenseExpression"]))
    }.toSet() && licenses.size == packages.size) { "Native license notices and the Cargo graph differ" }
    require(bom == nativeBom(graph, host, epoch)) { "CycloneDX BOM differs from the native dependency graph" }
    validateCycloneDx(bom)
    val bomDigest = nativeDigest(bomFile)
    require(provenance["sbomSha256"] == bomDigest) { "Producer evidence names a different native BOM" }
    return mapOf("runtimeId" to runtimeId, "targetTriple" to host.triple, "manifestSha256" to manifestDigest,
        "nativeSha256" to nativeSha256, "sbomSha256" to bomDigest,
        "provenanceSha256" to nativeDigest(provenanceFile), "metadataSha256" to nativeDigest(metadataFile))
}
