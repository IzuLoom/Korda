package korda

import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.io.path.*

/** Tests the published runtime loader using separate JVMs and the packaged candidate. */
internal class JvmLoader(private val harness: JvmHarness) {
    private val module = JvmHarness.module
    private val main = "acceptance.loader.LoaderProbe"
    private val runtime = when {
        JvmHarness.windows -> "windows-x86_64"
        JvmHarness.macos -> "macos-aarch64"
        JvmHarness.linux -> "linux-x86_64"
        else -> error("Unsupported loader test host")
    }
    private val relative = when (runtime) {
        "windows-x86_64" -> "native/mxc_ffi.dll"
        "macos-aarch64" -> "native/libmxc_ffi.dylib"
        else -> "native/libmxc_ffi.so"
    }
    private val prefix = "META-INF/korda-mxc/$runtime/"
    private val fixtureRoot = harness.output.resolve("loader-aot-fixtures")
    private val fixtureCases = listOf("control", "missing-symbol", "test-export", "wrong-native-version", "elf-class", "elf-machine")

    /** Runs all matching-host loader checks from a fresh cache and records the actual outcomes. */
    fun check() {
        val parent = Path.of(System.getenv("MXC_PRIVATE_TMPDIR") ?: if (JvmHarness.windows)
            System.getenv("LOCALAPPDATA") ?: System.getProperty("user.home") else System.getProperty("user.home"))
        val work = Files.createTempDirectory(parent.toRealPath(), ".korda-loader-")
        try {
            checkCandidate(work)
        } finally {
            clean(work)
        }
    }

    /** Cleans only the test-created workspace and preserves an external symlink target. */
    private fun clean(work: Path) {
        if (!JvmHarness.windows) {
            Files.walk(work).use { paths ->
                paths.filter { Files.isDirectory(it, NOFOLLOW_LINKS) }
                    .forEach { Files.setPosixFilePermissions(it, PosixFilePermissions.fromString("rwx------")) }
            }
        }
        Files.walk(work).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
        }
    }

    /** Opens a timed probe with native-access and candidate options scoped to that process. */
    private fun probe(
        cache: Path,
        args: List<String>,
        jars: List<Path> = harness.jars,
        access: Boolean = true,
        options: List<String> = emptyList(),
        program: String = main,
        launcher: List<String> = emptyList(),
    ): JvmTestProcess {
        if (!Files.exists(cache, NOFOLLOW_LINKS)) privateDirectory(cache)
        val accessArgs = if (access) listOf("--enable-native-access=ALL-UNNAMED") else emptyList()
        return harness.run(launcher + listOf(harness.tool("java"), "-ea") + accessArgs + options +
            listOf("-cp", harness.pathList(listOf(harness.classes) + jars), program) + args,
            environment = mapOf("XDG_CACHE_HOME" to cache.toString()))
    }

    /** Loads, mutates and rechecks isolated test copies of the matching candidate family. */
    private fun checkCandidate(work: Path) {
        val cache = work.resolve("cache")
        val original: ByteArray
        val libraryBytes: ByteArray
        val manifest: Map<*, *>
        ZipFile(harness.candidate.toFile()).use { zip ->
            original = read(zip, prefix + "runtime.json")
            libraryBytes = read(zip, prefix + relative)
            manifest = json(original)
            val families = (json(read(zip, "META-INF/korda-mxc/expected-runtimes.json"))["runtimes"] as Map<*, *>).keys
            require(runtime in families) { "Candidate lacks $runtime" }
            for (family in families) {
                val familyPrefix = "META-INF/korda-mxc/$family/"
                val value = json(read(zip, familyPrefix + "runtime.json"))
                for (entry in entries(value)) {
                    val resource = familyPrefix + entry.getValue("path")
                    require(jvmSha(read(zip, resource)) == entry.getValue("sha256")) { "Runtime manifest differs from $resource" }
                }
            }
        }
        val first = probe(cache, listOf("load"))
        require("LOADED $runtime " in first.stdout) { "Packaged runtime did not load: ${first.diagnostic()}" }
        require("CONCURRENT $runtime" in probe(work.resolve("threads"), listOf("concurrent")).stdout)
        val trustedHash = jvmSha(libraryBytes)
        concurrentLoads(work, trustedHash)
        if (JvmHarness.windows || JvmHarness.macos) {
            val version = if (JvmHarness.windows) "6.3" else "10.0"
            probe(cache, listOf("failure", "UNSUPPORTED_PLATFORM"), options = listOf("-Dos.version=$version"))
        }
        probe(cache, listOf("failure", "NATIVE_ACCESS_DENIED"), access = false)
        probe(cache, listOf("failure", "UNSUPPORTED_PLATFORM"), options = listOf("-Dos.name=OtherOS"))
        probe(cache, listOf("failure", "UNSUPPORTED_PLATFORM"), options = listOf("-Dos.arch=unsupported-cpu"))
        probe(cache, listOf("failure", "UNSUPPORTED_PLATFORM"), options = listOf("-Dos.name=OtherOS"), access = false)
        for (mode in listOf("claim-malformed", "claim-object", "claim-replaced")) probe(cache, listOf(mode))
        val claim = probe(work.resolve("cold-definitions"), harness.jars.map(Path::toString), program = "acceptance.loader.LoaderDefinitions")
        require("DEFINING CLASSLOADER CLAIM PASSED" in claim.stdout)
        interrupted(work, manifest, original)

        val bad = libraryBytes.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
        val mismatched = listOf("failure", "RUNTIME_MISMATCH")
        val missing = listOf("failure", "RUNTIME_NOT_FOUND")
        val manifestPath = prefix + "runtime.json"
        val libraryPath = prefix + relative
        val negative = work.resolve("negative-fixtures").createDirectory()
        if (JvmHarness.macos) checkDarwinNotices(negative, manifest, original)
        val tamperedManifest = negative.resolve("manifest-tamper.jar")
        rewrite(tamperedManifest, mapOf(manifestPath to (original + " ".toByteArray())))
        probe(cache, mismatched, listOf(tamperedManifest) + harness.dependencies)
        val missingFamily = negative.resolve("missing-family.jar")
        rewrite(missingFamily, removed = setOf(manifestPath))
        probe(cache, missing, listOf(missingFamily) + harness.dependencies)
        val tamperedFile = negative.resolve("file-tamper.jar")
        rewrite(tamperedFile, mapOf(libraryPath to bad))
        probe(cache, mismatched, listOf(tamperedFile) + harness.dependencies)
        val rewritten = negative.resolve("rewritten-untrusted-manifest.jar")
        rewrite(rewritten, mapOf(libraryPath to bad, manifestPath to changeDigest(manifest, jvmSha(bad)),
            "META-INF/korda-mxc/expected-runtimes.json" to "{}".toByteArray()))
        probe(cache, mismatched, listOf(rewritten) + harness.dependencies)
        val shadow = negative.resolve("manifest-from-another.jar")
        writeJar(shadow, mapOf(manifestPath to original))
        probe(cache, missing, listOf(missingFamily, shadow) + harness.dependencies)
        val auditShadow = negative.resolve("untrusted-audit.jar")
        rewrite(auditShadow, mapOf("META-INF/korda-mxc/expected-runtimes.json" to "{}".toByteArray()))
        probe(cache, listOf("load"), listOf(auditShadow) + harness.dependencies)
        for (same in listOf(true, false)) {
            val resourceShadow = negative.resolve("shadow-$same.jar")
            writeJar(resourceShadow, mapOf(manifestPath to if (same) original else original + " ".toByteArray()))
            probe(cache, if (same) listOf("load") else mismatched, harness.jars + listOf(resourceShadow))
        }

        val entry = entry(cache, manifest, original)
        val library = entry.resolve(relative)
        require(jvmSha(library) == trustedHash)
        val external = work.resolve("external-bundle")
        copyRuntime(entry, external)
        probe(cache, listOf("external", external.toRealPath().toString()))
        tamperCache(work, cache, library, libraryBytes, bad)
        val linked = work.resolve("linked-cache")
        if (JvmHarness.windows) {
            harness.run(listOf("powershell.exe", "-NoProfile", "-NonInteractive", "-Command",
                "New-Item -ItemType Junction -Path \$env:MXC_TEST_JUNCTION -Target \$env:MXC_TEST_CACHE -ErrorAction Stop"),
                mapOf("MXC_TEST_JUNCTION" to linked.toString(), "MXC_TEST_CACHE" to cache.toString()))
        } else Files.createSymbolicLink(linked, cache)
        try {
            probe(linked, mismatched)
        } finally {
            Files.delete(linked)
        }
        val fixtures = if (JvmHarness.linux) fixtureCases else emptyList()
        for (case in fixtures) nativeFixture(work, case, manifest, original)
        verifyNamedModule(work, cache)
        readonly(work)
        val noexec = if (JvmHarness.linux) {
            val minimum = Files.walk(entry).use { paths -> paths.mapToLong { Files.size(it) + 4096 }.sum() } + 1024 * 1024
            verifyNoexec(work, trustedHash, minimum)
        } else mapOf("status" to "platform-not-applicable")
        val image = work.resolve("loader-image")
        print(harness.run(listOf(harness.imageTool(), "-O2", "-march=compatibility", "--parallelism=4", "-J-Xmx4g",
            "--enable-native-access=ALL-UNNAMED", "-cp", harness.classpath, main, image.toString()), timeoutSeconds = 1800).stdout)
        val aotCache = privateDirectory(work.resolve("aot-cache"))
        val imageLoad = harness.run(listOf(harness.executable(image), "load"), mapOf("XDG_CACHE_HOME" to aotCache.toString()))
        require("LOADED $runtime " in imageLoad.stdout) { imageLoad.diagnostic() }
        val receipt = mapOf("runtimeId" to runtime, "jarSha256" to jvmSha(harness.candidate), "classpath" to true,
            "JPMS" to true, "nativeImage" to true, "interruptedExtraction" to true,
            "readonly" to true, "noexecFixture" to noexec, "fixtureLabels" to fixtures)
        Files.writeString(harness.output.resolve("loader.json"), JsonOutput.prettyPrint(JsonOutput.toJson(receipt)))
        if (fixtures.isNotEmpty()) {
            Files.createDirectories(fixtureRoot)
            val identity = fixtures.associateWith { case ->
                val fixture = Files.copy(work.resolve("$case/fixture-only.jar"), fixtureRoot.resolve("$case.jar"), REPLACE_EXISTING)
                jvmSha(fixture)
            }
            Files.writeString(fixtureRoot.resolve("identity.json"), JsonOutput.toJson(mapOf(
                "candidate" to jvmSha(harness.candidate), "fixtures" to identity,
            )))
        }
        println(JsonOutput.toJson(receipt))
    }

    /** Reuses the JVM-tested fixture JARs to distinguish specific Native Image loader failures. */
    fun checkAotFixtures() {
        check(JvmHarness.linux) { "Loader ABI and ELF fixtures require Linux x86_64" }
        val identity = json(Files.readAllBytes(fixtureRoot.resolve("identity.json")))
        val expected = identity["fixtures"] as Map<*, *>
        require(identity["candidate"] == jvmSha(harness.candidate) && expected.keys == fixtureCases.toSet()) {
            "Loader fixture identity differs from the staged candidate"
        }
        val parent = Path.of(System.getenv("MXC_PRIVATE_TMPDIR") ?: System.getProperty("user.home")).toRealPath()
        val work = Files.createTempDirectory(parent, ".korda-loader-fixtures-")
        try {
            val trustedLibrary = fixtureLibrary(fixtureRoot.resolve("control.jar"))
            checkElfControl(trustedLibrary)
            val results = fixtureCases.associateWith { case ->
                val fixture = fixtureRoot.resolve("$case.jar")
                val hash = jvmSha(fixture)
                require(hash == expected[case]) { "JVM-tested fixture changed after verification: $case" }
                val library = fixtureLibrary(fixture)
                if (case in setOf("elf-class", "elf-machine")) {
                    val changed = trustedLibrary.copyOf()
                    changeElf(changed, case)
                    require(changed.contentEquals(library)) { "Fixture differs outside the selected ELF field: $case" }
                }
                val dir = privateDirectory(work.resolve(case))
                val executable = dir.resolve("loader")
                val classpath = harness.pathList(listOf(harness.classes, fixture) + harness.dependencies)
                print(harness.run(listOf(harness.imageTool(), "-O2", "-march=compatibility", "--parallelism=4", "-J-Xmx4g",
                    "--enable-native-access=ALL-UNNAMED", "-cp", classpath, main, executable.toString()),
                    timeoutSeconds = 1800).stdout)
                val cache = privateDirectory(dir.resolve("cache"))
                val native = harness.run(listOf(executable.toString()) + nativeArguments(case),
                    mapOf("XDG_CACHE_HOME" to cache.toString()))
                val lines = native.stdout.trim().lines()
                if (case == "control") {
                    val files = Files.walk(cache).use { paths -> paths.filter { it.name == "libmxc_ffi.so" }.toList() }
                    val file = files.single()
                    require(jvmSha(file) == jvmSha(library) && lines.single().startsWith("LOADED $runtime ") &&
                        lines.single().endsWith(" $file")) { "Native Image positive control used an unexpected library" }
                } else {
                    require(lines == listOf("EXPECTED RUNTIME_MISMATCH")) { "Unexpected Native Image refusal for $case: $lines" }
                }
                require(jvmSha(fixture) == hash) { "Loader test mutated the fixture input $case" }
                mapOf("status" to "passed", "fixtureOnly" to true, "fixtureJarSha256" to hash,
                    "nativeSha256" to jvmSha(library), "imageSha256" to jvmSha(executable), "arguments" to nativeArguments(case))
            }
            val receipt = mapOf("candidate" to identity["candidate"], "fixtures" to results)
            Files.writeString(harness.output.resolve("loader-aot-fixtures.json"), JsonOutput.prettyPrint(JsonOutput.toJson(receipt)))
            println(JsonOutput.toJson(receipt))
        } finally {
            clean(work)
        }
    }

    /** Reads the matching native library from a test-only cohort. */
    private fun fixtureLibrary(fixture: Path): ByteArray =
        ZipFile(fixture.toFile()).use { read(it, prefix + relative) }

    /** Establishes a native x86_64 ELF control before checking single-field mutations. */
    private fun checkElfControl(control: ByteArray) {
        require(control.size >= 64 && control.take(6) == listOf<Byte>(0x7f, 0x45, 0x4c, 0x46, 2, 1) &&
            control[18] == 62.toByte() && control[19] == 0.toByte()) { "Loader control must be a native ELF64 library" }
    }

    /** Checks contention between independent JVMs and verifies the single published library. */
    private fun concurrentLoads(work: Path, trustedHash: String) {
        val race = privateDirectory(work.resolve("process-race"))
        Executors.newFixedThreadPool(6).use { pool ->
            val results = (1..6).map { pool.submit<JvmTestProcess> { probe(race, listOf("load")) } }
            for (result in results) require("LOADED $runtime " in result.get(130, TimeUnit.SECONDS).stdout)
        }
        val outputs = Files.walk(race).use { entries ->
            entries.filter { it.fileName.toString() == Path.of(relative).fileName.toString() }.toList()
        }
        require(outputs.size == 1 && jvmSha(outputs.single()) == trustedHash) { "Racing JVMs must publish one verified library" }
    }

    /** Forces a real cross-process file-lock wait, interruption and successful retry. */
    private fun interrupted(work: Path, manifest: Map<*, *>, original: ByteArray) {
        val cache = privateDirectory(work.resolve("interrupted"))
        val lockRoot = entry(cache, manifest, original).parent
        if (JvmHarness.windows) probe(cache, listOf("load"))
        else {
            var directory = cache
            for (part in cache.relativize(lockRoot)) directory = privateDirectory(directory.resolve(part))
        }
        val orphan = privateDirectory(lockRoot.resolve(".extract-interrupted"))
        Files.writeString(orphan.resolve("partial"), "incomplete")
        val lockFile = lockRoot.resolve(jvmSha(original) + ".lock")
        FileChannel.open(lockFile, CREATE, WRITE).use { channel ->
            if (!JvmHarness.windows) mode(lockFile, "rw-------")
            channel.lock(0L, 1L, false).use { lock ->
                val process = ProcessBuilder(harness.tool("java"), "--enable-native-access=ALL-UNNAMED",
                    "-cp", harness.classpath, "acceptance.loader.LoaderInterrupted")
                    .redirectErrorStream(true)
                    .apply { environment()["XDG_CACHE_HOME"] = cache.toString() }.start()
                try {
                    process.inputStream.bufferedReader().use { reader ->
                        Executors.newSingleThreadExecutor().use { pool ->
                            try {
                                val handshake = pool.submit<String> { reader.readLine() }.get(45, TimeUnit.SECONDS)
                                require(handshake == "INTERRUPTED_BEFORE_NATIVE_LOAD") { "Unexpected lock handshake $handshake" }
                                lock.release()
                                process.outputStream.use { it.write("released\n".toByteArray()) }
                                val result = pool.submit<String> { reader.readText() }.get(120, TimeUnit.SECONDS)
                                require(process.waitFor(5, TimeUnit.SECONDS) && process.exitValue() == 0 &&
                                    "PRELOAD_RETRY_PASSED" in result) { "Interrupted extraction failed: $result" }
                            } finally {
                                if (process.isAlive) process.destroyForcibly()
                            }
                        }
                    }
                } finally {
                    if (process.isAlive) process.destroyForcibly()
                }
            }
        }
        require(Files.exists(orphan)) { "Loader removed another extraction owner's staging directory" }
    }

    /** Rejects a damaged notice before publication, then checks every sealed notice after a clean retry. */
    private fun checkDarwinNotices(work: Path, manifest: Map<*, *>, original: ByteArray) {
        val notices = entries(manifest).filter { it["role"] == "notice" }
        val resource = prefix + notices.last().getValue("path")
        val broken = work.resolve("notice-tamper.jar")
        rewrite(broken, mapOf(resource to "changed notice".toByteArray()))
        val cache = work.resolve("notice-cache")
        val target = entry(cache, manifest, original)
        probe(cache, listOf("failure", "RUNTIME_MISMATCH"), listOf(broken) + harness.dependencies)
        require(Files.notExists(target, NOFOLLOW_LINKS)) { "A damaged runtime was published" }
        probe(cache, listOf("load"))
        for (notice in notices) {
            val file = target.resolve(notice.getValue("path").toString())
            require(jvmSha(file) == notice.getValue("sha256"))
            require(Files.getPosixFilePermissions(file, NOFOLLOW_LINKS) == PosixFilePermissions.fromString("r--------"))
        }
    }

    /** Tests modified cached bytes and POSIX write-permission rejection. */
    private fun tamperCache(work: Path, cache: Path, library: Path, original: ByteArray, modified: ByteArray) {
        val args = listOf("failure", "RUNTIME_MISMATCH")
        if (JvmHarness.windows) {
            val bytes = Files.write(work.resolve("test-bytes"), modified)
            probe(cache, listOf("fixture-write", library.toString(), bytes.toString()))
            probe(cache, args)
            Files.write(bytes, original)
            probe(cache, listOf("fixture-write", library.toString(), bytes.toString()))
        } else {
            mode(library, "rw-------")
            Files.write(library, modified)
            mode(library, "r--------")
            probe(cache, args)
            mode(library, "rw-------")
            Files.write(library, original)
            mode(library, "r--r-----")
            probe(cache, args)
            mode(library, "r--------")
        }
    }

    /** Exercises checked module access and a denied native-access request. */
    private fun verifyNamedModule(work: Path, cache: Path) {
        val classes = work.resolve("loader-module")
        harness.run(listOf(harness.tool("javac"), "--release", "25", "-Xlint:all", "-Werror", "--module-path",
            harness.pathList(harness.jars), "-d", classes.toString(),
            harness.base.resolve("jpms/loader/module-info.java").toString(),
            harness.base.resolve("java/loader/LoaderProbe.java").toString()))
        val args = listOf("--module-path", harness.pathList(listOf(classes) + harness.jars), "-m", "korda.mxc.loader.probe/$main")
        val env = mapOf("XDG_CACHE_HOME" to cache.toString())
        harness.run(listOf(harness.tool("java"), "--enable-native-access=$module") + args + "load", env)
        harness.run(listOf(harness.tool("java")) + args + listOf("failure", "NATIVE_ACCESS_DENIED"), env)
    }

    /** Verifies loader refusal when its owned cache root cannot be written. */
    private fun readonly(work: Path) {
        val cache = privateDirectory(work.resolve("readonly"))
        val args = listOf("readonly", "IO_ERROR")
        if (JvmHarness.windows) {
            val output = harness.run(listOf("whoami", "/user", "/fo", "csv", "/nh")).stdout
            val sid = Regex("S-1-[\\d-]+").find(output)?.value ?: error("Unable to identify the test account SID")
            harness.run(listOf("icacls", cache.toString(), "/deny", "*$sid:(WD,AD)"))
            try {
                probe(cache, args)
            } finally {
                harness.run(listOf("icacls", cache.toString(), "/remove:d", "*$sid"))
            }
        } else {
            mode(cache, "r-x------")
            try {
                val effective = if (JvmHarness.linux) Files.readAllLines(Path.of("/proc/self/status"))
                    .first { it.startsWith("CapEff:") }.substringAfter(':').trim().toULong(16) else 0uL
                val dropWriteOverride = if (effective and 2u != 0uL) listOf("setpriv", "--bounding-set=-dac_override", "--") else emptyList()
                probe(cache, args, launcher = dropWriteOverride)
            } finally {
                mode(cache, "rwx------")
            }
        }
    }

    /** Checks real noexec mapping failure and differentiates unavailable host namespaces. */
    private fun verifyNoexec(work: Path, trustedHash: String, minimum: Long): Map<String, String> {
        val own = harness.run(listOf("id", "-u")).stdout.trim()
        val mounts = Path.of("/proc/self/mountinfo").readLines().map { line ->
            val cols = line.split(' ')
            val path = Path.of(Regex("\\\\([0-7]{3})").replace(cols[4]) { it.groupValues[1].toInt(8).toChar().toString() })
            path to ("noexec" in cols[5].split(','))
        }
        val configured = listOf("MXC_TEST_NOEXEC_ROOT", "XDG_RUNTIME_DIR", "TMPDIR")
            .mapNotNull { System.getenv(it)?.takeIf(String::isNotBlank)?.let(Path::of) }
        val defaults = listOf(Path.of("/dev/shm"), Path.of("/run/user", own), Path.of("/run/lock"))
        val candidates = (configured + defaults + mounts.filter { it.second }.map { it.first }).distinct()
        for (parent in candidates) {
            val current = mounts.filter { parent.startsWith(it.first) }.maxByOrNull { it.first.nameCount }
            if (current?.second != true) continue
            val cache = try {
                if (!trustedMount(parent, own, minimum)) continue
                Files.createTempDirectory(parent, "mxc-loader-",
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
            } catch (_: IOException) {
                continue
            }
            try {
                probe(cache, listOf("sticky", "RUNTIME_MISMATCH"))
                val view = Files.walk(cache).use { entries -> entries.filter { it.name == "libmxc_ffi.so" }.toList() }
                require(view.size == 1 && jvmSha(view.single()) == trustedHash)
                return mapOf("status" to "passed", "mount" to parent.toString())
            } finally {
                clean(cache)
            }
        }
        val namespace = Files.readSymbolicLink(Path.of("/proc/self/ns/mnt")).toString()
        val result = harness.run(listOf("unshare", "--user", "--map-root-user", "--mount", "--propagation", "private", "--",
            "/bin/sh", harness.base.resolve("shell/loader-noexec.sh").toString(), namespace, trustedHash,
            harness.tool("java"), "-ea", "--enable-native-access=ALL-UNNAMED", "-cp", harness.classpath,
            main, "sticky", "RUNTIME_MISMATCH"), mapOf("LC_ALL" to "C"), directory = work, requireExit = null)
        if (result.exit == 0 && "NOEXEC_MAPPING_PASSED" in result.stdout) return mapOf("status" to "passed", "mount" to "private tmpfs")
        val unavailable = (result.exit == 1 && "NOEXEC_MOUNT_READY" !in result.stdout &&
            Regex("^unshare: .*: (Operation not permitted|Permission denied)$", RegexOption.MULTILINE).containsMatchIn(result.stderr)) ||
            (result.exit == 77 && "BLOCKED noexec mount permission:" in result.stderr)
        require(unavailable && System.getenv("RUNNER_ENVIRONMENT") == "github-hosted") {
            "Could not verify the actual noexec loader refusal: ${result.diagnostic()}"
        }
        return mapOf("status" to "deferred", "reason" to result.stderr.trim())
    }

    /** Checks mount ownership and available space before extracting a candidate into it. */
    private fun trustedMount(parent: Path, own: String, minimum: Long): Boolean {
        if (!parent.isAbsolute || !Files.isDirectory(parent) || !Files.isWritable(parent) ||
            !Files.isExecutable(parent) || Files.getFileStore(parent).usableSpace < minimum) return false
        return generateSequence(parent) { it.parent }.all { part ->
            val mode = Files.getAttribute(part, "unix:mode", NOFOLLOW_LINKS) as Int
            val uid = Files.getAttribute(part, "unix:uid", NOFOLLOW_LINKS).toString()
            (mode and 0xf000) == 0x4000 && uid in setOf("0", own) &&
                (mode and 0x12 == 0 || uid == "0" && mode and 0x200 != 0)
        }
    }

    /** Creates a test-only native cohort for symbol, ABI version and ELF rejection cases. */
    private fun nativeFixture(work: Path, case: String, manifest: Map<*, *>, original: ByteArray) {
        val directory = work.resolve(case).createDirectory()
        val abi = JsonSlurper().parse(harness.base.resolve("../generator/abi/native-abi.json").normalize().toFile()) as Map<*, *>
        val entries = (abi["entries"] as List<*>).filterIsInstance<Map<*, *>>()
        val functions = entries.filter { it["kind"] == "function" && it["required_in_linux_runtime"] == true }.map { it["id"] as String }
        require("mxc_version" in functions)
        val omitted = if (case == "missing-symbol") functions.first { it != "mxc_version" } else ""
        val version = if (case == "wrong-native-version") "fixture-wrong-version" else manifest["nativeVersion"]
        val source = buildString {
            append("const char *mxc_version(void) { return \"$version\"; }\n")
            for (name in functions.filterNot { it in setOf("mxc_version", omitted) }) {
                require(name.matches(Regex("mxc_[a-z_0-9]+")))
                append("void $name(void) {}\n")
            }
            if (case == "test-export") append("void mxc_test_fake_sandbox_new(void) {}\n")
        }
        val c = directory.resolve("fixture.c")
        Files.writeString(c, source)
        val libraryPath = directory.resolve("libmxc_ffi.so")
        harness.run(listOf("cc", "-shared", "-fPIC", "-o", libraryPath.toString(), c.toString()))
        val library = libraryPath.readBytes()
        changeElf(library, case)
        val changed = changeDigest(manifest, jvmSha(library))
        val className = module.replace('.', '/') + "/internal/loading/RuntimeExpectations.class"
        val compiled = ZipFile(harness.candidate.toFile()).use { read(it, className) }
        val oldHash = jvmSha(original).toByteArray()
        val replacement = jvmSha(changed).toByteArray()
        val offsets = (0..compiled.size - oldHash.size).filter { start -> oldHash.indices.all { compiled[start + it] == oldHash[it] } }
        val offset = offsets.single()
        replacement.copyInto(compiled, offset)
        val output = directory.resolve("fixture-only.jar")
        rewrite(output, mapOf(prefix + "runtime.json" to changed, prefix + relative to library, className to compiled))
        probe(directory.resolve("cache"), nativeArguments(case), listOf(output) + harness.dependencies)
    }

    /** Alters only the selected ELF header field in the test copy. */
    private fun changeElf(library: ByteArray, case: String) {
        when (case) {
            "elf-class" -> library[4] = 1
            "elf-machine" -> {
                library[18] = 183.toByte()
                library[19] = 0
            }
        }
    }

    /** Selects the exact failure detail expected for the controlled native cohort. */
    private fun nativeArguments(case: String): List<String> = when (case) {
        "control" -> listOf("load")
        "missing-symbol" -> listOf("sticky", "RUNTIME_MISMATCH", "MXC runtime is missing a required ABI symbol: mxc_run_json")
        "test-export" -> listOf("sticky", "RUNTIME_MISMATCH", "MXC production runtime exposes a test-only ABI symbol: mxc_test_fake_sandbox_new")
        "wrong-native-version" -> listOf("sticky", "RUNTIME_MISMATCH", "MXC native version differs from the compiled cohort")
        "elf-class", "elf-machine" -> listOf("failure", "RUNTIME_MISMATCH", "Native library is not the expected little-endian ELF64 shared object")
        else -> error("Unknown loader fixture $case")
    }

    /** Uses existing verified cache files to prepare an inspected external bundle. */
    private fun copyRuntime(source: Path, target: Path) {
        Files.walk(source).use { paths ->
            paths.forEach { file ->
                val destination = target.resolve(source.relativize(file))
                if (file.isDirectory()) privateDirectory(destination)
                else {
                    Files.copy(file, destination)
                    if (!JvmHarness.windows) mode(destination, "r--------")
                }
            }
        }
    }

    /** Returns the required manifest for an opened ZIP entry. */
    private fun read(zip: ZipFile, entry: String): ByteArray =
        zip.getInputStream(requireNotNull(zip.getEntry(entry)) { "Missing packaged resource $entry" }).use { it.readBytes() }

    /** Reads the archived runtime manifest without changing the candidate. */
    private fun json(bytes: ByteArray): Map<*, *> = JsonSlurper().parse(bytes) as Map<*, *>

    /** Reads the runtime file inventory and normalizes its field types. */
    private fun entries(manifest: Map<*, *>): List<Map<String, Any?>> =
        (manifest["files"] as List<*>).map { item ->
            (item as Map<*, *>).entries.associate { (key, value) -> key as String to value }
        }

    /** Creates an altered manifest for an explicitly test-only candidate. */
    private fun changeDigest(manifest: Map<*, *>, digest: String): ByteArray {
        val changed = manifest.entries.associateTo(sortedMapOf()) { it.key.toString() to it.value }
        changed["files"] = entries(manifest).map { if (it["path"] == relative) it + ("sha256" to digest) else it }
        return (JsonOutput.toJson(changed) + "\n").toByteArray()
    }

    /** Resolves the loader cache location for the immutable manifest identity. */
    private fun entry(cache: Path, manifest: Map<*, *>, original: ByteArray): Path =
        cache.resolve("izuloom/korda-mxc/v1/${manifest["sdkVersion"]}/$runtime/${jvmSha(original)}")

    /** Creates an isolated cache directory with appropriate owner permissions. */
    private fun privateDirectory(path: Path): Path =
        if (JvmHarness.windows) Files.createDirectory(path)
        else Files.createDirectory(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))

    /** Sets owner permissions for a POSIX test fixture. */
    private fun mode(path: Path, permissions: String) = Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(permissions))

    /** Creates an isolated shadow JAR with only the supplied fixture resources. */
    private fun writeJar(output: Path, resources: Map<String, ByteArray>) {
        ZipOutputStream(Files.newOutputStream(output)).use { zip ->
            for ((path, bytes) in resources) {
                zip.putNextEntry(ZipEntry(path))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
    }

    /** Rewrites copies of candidate bytes for negative testing. The original artifact stays immutable. */
    private fun rewrite(output: Path, replacements: Map<String, ByteArray> = emptyMap(), removed: Set<String> = emptySet()) {
        ZipFile(harness.candidate.toFile()).use { source ->
            ZipOutputStream(Files.newOutputStream(output)).use { zip ->
                for (entry in source.entries().asSequence().filterNot { it.name in removed }) {
                    zip.putNextEntry(ZipEntry(entry.name))
                    val replacement = replacements[entry.name]
                    if (replacement == null) source.getInputStream(entry).use { it.copyTo(zip) }
                    else zip.write(replacement)
                    zip.closeEntry()
                }
            }
        }
    }
}
