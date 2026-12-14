package korda

import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.gradle.api.Project

private const val reachability = "META-INF/native-image/io.github.izuloom.korda/mxc/"
internal const val reachabilityMetadata = "${reachability}reachability-metadata.json"
private const val aotModule = "korda.mxc.aot.probe"
private const val aotProbe = "acceptance.aot.AotProbe"

/** Construct and execute both real images and the negative named-resource fixture. */
fun Project.verifyConsumerAot(candidate: ConsumerCandidate): List<String> {
    val work = candidate.work.resolve("aot").apply { mkdirs() }
    val fixtures = candidate.fixtures.resolve("aot")
    val smoke = candidate.fixtures.resolve("java/consumer/RuntimeSmoke.java")
    val probe = fixtures.resolve("AotProbe.java")
    val abi = fixtures.resolve("AbiFamilies.java")
    val cp = work.resolve("classpath-classes")
    val jpms = work.resolve("jpms-classes")
    compileConsumerJava(candidate, cp, listOf(probe, smoke, abi))
    compileConsumerJava(candidate, jpms, listOf(fixtures.resolve("module-info.java"), probe, smoke), modular = true)
    val hashes = work.resolve("resources.txt")
    val negativeJar = work.resolve("missing-named.jar")
    val negativeHashes = work.resolve("missing-named.txt")
    val abiInputs = projectDir.resolve("src/generator/abi").toPath()
    val pins = projectDir.resolve("src/native/pins.json").toPath()
    val inventory = abiDescriptors(checkedAbi(abiInputs, pins), abiInputs)
    val missing = prepareResourceChecks(candidate.jar, hashes, negativeJar, negativeHashes, inventory)
    val successful = mutableListOf<String>()
    for ((classes, named) in listOf(cp to false, jpms to true)) {
        val mode = if (named) "JPMS" else "classpath"
        val base = work.resolve(if (named) "jpms-probe" else "classpath-probe")
        val classpath = consumerClasspath(classes, candidate.classpath)
        val options = consumerImageOptions(named, classpath, aotModule, aotProbe)
        logger.lifecycle("Building the $mode Maven consumer with Native Image on ${candidate.runtimeId}")
        val executable = buildConsumerImage(candidate, options, base)
        withConsumerPrivateCache { cache ->
            val output = consumerProcess(work, listOf(executable.path, "load", hashes.path),
                mapOf("XDG_CACHE_HOME" to cache.path), timeout = 120).output
            val prefix = "REAL_SDK ${candidate.runtimeId} "
            val actual = output.lineSequence().single { it.startsWith(prefix) }.removePrefix(prefix)
            candidate.verifyLoaded(cache, actual)
            check("DYNAMIC_RESOURCE_HASHES_PASSED " in output) { "Native Image did not exercise the embedded resource inventory" }
            logger.lifecycle(output.trim())
        }
        successful += mode
    }
    val calls = buildConsumerImage(candidate, consumerImageOptions(false,
        consumerClasspath(cp, candidate.classpath), aotModule, "acceptance.aot.AbiFamilies"), work.resolve("abi-probe"))
    withConsumerPrivateCache { cache ->
        val output = consumerProcess(work, listOf(calls.path), mapOf("XDG_CACHE_HOME" to cache.path)).output
        val expected = Regex("\"(mxc_[a-z_]+)\"").findAll(abi.readText()).map { it.groupValues[1] }.toSet()
            .filterNot { it.startsWith("mxc_probe_request") && !consumerWindows }.toSet()
        val executed = output.lineSequence().filter { it.startsWith("mxc_") }.toSet()
        val shapes = generatorObject(inventory["functions"])
        val executedShapes = executed.map { generatorCanonical(shapes.getValue(it)) }.toSet()
        check(executed == expected && executedShapes == shapes.values.map(::generatorCanonical).toSet()) {
            "Native Image ABI probe did not execute every reviewed representative\n$output"
        }
    }
    val dependencies = candidate.classpath.split(File.pathSeparator).filter { File(it).canonicalFile != candidate.jar.canonicalFile }
    val brokenClasspath = consumerClasspath(jpms, negativeJar) + File.pathSeparator + dependencies.joinToString(File.pathSeparator)
    val broken = buildConsumerImage(candidate, consumerImageOptions(true, brokenClasspath, aotModule, aotProbe),
        work.resolve("missing-named-probe"))
    val failure = consumerProcess(work, listOf(broken.path, "resources", negativeHashes.path), expected = null)
    check(failure.exit != 0 && "MISSING_DYNAMIC_SDK_RESOURCE $missing" in failure.output) {
        "Removing named resource registrations did not fail at the intended dynamic lookup\n${failure.output}"
    }
    candidate.assertFiles()
    return successful
}

/** Checks the actual JAR against both resource registration modes before any images are built. */
internal fun verifyNativeImageInventory(names: Collection<String>, metadata: Map<*, *>): List<String> {
    val resources = names.filter {
        it.startsWith("META-INF/korda-mxc/") || it.startsWith("META-INF/licenses/") ||
            it == "META-INF/LICENSE" || it == "META-INF/NOTICE"
    }.sorted()
    val rows = metadata["resources"] as List<*>
    val actual = rows.map { row ->
        check(row is Map<*, *> && row["glob"] is String) { "Invalid Native Image resource registration: $row" }
        row["module"] to row["glob"]
    }
    val expected = resources.flatMap { listOf(null to it, consumerModule to it) }.toSet()
    val observed = actual.toSet()
    check(observed == expected && actual.size == expected.size) {
        val duplicates = actual.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
        "Native Image resource mismatch. Missing ${expected - observed}, extra ${observed - expected}, duplicate $duplicates"
    }
    return resources
}

/** Bind exact named and unnamed metadata to every packaged native and license resource. */
private fun prepareResourceChecks(
    jar: File, hashes: File, negativeJar: File, negativeHashes: File, abi: Map<String, Any?>
): String {
    ZipFile(jar).use { source ->
        val entries = source.entries().asSequence().filterNot { it.isDirectory }.toList()
        val names = entries.map { it.name }
        check(names.toSet().size == names.size) { "Duplicate SDK archive resource" }
        val metadataName = reachabilityMetadata
        val metadata = source.getInputStream(source.getEntry(metadataName)).use { JsonSlurper().parse(it) as Map<*, *> }
        val resources = verifyNativeImageInventory(names, metadata)
        val rows = (metadata["resources"] as List<*>).map { it as Map<*, *> }
        val properties = source.getInputStream(source.getEntry(reachability + "native-image.properties")).use {
            it.bufferedReader().readText()
        }
        check("--enable-native-access" !in properties && "EnableFallbackCompilation" !in properties &&
            "--initialize-at-run-time=" in properties && "internal.loading" in properties)
        val foreign = metadata["foreign"] as Map<*, *>
        val downcalls = foreign["downcalls"] as List<*>
        val required = generatorArray(generatorObject(abi["foreign"])["downcalls"]).map(::generatorCanonical).toSet()
        val actual = downcalls.map(::generatorCanonical).toSet()
        check(actual == required && downcalls.size == actual.size) {
            "Native Image downcalls differ from the reviewed portable ABI inventory"
        }
        val consent = (foreign["directUpcalls"] as List<*>).single() as Map<*, *>
        check(consent["class"] == "$consumerModule.internal.diagnostics.TelemetryAdapter" &&
            consent["method"] == "present" && consent["returnType"] == "int" &&
            consent["parameterTypes"] == listOf("void*", "void*")) { "Missing reviewed consent callback" }
        val digests = resources.associateWith { resource ->
            source.getInputStream(source.getEntry(resource)).use { consumerHash(it.readBytes()) }
        }
        hashes.writeText(digests.entries.joinToString(separator = "\n", postfix = "\n") { (path, sha) -> "$path\n$sha" })
        val target = resources.first { it.endsWith("/runtime.json") }
        negativeHashes.writeText("$target\n${digests.getValue(target)}\n")
        val broken = metadata.entries.associate { (key, value) -> key.toString() to value } +
            ("resources" to rows.filter { "module" !in it })
        ZipOutputStream(negativeJar.outputStream().buffered()).use { output ->
            for (entry in entries) {
                output.putNextEntry(ZipEntry(entry.name))
                if (entry.name == metadataName) output.write(JsonOutput.toJson(broken).toByteArray())
                else source.getInputStream(entry).use { it.copyTo(output) }
                output.closeEntry()
            }
        }
        return target
    }
}

/** Selects Native Image arguments for a named-module launch or classpath launch. */
private fun consumerImageOptions(named: Boolean, classpath: String, module: String, main: String): List<String> =
    if (named) listOf("--enable-native-access=$consumerModule", "--module-path", classpath, "-m", "$module/$main")
    else listOf("--enable-native-access=ALL-UNNAMED", "-cp", classpath, main)

/** Builds the consumer executable and checks that SDK extraction waits until runtime. */
internal fun buildConsumerImage(
    candidate: ConsumerCandidate, arguments: List<String>, output: File,
    environment: Map<String, String> = emptyMap(),
): File {
    val native = consumerTool(candidate.javaHome, "native-image")
    check(File(native).isFile) { "GraalVM Java 25 Native Image is required for this task: $native" }
    withConsumerPrivateCache { cache ->
        consumerProcess(candidate.work, listOf(native, "-O2", "-march=compatibility", "--parallelism=4", "-J-Xmx4g",
            "-o", output.path) + arguments, environment + ("XDG_CACHE_HOME" to cache.path), timeout = 600)
        check(!cache.resolve("izuloom").exists()) { "SDK native extraction ran during image construction" }
    }
    val executable = File(output.path + if (consumerWindows) ".exe" else "")
    check(executable.isFile) { "Missing expected Native Image output $executable" }
    return executable
}

/** Exercise executable examples now stored as normal Java and Kotlin test sources. */
internal fun Project.verifyConsumerExamples(candidate: ConsumerCandidate) {
    val fixture = candidate.fixtures.resolve("examples")
    val sources = fixture.resolve("java/docs").listFiles().orEmpty().filter { it.extension == "java" }.sorted()
    check(sources.isNotEmpty())
    val aot = candidate.work.resolve("examples-aot").apply { mkdirs() }
    val modules = "example.mxc"
    val cases = listOf("InspectRuntime", "Capture", "Duplex", "Cancel", "Terminal", "DevCapture")
    val compiler = consumerKotlin(candidate.javaHome)
    val kotlin = candidate.work.resolve("kotlin-examples")
    compiler.compile(candidate.work, candidate.classpath, kotlin, listOf(fixture.resolve("KotlinValues.kt")))
    consumerProcess(candidate.work, candidate.javaCommand(false,
        consumerClasspath(kotlin, candidate.classpath, compiler.stdlib), "docs.KotlinValuesKt", modules))
    for (named in listOf(false, true)) {
        val classes = candidate.work.resolve(if (named) "example-jpms" else "example-classpath")
        compileConsumerJava(candidate, classes,
            if (named) sources + fixture.resolve("module-info.java") else sources, modular = named)
        val classpath = consumerClasspath(classes, candidate.classpath)
        withConsumerPrivateCache { cache ->
            cases.filter { it == "InspectRuntime" || candidate.runtimeId == "linux-x86_64" }.forEach { main ->
                consumerProcess(candidate.work, candidate.javaCommand(named, classpath, "docs.$main", modules),
                    mapOf("XDG_CACHE_HOME" to cache.path), timeout = 80)
            }
        }
        val image = buildConsumerImage(candidate, consumerImageOptions(named, classpath, modules, "docs.InspectRuntime"),
            aot.resolve(if (named) "jpms-example" else "classpath-example"))
        withConsumerPrivateCache { cache ->
            val result = consumerProcess(candidate.work, listOf(image.path), mapOf("XDG_CACHE_HOME" to cache.path))
            check("${candidate.version} " in result.output && candidate.runtimeId in result.output)
        }
    }
    candidate.assertFiles()
}
