package korda

import org.gradle.api.Project
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.jvm.toolchain.JavaToolchainService
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

private const val schemaModule = "io.github.izuloom.korda.mxc"
private const val schemaEntryPoint = "SchemaSuite"
private const val fixtureCount = 1735
private const val coverageCount = 785
private const val stableCount = 496

/** Requires an object when reading a nested fixture value. */
internal fun Any?.obj(): Map<String, Any?> = generatorObject(this)

/** Requires an array when reading a nested fixture value. */
internal fun Any?.array(): List<Any?> = generatorArray(this)

/** Configures codec tests and compatibility checks for the Maven candidate. */
fun Project.configureSchemaTests() {
    val externalRepo = providers.gradleProperty("candidateRepo")
    val toolchain = extensions.getByType(JavaPluginExtension::class.java).toolchain
    val java = extensions.getByType(JavaToolchainService::class.java).launcherFor(toolchain)
    val runtimeClasspath = configurations.named("runtimeClasspath")
    val schemaFixtures = layout.projectDirectory.dir("src/schemaTest")
    val work = layout.buildDirectory.dir("verification/schema")
    val repository = externalRepo.orElse(layout.buildDirectory.dir("repository").map { it.asFile.absolutePath })

    val generateCorpus = tasks.register("generateSchemaCorpus") {
        group = "verification"
        description = "Compiles the reviewed Draft 7 cases into Java test sources."
        inputs.file(schemaFixtures.file("resources/draft7-oracle.json"))
        inputs.files(fileTree("src/generator/schema") { include("schema-mapping.json") })
        outputs.dir(work.map { it.dir("generated") })
        doLast {
            val source = upstreamSchemaSource()
            val fixture = generatorJson(schemaFixtures.file("resources/draft7-oracle.json").asFile.toPath()).obj()
            verifyOracleFixture(fixture, source, file("src/generator/schema/schema-mapping.json").toPath())
            val rows = fixture.getValue("cases").array().map { it.array() }
            val generated = work.get().dir("generated").asFile.toPath()
            Files.createDirectories(generated)
            writeSchemaSuite(generated, "$schemaModule.dev.internal.schema", "GeneratedCorpus", rows, false)
            writeSchemaSuite(generated, "$schemaModule.internal.json", "StableCorpus",
                rows.filter { (it.first() as String).startsWith("1.0.0:") }, true)
        }
        // The upstream checkout may not exist at configuration time. Recheck its exact bytes.
        dependsOn("prepareMxcSource")
        outputs.upToDateWhen { false }
    }

    val compileCorpus = tasks.register("compileSchemaTests") {
        group = "verification"
        dependsOn(generateCorpus)
        if (!externalRepo.isPresent) dependsOn("stageMaven")
        inputs.files(fileTree(schemaFixtures.dir("java").asFile))
        inputs.dir(work.map { it.dir("generated") })
        outputs.dir(work.map { it.dir("classes") })
        outputs.upToDateWhen { false }
        doLast {
            val candidate = SchemaCandidate.read(file(repository.get()).toPath(), version.toString())
            val directory = work.get().asFile.toPath()
            val sources = fileTree(directory.resolve("generated").toFile()).matching { include("**/*.java") }.files +
                fileTree(schemaFixtures.dir("java").asFile).matching { include("**/*.java") }.files
            val classpath = classpathOf(candidate.jar.toFile(), runtimeClasspath.get().files)
            schemaCompile(java.get().metadata.installationPath.asFile.toPath(), directory,
                sources.map { it.toPath() }, classpath, directory.resolve("classes"))
            candidate.confirmBytes()
        }
    }
    val jvm = tasks.register("checkSchemaJvm") {
        group = "verification"
        description = "Checks the packaged codec and independent Draft 7 corpus on the JVM."
        dependsOn(compileCorpus, "checkSchemaGenerator")
        doLast {
            val directory = work.get().asFile.toPath()
            val candidate = SchemaCandidate.read(file(repository.get()).toPath(), version.toString())
            val classpath = classpathOf(directory.resolve("classes").toFile(),
                listOf(candidate.jar.toFile()) + runtimeClasspath.get().files)
            schemaCommand(directory, "jvm", listOf(schemaTool(java.get().metadata.installationPath.asFile.toPath(), "java"),
                "-ea", "-cp", classpath, schemaEntryPoint), 120)
            candidate.confirmBytes()
        }
    }
    tasks.register("checkSchema") {
        group = "verification"
        description = "Checks the packaged codec on the JVM and Native Image."
        dependsOn(jvm)
        doLast {
            val directory = work.get().asFile.toPath()
            val candidate = SchemaCandidate.read(file(repository.get()).toPath(), version.toString())
            val classpath = classpathOf(directory.resolve("classes").toFile(),
                listOf(candidate.jar.toFile()) + runtimeClasspath.get().files)
            val imageTool = consumerTool(project.consumerJavaHome(), "native-image")
            check(File(imageTool).isFile) { "Missing Native Image compiler at $imageTool" }
            val binary = directory.resolve("schema-suite")
            val nativeCommand = listOf(imageTool, "-O2", "-march=compatibility", "--parallelism=4", "-J-Xmx4g",
                "-cp", classpath, schemaEntryPoint, binary.toString())
            schemaCommand(directory, "native-image", nativeCommand, 35 * 60)
            schemaCommand(directory, "native-run", listOf(schemaExecutable(binary).toString()), 120)
            candidate.confirmBytes()
        }
    }

    tasks.register("checkSchemaGenerator") {
        group = "verification"
        description = "Checks schema generation determinism and rejection of unsupported inputs."
        dependsOn("prepareMxcSource")
        doLast {
            verifySchemaGenerator(upstreamSchemaSource(), file("src/generator/schema").toPath(),
                file("src/native/pins.json").toPath(), layout.buildDirectory.get().dir("verification/schema-generator").asFile.toPath())
        }
    }
    configureCompatibilityChecks(repository, externalRepo.isPresent, java, runtimeClasspath)
}

/** Locates the pinned source prepared by the native producer. */
internal fun Project.upstreamSchemaSource(): Path = nativeSettings().source

/** Checks the frozen corpus and its source rows against the pinned schema bytes. */
private fun verifyOracleFixture(fixture: Map<String, Any?>, upstream: Path, mapping: Path) {
    check(fixture["oracle"] == "jsonschema 4.26.0 Draft7Validator") { "Unexpected independent oracle identity" }
    check(fixture["upstreamCommit"] == "c66201839d63cae2239db5e92f1f1d6076cf5181")
    val schemas = fixture.getValue("schemaSha256").obj()
    check(schemas.size == 3)
    for ((relative, digest) in schemas) {
        check(schemaSha256(upstream.resolve(relative)) == digest) {
            "Pinned schema bytes changed. Review the independent Draft 7 corpus for $relative."
        }
    }
    val coverage = fixture.getValue("coverage").array().map { it.obj() }
    val rows = fixture.getValue("cases").array().map { it.array() }
    val reviewedIds = coverage.map { it["source_id"] }.toSet()
    val mappingIds = generatorJson(mapping).obj().getValue("entries").array().map { it.obj()["source_id"] }
    check(coverage.size == coverageCount && reviewedIds.size == coverageCount)
    check(mappingIds.size == coverageCount && mappingIds.toSet() == reviewedIds)
    val assertions = rows.map { (it[0] as String).substringAfter(':') to it[4] }.toSet()
    for (entry in coverage) {
        val id = entry.getValue("source_id")
        check(entry["positive"] == true && ("$id:positive" to true) in assertions)
        check(entry["negative"] == (("$id:negative" to false) in assertions))
    }
    check(rows.size == fixtureCount)
    check(rows.count { (it[0] as String).startsWith("1.0.0:") } == stableCount)
    val historical = rows.filterNot { "#" in it[0] as String }
        .groupBy { (it[0] as String).substringBefore(':') }
        .mapValues { (_, cases) -> cases.size to cases.count { it[4] == true } }
    check(historical == mapOf("0.9.0-alpha" to (59 to 22), "1.0.0" to (59 to 22), "1.1.0-alpha" to (73 to 26)))
}

/** Generates direct calls to the validators so Native Image executes the same cases without reflection. */
private fun writeSchemaSuite(
    output: Path,
    packageName: String,
    className: String,
    rows: List<List<Any?>>,
    stable: Boolean,
) {
    val batches = rows.chunked(80)
    val code = buildString {
        appendLine("package $packageName;")
        appendLine("import $schemaModule.config.JsonValue;")
        appendLine("public final class $className {")
        appendLine("    private $className() {}")
        appendLine("    private static void check(boolean actual, boolean expected, String id) {")
        appendLine("        if (actual != expected) throw new AssertionError(id);")
        appendLine("    }")
        appendLine("    public static void main(String[] args) {")
        batches.indices.forEach { appendLine("        batch$it();") }
        appendLine("        System.out.println(\"$className: ${rows.size} comparisons\");")
        appendLine("    }")
        for ((index, batch) in batches.withIndex()) {
            appendLine("    private static void batch$index() {")
            for ((label, validator, method, json, accepted) in batch) {
                val type = if (stable) "StableSchema" else validator as String
                check(type == "StableSchema" || Regex("Schema[0-9a-z_]+").matches(type))
                check(Regex("n[0-9]+").matches(method as String) && accepted is Boolean)
                appendLine("        check($type.$method(JsonValue.parse(${generatorCanonical(json)})), $accepted, ${generatorCanonical(label)});")
            }
            appendLine("    }")
        }
        appendLine("}")
    }
    Files.writeString(output.resolve("$className.java"), code)
}

/** Resolves an executable from the selected toolchain. */
internal fun schemaTool(home: Path, name: String): String {
    val base = home.resolve("bin").resolve(name)
    val candidates = if (File.separatorChar == '\\') listOf(
        base.resolveSibling("$name.exe"), base.resolveSibling("$name.cmd"), base.resolveSibling("$name.bat")
    ) else listOf(base)
    return candidates.firstOrNull(Files::isRegularFile)?.toString()
        ?: error("Missing $name in the selected JDK or GraalVM home $home")
}

/** Returns the platform-specific Native Image output file. */
internal fun schemaExecutable(path: Path): Path =
    if (File.separatorChar == '\\') path.resolveSibling("${path.fileName}.exe") else path

/** Joins runtime class paths without adding any product class directory implicitly. */
internal fun classpathOf(first: File, remaining: Iterable<File>): String =
    (listOf(first) + remaining).joinToString(File.pathSeparator) { it.absolutePath }

/** Compiles one isolated Java fixture against the selected candidate. */
internal fun schemaCompile(
    jdk: Path, work: Path, sources: List<Path>, classpath: String, destination: Path,
) {
    Files.createDirectories(destination)
    schemaCommand(work, "javac-${destination.fileName}", listOf(schemaTool(jdk, "javac"), "--release", "25",
        "-encoding", "UTF-8", "-Xlint:all", "-Werror", "-cp", classpath, "-d", destination.toString()) +
        sources.map { it.toString() }.sorted(), 120)
}

/** Captures one tool invocation with an explicit timeout and its exit status. */
internal fun schemaCommand(
    work: Path, label: String, arguments: List<String>, seconds: Long, requireSuccess: Boolean = true,
): Pair<Int, String> {
    Files.createDirectories(work)
    val log = work.resolve("$label.log")
    val wrapped = if (File.separatorChar == '\\' &&
        (arguments.first().endsWith(".cmd", ignoreCase = true) || arguments.first().endsWith(".bat", ignoreCase = true)))
        listOf("cmd.exe", "/d", "/c", "call") + arguments else arguments
    val command = ProcessBuilder(wrapped).directory(work.toFile()).redirectErrorStream(true).redirectOutput(log.toFile())
    command.environment()["XDG_CACHE_HOME"] = work.resolve("cache").toAbsolutePath().toString()
    val process = command.start()
    if (!process.waitFor(seconds, TimeUnit.SECONDS)) {
        process.descendants().forEach { it.destroyForcibly() }
        process.destroyForcibly()
        error("$label exceeded ${seconds}s. See $log")
    }
    val output = Files.readString(log)
    if (requireSuccess) {
        print(output)
        check(process.exitValue() == 0) { "$label exited ${process.exitValue()}. See $log" }
    }
    return process.exitValue() to output
}

/** Computes the SHA-256 of a file without making a text normalization pass. */
internal fun schemaSha256(path: Path): String {
    val digest = MessageDigest.getInstance("SHA-256")
    Files.newInputStream(path).use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count == -1) break
            digest.update(buffer, 0, count)
        }
    }
    return java.util.HexFormat.of().formatHex(digest.digest())
}

/** Writes a test result atomically after the final candidate hash check. */
internal fun writeSchemaReceipt(path: Path, value: Any?) {
    Files.createDirectories(path.parent)
    val temporary = Files.createTempFile(path.parent, path.fileName.toString(), ".tmp")
    try {
        Files.writeString(temporary, generatorCanonical(value) + "\n")
        Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally {
        Files.deleteIfExists(temporary)
    }
}
