package korda

import groovy.json.JsonSlurper
import org.gradle.api.Project
import java.nio.file.Path
import kotlin.io.path.appendText
import kotlin.io.path.readText

private val stableRelease = Regex("(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)")
internal val releaseSha = Regex("[0-9a-f]{40}")
internal val releaseDigest = Regex("[0-9a-f]{64}")
private val releaseCredentials = setOf("CENTRAL_USERNAME", "CENTRAL_PASSWORD", "MAVEN_GPG_KEY", "MAVEN_GPG_PASSPHRASE")

/** Resolve a stable product version while keeping MXC's audited 0.1.0 bootstrap immutable. */
internal fun stableReleaseVersion(version: String, product: String = "mxc"): String {
    require(stableRelease.matches(version) && (version != "0.1.0" || product == "signalr")) {
        "Expected a new stable release version for $product"
    }
    return version
}

/** Load an object from a JSON document. */
internal fun releaseJson(input: String): Map<*, *> =
    JsonSlurper().parseText(input) as? Map<*, *> ?: error("Expected a JSON object")

/** Run a release tool with any input delivered on stdin. */
internal fun releaseCommand(
    dir: Path,
    args: List<String>,
    input: ByteArray = byteArrayOf(),
    safeFailure: String? = null
): String {
    val command = ProcessBuilder(args).directory(dir.toFile())
    releaseCredentials.forEach {
        command.environment().remove(it)
    }
    if (safeFailure == null) command.redirectError(ProcessBuilder.Redirect.INHERIT)
    else command.redirectError(ProcessBuilder.Redirect.DISCARD)
    val process = command.start()
    process.outputStream.use { it.write(input) }
    val output = process.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
    check(process.waitFor() == 0) { safeFailure ?: "${args.first()} failed (${args.getOrNull(1).orEmpty()})" }
    return output.trim()
}

/** Retries only Git requests that read remote release refs or their pinned objects. */
internal fun releaseGitDownload(dir: Path, vararg arguments: String): String {
    val action = arguments.first()
    require(action == "ls-remote" || action == "fetch")
    val environment = System.getenv().filterKeys { key -> releaseCredentials.none { it.equals(key, ignoreCase = true) } }
        .toMutableMap().apply { putNativeEnv("LC_ALL", "C") }
    return retryDownload("release Git $action") {
        val result = nativeRun(listOf("git", *arguments), dir, environment, check = false)
        result.requireDownloadSuccess("Git $action")
        result.stdout.trim()
    }
}

/** Read the exact Git revision of a local checkout. */
internal fun releaseHead(directory: Path): String =
    releaseCommand(directory, listOf("git", "rev-parse", "--verify", "HEAD")).also {
        require(releaseSha.matches(it)) { "Expected an immutable checkout" }
    }

/** Write numeric or validated GitHub step outputs. */
internal fun releaseOutput(vararg pairs: Pair<String, String>) {
    require(pairs.all { (key, value) ->
        key.matches(Regex("[a-z_]+")) && value.matches(Regex("[0-9A-Za-z./_-]+"))
    }) { "Unsafe workflow output" }
    System.getenv("GITHUB_OUTPUT")?.let { path ->
        Path.of(path).appendText(pairs.joinToString(separator = "\n", postfix = "\n") { "${it.first}=${it.second}" })
    }
}

/** Identifies a release by its product, version, source revision and annotated tag object. */
internal data class ReleaseTag(val product: String, val version: String, val commit: String, val oid: String) {
    /** Formats the product-specific Git tag name. */
    val name: String get() = "$product/v$version"
}

/** Validate the triggering main revision and the live annotation, optionally creating it via a manual dispatch. */
internal fun validateLiveReleaseTag(project: Project, create: Boolean = false): ReleaseTag {
    val directory = project.rootProject.projectDir.toPath()
    val module = project.name
    val environment = System.getenv()
    val trigger = environment.getValue("GITHUB_SHA")
    require(environment["GITHUB_REF"] == "refs/heads/main" && releaseSha.matches(trigger)
        && releaseHead(directory) == trigger) { "Release controls must run on the triggering main revision" }
    val event = releaseJson(Path.of(environment.getValue("GITHUB_EVENT_PATH")).readText())
    val kind = environment.getValue("GITHUB_EVENT_NAME")
    require(kind == "workflow_dispatch" || kind == "repository_dispatch") { "Expected a release event" }
    val manual = kind == "workflow_dispatch"
    if (module == "signalr") {
        require(manual && environment["GITHUB_REPOSITORY"] == "IzuLoom/Korda") {
            "SignalR releases require a manual dispatch on IzuLoom/Korda"
        }
    }
    val push = (event["client_payload"] as? Map<*, *>)?.get("push") as? Map<*, *>
    val inputs = event["inputs"] as? Map<*, *>
    val requestedVersion = if (manual) {
        require(event["ref"] in setOf("main", "refs/heads/main") && inputs?.get("product") == module) {
            "Dispatch the registered product from main"
        }
        inputs?.get("version") as? String ?: error("Missing release version")
    } else {
        require(event["action"] == "product-tag-pushed" && push?.get("created") == true && push["deleted"] == false
            && push["forced"] == false && push["before"] == "0".repeat(40)) { "Expected a newly created product tag" }
        val ref = push["ref"] as? String ?: error("Missing triggering tag")
        require(ref.startsWith("refs/tags/$module/v")) { "Tag must select the registered product" }
        ref.removePrefix("refs/tags/$module/v")
    }
    val version = stableReleaseVersion(requestedVersion, module)
    val tag = "$module/v$version"
    val ref = "refs/tags/$tag"
    val peeledRef = "$ref^{}"
    /** Runs Git in the release checkout to inspect or prepare the authenticated tag. */
    fun git(vararg args: String): String = releaseCommand(directory, listOf("git", *args))
    /** Reads and validates the remote identity of the annotated tag and its peeled commit. */
    fun remoteTag(): Map<String, String> = releaseGitDownload(directory, "ls-remote", "origin", ref, peeledRef)
        .lineSequence().filter(String::isNotBlank).associate { line ->
            val (oid, name) = line.split('\t', limit = 2)
            require(releaseSha.matches(oid) && name in setOf(ref, peeledRef)) { "Invalid remote tag record" }
            name to oid
        }
    var live = remoteTag()
    val commit = if (manual) trigger else live[peeledRef] ?: error("Expected an annotated release tag")
    releaseGitDownload(directory, "fetch", "--quiet", "--no-tags", "origin", "refs/heads/main")
    git("merge-base", "--is-ancestor", commit, "FETCH_HEAD")
    git("merge-base", "--is-ancestor", commit, trigger)
    git("cat-file", "-e", "$commit:modules/$module/build.gradle.kts")
    if (live.isEmpty() && manual && create) {
        git(
            "-c", "user.name=github-actions[bot]", "-c",
            "user.email=41898282+github-actions[bot]@users.noreply.github.com",
            "tag", "--no-sign", "-a", "-m", "Release $tag", tag, commit
        )
        val pushed = runCatching { git("push", "origin", "$ref:$ref") }
        live = remoteTag()
        if (live.isEmpty()) pushed.getOrThrow()
    }
    val oid = live[ref] ?: error("Expected an annotated release tag")
    require(live[peeledRef] == commit) { "The annotated tag differs from the selected source commit" }
    if (!manual) {
        require(push?.get("tag_oid") == oid && push["sha"] in setOf(oid, commit) && push["after"] in setOf(oid, commit)) {
            "The live tag differs from the forwarded push"
        }
    }
    environment["RELEASE_TAG_OID"]?.takeIf(String::isNotEmpty)?.let {
        require(it == oid) { "The release annotation changed after verification" }
    }
    environment["RELEASE_SOURCE_SHA"]?.takeIf(String::isNotEmpty)?.let {
        require(it == commit) { "The selected release commit changed after verification" }
    }
    releaseGitDownload(directory, "fetch", "--quiet", "--no-tags", "origin", ref)
    require(git("cat-file", "tag", oid).replace("\r\n", "\n").startsWith("object $commit\ntype commit\ntag $tag\n")) {
        "The annotation must point directly at the release commit and name the exact product tag"
    }
    return ReleaseTag(module, version, commit, oid)
}

/** Publish the immutable tag identity to dependent workflow jobs. */
internal fun ReleaseTag.writeOutputs() {
    releaseOutput("product" to product, "version" to version, "tag" to name, "tag_oid" to oid, "commit" to commit)
}
