package korda

import org.gradle.api.Project
import org.gradle.api.artifacts.Configuration
import org.gradle.api.provider.Provider
import org.gradle.jvm.toolchain.JavaLauncher
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.zip.ZipFile
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

private const val compatibilityModule = "io.github.izuloom.korda.mxc"
private const val upstreamCommit = "c66201839d63cae2239db5e92f1f1d6076cf5181"
private const val designCommit = "810366750845a5e3d43cb3369f6d53475ff4552a"
private const val apiIdentity = "17aa1f6c4191d237b67a6669e843d0f7e22c6d0dcab8347708d314b7c380261e"
private const val abiIdentity = "6894db95891ff6f12013d855ddefadecbc75071828a2e6af99c97a99e7e87862"
private const val schemaIdentity = "34ec6be35a4ceec032e8ed28f214cc415e760488b3af01e122a938152fd02809"
private const val dispositionIdentity = "e48453c7e1dea45497115c443983c07c36b45fb46d73542f80c6aa4dd4b9d216"
private const val resourceRoot = "META-INF/korda-mxc/"
private const val nativeImageRoot = "META-INF/native-image/io.github.izuloom.korda/mxc/"
private const val embeddedPom = "META-INF/maven/io.github.izuloom.korda/mxc/pom.xml"
private val publicPackages = setOf(compatibilityModule, "$compatibilityModule.config", "$compatibilityModule.dev")

/** Binds the candidate identity to its installed POM and runtime index. */
internal data class SchemaCandidate(val jar: Path, val pom: Path, val version: String, val digest: String, val pomDigest: String) {
    /** Refuses evidence generated while the staged Maven files were changing. */
    fun confirmBytes() {
        check(schemaSha256(jar) == digest && schemaSha256(pom) == pomDigest) {
            "Candidate JAR or POM SHA-256 changed during verification"
        }
    }

    companion object {
        /** Reads one staged Maven candidate and validates its embedded identity. */
        fun read(repository: Path, version: String): SchemaCandidate {
            require(Regex("[A-Za-z0-9][A-Za-z0-9.+-]*").matches(version)) { "Invalid candidate version" }
            val base = repository.resolve("io/github/izuloom/korda/mxc").resolve(version).resolve("mxc-$version")
            val jar = base.resolveSibling("${base.fileName}.jar")
            val pom = base.resolveSibling("${base.fileName}.pom")
            val originalPom = Files.readAllBytes(pom)
            val xml = DocumentBuilderFactory.newDefaultInstance().apply {
                isNamespaceAware = true
                setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
                setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
                setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
            }.newDocumentBuilder().parse(ByteArrayInputStream(originalPom))
            val elements = xml.documentElement.childNodes
            val versions = (0 until elements.length).map(elements::item).filter { it.localName == "version" }
            check(versions.single().textContent == version) { "Installed candidate POM version differs" }
            ZipFile(jar.toFile()).use { zip ->
                val names = zip.entries().asSequence().map { it.name }.toList()
                check(names.count { it == embeddedPom } == 1 && names.count { it == "${resourceRoot}expected-runtimes.json" } == 1)
                check(zip.bytes(embeddedPom).contentEquals(originalPom)) { "Candidate POM differs from the embedded POM" }
                check(zip.json("${resourceRoot}expected-runtimes.json")["sdkVersion"] == version) {
                    "Installed candidate and runtime index versions differ"
                }
            }
            return SchemaCandidate(jar, pom, version, schemaSha256(jar), sha(originalPom))
        }
    }
}

/** Registers compatibility evidence as a Gradle verification task with shared prerequisites. */
internal fun Project.configureCompatibilityChecks(
    repository: Provider<String>,
    externalRepo: Boolean,
    java: Provider<JavaLauncher>,
    runtimeClasspath: Provider<Configuration>,
) {
    val axesOnly = providers.gradleProperty("compatibilityAxesOnly").map(String::toBoolean).orElse(false)
    val work = layout.buildDirectory.dir("verification/compatibility")
    val fixture = layout.projectDirectory.dir("src/compatibilityTest")
    val hello = configurations.detachedConfiguration(dependencies.create("io.github.izuloom.korda:mxc:0.1.0")).apply {
        isTransitive = false
    }
    val helloPom = configurations.detachedConfiguration(dependencies.create("io.github.izuloom.korda:mxc:0.1.0@pom")).apply {
        isTransitive = false
    }
    val identity = tasks.register("recordCompatibilityCandidate") {
        group = "verification"
        description = "Captures the candidate before its compatibility prerequisites run."
        if (!externalRepo) dependsOn("stageMaven")
        doLast {
            val directory = work.get().asFile.toPath()
            Files.deleteIfExists(directory.resolve("compatibility.json"))
            val product = SchemaCandidate.read(file(repository.get()).toPath(), version.toString())
            writeSchemaReceipt(directory.resolve("candidate.json"), candidateIdentity(product))
        }
    }
    val observations = listOf("checkApi", "checkSchemaJvm", "checkAbi", "checkLoader", "checkPackage", "checkAot")
    tasks.matching { it.name in observations }.configureEach { mustRunAfter(identity) }
    tasks.register("checkCompatibility") {
        group = "verification"
        description = "Checks reviewed ABI, schema, API and Maven compatibility on the same candidate."
        dependsOn(identity, "prepareMxcSource", "checkApi", "checkSchemaJvm")
        if (!axesOnly.get()) dependsOn("checkAbi", "checkLoader", "checkPackage", "checkAot")
        doLast {
            val directory = work.get().asFile.toPath()
            val baseline = generatorJson(fixture.file("resources/baseline.json").asFile.toPath()).obj()
            val candidate = SchemaCandidate.read(file(repository.get()).toPath(), version.toString())
            check(generatorJson(directory.resolve("candidate.json")).obj() == candidateIdentity(candidate)) {
                "Compatibility prerequisites observed a different candidate"
            }
            val upstream = upstreamSchemaSource()
            checkCompatibilityBaseline(baseline, upstream,
                file("src/generator/abi/native-abi.json").toPath(),
                file("src/generator/schema/schema-mapping.json").toPath(),
                file("src/consumerTest/api/declarations.json").toPath())
            val compiled = layout.buildDirectory.file("verification/api-rows.txt").get().asFile.readLines().toSet()
            val reference = baseline.getValue("compiledRows").array().map { it as String }.toSet()
            check(reference == baseline.getValue("symbols").array().map { apiRow(it.obj()) }.toSet()) {
                "Compiled row fixture diverges from the reviewed public API"
            }
            check(compiled == reference) { "Compiled API drift: ${(compiled - reference) + (reference - compiled)}" }
            val jdk = java.get().metadata.installationPath.asFile.toPath()
            val classpath = classpathOf(candidate.jar.toFile(), runtimeClasspath.get().files)
            val compiledExpectations = inspectCompatibilityCandidate(candidate, baseline, jdk, classpath,
                fixture.file("java/CohortProbe.java").asFile.toPath(), directory)
            checkMigration(jdk, classpath, directory, fixture.dir("java").asFile.toPath(),
                hello.singleFile.toPath(), helloPom.singleFile.toPath())
            verifyCompatibilityGeneration(candidate, upstream, directory, compiledExpectations.keys - compatibilityKeys)

            // Axes-only runs still verify the packaged runtime on their own matching host.
            val smoke = fileTree("src/consumerTest") { include("**/RuntimeSmoke.java") }.files.single().toPath()
            val current = directory.resolve("current-classes")
            schemaCompile(jdk, directory, listOf(smoke), classpath, current)
            schemaCommand(directory, "current-runtime", listOf(schemaTool(jdk, "java"), "--enable-native-access=ALL-UNNAMED",
                "-cp", current.toString() + File.pathSeparator + classpath,
                "consumer.RuntimeSmoke", candidate.version, candidate.digest), 60)

            val coverage = if (axesOnly.get()) CompatibilityCoverage("mechanism_verified", false, emptyMap())
                else checkCompatibilityReceipts(candidate, layout.buildDirectory.get().asFile.toPath())
            candidate.confirmBytes()
            writeSchemaReceipt(directory.resolve("compatibility.json"), candidateIdentity(candidate) + mapOf(
                "evidenceLevel" to coverage.level,
                "sourceRows" to 2212,
                "publicSymbols" to 763,
                "helloMigration" to "intentional_breaking_0.x",
                "checks" to if (axesOnly.get()) listOf("checkApi", "checkSchemaJvm", "packaged-runtime")
                    else observations + "packaged-runtime",
                "deferredBackends" to coverage.deferred,
                "completeAcceptance" to coverage.complete,
            ))
            logger.lifecycle("Compatibility ${coverage.level} for ${candidate.digest}")
        }
    }
}

/** Records the scope actually demonstrated by the candidate's matching-host checks. */
private data class CompatibilityCoverage(val level: String, val complete: Boolean, val deferred: Map<String, Any?>)

/** Checks candidate hashes and deferrals in the already completed consumer and AOT jobs. */
private fun checkCompatibilityReceipts(candidate: SchemaCandidate, build: Path): CompatibilityCoverage {
    val runtime = NativeRuntime.host().id
    val consumer = generatorJson(build.resolve("receipts/$runtime.json"))
    check(consumer["runtimeId"] == runtime && consumer["version"] == candidate.version)
    val hashes = consumer.getValue("files").obj()
    check(hashes[candidate.jar.fileName.toString()] == candidate.digest && hashes[candidate.pom.fileName.toString()] == candidate.pomDigest)
    check(consumer["kotlinExecuted"] == true && consumer["gradleExecuted"] == true)
    val modes = setOf("classpath", "JPMS")
    check(consumer["javaModes"].array().toSet() == modes && consumer["nativeImageModes"].array().toSet() == modes)
    if (runtime != "linux-x86_64") return CompatibilityCoverage("runnable_cases_executed", false, emptyMap())

    val behavior = generatorJson(build.resolve("verification/checkBehaviorAot/evidence.json"))
    check(behavior["mode"] == "native-image" && behavior["jarSha256"] == candidate.digest)
    check(behavior["blocked"].array().isEmpty()) { "The candidate's required backend tests were blocked" }
    val passed = behavior["passed"].array().map { it as String }.toSet()
    check(passed.containsAll(listOf("ownership", "telemetry", "io-allocation-failure",
        "streams/mechanisms", "async/mechanisms", "dev/mechanisms")))
    val deferred = behavior["deferred"].obj()
    val tested = setOf("bubblewrap", "lxc-unprivileged", "lxc-privileged") - deferred.keys
    check(tested.all { backend -> listOf("streams", "async", "pty", "dev").all { "$it/$backend" in passed } })
    return if (deferred.isEmpty()) CompatibilityCoverage("product_verified", true, deferred)
        else CompatibilityCoverage("runnable_cases_executed", false, deferred)
}

/** Builds the candidate identity used by verification and its receipt. */
private fun candidateIdentity(candidate: SchemaCandidate) = mapOf(
    "candidateVersion" to candidate.version,
    "candidateSha256" to candidate.digest,
    "pomSha256" to candidate.pomDigest,
)

/** Checks that each source disposition still describes its reviewed input. */
private fun checkCompatibilityBaseline(
    baseline: Map<String, Any?>, upstream: Path, abiFile: Path, schemaMapping: Path, declarations: Path,
) {
    verifyCompatibilityJson()
    check(baseline["designCommit"] == designCommit && baseline["upstreamCommit"] == upstreamCommit)
    val symbols = baseline.getValue("symbols").array().map { it.obj() }
    val rows = baseline.getValue("sourceDispositions").array().map { it.obj() }
    check(symbols.size == 763 && rows.size == 2212)
    check(sha((generatorCanonical(symbols.map { mapOf("id" to it["id"], "signature" to it["signature"]) }) + "\n").toByteArray()) == apiIdentity)
    check(sha(generatorCanonical(rows).toByteArray()) == dispositionIdentity)
    val ids = symbols.map { it["id"] }.toSet()
    check(rows.map { it["manifest"] to it["sourceId"] }.toSet().size == rows.size)
    check(rows.groupingBy { it["manifest"] }.eachCount() ==
        mapOf("api-coverage.json" to 1339, "schema-coverage.json" to 785, "native-abi.json" to 88))
    for (row in rows) {
        check((row["disposition"] as String).isNotBlank() && (row["rationale"] as String).isNotBlank())
        check(row["tasks"].array().isNotEmpty() && row["tests"].array().isNotEmpty())
        val targets = row["javaSymbols"].array()
        check(row["disposition"] != "public_api" || targets.isNotEmpty())
        check(ids.containsAll(targets)) { "Source disposition references an absent Java declaration" }
    }
    val liveSymbols = generatorJson(declarations).obj().getValue("symbols").array().map { it.obj() }
    val declarationKeys = setOf("owner", "kind", "signature")
    check(liveSymbols.map { it.filterKeys(declarationKeys::contains) } ==
        symbols.map { it.filterKeys(declarationKeys::contains) }) { "Public declaration catalog drift" }
    val abi = generatorJson(abiFile).obj()
    check(sha(generatorCanonical(abi).toByteArray()) == abiIdentity) { "Reviewed ABI manifest changed" }
    val abiEntries = abi.getValue("entries").array().map { it.obj() }.associateBy { it["id"] }
    for (row in rows.filter { it["manifest"] == "native-abi.json" }) {
        check(sha(generatorCanonical(abiEntries.getValue(row["sourceId"])).toByteArray()) == row["sourceSha256"])
    }
    val reviewedSchema = rows.filter { it["manifest"] == "schema-coverage.json" }.associateBy { it["sourceId"] }
    val mapping = generatorJson(schemaMapping).obj().getValue("entries").array().map { it.obj() }
    check(mapping.size == 785 && mapping.map { it["source_id"] }.toSet() == reviewedSchema.keys)
    for (entry in mapping) {
        val reviewed = reviewedSchema.getValue(entry["source_id"])
        check(entry["disposition"] == reviewed["disposition"] && entry["java_symbols"] == reviewed["javaSymbols"])
    }
    val schemaRows = baseline.getValue("schemas").obj().toSortedMap().map { (version, record) ->
        val row = record.obj()
        val actual = schemaSha256(upstream.resolve(row["path"] as String))
        check(actual == row["sha256"]) { "Original upstream schema bytes changed for $version" }
        mapOf("version" to version, "sha256" to actual)
    }
    check(sha(generatorCanonical(schemaRows).toByteArray()) == schemaIdentity)
}

/** Distinguishes the canonical manifest fingerprint from the runtime's original byte identity. */
private fun verifyCompatibilityJson() {
    for (invalid in listOf("""{"x":1,"x":2}""", """{"x":NaN}""", """{"x":Infinity}""")) {
        check(runCatching { generatorJson(invalid.toByteArray()) }.isFailure) { "Strict JSON accepted $invalid" }
    }
    val compact = """{"value":1}""".toByteArray()
    val spaced = "{ \"value\": 1 }\n".toByteArray()
    check(sha(compact) != sha(spaced))
    check(generatorCanonical(generatorJson(compact)) == generatorCanonical(generatorJson(spaced)))
    check(sha(generatorCanonical(mapOf("abi" to 1, "annotation" to "a")).toByteArray()) !=
        sha(generatorCanonical(mapOf("abi" to 1, "annotation" to "b")).toByteArray()))
}

/** Converts an API declaration to the form emitted by the compiled reflection probe. */
private fun apiRow(symbol: Map<String, Any?>): String {
    val owner = symbol.getValue("owner") as String
    val kind = symbol.getValue("kind") as String
    var signature = symbol.getValue("signature") as String
    if (kind == "constructor" || kind == "method") {
        val head = signature.substringBefore('(')
        val arguments = signature.substringAfter('(').substringBefore(')')
        val tail = signature.substringAfter(')')
        val parameters = mutableListOf<String>()
        var depth = 0
        var start = 0
        for ((index, character) in arguments.withIndex()) {
            when (character) {
                '<', '(', '[' -> depth++
                '>', ')', ']' -> depth--
                ',' -> if (depth == 0) {
                    parameters.add(arguments.substring(start, index).trim().substringBeforeLast(' '))
                    start = index + 1
                }
            }
        }
        val last = arguments.substring(start).trim()
        if (last.isNotEmpty()) parameters.add(last.substringBeforeLast(' '))
        signature = head + "(" + parameters.joinToString(", ") + ")" + tail
    }
    return "$kind|$owner|$signature"
}

private val compatibilityKeys = setOf("sdkVersion", "nativeVersion", "upstreamCommit", "abiManifestSha256", "schemaSha256")
private val runtimeLibraries = mapOf(
    "linux-x86_64" to "libmxc_ffi.so",
    "macos-aarch64" to "libmxc_ffi.dylib",
    "windows-x86_64" to "mxc_ffi.dll",
)

/** Compares embedded runtime bytes, metadata and compiled trust against the reviewed cohort. */
private fun inspectCompatibilityCandidate(
    candidate: SchemaCandidate, baseline: Map<String, Any?>, jdk: Path, classpath: String, probe: Path, directory: Path,
): Map<String, String> {
    val expected = linkedMapOf("sdkVersion" to candidate.version, "nativeVersion" to "1.1.0",
        "upstreamCommit" to upstreamCommit, "abiManifestSha256" to abiIdentity, "schemaSha256" to schemaIdentity)
    ZipFile(candidate.jar.toFile()).use { zip ->
        val entries = zip.entries().asSequence().toList()
        val files = entries.filterNot { it.isDirectory }.map { it.name }
        check(entries.map { it.name }.toSet().size == entries.size) { "Duplicate candidate ZIP entries" }
        check(files.none { it.startsWith('/') || '\\' in it || ".." in it.split('/') }) { "Unsafe ZIP path" }
        val publicFiles = files.filter {
            it.endsWith(".class") && !it.endsWith("package-info.class") &&
                it.substringBeforeLast('/').replace('/', '.') in publicPackages
        }.map { it.removeSuffix(".class").replace('/', '.').replace('$', '.') }.toSet()
        val publicTypes = baseline.getValue("symbols").array().map { it.obj() }
            .filter { it["kind"] == "type" }.map { it["owner"] }.toSet()
        check(publicFiles == publicTypes) { "Unexpected type inventory in an exported package" }
        val audit = zip.json("${resourceRoot}expected-runtimes.json")
        check(expected.filterKeys { it != "schemaSha256" }.all { (key, value) -> audit[key] == value })
        val runtimes = audit.getValue("runtimes").obj()
        check(runtimes.keys == runtimeLibraries.keys || (runtimes.size == 1 && runtimes.keys.single() in runtimeLibraries))
        for ((runtime, recorded) in runtimes) {
            val prefix = "$resourceRoot$runtime/"
            val raw = zip.bytes("${prefix}runtime.json")
            val manifest = generatorJson(raw)
            val digest = sha(raw)
            expected[runtime] = digest
            check(recorded.obj()["manifestSha256"] == digest)
            check(manifest["runtimeId"] == runtime && manifest["sdkVersion"] == candidate.version)
            check(manifest["nativeFeatures"].array().isEmpty() && manifest["abiManifestSha256"] == abiIdentity)
            val declared = manifest.getValue("files").array().map { it.obj() }
            val paths = declared.map { it["path"] as String }.toSet()
            check(paths.size == declared.size)
            check(files.filter { it.startsWith(prefix) }.map { it.removePrefix(prefix) }.toSet() == paths + "runtime.json")
            for (member in declared) check(sha(zip.bytes(prefix + member["path"])) == member["sha256"])
            checkNativeHeader(runtime, zip.bytes("${prefix}native/${runtimeLibraries.getValue(runtime)}"))
        }
        val metadata = zip.json("${nativeImageRoot}reachability-metadata.json")
        val entriesForAot = metadata.getValue("resources").array().map { it.obj() }
        val resources = files.filter { it.startsWith(resourceRoot) || it.startsWith("META-INF/licenses/") ||
            it == "META-INF/LICENSE" || it == "META-INF/NOTICE" }
        val paired = resources.flatMap { listOf(null to it, compatibilityModule to it) }.toSet()
        check(entriesForAot.map { it["module"] to it["glob"] }.toSet() == paired && entriesForAot.size == paired.size)
        val properties = zip.bytes("${nativeImageRoot}native-image.properties").decodeToString()
        check("--enable-native-access" !in properties && "EnableFallbackCompilation" !in properties)
    }
    val classes = directory.resolve("cohort-classes")
    schemaCompile(jdk, directory, listOf(probe), classpath, classes)
    val compiled = schemaCommand(directory, "native-cohort", listOf(schemaTool(jdk, "java"), "-cp",
        classes.toString() + java.io.File.pathSeparator + classpath, "$compatibilityModule.internal.loading.CohortProbe"), 60)
        .second.lineSequence().filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=') }
    check(compiled == expected) { "Compiled loader trust values differ from candidate native or schema identities" }
    return compiled
}

/** Rejects native binaries with architecture or object format outside the candidate cohort. */
private fun checkNativeHeader(runtime: String, data: ByteArray) {
    val bytes = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
    val correct = when (runtime) {
        "linux-x86_64" -> data.size >= 64 && data.take(6).map { it.toInt() } == listOf(0x7f, 69, 76, 70, 2, 1) &&
            bytes.getShort(18).toInt() == 62
        "macos-aarch64" -> data.size >= 32 && bytes.getInt(0) == 0xfeedfacf.toInt() &&
            bytes.getInt(4) == 0x0100000c && bytes.getInt(12) == 6
        "windows-x86_64" -> {
            val pe = if (data.size >= 64) bytes.getInt(60) else 0
            pe >= 64 && pe <= data.size - 26 && bytes.getShort(0).toInt() == 0x5a4d &&
                bytes.getInt(pe) == 0x00004550 && bytes.getShort(pe + 4).toInt() and 0xffff == 0x8664 &&
                bytes.getShort(pe + 22).toInt() and 0x2002 == 0x2002 && bytes.getShort(pe + 24).toInt() == 0x20b
        }
        else -> false
    }
    check(correct) { "Native binary is incompatible with $runtime" }
}

/** Checks the immutable bootstrap and distinguishes expected migration errors from any other compiler failure. */
private fun checkMigration(
    jdk: Path, classpath: String, work: Path, fixture: Path, oldJar: Path, oldPom: Path,
) {
    check(schemaSha256(oldJar) == "1c83aa274059d5c5a279c2da51de174a9475794d4a5691c8aae7c2e9cfaafeba")
    check(schemaSha256(oldPom) == "0bd9bd7728c3a757867e0e90100fcf97bd49e79ecbf5cd312d64475a2a9bb212")
    val hello = fixture.resolve("HelloConsumer.java")
    val oldClasses = work.resolve("hello-classes")
    schemaCompile(jdk, work, listOf(hello), oldJar.toString(), oldClasses)
    val output = schemaCommand(work, "old-hello", listOf(schemaTool(jdk, "java"), "-cp",
        oldClasses.toString() + java.io.File.pathSeparator + oldJar, "migration.HelloConsumer"), 60).second
    check(output.trim() == "Hello, World!") { "Published bootstrap greeting changed" }
    val missingHello = "compiler.err.cant.resolve.location: kindname.class, HelloWorld, , , " +
        "(compiler.misc.location: kindname.package, $compatibilityModule, null)"
    val missingClassifier = "compiler.err.cant.resolve.location.args: kindname.method, classifier, , , " +
        "(compiler.misc.location.1: kindname.variable, info, $compatibilityModule.RuntimeInfo)"
    missingSymbol(jdk, hello, classpath, work, missingHello)
    missingSymbol(jdk, fixture.resolve("Classifier.java"), classpath, work, missingClassifier)
    rejectUnrelatedDiagnostics(jdk, hello, work, missingHello, missingClassifier)
}

/** Exercises the negative fixtures with compiler failures that must not count as intended removals. */
private fun rejectUnrelatedDiagnostics(jdk: Path, hello: Path, work: Path, missingHello: String, missingClassifier: String) {
    val directory = Files.createDirectories(work.resolve("wrong-diagnostics"))
    val partial = directory.resolve("HelloWorld.java")
    Files.writeString(partial, "package $compatibilityModule; public class HelloWorld { public static void main(String[] args) {} }")
    val partialClasses = directory.resolve("classes")
    schemaCompile(jdk, directory, listOf(partial), directory.toString(), partialClasses)
    val helloFailure = runCatching { missingSymbol(jdk, hello, partialClasses.toString(), directory, missingHello) }.exceptionOrNull()
    check(helloFailure?.message.orEmpty().contains("kindname.method, greeting,"))

    val unrelated = directory.resolve("WrongReceiver.java")
    Files.writeString(unrelated, "class WrongReceiver { void use(String info) { info.classifier(); } }")
    val classifierFailure = runCatching {
        missingSymbol(jdk, unrelated, directory.toString(), directory, missingClassifier)
    }.exceptionOrNull()
    check(classifierFailure?.message.orEmpty().contains("kindname.variable, info, java.lang.String"))
}

/** Verifies a precise javac diagnostic for one intentionally retired symbol. */
private fun missingSymbol(jdk: Path, source: Path, classpath: String, work: Path, diagnostic: String) {
    val (exit, output) = schemaCommand(work, "negative-${source.fileName}", listOf(
        schemaTool(jdk, "javac"), "-XDrawDiagnostics", "--release", "25", "-cp", classpath,
        "-d", Files.createDirectories(work.resolve("negative-classes")).toString(), source.toString(),
    ), 60, requireSuccess = false)
    check(exit == 1 && output.lineSequence().any { it.endsWith(diagnostic) }) {
        "Migration fixture failed for an unexpected reason: $output"
    }
}

/** Reads an exact named candidate entry without extracting it to the filesystem. */
private fun ZipFile.bytes(name: String): ByteArray =
    getInputStream(getEntry(name) ?: error("Missing candidate entry $name")).use { it.readAllBytes() }

/** Reads a JSON object embedded in a candidate archive. */
private fun ZipFile.json(name: String): Map<String, Any?> = generatorJson(bytes(name))

/** Computes the reviewed SHA-256 fingerprint for the supplied bytes. */
private fun sha(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
