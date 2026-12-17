package korda.ci

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Duration

private const val bootstrapName = "Check shared Gradle build logic"
private const val noRunner = "The job was not acquired by Runner of type hosted even after multiple attempts"
// Actions reports the matrix as abandoned even when its REST job conclusion is cancelled.
private val interruptedResults = setOf("abandoned", "cancelled", "failure")

/** Checks a single GitHub Actions attempt. Only GitHub metadata can account for a reader without a receipt. */
internal class HostedCapacity(
    val run: Long,
    val attempt: Long,
    val head: String,
    val jobs: List<Map<*, *>>,
    val annotations: (Long) -> List<Map<*, *>>,
) {
    /**
     * Matches the actual job roster to [module] and returns the cell keys and job IDs that never started.
     * [bootstrap] selects the E4 workflow. [finalCheck] also requires its independent verifier to have passed.
     * Rejects missing, duplicate or mismatched jobs, including any other failure beside an allocation error.
     */
    fun deferred(module: StageModule, bootstrap: Boolean, finalCheck: Boolean): Map<String, Long> {
        val prefix = (if (bootstrap) bootstrapName else "Headless library (${module.id})") + " / "
        val verifier = if (bootstrap) "Verify all 15 E4 results" else "Verify complete library matrix and signed readback"
        val required = if (bootstrap) listOf("Check conventions and seal the E4 fixture")
            else listOf("Freeze library matrix roster", "Stage once")
        val readers = consumerCellsFor(module).associateBy { cell ->
            if (bootstrap) {
                val host = when (cell.host) {
                    "linux-x64" -> "Linux X64"
                    "macos-arm64" -> "macOS ARM64"
                    "windows-x64" -> "Windows X64"
                    else -> error("Unknown E4 host ${cell.host}")
                }
                "E4 ${cell.task.substringAfterLast(':')} ($host)"
            } else "Consume (${cell.host} / ${cell.lane})"
        }
        val expected = (required + readers.keys + if (finalCheck) listOf(verifier) else emptyList()).toSet()
        val group = jobs.filter {
            (it["name"] as String).startsWith(prefix) && (finalCheck || it["name"] != prefix + verifier)
        }
        require(group.size == expected.size && group.map { (it["name"] as String).removePrefix(prefix) }.toSet() == expected) {
            "Missing, duplicated or unexpected jobs for $prefix"
        }
        val seen = mutableSetOf<Long>()
        val missing = linkedMapOf<String, Long>()
        for (job in group) {
            val name = job["name"] as String
            val id = requireNotNull(job["id"] as? Long)
            require(id > 0 && seen.add(id) && job["run_id"] == run && job["run_attempt"] == attempt &&
                job["head_sha"] == head && job["status"] == "completed") { "Unverified attempt for $name" }
            if (job["conclusion"] == "success") continue
            val cell = requireNotNull(readers[name.removePrefix(prefix)]) { "Required job did not succeed: $name" }
            val runner = if (bootstrap && cell.host == "linux-x64") "ubuntu-24.04" else cell.runner
            require(job["labels"] == listOf(runner) && job["conclusion"] in setOf("cancelled", "failure") &&
                job["runner_id"] == 0L && job["runner_name"] == "" && job["steps"] == emptyList<Any>()) {
                "Job failed or cannot prove zero execution: $name"
            }
            val evidence = annotations(id)
            val failure = evidence.filter { it["annotation_level"] != "notice" }.singleOrNull()
            require(failure?.get("annotation_level") == "failure" && failure["message"] == noRunner) {
                "No unambiguous hosted runner allocation failure for $name"
            }
            missing[cell.cellKey] = id
        }
        return missing
    }
}

/** Downloads all jobs for this attempt, never a previous run for the same commit. No retry or write API is used. */
internal fun currentCapacity(): HostedCapacity {
    val run = System.getenv("GITHUB_RUN_ID").toLong()
    val attempt = System.getenv("GITHUB_RUN_ATTEMPT").toLong()
    val head = requireNotNull(System.getenv("CI_HEAD_SHA"))
    val repo = requireNotNull(System.getenv("GITHUB_REPOSITORY"))
    val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()
    /** Fetches one read-only API response and fails closed on inaccessible or malformed evidence. */
    fun get(path: String): Any? {
        val request = HttpRequest.newBuilder(URI.create("https://api.github.com/repos/$repo/$path"))
            .timeout(Duration.ofSeconds(20)).header("Accept", "application/vnd.github+json")
            .header("Authorization", "Bearer " + requireNotNull(System.getenv("GH_TOKEN"))).build()
        val response = client.send(request, HttpResponse.BodyHandlers.ofByteArray())
        check(response.statusCode() == 200) { "Cannot verify GitHub job evidence (HTTP ${response.statusCode()})" }
        return parseStrictCiJson(response.body())
    }
    val jobs = mutableListOf<Map<*, *>>()
    var page = 1
    do {
        val data = get("actions/runs/$run/attempts/$attempt/jobs?per_page=100&page=${page++}") as Map<*, *>
        val batch = data["jobs"] as List<*>
        jobs.addAll(batch.map { it as Map<*, *> })
        val total = data["total_count"] as Long
        require(batch.isNotEmpty() && jobs.size <= total) { "Incomplete GitHub job listing" }
    } while (jobs.size < total)
    return HostedCapacity(run, attempt, head, jobs) { id ->
        val notes = get("check-runs/$id/annotations?per_page=100") as List<*>
        require(notes.size < 100) { "Cannot rule out further failures for job $id" }
        notes.map { it as Map<*, *> }
    }
}

/** Records unexecuted cells separately from successful tests and links each one to the original GitHub job. */
internal fun reportDeferred(deferred: Map<String, Long>) {
    if (deferred.isEmpty()) return
    val run = System.getenv("GITHUB_RUN_ID")
    val url = "https://github.com/${System.getenv("GITHUB_REPOSITORY")}/actions/runs/$run/job"
    val summary = deferred.entries.joinToString("\n", postfix = "\n") { (key, id) ->
        println("::warning::Deferred $key (GitHub did not allocate a hosted runner, job $id)")
        "- Deferred `$key` · [job $id]($url/$id) received no runner and executed no steps."
    }
    System.getenv("GITHUB_STEP_SUMMARY")?.let { Files.writeString(Path.of(it), summary, StandardOpenOption.APPEND) }
}

/** Keeps the usual receipt-only path independent of the GitHub API when all readers succeeded. */
internal fun deferredReaders(
    result: String,
    module: StageModule,
    bootstrap: Boolean,
    evidence: () -> HostedCapacity = ::currentCapacity,
): Map<String, Long> {
    if (result == "success") return emptyMap()
    require(result in interruptedResults) { "Missing reader matrix ($result)" }
    return evidence().deferred(module, bootstrap, finalCheck = false).also {
        require(it.isNotEmpty()) { "Reader failure without a confirmed capacity issue" }
    }
}

/**
 * Audits every selected reusable workflow that reported a failure or cancellation at the caller.
 * Every producer, readback and aggregate must succeed, even when another module has a deferred job.
 */
internal fun auditCapacity(
    flags: Map<String, String>,
    capacity: HostedCapacity,
    catalog: Map<String, CiCatalogEntry>,
): Map<String, Long> {
    val deferred = linkedMapOf<String, Long>()
    if (flags.getValue("--build") in interruptedResults) {
        val cells = capacity.deferred(stageModule(catalog.getValue("workspace")), true, finalCheck = true)
        require(cells.isNotEmpty()) { "No explanation for the failed shared build" }
        deferred.putAll(cells.mapKeys { "E4|${it.key}" })
    }
    if (flags.getValue("--libraries") in interruptedResults) {
        val ids = parseStrictCiJson(flags.getValue("--modules").toByteArray()) as List<*>
        val readers = ids.flatMap { id ->
            capacity.deferred(stageModule(catalog.getValue(id as String)), false, finalCheck = true).entries
        }
        require(readers.isNotEmpty()) { "No explanation for the failed library workflow" }
        for ((key, job) in readers) deferred[key] = job
    }
    require(deferred.isNotEmpty()) { "No confirmed hosted runner capacity issue" }
    return deferred
}
