package korda

import org.gradle.api.Project
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile

/** Checks deterministic output, corpus coverage and the generator's unsupported-input failures. */
internal fun verifySchemaGenerator(upstream: Path, inputs: Path, pins: Path, output: Path) {
    Files.createDirectories(output)
    val work = Files.createTempDirectory(output, "trial-")
    val first = work.resolve("first")
    val second = work.resolve("second")
    generateSchema(inputs, pins, upstream, first.resolve("sources"), first.resolve("schema-generation.json"))
    generateSchema(inputs, pins, upstream, second.resolve("sources"), second.resolve("schema-generation.json"))
    sameSchemaTree(first, second, "Schema")
    check(generatorJson(first.resolve("schema-generation.json")).obj()["coverage"].array().size == 785)

    rejectGeneratorInput("Unknown assertion") {
        SchemaCompiler(mapOf("type" to "object", "properties" to mapOf("security" to mapOf("futureAssertion" to true))))
    }
    rejectGeneratorInput("Unreviewed regular expression") {
        SchemaCompiler(mapOf("definitions" to mapOf("W365AgentsGuid" to mapOf("pattern" to ".*"))))
    }
    rejectGeneratorInput("Unsupported reference") {
        SchemaCompiler(mapOf("\$ref" to "https://example.invalid/schema")).source("test", "Test")
    }
    val alteredUpstream = work.resolve("altered")
    for ((_, original) in schemaPaths(upstream)) {
        val destination = alteredUpstream.resolve(upstream.relativize(original))
        Files.createDirectories(destination.parent)
        Files.copy(original, destination)
    }
    Files.writeString(alteredUpstream.resolve("schemas/stable/mxc-config.schema.0.9.0-alpha.json"), "{}")
    rejectGeneratorInput("source hash mismatch") {
        generateSchema(inputs, pins, alteredUpstream, work.resolve("bad-sources"), work.resolve("bad-receipt.json"))
    }
}

/** Requires an input to fail with the expected generator diagnostic. */
private fun rejectGeneratorInput(message: String, action: () -> Unit) {
    val failure = runCatching(action).exceptionOrNull()
    check(failure is IllegalArgumentException && failure.message.orEmpty().contains(message, ignoreCase = true)) {
        "Expected generator rejection '$message', received $failure"
    }
}

/** Verifies generation against the exact runtime cohort already stored in the candidate. */
internal fun Project.verifyCompatibilityGeneration(
    candidate: SchemaCandidate, upstream: Path, output: Path, runtimeIds: Set<String>,
) {
    val work = Files.createTempDirectory(output, "metadata-")
    val nativeRoot = work.resolve("native")
    val staticResources = layout.projectDirectory.dir("src/main/resources").asFile.toPath()
    val abiInputs = layout.projectDirectory.dir("src/generator/abi").asFile.toPath()
    val pins = layout.projectDirectory.file("src/native/pins.json").asFile.toPath()
    val descriptors = work.resolve("abi")
    Files.createDirectories(descriptors)
    val abi = checkedAbi(abiInputs, pins)
    val abiHash = generatorHash(generatorCanonical(abi).toByteArray())
    Files.writeString(descriptors.resolve("descriptors.json"), generatorCanonical(
        abiDescriptors(abi, abiInputs) + ("abiManifestSha256" to abiHash)
    ) + "\n")

    val archiveRoot = "META-INF/korda-mxc/"
    ZipFile(candidate.jar.toFile()).use { archive ->
        for (entry in archive.entries().asSequence().filter { !it.isDirectory && it.name.startsWith(archiveRoot) }) {
            val relative = entry.name.removePrefix(archiveRoot)
            if (relative.substringBefore('/') !in runtimeIds) continue
            val target = nativeRoot.resolve(relative).normalize()
            check(target.startsWith(nativeRoot) && '\\' !in relative) { "Unsafe runtime archive entry" }
            Files.createDirectories(target.parent)
            archive.getInputStream(entry).use { Files.copy(it, target) }
        }
    }
    for (attempt in listOf("first", "second")) {
        val directory = work.resolve(attempt)
        val resources = directory.resolve("resources")
        generateRuntime(abiInputs, pins, upstream, nativeRoot, runtimeIds.sorted(), candidate.version,
            directory.resolve("sources"), resources)
        generateNativeImage(abiInputs, pins, descriptors, resources, staticResources, directory.resolve("native-image"))
    }
    sameSchemaTree(work.resolve("first"), work.resolve("second"), "Runtime trust and Native Image")
    val generated = work.resolve("first/native-image/META-INF/native-image/io.github.izuloom.korda/mxc")
    ZipFile(candidate.jar.toFile()).use { archive ->
        for (name in listOf("reachability-metadata.json", "native-image.properties")) {
            val entry = archive.getEntry("META-INF/native-image/io.github.izuloom.korda/mxc/$name")
                ?: error("Missing packaged $name")
            val actual = archive.getInputStream(entry).use { it.readAllBytes() }
            val equivalent = if (name.endsWith(".json")) generatorJson(generated.resolve(name)) == generatorJson(actual)
                else Files.readAllBytes(generated.resolve(name)).contentEquals(actual)
            check(equivalent) {
                "Packaged AOT metadata differs from regenerated $name"
            }
        }
    }
}

/** Compares each file and its relative path from two isolated generator runs. */
private fun sameSchemaTree(first: Path, second: Path, description: String) {
    check(schemaTreeHashes(first) == schemaTreeHashes(second)) { "$description generation changed between repeats" }
}

/** Collects a byte-level identity for every file in a generator output directory. */
private fun schemaTreeHashes(root: Path): Map<String, String> = Files.walk(root).use { entries ->
    entries.filter { Files.isRegularFile(it) }.toList().associate { root.relativize(it).toString() to schemaSha256(it) }
}
