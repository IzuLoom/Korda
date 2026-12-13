package korda

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.HexFormat
import kotlin.io.path.*

/** Describes a Git index entry and whether its contents were excluded by sparse checkout. */
private data class TrackedInput(val path: String, val mode: String, val blob: String, val sparse: Boolean)
private val commitId = Regex("[a-f0-9]{40}")

/** Hashes the Git object header and content to derive the blob identifier for the supplied bytes. */
internal fun nativeGitBlob(bytes: ByteArray): String {
    val hash = MessageDigest.getInstance("SHA-1")
    hash.update("blob ${bytes.size}\u0000".toByteArray())
    return HexFormat.of().formatHex(hash.digest(bytes))
}

/** Lists the indexed ordinary source files and rejects entries omitted by sparse checkout. */
private fun trackedInputs(directory: Path): List<TrackedInput> {
    val sparse = nativeGit(directory, "ls-files", "-t", "-z").split('\u0000')
        .filter { it.startsWith("S ") }.map { it.substring(2) }.toSet()
    return nativeGit(directory, "ls-files", "--stage", "-z").split('\u0000').filter(String::isNotEmpty).map { row ->
        val identity = row.substringBefore('\t').split(' ')
        val name = row.substringAfter('\t')
        require(identity.size == 3 && identity[2] == "0" && identity[1].matches(commitId))
        require(!Path.of(name).isAbsolute && Path.of(name).none { it.toString() in setOf(".", "..", ".git") })
        TrackedInput(name, identity[0], identity[1], name in sparse)
    }
}

/** Verifies the pinned checkout and indexed file bytes, returning a digest of the materialized source. */
private fun verifyTree(directory: Path, expectedCommit: String): NativeJson {
    require(directory.isDirectory() && expectedCommit.matches(commitId))
    val gitRoot = Path.of(nativeGit(directory, "rev-parse", "--show-toplevel").trim())
    require(gitRoot.toRealPath() == directory.toRealPath()) { "Expected a standalone pinned native checkout: $directory" }
    val actualCommit = nativeGit(directory, "rev-parse", "HEAD").trim()
    require(actualCommit == expectedCommit) { "Native source expected $expectedCommit but found $actualCommit" }
    require(nativeGit(directory, "diff-index", "--cached", "--raw", "HEAD", "--").isEmpty()) {
        "Native source index differs from the pinned commit"
    }
    require(nativeGit(directory, "status", "--porcelain", "--untracked-files=no").isEmpty()) {
        "Tracked native source files are modified"
    }
    val materialized = trackedInputs(directory).mapNotNull { entry ->
        val file = directory.resolve(entry.path)
        if (!file.exists(LinkOption.NOFOLLOW_LINKS) && entry.sparse) return@mapNotNull null
        val content = when (entry.mode) {
            "120000" -> {
                require(file.isSymbolicLink()) { "Stored native source symlink changed type: ${entry.path}" }
                Files.readSymbolicLink(file).nativeSlashes().toByteArray(Charsets.UTF_8)
            }
            "100644", "100755" -> {
                require(file.isRegularFile(LinkOption.NOFOLLOW_LINKS)) { "Missing or altered native source: ${entry.path}" }
                if (NativeRuntime.host() != NativeRuntime.WINDOWS) {
                    require(Files.isExecutable(file) == (entry.mode == "100755")) {
                        "Native source changed executable mode: ${entry.path}"
                    }
                }
                file.readBytes()
            }
            else -> error("Unexpected Git mode ${entry.mode} in native source")
        }
        require(nativeGitBlob(content) == entry.blob) { "Tracked native source bytes changed: ${entry.path}" }
        listOf(entry.path, entry.mode, entry.blob)
    }
    return mapOf("upstreamCommit" to actualCommit, "sourceTree" to nativeGit(directory, "rev-parse", "HEAD^{tree}").trim(),
        "materializedFiles" to materialized.size,
        "materializedSha256" to nativeDigest(nativeJson(materialized).toByteArray(Charsets.UTF_8)))
}

/** Confirms the upstream revision, Cargo lockfile blob and workspace version before native compilation. */
internal fun NativeSettings.checkSource(directory: Path = source): NativeJson {
    val identity = verifyTree(directory, pins.upstreamCommit)
    val cargoSettings = listOf(".cargo", "src/.cargo", "src/ffi/.cargo", "src/ffi/mxc_ffi/.cargo")
        .flatMap { parent -> listOf("$parent/config", "$parent/config.toml") }
    val materializedConfig = cargoSettings.filter { directory.resolve(it).exists(LinkOption.NOFOLLOW_LINKS) }
    val storedConfig = nativeGit(directory, "ls-files", "--", *cargoSettings.toTypedArray()).lineSequence().toSet()
    require(materializedConfig.all { it in storedConfig }) { "Untracked Cargo settings in pinned native source" }
    val lock = directory.resolve("src/Cargo.lock")
    require(nativeGitBlob(lock.readBytes()) == pins.lockBlob) { "Cargo.lock differs from the pinned Git blob" }
    require("version = \"${pins.nativeVersion}\"" in directory.resolve("src/Cargo.toml").readText()) {
        "Upstream workspace version differs from the lock"
    }
    return identity + ("cargoLockSha256" to nativeDigest(lock))
}

/** Fetch into an isolated staging directory and publish only a verified checkout. */
internal fun NativeSettings.prepareSource() {
    if (source.exists()) {
        checkSource()
        return
    }
    require(!offline) { "Offline build is missing the pinned MXC checkout at $source" }
    require(pins.upstreamRepository.startsWith("https://")) { "Native source URL must use HTTPS" }
    source.parent.createDirectories()
    var failed: Exception? = null
    repeat(3) { attempt ->
        val temporary = Files.createTempDirectory(source.parent, "mxc-")
        try {
            nativeGit(temporary, "init", "--quiet")
            nativeGit(temporary, "config", "core.autocrlf", "false")
            nativeGit(temporary, "remote", "add", "origin", pins.upstreamRepository)
            nativeGit(temporary, "fetch", "--depth=1", "origin", pins.upstreamCommit)
            nativeGit(temporary, "checkout", "--detach", pins.upstreamCommit)
            checkSource(temporary)
            Files.move(temporary, source)
            return
        } catch (error: java.nio.file.FileAlreadyExistsException) {
            checkSource()
            return
        } catch (error: IllegalStateException) {
            failed = error
            if (attempt < 2) Thread.sleep((attempt + 1) * 1000L)
        } finally {
            nativeDeleteTree(temporary)
        }
    }
    throw IllegalStateException("Could not fetch the pinned MXC source", failed)
}

/** Clone only tracked materialized inputs without using the network or sharing Git objects. */
internal fun NativeSettings.snapshotSource(destination: Path) {
    val expected = checkSource()
    destination.createDirectory()
    nativeGit(destination, "init", "--quiet")
    nativeGit(destination, "config", "core.autocrlf", "false")
    val original = Path.of(nativeGit(source, "rev-parse", "--absolute-git-dir").trim())
    val common = source.resolve(nativeGit(source, "rev-parse", "--git-common-dir").trim()).normalize()
    val git = destination.resolve(".git")
    require(!common.resolve("objects/info/alternates").exists()) { "MXC checkout must contain its own pinned Git objects" }
    nativeCopyTree(common.resolve("objects"), git.resolve("objects"))
    Files.copy(original.resolve("index"), git.resolve("index"))
    if (common.resolve("shallow").isRegularFile()) Files.copy(common.resolve("shallow"), git.resolve("shallow"))
    val pattern = listOf(original, common).map { it.resolve("info/sparse-checkout") }.firstOrNull { it.isRegularFile() }
    if (pattern != null) {
        Files.copy(pattern, git.resolve("info/sparse-checkout"))
        nativeGit(destination, "config", "core.sparseCheckout", "true")
        val cone = nativeRun(listOf("git", "config", "--get", "core.sparseCheckoutCone"), source, check = false)
        nativeGit(destination, "config", "core.sparseCheckoutCone", if (cone.stdout.trim() == "true") "true" else "false")
    }
    for (entry in trackedInputs(source)) {
        val path = source.resolve(entry.path)
        if (entry.sparse && !path.exists(LinkOption.NOFOLLOW_LINKS)) continue
        val copy = destination.resolve(entry.path)
        copy.parent.createDirectories()
        Files.copy(path, copy, StandardCopyOption.COPY_ATTRIBUTES, LinkOption.NOFOLLOW_LINKS)
    }
    git.resolve("HEAD").writeText(pins.upstreamCommit + "\n")
    check(checkSource(destination) == expected && checkSource() == expected) {
        "Fresh MXC snapshot changed a pinned source input"
    }
}

/** Reads a validated reproducibility timestamp from the build environment or current commit. */
internal fun NativeSettings.sourceEpoch(): Long {
    val epoch = System.getenv("SOURCE_DATE_EPOCH") ?: nativeGit(root, "show", "-s", "--format=%ct", "HEAD").trim()
    return epoch.toLongOrNull()?.takeIf { it >= 0 } ?: error("SOURCE_DATE_EPOCH must be a nonnegative integer")
}
