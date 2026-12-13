package korda

import groovy.json.JsonOutput
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.io.path.*

/** Platform profiles in their canonical execution order. */
internal val linuxProfiles = listOf("bubblewrap", "lxc-unprivileged", "lxc-privileged")

/** Independently observed execution scope for this host. */
internal data class LinuxBackends(
    val profiles: List<String>,
    val deferred: Map<String, String>,
    val env: Map<String, String>,
    val hosted: Boolean,
)

/** Paths of a private test workload and its writable sandbox. */
internal data class LinuxFixture(val workload: Path, val sandbox: Path)

/** A subprocess exceeded the test's explicit deadline. */
internal class LinuxCommandTimeout(message: String) : IllegalStateException(message)

/** Native process output, kept separately to support timeout and failure assertions. */
internal data class LinuxResult(val status: Int, val stdout: String, val stderr: String) {
    /** Check the actual status before extracting evidence. */
    fun requireSuccess(label: String): LinuxResult {
        check(status == 0) { "$label exited $status\n${stdout.takeLast(3000)}\n${stderr.takeLast(6000)}" }
        return this
    }
}

/** Common primitives for platform-specific qualification tasks. */
internal object LinuxHost {
    private val lxcTools = listOf("lxc-start", "lxc-stop", "lxc-info", "lxc-create", "lxc-attach", "lxc-destroy", "lxc-ls")
    private val namespaceOperation = Regex(
        "RTM_NEWADDR|NETLINK_ROUTE|[gu]id_map|new[gu]idmap|\\b(unshare|clone_newuser|user namespace|clone child process)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val permissionError = Regex("operation not permitted|permission denied", RegexOption.IGNORE_CASE)

    /** Run a bounded command, with separate output streams and no shell interpolation. */
    fun run(
        command: List<String>, work: Path, env: Map<String, String> = System.getenv(),
        timeout: Duration = Duration.ofMinutes(3), log: Boolean = false,
    ): LinuxResult {
        work.createDirectories()
        val temporary = Files.createTempDirectory(work, "process-")
        try {
            val stdout = temporary.resolve("stdout")
            val stderr = temporary.resolve("stderr")
            val process = ProcessBuilder(command).directory(work.toFile())
                .redirectInput(ProcessBuilder.Redirect.from(Path.of(if (isWindows()) "NUL" else "/dev/null").toFile()))
                .redirectOutput(stdout.toFile()).redirectError(stderr.toFile())
                .apply { environment().clear(); environment().putAll(env) }
                .start()
            var complete = false
            try {
                complete = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)
                if (!complete) throw LinuxCommandTimeout(
                    "${command.first()} timed out after $timeout\n${readOutput(stderr).takeLast(4000)}",
                )
            } finally {
                if (!complete) {
                    process.descendants().forEach { it.destroyForcibly() }
                    process.destroyForcibly()
                    process.waitFor(10, TimeUnit.SECONDS)
                }
            }
            val result = LinuxResult(process.exitValue(), readOutput(stdout), readOutput(stderr))
            if (log || result.status != 0) {
                if (result.stdout.isNotEmpty()) print(result.stdout)
                if (result.stderr.isNotEmpty()) System.err.print(result.stderr)
            }
            return result
        } finally {
            linuxDeleteScratch(temporary)
        }
    }

    /** Decode command output without hiding a non-UTF-8 platform diagnostic. */
    private fun readOutput(path: Path): String = String(path.readBytes(), UTF_8)

    /** Whether executables need the Windows suffix. */
    fun isWindows(): Boolean = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)

    /** Test whether this is the original matching x86_64 Linux lane. */
    fun isLinuxX64(): Boolean = System.getProperty("os.name") == "Linux" &&
        System.getProperty("os.arch") in setOf("amd64", "x86_64")

    /** Apply an explicit local selection to this check's supported profiles. */
    fun requested(explicit: String?, supported: List<String>): List<String> {
        if (explicit == null) return supported
        val names = explicit.split(',').map(String::trim)
        require(names.distinct() == names && linuxProfiles.containsAll(names)) { "Unknown or duplicate linuxBackends selection" }
        return names.filter { it in supported }
    }

    /** Resolve an executable from the supplied environment. */
    fun executable(name: String, env: Map<String, String>): Path? = env["PATH"]
        ?.split(java.io.File.pathSeparator)?.asSequence()?.filter { it.isNotBlank() }
        ?.map { Path.of(it, name) }?.firstOrNull { it.isRegularFile() && it.isExecutable() }

    /** Verify host tools, probe available backends and scope any temporary LXC configuration. */
    fun <T> withBackends(work: Path, requested: List<String>, block: (LinuxBackends) -> T): T {
        require(isLinuxX64()) { "Linux integration requires native x86_64 Linux" }
        require(requested.distinct() == requested && linuxProfiles.containsAll(requested)) { "Unknown or duplicate Linux backend" }
        val env = System.getenv().toMutableMap()
        env["PATH"] = (env["PATH"].orEmpty().split(':') + listOf("/usr/sbin", "/sbin"))
            .filter(String::isNotEmpty).distinct().joinToString(":")
        val hosted = env["RUNNER_ENVIRONMENT"] == "github-hosted"
        val uid = run(listOf("id", "-u"), work, env).requireSuccess("uid probe").stdout.trim().toInt()
        check(run(listOf("getconf", "GNU_LIBC_VERSION"), work, env).requireSuccess("libc probe").stdout.startsWith("glibc ")) {
            "Linux integration requires glibc"
        }
        check(run(listOf("openssl", "version"), work, env).requireSuccess("OpenSSL probe").stdout.startsWith("OpenSSL 3.")) {
            "Linux integration requires OpenSSL 3"
        }
        val deferred = linkedMapOf<String, String>()
        for (profile in requested) {
            val tools = if (profile == "bubblewrap") listOf("bwrap") else lxcTools
            val missing = tools.filter { executable(it, env) == null }
            check(missing.isEmpty()) { "$profile is missing required executables: ${missing.joinToString()}" }
            val reason = when {
                profile == "lxc-privileged" && uid != 0 -> "Privileged LXC requires a provisioned root identity"
                profile == "lxc-unprivileged" && uid == 0 -> "Unprivileged LXC requires a mapped non-root identity"
                else -> null
            }
            if (reason != null) {
                check(hosted) { "$profile is blocked: $reason. Select an applicable backend for this host." }
                deferred[profile] = reason
            }
        }
        val close = if (hosted && "lxc-unprivileged" in requested && "lxc-unprivileged" !in deferred) {
            configureLxc(work, env, uid, deferred)
        } else AutoCloseable {}
        close.use {
            if (hosted && "bubblewrap" in requested) {
                probe(
                    listOf("bwrap", "--unshare-user", "--unshare-net", "--ro-bind", "/", "/", "--", "/usr/bin/true"),
                    work, env,
                )?.let { deferred["bubblewrap"] = it }
            }
            if (hosted && "lxc-unprivileged" in requested && "lxc-unprivileged" !in deferred) {
                try {
                    probeLxc(work, env)?.let { deferred["lxc-unprivileged"] = it }
                } catch (failure: LinuxCommandTimeout) {
                    System.err.println("LXC host probe timed out. The full selected test will execute: ${failure.message}")
                }
            }
            val active = requested.filterNot(deferred::containsKey)
            println("Linux backend selection: githubHosted=$hosted uid=$uid active=$active deferred=$deferred")
            return block(LinuxBackends(active, deferred, env.toMap(), hosted))
        }
    }

    /** Provisions the temporary no-network unprivileged LXC configuration used by hosted checks. */
    private fun configureLxc(
        work: Path, env: MutableMap<String, String>, uid: Int, deferred: MutableMap<String, String>,
    ): AutoCloseable {
        val config = Path.of(run(listOf("lxc-config", "lxc.default_config"), work, env)
            .requireSuccess("LXC default configuration locator").stdout.trim())
        if (config.exists()) {
            env.putIfAbsent("LXC_PATH", run(listOf("lxc-config", "lxc.lxcpath"), work, env)
                .requireSuccess("LXC storage locator").stdout.trim())
            return AutoCloseable {}
        }
        val username = run(listOf("id", "-un"), work, env).requireSuccess("LXC user lookup").stdout.trim()
        val user = subordinate(Path.of("/etc/subuid"), username, uid)
        val group = subordinate(Path.of("/etc/subgid"), username, uid)
        val perUser = Path.of(System.getProperty("user.home"), ".config/lxc/default.conf")
        if (user == null || group == null || config != perUser) {
            deferred["lxc-unprivileged"] = "No existing LXC per-user configuration or subordinate ID mapping for $username"
            return AutoCloseable {}
        }
        val directory = Files.createTempDirectory(Path.of("/var/tmp"), "korda-lxc-")
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx--x--x"))
        val content = "lxc.idmap = u 0 ${user.first} ${user.second}\nlxc.idmap = g 0 ${group.first} ${group.second}\n" +
            "lxc.net.0.type = empty\nlxc.init.cmd = /usr/bin/sleep infinity\n"
        try {
            config.parent.createDirectories()
            Files.writeString(config, content, CREATE_NEW)
        } catch (failure: Exception) {
            linuxDeleteScratch(directory)
            throw failure
        }
        env["LXC_PATH"] = directory.toString()
        env["MXC_TEST_LXC_ROOT_UID"] = user.first.toString()
        return AutoCloseable {
            if (config.isRegularFile() && config.readText() == content) config.deleteExisting()
            linuxDeleteScratch(directory)
        }
    }

    /** Select the largest delegated range up to one standard container map. */
    private fun subordinate(file: Path, user: String, uid: Int): Pair<Int, Int>? {
        if (!file.isRegularFile()) return null
        return file.readLines().mapNotNull {
            val fields = it.split(':')
            if (fields.size != 3 || fields[0] !in setOf(user, uid.toString())) return@mapNotNull null
            val base = fields[1].toIntOrNull() ?: return@mapNotNull null
            val count = fields[2].toIntOrNull() ?: return@mapNotNull null
            if (base >= 0 && count > 0) base to count.coerceAtMost(65536) else null
        }.maxByOrNull { it.second }
    }

    /** Probe a throw-away LXC container with the same no-network template as the engine. */
    private fun probeLxc(work: Path, env: Map<String, String>): String? {
        val storage = env.getValue("LXC_PATH")
        val name = "korda-mxc-probe-" + UUID.randomUUID().toString().replace("-", "")
        val args = listOf("-P", storage, "-n", name)
        val log = work.resolve("$name.log")
        try {
            val create = run(
                listOf("lxc-create") + args + listOf(
                    "-l", "DEBUG", "-o", log.toString(), "-t", "download", "--",
                    "-d", "debian", "-r", "bookworm", "-a", "amd64",
                ), work, env + ("LC_ALL" to "C"),
            )
            if (create.status != 0) return denial(create.stderr + create.stdout + if (log.exists()) log.readText() else "")
            val start = run(
                listOf("lxc-start") + args + listOf("-l", "DEBUG", "-o", log.toString(), "-s", "lxc.net.0.type=empty", "-d"),
                work, env + ("LC_ALL" to "C"),
            )
            if (start.status != 0) return denial(start.stderr + start.stdout + if (log.exists()) log.readText() else "")
            return probe(listOf("lxc-attach") + args + listOf("--", "/bin/true"), work, env)
        } finally {
            if (Path.of(storage, name).exists()) {
                run(listOf("lxc-destroy") + args + "-f", work, env).requireSuccess("Disposable LXC cleanup")
            }
            log.deleteIfExists()
        }
    }

    /** Return a concrete observed namespace denial; unrelated command failures stay unclassified. */
    private fun denial(text: String): String? = text.lineSequence().firstOrNull { line ->
        ("no permissions to create" in line.lowercase() && "new namespace" in line.lowercase()) ||
            (namespaceOperation.containsMatchIn(line) && permissionError.containsMatchIn(line))
    }?.trim()

    /** Probe a namespace operation independently of the binding under test. */
    private fun probe(command: List<String>, work: Path, env: Map<String, String>): String? {
        val result = try {
            run(command, work, env + ("LC_ALL" to "C"))
        } catch (failure: LinuxCommandTimeout) {
            System.err.println("Namespace host probe timed out. The full selected test will execute: ${failure.message}")
            return null
        }
        return if (result.status == 0) null else denial(result.stderr + result.stdout)
    }

    /** Copy the workload into a private per-invocation directory with matching subordinate UID ACLs. */
    fun <T> withFixture(profile: String, workload: Path, env: Map<String, String>, block: (LinuxFixture) -> T): T {
        val root = Files.createTempDirectory(Path.of("/var/tmp"), "korda-parity-")
        try {
            val tools = root.resolve("tools").createDirectory()
            val sandbox = root.resolve("sandbox").createDirectory()
            val child = workload.copyTo(tools.resolve("workload"))
            Files.setPosixFilePermissions(child, PosixFilePermissions.fromString("rwx------"))
            if (profile == "lxc-unprivileged") {
                val defaults = Path.of(System.getProperty("user.home"), ".config/lxc/default.conf")
                val mapped = Regex("(?m)^\\s*lxc\\.idmap\\s*=\\s*u\\s+0\\s+(\\d+)\\s+\\d+\\s*$")
                    .find(if (defaults.exists()) defaults.readText() else "")?.groupValues?.get(1)
                val uid = (env["MXC_TEST_LXC_ROOT_UID"] ?: mapped)?.toIntOrNull()
                require(uid != null && uid >= 0) { "Unprivileged LXC test fixtures require a subordinate root UID" }
                for (rules in listOf(
                    listOf("u:$uid:--x", root.toString()),
                    listOf("u:$uid:r-x", tools.toString(), child.toString()),
                    listOf("u:$uid:rwx,d:u:$uid:rwx", sandbox.toString()),
                )) run(listOf("setfacl", "-m") + rules, root, env).requireSuccess("LXC workload ACL")
            }
            return block(LinuxFixture(child, sandbox))
        } finally {
            linuxDeleteScratch(root)
        }
    }

    /** Give each process a separate runtime extraction cache and temporary directory. */
    fun isolated(work: Path, profile: String, inherited: Map<String, String>): Map<String, String> {
        work.createDirectories()
        if (!isWindows()) Files.setPosixFilePermissions(work, PosixFilePermissions.fromString("rwx------"))
        val cache = work.resolve("cache").createDirectories()
        val temporary = work.resolve("temporary").createDirectories()
        return inherited + mapOf(
            "XDG_CACHE_HOME" to cache.toString(), "TMPDIR" to temporary.toString(),
            "TMP" to temporary.toString(), "TEMP" to temporary.toString(), "MXC_TEST_BACKEND" to profile,
        )
    }
}

/** Remove owned scratch entries without following any symlink created by a workload. */
internal fun linuxDeleteScratch(root: Path) {
    if (root.notExists()) return
    Files.walk(root).use { entries ->
        entries.sorted(Comparator.reverseOrder()).forEach(Files::delete)
    }
}

/** Hash the received bytes without hex or line-ending conversions. */
internal fun linuxSha256(bytes: ByteArray): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

/** Hash a single test input. */
internal fun linuxSha256(path: Path): String = linuxSha256(path.readBytes())

/** Save an evidence document for consumption by the same candidate's gates. */
internal fun linuxReceipt(path: Path, values: Map<String, Any?>) {
    path.parent.createDirectories()
    val pending = Files.createTempFile(path.parent, ".evidence-", ".json")
    try {
        pending.writeText(JsonOutput.prettyPrint(JsonOutput.toJson(values)) + "\n")
        Files.move(pending, path, java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    } finally {
        pending.deleteIfExists()
    }
}

/** Invalidate stale results while holding exclusive ownership of this verification receipt. */
internal fun <T> linuxEvidence(directory: Path, block: (Path, Path) -> T): T {
    directory.createDirectories()
    FileChannel.open(directory.resolve("qualification.lock"), CREATE, WRITE).use { file ->
        checkNotNull(file.tryLock()) { "Another qualification already owns $directory" }.use {
            val receipt = directory.resolve("evidence.json")
            receipt.deleteIfExists()
            val work = Files.createTempDirectory(directory, "run-")
            try {
                return block(work, receipt)
            } catch (failure: Exception) {
                if (!receipt.isRegularFile()) linuxReceipt(receipt, mapOf(
                    "status" to "failed", "reason" to failure.toString(), "completeHostLane" to false, "lanes" to emptyMap<String, Any?>(),
                ))
                throw failure
            }
        }
    }
}
