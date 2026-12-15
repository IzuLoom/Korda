package korda

import groovy.json.JsonOutput
import org.gradle.api.Project
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.jvm.toolchain.JavaToolchainService
import org.gradle.kotlin.dsl.getByType
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat
import java.util.zip.ZipFile
import kotlin.io.path.*

private const val mainProbe = "acceptance.performance.PerformanceProbe"
private const val MiB = 1048576
private val modes = listOf("jvm", "native-image", "native")
private val resourcePrefix = "META-INF/korda-mxc/"
internal val performancePlacements = linkedMapOf(
    "blocked-input" to 100, "blocked-output" to 100, "descendant" to 100,
    "fixture-cancel" to 100, "fixture-lifecycle" to 10000,
)
internal val coldLaunchIterations = -10 until 50
internal const val memoryPressureBytes = 16 * MiB
internal val memoryPressureCase = PerformanceCase("memory/incremental", "emit", 65536, "both", 8, 1, 1)

/** Selects the matching host's complete performance suite against a staged or provided Maven candidate. */
fun Project.configurePerformanceTests() {
    val source = layout.projectDirectory.dir("src/performanceTest")
    val parity = layout.projectDirectory.dir("src/nativeTest")
    val tools = extensions.getByType<JavaToolchainService>()
    val javaToolchain = extensions.getByType<JavaPluginExtension>().toolchain
    val launcher = tools.launcherFor(javaToolchain)
    val compiler = tools.compilerFor(javaToolchain)
    val distribution = configurations.named("runtimeClasspath")
    val external = providers.gradleProperty("candidateRepo")
    val externalParity = providers.gradleProperty("performanceParityReceipt")
    val version = providers.gradleProperty("releaseVersion").orElse("0-SNAPSHOT")
    val base = layout.buildDirectory.dir("reports/performance")
    val recipe = layout.buildDirectory.file("generated/abi/mxc.h")
    val macOS = NativeRuntime.host() == NativeRuntime.MACOS
    val parityReceipt = layout.buildDirectory.file(if (macOS) "reports/platform/parity.json" else "linux/test/evidence.json")
    val rootPath = rootProject.layout.projectDirectory.asFile.toPath()
    val controls = tasks.register("checkPerformanceControls") {
        group = "verification"
        description = "Check performance receipt and watchdog contracts without running a benchmark."
        doLast { checkPerformanceControls(base.get().asFile.toPath()) }
    }
    tasks.register("performanceTest") {
        group = "verification"
        description = "Measure native, JVM and Native Image workload and cleanup behavior on this host."
        if (consumerWindows) {
            dependsOn("windowsPerformanceTest")
            return@register
        }
        dependsOn(controls, "generateBindings")
        if (macOS) dependsOn("checkPlatform")
        else if (!externalParity.isPresent) dependsOn("linuxTest")
        if (!external.isPresent) dependsOn("stageMaven")
        doLast {
            val sdkVersion = version.get()
            val maven = external.orNull?.let { Path.of(it).toAbsolutePath() }
                ?: layout.buildDirectory.dir("repository").get().asFile.toPath()
            val candidate = maven / "io/github/izuloom/korda/mxc/$sdkVersion/mxc-$sdkVersion.jar"
            val nativeImage = listOfNotNull(
                System.getenv("GRAALVM_HOME")?.let { Path.of(it, "bin/native-image") },
                System.getenv("JAVA_HOME")?.let { Path.of(it, "bin/native-image") },
                launcher.get().metadata.installationPath.asFile.toPath() / "bin/native-image",
                LinuxHost.executable("native-image", System.getenv()),
            ).firstOrNull { it.isExecutable() } ?: error("performanceTest requires the selected GraalVM Native Image")
            val baseline = providers.gradleProperty("performanceBaseline").orNull?.let(Path::of)
            val repeats = providers.gradleProperty("performanceRepeats").orNull
                ?.split(File.pathSeparator)?.map(Path::of).orEmpty()
            require(repeats.isEmpty() || (baseline != null && repeats.size == 2 && repeats.map { it.toRealPath() }.distinct().size == 2)) {
                "Regression confirmation requires a baseline and two distinct performanceRepeats"
            }
            val selection = if (macOS) null else (providers.gradleProperty("linuxBackends").orNull
                ?: System.getenv("MXC_PERFORMANCE_BACKEND"))
            val receipt = if (macOS) null else externalParity.orNull?.let(Path::of)
            val settings = PerformanceSettings(
                source.asFile.toPath(), parity.asFile.toPath(), base.get().asFile.toPath(), rootPath,
                recipe.get().asFile.toPath(), receipt ?: parityReceipt.get().asFile.toPath(), candidate,
                distribution.get().files.map(File::toPath), launcher.get().executablePath.asFile.toPath(),
                compiler.get().executablePath.asFile.toPath(), nativeImage, baseline,
                repeats, providers.gradleProperty("performanceVerifyOnly").orNull == "true",
                providers.gradleProperty("performanceFixturePath").orNull?.let(Path::of)
                    ?: System.getenv("MXC_PERFORMANCE_FIXTURE_PATH")?.let(Path::of),
                providers.gradleProperty("performanceLxcGuest").orNull ?: System.getenv("MXC_PERFORMANCE_LXC_GUEST"),
                selection != null,
            )
            val selected = if (macOS) listOf("seatbelt") else LinuxHost.requested(selection, linuxProfiles)
            PerformanceBenchmark(settings).run(selected)
        }
    }
}

/** Immutable inputs shared by the timed launchers and their independent controls. */
private data class PerformanceSettings(
    val sources: Path,
    val parity: Path,
    val output: Path,
    val checkout: Path,
    val header: Path,
    val parityReceipt: Path,
    val candidate: Path,
    val javaLibraries: List<Path>,
    val java: Path,
    val javac: Path,
    val image: Path,
    val baseline: Path?,
    val repeatSummaries: List<Path>,
    val correctnessOnly: Boolean,
    val fixturePath: Path?,
    val guest: String?,
    val explicitBackends: Boolean,
)

/** One of the original startup, streaming, concurrency or retention workloads. */
internal data class PerformanceCase(
    val name: String, val kind: String, val size: Int = 0,
    val stream: String = "stdout", val width: Int = 1, val warmups: Int = 10, val iterations: Int = 30,
) {
    /** Identifies series that measure a concurrent group of workloads. */
    val cohort get() = name.startsWith("concurrent/")
    /** Selects terminal I/O for workloads that request a PTY. */
    val pty get() = kind.startsWith("pty")
    /** The input byte count for workloads that exchange data with the fixture. */
    val input get() = if (kind in listOf("duplex", "ping", "ping-buffered", "buffered-control")) size else 0
    /** The expected stdout byte count for the selected stream mode. */
    val stdout get() = if (stream != "stderr") size else 0
    /** The expected stderr byte count for the selected stream mode. */
    val stderr get() = if (stream in listOf("stderr", "both")) size else 0
}

/** Matches the old C07 workload sizes, admission widths and measurement counts. */
internal fun performanceCases(capacity: Int): List<PerformanceCase> = buildList {
    add(PerformanceCase("startup/empty", "empty", iterations = 50))
    add(PerformanceCase("startup/4KiB", "emit", 4096, iterations = 50))
    for (size in listOf(MiB, 64 * MiB)) for (stream in listOf("stdout", "stderr", "both"))
        add(PerformanceCase("binary/$size/$stream", "emit", size, stream))
    add(PerformanceCase("interactive/ping", "ping", 65536))
    add(PerformanceCase("interactive/duplex", "duplex", 16 * MiB, "both"))
    add(PerformanceCase("pty/short-delayed", "pty-stalled", maxOf(131072, 2 * capacity)))
    add(PerformanceCase("pty/large-delayed", "pty-stalled", maxOf(MiB, 4 * capacity)))
    for (width in listOf(1, 8, 32, 64)) for (kind in listOf("emit", "pty"))
        add(PerformanceCase("concurrent/$kind/$width", kind, MiB, width = width))
    add(PerformanceCase("retained/genuine", "retention", warmups = 10, iterations = 1000))
}

/** Registers the four downcall shapes used by the test-only native lifetime fixtures. */
internal fun writeLifetimeMetadata(classes: Path) {
    val ffm = listOf("void*" to emptyList(), "int" to listOf("void*", "void*"), "int" to listOf("void*"),
        "void" to listOf("void*")).map { (result, args) -> mapOf("returnType" to result, "parameterTypes" to args) }
    writePerformanceJson(classes / "META-INF/native-image/io.github.izuloom.korda.tests/performance/reachability-metadata.json",
        mapOf("foreign" to mapOf("downcalls" to ffm)))
}

/** Expected transport byte count and checksum, including observed terminal translation. */
private data class PerformanceWire(val bytes: Int, val hash: String)

/** Hashes the original repeating byte sequence without allocating the full payload. */
private fun expectedWire(size: Int, onlcr: Boolean = false): PerformanceWire {
    val hash = MessageDigest.getInstance("SHA-256")
    val values = ByteArray(65536) { it.toByte() }
    val translated = ByteArray(values.size + values.size / 256)
    if (onlcr) {
        var position = 0
        for (value in values) {
            if (value == 10.toByte()) translated[position++] = 13
            translated[position++] = value
        }
    }
    var remaining = size
    var bytes = 0
    while (remaining > 0) {
        val count = minOf(remaining, values.size)
        val n = if (onlcr) count + (count + 245) / 256 else count
        hash.update(if (onlcr) translated else values, 0, n)
        remaining -= count
        bytes += n
    }
    return PerformanceWire(bytes, HexFormat.of().formatHex(hash.digest()))
}

/** Artifacts built once and reused by the three performance launchers. */
private data class PerformanceExecutables(
    val jvm: List<String>, val image: List<String>, val native: Path,
    val workload: Path, val lifetime: Path, val library: Path,
)

/** Raw observations of successful waves and process shutdown. */
private data class PerformanceSamples(
    val rows: List<PerformanceJson>,
    val counters: PerformanceJson,
    val quiescent: List<PerformanceJson>,
)

/** Builds launchers once and measures policy-equivalent workloads on Linux or macOS. */
private class PerformanceBenchmark(private val settings: PerformanceSettings) {
    private val runtime = NativeRuntime.host()
    private val runtimeId = runtime.id
    private val macOS = runtime == NativeRuntime.MACOS
    // The local arm64 launcher needs the host's SHA-2 instructions for the timed payload checks.
    private val imageTarget = if (macOS) "native" else "compatibility"
    private lateinit var tools: PerformanceExecutables
    private lateinit var monitor: PerformanceMonitor
    private lateinit var scratch: Path
    private lateinit var jarHash: String
    private lateinit var metadata: PerformanceJson
    private lateinit var inventory: Map<String, PerformanceJson>
    private val wire = mutableMapOf<Pair<Int, Boolean>, PerformanceWire>()

    /** Acquires private scratch space and publishes results only after cleanup. */
    fun run(requested: List<String>) {
        settings.output.createDirectories()
        // The loader checks every cache ancestor. Keep macOS caches off shared checkout paths.
        scratch = if (macOS) {
            val parent = Path.of(System.getenv("MXC_PRIVATE_TMPDIR") ?: System.getProperty("user.home")).toRealPath()
            Files.createTempDirectory(parent, ".korda-perf-")
        } else Files.createTempDirectory(settings.output, ".tools-")
        val acquired = Files.readAttributes(scratch, BasicFileAttributes::class.java)
        try {
            jarHash = performanceHash(settings.candidate)
            val library = scratch / runtime.library
            inspectCandidate(library)
            tools = compile(library)
            monitor = PerformanceMonitor(scratch, if (macOS) scratch / "macos-monitor" else null)
            val host = probeEnvironment(System.getenv())
            for (mode in modes.take(2)) {
                LinuxHost.run(launcher(mode) + "probe-controls", scratch, host, Duration.ofSeconds(30), log = true)
                    .requireSuccess("$mode performance probe controls")
            }
            val capacity = LinuxHost.run(listOf(tools.native.toString(), "--pipe-capacity"), scratch, host)
                .requireSuccess("Host pipe capacity").stdout.trim().toInt()
            if (macOS) {
                val parity = performanceJson(settings.parityReceipt.readText())
                checkSeatbeltCandidate(parity, jarHash, performanceHash(library))
                measureProfile(requested.single(), host, parity, capacity, null)
            } else LinuxHost.withBackends(scratch, requested) { backends ->
                val guest = selectPerformanceGuest(settings.guest, backends.hosted, settings.explicitBackends)
                require(guest in listOf("ubi9-micro", "configured")) { "Unknown performance LXC guest $guest" }
                if (settings.explicitBackends) check(backends.deferred.isEmpty()) {
                    "A requested benchmark backend is unavailable: ${backends.deferred}"
                }
                val statuses = linkedMapOf<String, String>()
                val errors = mutableListOf<Exception>()
                if (backends.profiles.isEmpty()) {
                    withoutBackend(backends)
                } else {
                    val parity = performanceJson(settings.parityReceipt.readText())
                    check(parity["jarSha256"] == jarHash && parity["host"] == runtimeId) {
                        "Linux parity did not consume this main JAR on the matching platform"
                    }
                    val selected = parity["selectedBackends"] as? List<*> ?: error("Missing parity backend prerequisites")
                    check(selected.containsAll(backends.profiles)) { "Parity evidence omits a requested performance backend" }
                    for (profile in backends.profiles) {
                        try {
                            measureProfile(profile, probeEnvironment(backends.env), parity, capacity, guest)
                            statuses[profile] = if (settings.correctnessOnly) "correctness_verified" else "measured"
                        } catch (failure: Exception) {
                            statuses[profile] = "failed"
                            errors.add(failure)
                            System.err.println("Performance $profile failed: $failure")
                        }
                    }
                }
                println(JsonOutput.toJson(mapOf("performanceProfiles" to statuses, "deferredProfiles" to backends.deferred,
                    "validationProfile" to if (backends.hosted) "hosted-linux-integration" else "local-linux-integration")))
                if (errors.isNotEmpty()) throw IllegalStateException("Selected performance profiles failed").apply {
                    errors.forEach(::addSuppressed)
                }
            }
            check(performanceHash(settings.candidate) == jarHash) { "Performance testing modified the Maven candidate" }
        } finally {
            deletePerformanceTree(scratch, acquired)
        }
    }

    /** Inspects resource families and materializes the bit-identical native baseline. */
    private fun inspectCandidate(library: Path) {
        ZipFile(settings.candidate.toFile()).use { zip ->
            val entries = zip.entries().asSequence().filterNot { it.isDirectory }.toList()
            check(entries.map { it.name }.distinct().size == entries.size) { "Duplicate SDK JAR entries" }
            val families = entries.map { it.name }.filter { it.startsWith(resourcePrefix) && it.endsWith("/runtime.json") }
                .map { it.removePrefix(resourcePrefix).substringBefore('/') }
            check(runtimeId in families && families.all { name -> NativeRuntime.entries.any { it.id == name } }) {
                "Expected a matching SDK runtime and no unknown runtime families"
            }
            inventory = families.associateWith { name ->
                val prefix = "$resourcePrefix$name/"
                val manifest = zip.getInputStream(zip.getEntry(prefix + "runtime.json")).use { it.readAllBytes() }
                val parsed = performanceJson(manifest.toString(Charsets.UTF_8))
                check(parsed["runtimeId"] == name && Regex("[0-9a-f]{40}").matches(parsed["upstreamCommit"].toString()))
                val files = parsed["files"] as? List<*> ?: error("No packaged native resource inventory")
                for (value in files) {
                    val row = value as Map<*, *>
                    val entry = zip.getEntry(prefix + row["path"]) ?: error("Missing native resource ${row["path"]}")
                    val hash = zip.getInputStream(entry).use { performanceHash(it.readAllBytes()) }
                    check(hash == row["sha256"]) { "Native SDK resource digest does not match: ${entry.name}" }
                }
                val all = entries.filter { it.name.startsWith(prefix) }
                val binary = all.single { it.name.startsWith(prefix + "native/") }
                if (name == runtimeId) {
                    metadata = parsed
                    zip.getInputStream(binary).use { input -> library.outputStream().use { input.copyTo(it) } }
                }
                mapOf("manifestSha256" to performanceHash(manifest),
                    "uncompressedBytes" to all.sumOf { it.size }, "compressedBytes" to all.sumOf { it.compressedSize },
                    "nativeBytes" to binary.size)
            }
        }
    }

    /** Compiles the inherited Java probes and the separate native executable. */
    private fun compile(library: Path): PerformanceExecutables {
        val environment = System.getenv()
        val cc = environment["CC"] ?: "cc"
        val native = scratch / "native-benchmark"
        val workload = scratch / "workload"
        val lifetime = scratch / if (macOS) "lifetime_fixture.dylib" else "lifetime_fixture.so"
        /** Runs a fixture compiler under the selected environment and checks its exit status. */
        fun exec(vararg command: String, seconds: Long = 180) = LinuxHost.run(
            command.toList(), scratch, environment, Duration.ofSeconds(seconds), log = true,
        ).requireSuccess(command.first())
        if (macOS) {
            val helper = scratch / "macos-monitor"
            exec(cc, "-std=gnu11", "-O2", "-Wall", "-Wextra", "-Werror",
                (settings.sources / "c/macos_monitor.c").toString(), "-o", helper.toString())
            runWatchdogControls(scratch, helper)
        }
        val libraries = if (macOS) emptyArray() else arrayOf("-ldl", "-lcrypto")
        val features = if (macOS) arrayOf("-D_DARWIN_C_SOURCE") else emptyArray()
        exec(cc, "-std=gnu11", "-O2", "-Wall", "-Wextra", "-Werror", "-pthread",
            "-I${settings.header.parent}", (settings.sources / "c/native_benchmark.c").toString(),
            *libraries, "-o", native.toString())
        exec(cc, "-std=c11", "-O2", "-Wall", "-Wextra", "-Werror", "-pthread",
            *features, (settings.parity / "c/parity-workload.c").toString(), "-o", workload.toString())
        exec(cc, "-std=c11", "-O2", "-Wall", "-Wextra", "-Werror", "-fPIC", if (macOS) "-dynamiclib" else "-shared", "-pthread",
            (settings.sources / "c/lifetime_fixture.c").toString(), "-o", lifetime.toString())
        val classes = (scratch / "classes").createDirectories()
        val dependencies = (listOf(settings.candidate) + settings.javaLibraries).joinToString(File.pathSeparator)
        val javaSources = Files.list(settings.sources / "java").use { stream ->
            stream.filter { it.extension == "java" }.sorted().toList()
        } + listOf("PolicyCorpus.java", "Observations.java").map { settings.parity / "java/$it" }
        exec(*(listOf(settings.javac.toString(), "--release", "25", "-encoding", "UTF-8", "-Xlint:all", "-Werror",
            "-d", classes.toString(), "-classpath", dependencies) + javaSources.map(Path::toString)).toTypedArray())
        writeLifetimeMetadata(classes)
        val cp = "$classes${File.pathSeparator}$dependencies"
        val image = scratch / "performance"
        exec(settings.image.toString(), "-O2", "-march=$imageTarget", "--parallelism=4", "-J-Xmx4g",
            "--enable-native-access=ALL-UNNAMED", "--initialize-at-run-time=io.github.izuloom.korda.mxc.tests.NativeLifetimeFixture",
            "-cp", cp, mainProbe, image.toString(), seconds = 1200)
        check(image.isExecutable()) { "Native Image did not produce the performance launcher" }
        return PerformanceExecutables(
            listOf(settings.java.toString(), "-Xmx256m", "--enable-native-access=ALL-UNNAMED", "-cp", cp, mainProbe),
            listOf(image.toString(), "-Xmx256m"), native, workload, lifetime, library,
        )
    }

    /** Returns the materialized host configuration used for baseline comparability. */
    private fun conditions(profile: String, env: Map<String, String>): MutableMap<String, Any?> {
        /** Records a short tool or host probe only when the command exits successfully. */
        fun capture(vararg cmd: String): String? = runCatching {
            LinuxHost.run(cmd.toList(), scratch, env, Duration.ofSeconds(15))
                .takeIf { it.status == 0 }?.let { (it.stdout + it.stderr).trim() }
        }.getOrNull()
        val heapFlags = listOf("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS")
            .flatMap { env[it].orEmpty().split(' ') }.filter { Regex("-X(?:mx|ms|ss)[0-9]+[kKmMgG]?").matches(it) }
        if (macOS) return linkedMapOf(
            "environmentHeapFlags" to heapFlags,
            "nativeImageMarch" to imageTarget,
            "system" to "macOS", "cpu" to "aarch64", "kernel" to capture("uname", "-r"),
            "distribution" to capture("sw_vers"), "cpuModel" to capture("sysctl", "-n", "machdep.cpu.brand_string"),
            "logicalCpus" to capture("sysctl", "-n", "hw.logicalcpu"), "physicalMemory" to capture("sysctl", "-n", "hw.memsize"),
            "fdLimit" to capture("/bin/sh", "-c", "ulimit -Sn && ulimit -Hn"),
            "cohortAdmission" to "serial", "fixedFixturePath" to settings.fixturePath?.toString(),
            "loadAverage" to checkNotNull(capture("/usr/sbin/sysctl", "-n", "vm.loadavg"))
                .removeSurrounding("{", "}").trim().split(Regex("\\s+")).map(String::toDouble).also { check(it.size == 3) },
            "tools" to mapOf("java" to capture(settings.java.toString(), "-version"),
                "native-image" to capture(settings.image.toString(), "--version"), "cc" to capture(env["CC"] ?: "cc", "--version")),
        )
        val proc = Path.of("/proc")
        /** Reads a host setting when the system exposes it as a readable file. */
        fun read(path: String) = Path.of(path).takeIf { it.isReadable() }?.readText()?.trim()
        val configs = linkedMapOf(
            "hostId" to read("/etc/machine-id")?.let { performanceHash(it.toByteArray()) },
            "system" to "Linux", "cpu" to "x86_64", "kernel" to capture("uname", "-r"),
            "distribution" to read("/etc/os-release"),
            "cpuModel" to (proc / "cpuinfo").readLines().firstOrNull { it.startsWith("model name") }?.substringAfter(':')?.trim(),
            "cpuAffinity" to (proc / "self/status").readLines().firstOrNull { it.startsWith("Cpus_allowed_list:") }?.substringAfter(':')?.trim(),
            "fdLimit" to (proc / "self/limits").readLines().firstOrNull { it.startsWith("Max open files") },
            "libc" to capture("getconf", "GNU_LIBC_VERSION"), "loadAverage" to performanceLoad(),
            "environmentHeapFlags" to heapFlags,
            "tools" to mapOf("java" to capture(settings.java.toString(), "-version"), "native-image" to capture(settings.image.toString(), "--version"),
                "bwrap" to capture("bwrap", "--version"), "lxc-start" to capture("lxc-start", "--version"),
                "rustc" to capture("rustc", "--version"), "xz" to capture("xz", "--version")),
        )
        if (profile.startsWith("lxc-")) {
            val config = capture("lxc-config", "lxc.default_config")?.takeIf { it.startsWith("/") }?.let(Path::of)
            configs["lxcConfiguration"] = mapOf("effectiveUid" to capture("id", "-u")?.toIntOrNull(),
                "LXC_PATH" to env["LXC_PATH"], "defaultConfigPath" to config?.toString(),
                "defaultConfigSha256" to config?.takeIf { it.isReadable() }?.let(::performanceHash))
            configs["rootfsDecoder"] = mapOf("XZ_DEFAULTS" to env["XZ_DEFAULTS"], "XZ_OPT" to env["XZ_OPT"],
                "threadCountSource" to "Peak /proc/<xz pid>/stat num_threads after an untimed empty launch",
                "maxObservedThreadsByMode" to linkedMapOf<String, Number?>())
        }
        return configs
    }

    /** Records shared runtime inputs and the tested source commit. */
    private fun evidence(profile: String, env: Map<String, String>): MutableMap<String, Any?> {
        /** Reads repository identity or checkout state for the performance evidence. */
        fun git(vararg args: String) = LinuxHost.run(listOf("git", "-C", settings.checkout.toString()) + args,
            scratch, env).requireSuccess("Source identity").stdout.trim()
        val stem = settings.candidate.name.removeSuffix(".jar")
        return linkedMapOf<String, Any?>("backend" to profile, "jarSha256" to jarHash, "candidateSha256" to jarHash,
            "mainJarBytes" to settings.candidate.fileSize(), "runtimeFamilies" to inventory,
            "host" to mapOf("runtimeId" to runtimeId, "system" to if (macOS) "macOS" else "Linux",
                "cpu" to if (macOS) "aarch64" else "x86_64"),
            "conditions" to conditions(profile, env), "sourceCommit" to git("rev-parse", "HEAD"),
            "sourceTreeClean" to git("status", "--porcelain").isEmpty(), "imageBytes" to Path.of(tools.image[0]).fileSize(),
            "runtimeMode" to mapOf("jvm" to "Java 25 with -Xmx256m", "native-image" to "GraalVM $imageTarget with -Xmx256m",
                "native" to "Direct C ABI over the shared library extracted from the same candidate"),
            "measurementLimits" to listOf("Operation times include byte verification and cleanup.",
                "Each watchdog window ends at verified completion of IO and physical cleanup.",
                "Process RSS includes runtime, heap, native allocations and stacks.",
                if (macOS) "Sampled RSS covers only the launcher and can miss short peaks."
                else "An absent decoder thread count means no xz process was observed.",
                "FFM samples each time 1024 version calls.", "Empirical distributions describe the measured host and policy."),
        ).apply {
            for (suffix in listOf("sources", "javadoc")) {
                val sidecar = settings.candidate.resolveSibling("$stem-$suffix.jar")
                this["${suffix}JarBytes"] = sidecar.fileSize()
                this["${suffix}JarSha256"] = performanceHash(sidecar)
            }
        }
    }

    /** Writes positive or deferred results without making a deferred backend look measured. */
    private fun withoutBackend(backends: LinuxBackends) {
        check(backends.hosted) { "No matching host backend to benchmark" }
        val env = LinuxHost.isolated(scratch / "no-backend", "native-fixture-only", backends.env)
        val report = evidence("native-fixture-only", env)
        report["validationProfile"] = "hosted-linux-integration"
        report["deferredBackendProfiles"] = backends.deferred
        report["backendMeasurements"] = "not_run"
        report["embeddedRuntimeResources"] = embedded(env)
        report["independentControls"] = modes.take(2).associateWith { mode ->
            val samples = samples(launcher(mode) + "ffm-crossing", env, 30, 180)
            val result = linkedMapOf<String, Any?>("verifiedNativeVersionCalls" to samples.rows.sumOf { (it["calls"] as Number).toLong() })
            for ((kind, count) in performancePlacements.filterKeys { it.startsWith("fixture-") }) {
                val observed = samples(launcher(mode) + listOf("retention-probe", (scratch / "controls").toString(),
                    tools.lifetime.toString(), "native-fixture-only", kind, count.toString()), env, count, 240, count + 1)
                result[kind] = mapOf("iterations" to count, "quiescence" to observed.quiescent.last())
            }
            result
        }
        selectedCache(Path.of(env.getValue("XDG_CACHE_HOME")))
        writePerformanceJson(settings.output / "no-backend/resources.json", report)
        println("Backend measurements deferred: ${backends.deferred}")
    }

    /** Verifies both earlier parity modes and every current workload before timing. */
    private fun measureProfile(profile: String, environment: Map<String, String>, parity: PerformanceJson, capacity: Int, guest: String?) {
        val lanes = if (macOS) parity else parity.objectAt("lanes")
        if (!macOS) check(modes.take(2).all { mode ->
            val lane = lanes.objectAt("$profile/$mode")
            lane["status"] == "passed" && lane["positiveBackendAcceptance"] == true
        }) { "Performance requires successful real backend parity for $profile and $jarHash" }
        val output = (settings.output / profile).createDirectories()
        FileChannel.open(output / "measurement.lock", StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { lock ->
            checkNotNull(lock.tryLock()) { "A measurement is already active in $output" }.use {
                val pending = Files.createTempDirectory(output, ".pending-")
                val acquired = Files.readAttributes(pending, BasicFileAttributes::class.java)
                try {
                    val old = listOf("correctness.json", "summary.json", "samples.jsonl").filter { (output / it).isRegularFile() }
                    val archived = if (old.isEmpty()) emptyMap() else {
                        val archive = Files.createTempDirectory(output, "previous-receipts-")
                        old.associate { name -> (output / name).toRealPath() to
                            Files.move(output / name, archive / name, StandardCopyOption.ATOMIC_MOVE) }
                    }
                    /**
                     * Resolves comparison input from the archive if this run moved a previous
                     * receipt.
                     */
                    fun earlier(path: Path) = archived[path.toAbsolutePath().normalize()] ?: path
                    val baseline = settings.baseline?.let(::earlier)
                    val repeats = settings.repeatSummaries.map(::earlier)
                    withFixture(profile, environment) { fixture ->
                        val env = LinuxHost.isolated(scratch / "runtime-$profile", profile, environment) +
                            mapOf("MXC_TEST_LIFETIME_FIXTURE" to tools.lifetime.toString(),
                                "MXC_TEST_PIPE_CAPACITY" to capacity.toString(),
                                "MXC_PERF_NATIVE_VERSION" to metadata.getValue("nativeVersion").toString())
                        if (profile.startsWith("lxc-") && guest == "ubi9-micro") {
                            withPerformanceGuest(fixture.sandbox.parent, scratch, env) { ub ->
                                measure(profile, fixture, ub.environment, lanes, capacity, ub.evidence, pending, baseline, repeats)
                            }
                        } else measure(profile, fixture, env, lanes, capacity, null, pending, baseline, repeats)
                    }
                    if (macOS) checkSeatbeltCandidate(parity, performanceHash(settings.candidate), performanceHash(tools.library))
                    val expected = if (settings.correctnessOnly) setOf("correctness.json")
                                   else setOf("correctness.json", "summary.json", "samples.jsonl")
                    check(Files.list(pending).use { it.map { file -> file.name }.toList().toSet() } == expected) {
                        "Missing or unexpected completed performance receipts"
                    }
                    expected.sortedBy { it == "summary.json" }.forEach { name ->
                        Files.move(pending / name, output / name, StandardCopyOption.ATOMIC_MOVE)
                    }
                } finally {
                    deletePerformanceTree(pending, acquired)
                }
            }
        }
        println("Performance $profile verified in $output")
    }

    /** Preserves opt-in fixed-path comparisons while using ephemeral fixtures by default. */
    private fun <T> withFixture(profile: String, env: Map<String, String>, block: (LinuxFixture) -> T): T {
        val root = settings.fixturePath ?: if (macOS) scratch.toRealPath() / "seatbelt-fixture"
            else return LinuxHost.withFixture(profile, tools.workload, env, block)
        require(root.isAbsolute && root.normalize() == root && root.parent.toRealPath() == root.parent) {
            "The fixed fixture needs a new absolute path beneath a trusted parent"
        }
        val uid = LinuxHost.run(listOf("id", "-u"), scratch, env).requireSuccess("Fixture owner").stdout.trim().toInt()
        generateSequence(root.parent) { it.parent }.forEach { ancestor ->
            val attributes = Files.readAttributes(ancestor, "unix:mode,uid,isDirectory", LinkOption.NOFOLLOW_LINKS)
            val mode = attributes.getValue("mode") as Int
            require(attributes["isDirectory"] == true && attributes["uid"] in listOf(0, uid) &&
                (mode and 0b10010 == 0 || mode and 512 != 0)) { "Untrusted fixed fixture parent $ancestor" }
        }
        Files.createDirectory(root, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
        val created = Files.readAttributes(root, BasicFileAttributes::class.java)
        try {
            val sandbox = (root / "sandbox").createDirectory()
            val binaries = (root / "tools").createDirectory()
            val workload = tools.workload.copyTo(binaries / "workload")
            Files.setPosixFilePermissions(workload, PosixFilePermissions.fromString("rwx------"))
            if (profile == "lxc-unprivileged") {
                val defaults = Path.of(System.getProperty("user.home"), ".config/lxc/default.conf")
                val uidText = env["MXC_TEST_LXC_ROOT_UID"] ?: defaults.takeIf { it.isRegularFile() }?.readText()
                    ?.let { Regex("(?m)^\\s*lxc\\.idmap\\s*=\\s*u\\s+0\\s+(\\d+)\\s+\\d+\\s*$").find(it)?.groupValues?.get(1) }
                check(uidText?.toIntOrNull()?.let { it >= 0 } == true) { "A fixed LXC fixture needs a mapped root UID" }
                for (rule in listOf(
                    listOf("u:$uidText:--x", root.toString()),
                    listOf("u:$uidText:r-x", workload.toString(), binaries.toString()),
                    listOf("u:$uidText:rwx,d:u:$uidText:rwx", sandbox.toString()),
                )) LinuxHost.run(listOf("setfacl", "-m") + rule, scratch, env).requireSuccess("Fixed fixture ACL")
            }
            return block(LinuxFixture(workload, sandbox))
        } finally {
            deletePerformanceTree(root, created)
        }
    }

    /** Runs untimed equivalence, bounded-memory and shutdown controls, then all requested distributions. */
    private fun measure(
        profile: String, fixture: LinuxFixture, env: Map<String, String>, lanes: PerformanceJson, capacity: Int,
        guest: PerformanceJson?, reports: Path, baseline: Path?, repeats: List<Path>,
    ) {
        val report = evidence(profile, env)
        val series = linkedMapOf<String, Any?>()
        if (macOS) {
            report["platformParity"] = lanes
            report["librarySha256"] = lanes.getValue("librarySha256")
            report["pipeCapacityBytes"] = capacity
            report["cohortAdmission"] = "Seatbelt spawns are serialized. All handles and readers are ready before concurrent transfer."
        } else {
            report["backendParity"] = lanes
            report["lxcGuest"] = guest
        }
        report["fixedFixturePath"] = settings.fixturePath?.toString()
        report["series"] = series
        val onlcr = observeTerminal(profile, fixture, env)
        report["terminalOutputMode"] = if (onlcr) "ONLCR" else "raw"
        val requests = mutableMapOf<String, Path>()
        val verified = linkedMapOf<String, Any?>()
        val cases = performanceCases(capacity)
        val decoderByMode = linkedMapOf<String, Long?>()
        for (case in cases) {
            val proofs = linkedMapOf<String, Any?>()
            for (mode in modes) {
                println("Verify $profile/$mode/${case.name}")
                val once = case.copy(warmups = 0, iterations = 1)
                val decoder = case.name == "startup/empty" && profile.startsWith("lxc-")
                val observed = probe(mode, once, profile, fixture, env + ("MXC_PERF_VERIFY" to "1"), requests, onlcr, decoder)
                val row = observed.rows.single()
                if (mode != "native") check(row["runtimeId"] == runtimeId && row["nativeImage"] == (mode == "native-image")) {
                    "Performance workload reported the wrong runtime or launcher mode"
                }
                val policy = requestPath(row, fixture)
                if (mode == "jvm") requests[case.name] = policy
                check(requests.getValue(case.name) == policy) { "Workload policy differs between $mode and JVM" }
                val admission = row.objectAt("atAdmission")
                if (case.cohort) check(listOf("liveHandles", "readyReaders").all {
                    (admission[it] as? Number)?.toInt() == case.width
                }) { "$mode/${case.name} did not admit every native handle and reader" }
                if (decoder) {
                    val threads = (observed.counters.getValue("maxDecoderThreads") as Number).toLong()
                    decoderByMode[mode] = observedDecoderThreads(env["XZ_DEFAULTS"], mode, threads)
                }
                proofs[mode] = mapOf("requestSha256" to row["requestSha256"], "verifiedBytes" to row["bytes"],
                    "verifiedWireBytes" to row["wireBytes"], "atAdmission" to admission,
                    "quiescence" to observed.quiescent.last().getValue("after"))
            }
            verified[case.name] = proofs
        }
        if (profile.startsWith("lxc-")) {
            val conditions = report.objectAt("conditions")
            report["conditions"] = conditions + ("rootfsDecoder" to
                (conditions.objectAt("rootfsDecoder") + ("maxObservedThreadsByMode" to decoderByMode)))
        }
        independentlyCheckInteractiveReply(profile, fixture, env, onlcr, requests)
        if (macOS) {
            report["backendParity"] = seatbeltParity(cases, verified)
            report["policySha256"] = seatbeltPolicyHash(requests, fixture, settings.parity / "c/parity-workload.c")
        } else report["policySha256"] = performanceHash(JsonOutput.toJson(requests.toSortedMap().mapValues { performanceHash(it.value) })
            .toByteArray(Charsets.UTF_8))
        report["embeddedRuntimeResources"] = embedded(env)
        val pressure = memoryPressureCase
        report["memoryPressure"] = modes.take(2).associateWith { mode ->
            val constrained = arguments(mode, pressure, profile, fixture, requests, onlcr).map { if (it == "-Xmx256m") "-Xmx32m" else it }
            summarize(samples(constrained, env + mapOf("MXC_PERF_VERIFY" to "1", "MXC_PERF_STREAM_BYTES" to memoryPressureBytes.toString()),
                1, 240))
        }
        for (mode in modes.take(2)) for (placement in performancePlacements.keys) retention(mode, fixture, profile, placement, 1, env)
        report["verifiedWorkloads"] = verified
        report["verifiedControls"] = mapOf("pingEOFResponder" to listOf("ordinary-echo-complete", "interactive-deadline-confirmed"),
            "shutdownPlacements" to performancePlacements.keys.toList())
        selectedCache(Path.of(env.getValue("XDG_CACHE_HOME")))
        if (macOS) report["status"] = "correctness_verified"
        writePerformanceJson(reports / "correctness.json", report)
        if (settings.correctnessOnly) return
        val raw = reports / "samples.jsonl"
        raw.outputStream().bufferedWriter().use { writer ->
            /**
             * Writes the raw observations and stores the calculated summary for one measurement
             * series.
             */
            fun record(name: String, observed: PerformanceSamples) {
                writer.appendLine(JsonOutput.toJson(mapOf("series" to name, "samples" to observed.rows,
                    "processResources" to observed.counters, "quiescence" to observed.quiescent)))
                series[name] = summarize(observed)
            }
            for (case in cases) for (mode in listOf("native", "jvm", "native-image")) {
                println("Measure $profile/$mode/${case.name} (${case.warmups} warmups, ${case.iterations} samples)")
                record("$mode/${case.name}", probe(mode, case, profile, fixture, env, requests, onlcr, watchWaves = true))
                if (case.name.startsWith("startup/")) cold(mode, case, profile, fixture, env, requests, onlcr, ::record)
            }
            for (mode in modes.take(2)) {
                for ((placement, count) in performancePlacements) {
                    record("$mode/$placement", retention(mode, fixture, profile, placement, count, env, timed = true))
                }
                record("$mode/ffm-version/1024-calls", samples(launcher(mode) + "ffm-crossing", env, 30, 180))
            }
        }
        report["cacheBytes"] = cacheBytes(Path.of(env.getValue("XDG_CACHE_HOME")))
        report["samplesSha256"] = performanceHash(raw)
        report["regressionComparison"] = comparePerformance(report, baseline, repeats)
        if (macOS) report["status"] = "measured"
        writePerformanceJson(reports / "summary.json", report)
    }

    /** Calibrates the terminal using actual bytes from the selected backend before any timed run. */
    private fun observeTerminal(profile: String, fixture: LinuxFixture, env: Map<String, String>): Boolean {
        val observed = modes.take(2).map { mode ->
            val response = monitor.run(launcher(mode) + listOf("terminal-calibration", fixture.sandbox.toString(),
                fixture.workload.toString(), profile), env, 180, sample = false).requireSuccess(launcher(mode))
            val row = performanceJson(response.stdout.trim())
            val actual = PerformanceWire((row.getValue("bytes") as Number).toInt(), row.getValue("sha256").toString())
            listOf(false, true).single { expectedWire(4096, it) == actual }
        }
        check(observed.distinct().size == 1 && (profile != "bubblewrap" || !observed.first())) {
            "The two JVM modes reported inconsistent terminal output"
        }
        return observed.first()
    }

    /** Reads and rehashes the identical request shared between the Java and C probes. */
    private fun requestPath(row: PerformanceJson, fixture: LinuxFixture): Path {
        val sha = row.getValue("requestSha256").toString()
        check(Regex("[a-f0-9]{64}").matches(sha))
        val request = fixture.sandbox.resolveSibling("requests") / "$sha.json"
        check(performanceHash(request) == sha) { "Benchmark request bytes changed" }
        return request
    }

    /** Runs the control in ordinary and interactive mode with the same request bytes. */
    private fun independentlyCheckInteractiveReply(
        profile: String, fixture: LinuxFixture, env: Map<String, String>, onlcr: Boolean, requests: MutableMap<String, Path>,
    ) {
        val positive = PerformanceCase("interactive/EOF-control", "buffered-control", 65536, warmups = 0, iterations = 1)
        val negative = positive.copy(kind = "ping-buffered")
        val witness = fixture.sandbox / "delayed-input.bin"
        for (mode in modes) {
            val verified = requestPath(probe(mode, positive, profile, fixture, env, requests, onlcr).rows.single(), fixture)
            if (mode == "jvm") requests[positive.name] = verified
            check(requests.getValue(positive.name) == verified && witness.fileSize() == positive.size.toLong()) {
                "$mode buffered responder did not consume its identical complete request"
            }
            witness.deleteExisting()
            val arguments = arguments(mode, negative, profile, fixture, requests, onlcr)
            val failure = monitor.run(arguments, limits(env + ("MXC_PERF_ITERATIONS" to "1")), 240, sample = false)
            check(failure.code != 0 && firstPerformanceReplyRefused(mode, failure.stderr) && witness.isRegularFile() &&
                witness.fileSize() == 4096L) {
                "$mode did not observe the interactive first-response deadline: ${failure.stderr.takeLast(2000)}"
            }
            witness.deleteExisting()
        }
    }

    /** Builds the arguments for either the public SDK or raw C ABI. */
    private fun arguments(
        mode: String, case: PerformanceCase, profile: String, fixture: LinuxFixture,
        requests: Map<String, Path>, onlcr: Boolean,
    ): List<String> {
        val output = wire.getOrPut(case.stdout to (case.pty && onlcr)) { expectedWire(case.stdout, case.pty && onlcr) }
        if (mode == "native") {
            val request = requests.getValue(case.name)
            val error = wire.getOrPut(case.stderr to false) { expectedWire(case.stderr) }
            return listOf(tools.native.toString(), tools.library.toString(), request.toString(),
                if (case.kind == "ping-buffered") "5" else "0", case.width.toString(), case.warmups.toString(),
                if (case.pty) "1" else "0", case.input.toString(), case.stdout.toString(), case.stderr.toString(),
                output.bytes.toString(), if (case.kind == "pty-stalled") "1500" else "0",
                if (case.kind in listOf("ping", "ping-buffered")) "1" else "0",
                output.hash, error.hash, performanceHash(request),
                if (case.cohort) (fixture.sandbox / ".korda-c07-transfer").toString() else "")
        }
        return launcher(mode) + listOf(fixture.sandbox.toString(), fixture.workload.toString(), profile,
            (if (case.cohort) "cohort-" else "") + case.kind, case.size.toString(),
            case.stream, case.width.toString(), case.warmups.toString(), case.iterations.toString()) +
            if (case.pty) listOf(output.bytes.toString(), output.hash) else emptyList()
    }

    /** Keeps Linux procfs ESRCH messages stable for both the sampler and its controls. */
    private fun probeEnvironment(env: Map<String, String>): Map<String, String> =
        if (macOS) env else env + ("LC_ALL" to "C.UTF-8")

    /** Retrieves the matching compiled launcher. */
    private fun launcher(mode: String): List<String> = if (mode == "jvm") tools.jvm else tools.image

    /** Sets the same safe descriptor capacity for all launched modes. */
    private fun limits(env: Map<String, String>): Map<String, String> =
        if ("MXC_TEST_LIFETIME_FIXTURE" in env) env else env + ("MXC_TEST_LIFETIME_FIXTURE" to tools.lifetime.toString())

    /** Executes exact workload arguments with the selected completed-wave deadline. */
    private fun probe(
        mode: String, case: PerformanceCase, profile: String, fixture: LinuxFixture, env: Map<String, String>,
        requests: Map<String, Path>, onlcr: Boolean, decoder: Boolean = false, watchWaves: Boolean = false,
    ): PerformanceSamples = samples(arguments(mode, case, profile, fixture, requests, onlcr),
        env + ("MXC_PERF_ITERATIONS" to case.iterations.toString()), case.iterations, 240,
        (case.warmups + case.iterations).takeIf { watchWaves }, decoder)

    /** Performs an SDK cleanup experiment with explicit observation and quiescence evidence. */
    private fun retention(
        mode: String, fixture: LinuxFixture, profile: String, placement: String, count: Int, env: Map<String, String>,
        timed: Boolean = false,
    ): PerformanceSamples = samples(launcher(mode) + listOf("retention-probe", fixture.sandbox.toString(),
        fixture.workload.toString(), profile, placement, count.toString()), env, count,
        if (timed) 240 else 180, if (timed) count + 1 else null)

    /** Runs probes with the inherited hard limit and a soft descriptor limit of at least 4096 if possible. */
    private fun samples(
        command: List<String>, env: Map<String, String>, count: Int, seconds: Long,
        waves: Int? = null, decoder: Boolean = false,
    ): PerformanceSamples {
        val budget = if (macOS) command else linuxDescriptorBudget(command)
        val result = monitor.run(budget, limits(env), seconds, waves, decoder = decoder).requireSuccess(command)
        /** Parses the JSON observations emitted with the requested output marker. */
        fun records(marker: String) = result.stdout.lineSequence().filter { it.startsWith(marker) }
            .map { performanceJson(it.removePrefix(marker)) }.toList()
        val rows = records("SAMPLE ")
        check(rows.size == count) { "Expected $count completed measurements, observed ${rows.size}" }
        return PerformanceSamples(rows, result.counters, records("QUIESCENT "))
    }

    /** Raises only the soft Linux descriptor limit. The macOS launcher applies its own limit. */
    private fun linuxDescriptorBudget(command: List<String>): List<String> {
        val softHard = Path.of("/proc/self/limits").readLines().single { it.startsWith("Max open files") }
            .removePrefix("Max open files").trim().split(Regex("\\s+"))
        val soft = softHard[0].toLongOrNull() ?: Long.MAX_VALUE
        val hard = softHard[1].toLongOrNull() ?: Long.MAX_VALUE
        val target = minOf(4096L, hard)
        return if (soft < target) listOf("prlimit", "--nofile=$target:", "--") + command else command
    }

    /** Converts raw samples to the original per-series latency, throughput and resource distributions. */
    private fun summarize(value: PerformanceSamples): PerformanceJson {
        val rows = value.rows
        val result = linkedMapOf<String, Any?>(
            "latencyNanos" to performanceDistribution(rows.map { it.getValue("latencyNanos") as Number }),
            "processResources" to value.counters,
        )
        if ((rows.first()["bytes"] as? Number)?.toLong()?.let { it > 0 } == true) {
            result["bytesPerSecond"] = performanceDistribution(rows.map {
                (it.getValue("bytes") as Number).toDouble() * 1e9 / (it.getValue("latencyNanos") as Number).toDouble()
            })
        }
        for (key in listOf("childrenNanos", "spawnNanos", "transferNanos", "waitNanos", "cleanupNanos")) {
            if (key in rows.first()) result[key] = performanceDistribution(rows.flatMap {
                (it.getValue(key) as List<*>).map { sample -> sample as Number }
            })
        }
        for (key in listOf("cacheBytes", "observationNanos")) {
            if (key in rows.first()) result[key] = performanceDistribution(rows.map { it.getValue(key) as Number })
        }
        val admission = rows.filter { it["atAdmission"] != null }.map { it.objectAt("atAdmission") }.filter { it.isNotEmpty() }
        if (admission.isNotEmpty()) result["simultaneousAdmission"] = admission.first().keys.associateWith { key ->
            admission.maxOf { (it.getValue(key) as Number).toLong() }
        }
        if (value.quiescent.isNotEmpty()) result["quiescence"] = value.quiescent.last()
        return result
    }

    /** Runs direct native and cold/warm SDK launcher measurements with separate extraction caches. */
    private fun cold(
        mode: String, case: PerformanceCase, profile: String, fixture: LinuxFixture, env: Map<String, String>,
        requests: Map<String, Path>, onlcr: Boolean, record: (String, PerformanceSamples) -> Unit,
    ) {
        val once = case.copy(warmups = 0, iterations = 1)
        for (cacheState in if (mode == "native") listOf("direct") else listOf("cold-cache", "warm-cache")) {
            val wall = mutableListOf<PerformanceJson>()
            val open = mutableListOf<PerformanceJson>()
            val usage = mutableListOf<PerformanceJson>()
            for (i in coldLaunchIterations) {
                val cache = if (cacheState == "cold-cache") Files.createTempDirectory(scratch, "cold-") else null
                val identity = cache?.let { Files.readAttributes(it, BasicFileAttributes::class.java) }
                try {
                    val selected = env + if (cache == null) emptyMap() else mapOf("XDG_CACHE_HOME" to cache.toString())
                    val result = probe(mode, once, profile, fixture, selected + ("MXC_PERF_COLD_LAUNCH" to "1"), requests, onlcr)
                    val path = Path.of(selected.getValue("XDG_CACHE_HOME"))
                    if (mode != "native") selectedCache(path)
                    if (i >= 0) {
                        wall.add(mapOf("latencyNanos" to result.counters["elapsedNanos"], "cacheBytes" to
                            if (mode == "native") 0L else cacheBytes(path)))
                        open.add(mapOf("latencyNanos" to result.rows.single().getValue("openNanos")))
                        usage.add(result.counters)
                    }
                } finally {
                    if (cache != null && identity != null) deletePerformanceTree(cache, identity)
                }
            }
            val name = "$mode/cold-launch/$cacheState/${case.name}"
            val counters = mapOf("launches" to usage)
            record(name, PerformanceSamples(wall, counters, emptyList()))
            record("$name/open", PerformanceSamples(open, counters, emptyList()))
        }
    }

    /** Proves the executable embeds the exact resource bytes from each runtime family. */
    private fun embedded(env: Map<String, String>): PerformanceJson = ZipFile(settings.candidate.toFile()).use { zip ->
        inventory.mapValues { (family, info) ->
            val expected = scratch / "$family-embedded.txt"
            expected.bufferedWriter().use { writer ->
                zip.entries().asSequence().filter { !it.isDirectory && it.name.startsWith("$resourcePrefix$family/") }
                    .sortedBy { it.name }.forEach { entry ->
                        val hash = zip.getInputStream(entry).use { performanceHash(it.readAllBytes()) }
                        writer.appendLine("$hash ${entry.name}")
                    }
            }
            val command = tools.image + listOf("embedded", expected.toString())
            val actual = performanceJson(monitor.run(command, env, 180, sample = false).requireSuccess(command).stdout.trim())
            check((actual.getValue("uncompressedBytes") as Number).toLong() == info["uncompressedBytes"] &&
                (actual.getValue("resourceCount") as Number).toLong() > 0) { "Embedded runtime resources differ for $family" }
            actual
        }
    }

    /** Records only the runtime selected by the host loader. */
    private fun selectedCache(cache: Path) {
        val namespace = cache / "izuloom/korda-mxc/v1"
        val families = Files.list(namespace).use { versions ->
            versions.filter { it.isDirectory() }.flatMap { Files.list(it) }
                .filter { it.isDirectory() }.map { it.name }.toList().toSet()
        }
        check(families == setOf(runtimeId)) { "A consumer extracted an unexpected runtime family: $families" }
    }

    /** Measures unpacked cache bytes without following any link. */
    private fun cacheBytes(cache: Path): Long = Files.walk(cache).use { files ->
        files.filter { it.isRegularFile(LinkOption.NOFOLLOW_LINKS) }.mapToLong { it.fileSize() }.sum()
    }
}
