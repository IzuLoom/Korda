package korda

import groovy.json.JsonOutput
import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.tasks.TaskProvider
import org.gradle.api.tasks.compile.JavaCompile
import org.gradle.jvm.toolchain.JavaToolchainService
import org.gradle.kotlin.dsl.getByType
import org.gradle.kotlin.dsl.register
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Configures the packaged API, loader and JVM behavior tests for the module. */
fun Project.configureJvmTests() {
    val runtime = configurations.named("runtimeClasspath")
    val versionName = version.toString()
    val repository = providers.gradleProperty("candidateRepo").map { file(it) }
        .orElse(layout.buildDirectory.dir("repository").map { it.asFile })
    val candidate = repository.map { it.resolve("io/github/izuloom/korda/mxc/$versionName/mxc-$versionName.jar") }
    val files = layout.projectDirectory.dir("src/behaviorTest").asFile
    val output = layout.buildDirectory.dir("verification")
    val javaToolchain = extensions.getByType<JavaPluginExtension>().toolchain
    val jdk = extensions.getByType<JavaToolchainService>().compilerFor(javaToolchain)
    val backendSelection = providers.gradleProperty("linuxBackends")
    val compiled = tasks.register<JavaCompile>("compileBehaviorTestJava") {
        if (!providers.gradleProperty("candidateRepo").isPresent) dependsOn("stageMaven")
        javaCompiler.set(jdk)
        source(fileTree(files.resolve("java")) { include("**/*.java") })
        classpath = project.files(candidate, runtime)
        destinationDirectory.set(output.map { it.dir("behavior-classes") })
        options.release.set(javaToolchain.languageVersion.map { it.asInt() })
        options.encoding = "UTF-8"
        options.compilerArgs.addAll(listOf("-Xlint:all", "-Werror"))
    }

    /** Opens a harness against the exact staged candidate JAR used to compile the test code. */
    fun harness() = JvmHarness(
        base = files.toPath(),
        output = output.get().asFile.toPath(),
        candidate = candidate.get().toPath(),
        classes = compiled.get().destinationDirectory.get().asFile.toPath(),
        dependencies = runtime.get().files.map { it.toPath() },
        jdk = jdk.get().metadata.installationPath.asFile.toPath(),
        backendSelection = backendSelection.orNull,
    )

    tasks.register("checkApi") {
        group = "verification"
        description = "Compare the compiled declarations and package exports to the reviewed API."
        dependsOn(compiled)
        if (!providers.gradleProperty("candidateRepo").isPresent) dependsOn("javadoc")
        inputs.file(layout.projectDirectory.file("src/consumerTest/api/declarations.json"))
        inputs.file(candidate)
        inputs.files(compiled.map { it.destinationDirectory }, runtime)
        outputs.file(output.map { it.file("api-rows.txt") })
        doLast {
            JvmApi(harness()).check(layout.projectDirectory.file("src/consumerTest/api/declarations.json").asFile.toPath())
        }
    }
    tasks.register("checkLoader") {
        group = "verification"
        description = "Exercise loader success, negative fixtures and Native Image using the packaged candidate."
        dependsOn(compiled)
        doLast { JvmLoader(harness()).check() }
    }
    tasks.register("checkLoaderAotFixtures") {
        group = "verification"
        description = "Verify the Linux loader's positive control and ABI or ELF refusals in Native Image."
        dependsOn("checkLoader")
        onlyIf { JvmHarness.linux }
        doLast { JvmLoader(harness()).checkAotFixtures() }
    }
    val fixtures = tasks.register("compileBehaviorFixtures") {
        group = "verification"
        description = "Compile isolated native fixtures for JVM and AOT runtime tests."
        inputs.dir(files.resolve("c"))
        outputs.dir(output.map { it.dir("behavior-fixtures") })
        onlyIf { JvmHarness.linux }
        doLast { harness().compileFixtures() }
    }
    /** Registers a packaged AOT image with separately fingerprinted fixture inputs. */
    fun behaviorImage(name: String, ioFault: Boolean) = tasks.register(name) {
        group = "verification"
        description = "Compile the packaged Native Image " + (if (ioFault) "allocation fault cases." else "behavior cases.")
        dependsOn(compiled, fixtures)
        inputs.file(candidate)
        inputs.files(compiled.map { it.destinationDirectory }, runtime)
        inputs.dir(output.map { it.dir("behavior-fixtures") })
        outputs.file(output.map { it.file(if (ioFault) "behavior-io-image" else "behavior-image") })
        onlyIf { JvmHarness.linux }
        doLast { harness().compileImage(ioFault) }
    }
    val behaviorImage = behaviorImage("compileBehaviorImage", ioFault = false)
    val allocationImage = behaviorImage("compileBehaviorIoImage", ioFault = true)

    /** Registers a Linux behavior lane with its native prerequisites and isolated outputs. */
    fun behavior(name: String, suites: List<String>, aot: Boolean = false): TaskProvider<*> =
        tasks.register(name) {
            group = "verification"
            description = "Run packaged " + (if (aot) "Native Image" else "JVM") +
                " behavior cases for " + suites.joinToString()
            if (aot) {
                if (suites.any(::isAllocationFault)) dependsOn(allocationImage)
                if (suites.any { !isAllocationFault(it) }) dependsOn(behaviorImage)
            } else dependsOn(compiled)
            dependsOn(fixtures)
            onlyIf { JvmHarness.linux }
            doLast { harness().behavior(name, suites, aot) }
        }

    val ownership = behavior("checkJvmOwnership", listOf("ownership"))
    val errors = behavior("checkJvmErrors", listOf("errors", "native-allocation"))
    val telemetry = behavior("checkJvmCallbacks", listOf("telemetry"))
    val io = behavior("checkJvmIo", listOf("streams", "io-allocation-failure"))
    val pty = behavior("checkJvmPty", listOf("pty"))
    val dev = behavior("devTest", listOf("dev"))
    val policy = behavior("checkJvmPolicy", listOf("policy"))
    val rest = behavior("checkJvmBehavior", listOf("platform", "container", "process", "async"))
    behavior("checkBehaviorAot", listOf("ownership", "telemetry", "streams", "io-allocation-failure", "async", "pty", "dev"), aot = true)
    behavior("checkIoPressure", listOf("io-dual-output-pressure"), aot = true)
    tasks.register("jvmTest") {
        group = "verification"
        description = "Run the installed SDK, API, Schema and isolated JVM behavior suites."
        dependsOn("test", "checkApi", "checkSchemaJvm", "checkConsumers", ownership, errors, telemetry, io, pty, dev, policy, rest)
    }
}

/** Captured output from a bounded child process. */
internal data class JvmTestProcess(val exit: Int, val stdout: String, val stderr: String) {
    /** Includes both output channels when reporting a failed assertion. */
    fun diagnostic() = "exit=$exit\n$stdout\n$stderr"
}

/** Runs independent probes with one immutable packaged candidate and an explicit JDK. */
internal class JvmHarness(
    val base: Path,
    val output: Path,
    val candidate: Path,
    val classes: Path,
    val dependencies: List<Path>,
    private val jdk: Path,
    private val backendSelection: String?,
) {
    companion object {
        val windows = System.getProperty("os.name").startsWith("Windows")
        val linux = LinuxHost.isLinuxX64()
        val macos = System.getProperty("os.name") == "Mac OS X"
        const val module = "io.github.izuloom.korda.mxc"
        val packages = setOf(module, "$module.config", "$module.dev")
    }

    val jars = listOf(candidate) + dependencies
    /** Fixture classes followed by the candidate JAR and its runtime dependencies. */
    val classpath get() = pathList(listOf(classes) + jars)
    private val fixtures = output.resolve("behavior-fixtures")
    private val image = output.resolve("behavior-image")
    private val allocationImage = output.resolve("behavior-io-image")

    /** Resolves a tool in the selected Java 25 installation. */
    fun tool(name: String): String = jdk.resolve("bin/$name" + if (windows) ".exe" else "").toString()

    /** Resolves Native Image from the explicitly selected GraalVM or running JDK. */
    fun imageTool(): String {
        val name = if (windows) "native-image.cmd" else "native-image"
        return listOfNotNull(System.getenv("GRAALVM_HOME"), System.getenv("JAVA_HOME"), jdk.toString())
            .map { Path.of(it, "bin", name) }
            .firstOrNull { Files.isRegularFile(it) }
            ?.toString()
            ?: throw GradleException("Native Image is required. Set GRAALVM_HOME to the provisioned GraalVM.")
    }

    /** Selects a Native Image executable name on the current host. */
    fun executable(base: Path): String = if (windows) "$base.exe" else base.toString()

    /** Joins a sequence of directories and JARs into one native classpath argument. */
    fun pathList(paths: List<Path>): String = paths.joinToString(File.pathSeparator)

    /** Starts a process with the supplied environment overrides and drains its output concurrently. */
    fun run(
        command: List<String>,
        environment: Map<String, String> = emptyMap(),
        timeoutSeconds: Long = 120,
        directory: Path = output,
        requireExit: Int? = 0,
        timeoutDiagnostic: Path? = null,
    ): JvmTestProcess {
        Files.createDirectories(directory)
        val builder = ProcessBuilder(command).directory(directory.toFile())
        builder.environment().putAll(environment)
        val process = builder.start()
        process.outputStream.close()
        var stdout = ""
        var stderr = ""
        val readOut = thread(isDaemon = true) { stdout = process.inputStream.bufferedReader().use { it.readText() } }
        val readErr = thread(isDaemon = true) { stderr = process.errorStream.bufferedReader().use { it.readText() } }
        try {
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                if (timeoutDiagnostic != null && linux) {
                    val dump = ProcessBuilder("kill", "-QUIT", process.pid().toString()).start()
                    if (!dump.waitFor(3, TimeUnit.SECONDS)) dump.destroyForcibly()
                    process.waitFor(3, TimeUnit.SECONDS)
                }
                process.descendants().forEach { it.destroyForcibly() }
                process.destroyForcibly()
                process.waitFor(5, TimeUnit.SECONDS)
                if (timeoutDiagnostic != null) {
                    readOut.join(5000)
                    readErr.join(5000)
                    Files.writeString(timeoutDiagnostic, "$stdout\n$stderr")
                }
                throw GradleException("Timed out after $timeoutSeconds seconds running ${command.joinToString(" ")}")
            }
            readOut.join(Duration.ofSeconds(5).toMillis())
            readErr.join(Duration.ofSeconds(5).toMillis())
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
        val result = JvmTestProcess(process.exitValue(), stdout, stderr)
        if (requireExit != null && result.exit != requireExit) {
            throw GradleException("${command.joinToString(" ")}\n${result.diagnostic()}")
        }
        return result
    }

    /** Compiles the controlled native mechanisms and the actual isolated child workload. */
    fun compileFixtures() {
        Files.createDirectories(fixtures)
        val source = base.resolve("c")
        val options = listOf("cc", "-std=c11", "-Wall", "-Wextra", "-Werror")
        for ((file, directory) in mapOf("lifetime_fixture" to "lifetime", "allocation_fixture" to "errors",
            "pipe_fixture" to "io", "consent_fixture" to "diagnostics")) {
            run(options + listOf("-fPIC", "-shared", "-pthread", source.resolve("$directory/$file.c").toString(),
                "-o", fixtures.resolve("$file.so").toString()))
        }
        for ((file, name) in mapOf("posix_probe" to "posix-probe", "workload" to "workload")) {
            run(options + listOf(source.resolve("io/$file.c").toString(), "-o", fixtures.resolve(name).toString()))
        }
        val shapes = listOf(
            listOf("void*"), listOf("int", "void*", "void*"), listOf("int", "void*"),
            listOf("void", "void*"), listOf("int"), listOf("void*", "int", "long", "int", "void*"),
            listOf("int", "int"), listOf("int", "void*", "void*", "void*", "int")
        )
        val metadata = mapOf("foreign" to mapOf("downcalls" to shapes.map {
            mapOf("returnType" to it.first(), "parameterTypes" to it.drop(1))
        }))
        Files.writeString(fixtures.resolve("reachability-metadata.json"), JsonOutput.toJson(metadata))
    }

    /** Isolates the small heap diagnostic from the shared behavior image. */
    fun compileImage(ioFault: Boolean) {
        val runtimeClasses = if (ioFault) listOf("$module.internal.io.IoSuite") else
            listOf("$module.tests.NativeLifetimeFixture", "$module.tests.NativeAllocationSuite",
                "$module.internal.io.IoSuite", "$module.internal.diagnostics.ConsentFixtureSuite")
        val launcher = if (ioFault) "RuntimeIoSuite" else "RuntimeSuite"
        val target = if (ioFault) allocationImage else image
        val monitoring = if (ioFault) listOf("--enable-monitoring=threaddump") else emptyList()
        val result = run(listOf(imageTool(), "-O2", "-march=compatibility", "--parallelism=4", "-J-Xmx4g",
            "--enable-native-access=ALL-UNNAMED",
            "-H:ConfigurationFileDirectories=$fixtures", "--initialize-at-run-time=" + runtimeClasses.joinToString(","),
            "-cp", classpath) + monitoring + listOf(launcher, target.toString()), timeoutSeconds = 1800)
        print(result.stdout)
    }

    /** Runs all declared runtime cases with measured backend selection and recorded deferrals. */
    fun behavior(name: String, suites: List<String>, aot: Boolean) {
        val directory = output.resolve(name)
        Files.createDirectories(directory)
        val env = mapOf(
            "MXC_TEST_LIFETIME_FIXTURE" to fixtures.resolve("lifetime_fixture.so").toString(),
            "MXC_TEST_ALLOCATION_FIXTURE" to fixtures.resolve("allocation_fixture.so").toString(),
            "MXC_TEST_IO_FIXTURE" to fixtures.resolve("pipe_fixture.so").toString(),
            "MXC_TEST_CONSENT_FIXTURE" to fixtures.resolve("consent_fixture.so").toString(),
            "XDG_CACHE_HOME" to directory.resolve("cache").toString(),
        )
        val backendCases = setOf("container", "process", "streams", "async", "pty", "policy", "dev")
        val supported = when {
            suites.any { it in backendCases && it != "container" } -> linuxProfiles
            "container" in suites -> linuxProfiles.filter { it.startsWith("lxc-") }
            else -> emptyList()
        }
        val requested = LinuxHost.requested(backendSelection, supported)
        val excluded = (supported - requested.toSet()).associateWith { "Excluded by explicit -PlinuxBackends selection" }
        /** Runs each fixture against its selected backends and records passing and deferred cases. */
        fun execute(backends: LinuxBackends?) {
            val blocked = mutableListOf<String>()
            val passed = mutableListOf<String>()
            val knownDeferred = excluded + backends?.deferred.orEmpty()
            val baseEnvironment = backends?.env.orEmpty() + env
            if (suites.any { it.startsWith("io-") || it == "streams" }) {
                print(run(listOf(fixtures.resolve("posix-probe").toString())).stdout)
            }
            val burst = if ("pty" in suites)
                run(listOf(fixtures.resolve("workload").toString(), "pipe-burst")).stdout.trim() else ""
            for (suite in suites) {
                val heap = when (suite) {
                    "io-allocation-failure" -> listOf("-Xmx14m")
                    "ownership", "native-allocation", "io-dual-output-pressure" -> listOf("-Xmx32m")
                    else -> emptyList()
                }
                val prefix = if (aot) listOf(executable(if (isAllocationFault(suite)) allocationImage else image)) + heap
                else listOf(tool("java")) + heap + listOf("--enable-native-access=ALL-UNNAMED", "-ea", "-cp", classpath, "RuntimeSuite")
                val command = prefix + suite
                if (aot && isAllocationFault(suite)) {
                    val diagnostic = run(
                        listOf("bash", "-c", "ulimit -c 0; exec \"$@\"", "mxctest") +
                            prefix + listOf("-XX:+ReportFatalErrorOnOutOfMemoryError", suite),
                        baseEnvironment, 60, directory, null
                    )
                    val report = diagnostic.stdout + diagnostic.stderr
                    val stack = report.substringAfter("Stacktrace for the failing thread", "").substringBefore("\n\n")
                    require(diagnostic.exit != 0 && report.contains("Fatal error: reporting due to java.lang.OutOfMemoryError") &&
                        Regex("(slowPathNewArrayLikeObject|slowNewArrayLikeObject).*?\\.StreamEndpoint\\.grow\\(.*?\\.StreamEndpoint\\.writableForRead\\(.*?\\.IoEngine\\.read\\(",
                            RegexOption.DOT_MATCHES_ALL).containsMatchIn(stack)) {
                        "Unexpected native allocation failure site for $suite: ${diagnostic.diagnostic()}"
                    }
                    println("$suite exhausted the heap while reserving output storage before a native read")
                }
                if (suite == "io-dual-output-pressure") {
                    val observations = 150
                    repeat(observations) { index ->
                        val label = "Dual-output observation ${index + 1}/$observations"
                        val result = try {
                            run(command, baseEnvironment, 30, directory,
                                timeoutDiagnostic = directory.resolve("dual-output-thread-dump.txt"))
                        } catch (failure: GradleException) {
                            throw GradleException("$label failed. ${failure.message}", failure)
                        }
                        require("Dual-output process completed its cleanup and public telemetry query" in result.stdout) {
                            "$label did not complete the telemetry query. ${result.diagnostic()}"
                        }
                    }
                    println("Dual-output pressure passed in $observations fresh Native Image processes")
                    passed += suite
                    continue
                }
                if (suite !in backendCases) {
                    print(run(command, baseEnvironment, 300, directory).stdout)
                    passed += suite
                    continue
                }
                val profiles = backends?.profiles.orEmpty().filter { suite != "container" || it.startsWith("lxc-") }
                if (profiles.isEmpty() || suite in setOf("streams", "async", "dev")) {
                    print(run(command + "mechanisms", baseEnvironment, 300, directory).stdout)
                    passed += "$suite/mechanisms"
                }
                for (profile in profiles) {
                    val profileEnv = baseEnvironment + ("MXC_TEST_BACKEND" to profile) + ("MXC_TEST_PTY_BURST_BYTES" to burst)
                    // The mapped LXC user cannot traverse a private checkout. Stage the same
                    // read-only tool and private writable directory used by the C parity checks.
                    val result = LinuxHost.withFixture(profile, fixtures.resolve("workload"), profileEnv) { fixture ->
                        val childEnv = profileEnv + mapOf(
                            "MXC_TEST_BEHAVIOR_WORKLOAD" to fixture.workload.toString(),
                            "MXC_TEST_BEHAVIOR_SANDBOX" to fixture.sandbox.toString(),
                        )
                        run(command, childEnv, 600, directory, null)
                    }
                    print(result.stdout)
                    when (result.exit) {
                        0 -> passed += "$suite/$profile"
                        2 -> blocked += "$suite/$profile: ${result.stderr.trim()}"
                        else -> throw GradleException("Behavior case $suite/$profile failed: ${result.diagnostic()}")
                    }
                }
            }
            val receipt = mapOf("mode" to if (aot) "native-image" else "jvm", "jarSha256" to jvmSha(candidate),
                "passed" to passed, "deferred" to knownDeferred, "blocked" to blocked)
            Files.writeString(directory.resolve("evidence.json"), JsonOutput.prettyPrint(JsonOutput.toJson(receipt)))
            println(JsonOutput.toJson(receipt))
            require(blocked.isEmpty()) { "Required product backend returned unavailable: $blocked" }
        }
        if (requested.isEmpty()) execute(null)
        else LinuxHost.withBackends(directory, requested) { execute(it) }
    }
}

/** Returns the lower-case SHA-256 of a packaged file. */
internal fun jvmSha(path: Path): String = jvmSha(Files.readAllBytes(path))

/** Returns the lower-case SHA-256 of an immutable byte sequence. */
internal fun jvmSha(bytes: ByteArray): String = java.util.HexFormat.of().formatHex(
    java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
)

/** Selects the native image whose heap diagnostic depends on a small reachable application. */
private fun isAllocationFault(suite: String): Boolean =
    suite == "io-allocation-failure" || suite == "io-dual-output-pressure"
