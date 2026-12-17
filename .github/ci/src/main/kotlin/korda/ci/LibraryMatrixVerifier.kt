package korda.ci

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

private val digestPattern = Regex("[0-9a-f]{64}")

/**
 * Requires one post-cleanup marker for each executed E4 [fixture] reader and none for [deferred] cells.
 * The producer's [digest] binds the source commit. Separate artifact directories under [root]
 * keep a repeated task on a second runner visible instead of overwriting another marker.
 */
internal fun verifyBootstrapReceipts(fixture: CiCatalogEntry, root: Path, digest: String, deferred: Set<String> = emptySet()) {
    require(digestPattern.matches(digest)) { "Missing or malformed E4 producer digest" }
    val cells = consumerCellsFor(stageModule(fixture))
    val markers = cells.associate { cell ->
        val task = cell.task.substringAfterLast(':')
        cell.cellKey to root.resolve("bootstrap-receipt.${cell.host}.$task").resolve("$task.verified")
    }
    require(cells.size == 15 && markers.size == 15 && markers.values.toSet().size == 15) {
        "Expected three hosts and five distinct E4 tasks"
    }
    require(markers.keys.containsAll(deferred)) { "Unknown deferred E4 reader" }
    val expected = (markers - deferred).values.toSet()
    val found = Files.walk(root).use { paths ->
        paths.filter { !Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS) }.toList().toSet()
    }
    require(found == expected) { "Missing E4 receipts ${expected - found}, unexpected receipts ${found - expected}" }
    for (marker in expected) {
        require(Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS) && Files.readString(marker) == digest) {
            "Invalid E4 candidate digest in $marker"
        }
    }
    println("Verified ${expected.size} E4 receipts for $digest, ${deferred.size} deferred")
}

/** One frozen expected cell generated before any stage or consumer worker launches. */
data class ExpectedCiCell(
    val cellKey: String,
    val moduleId: String,
    val host: String,
    val lane: String,
    val task: String,
)

/** One worker receipt uploaded by a stage or consumer job. */
data class CiCellReceipt(
    val cellKey: String,
    val moduleId: String,
    val commit: String,
    val candidateDigest: String,
    val status: String,
    val cleanupStatus: String,
)

/** Closed-set verification verdict for the parallel CI matrix (E7). */
enum class CiVerdict { PASS, FAIL, INCOMPLETE }

/** Result returned by [verifyCiMatrix]. */
data class CiMatrixResult(
    val verdict: CiVerdict,
    val expectedCount: Int,
    val seenCount: Int,
    val findings: List<String>,
)

/**
 * Enumerates the complete expected cell roster (beforeStage + stageOnce + every consumer cell)
 * directly from the frozen [plan] before any worker executes.
 */
fun buildExpectedRoster(plan: LibrarySelectionPlan): List<ExpectedCiCell> =
    buildExpectedRoster(plan.modules, plan.consumers)

/** Expands the selected [modules] and [consumers] into the receipt keys for their workflow. */
fun buildExpectedRoster(modules: List<StageModule>, consumers: List<ConsumerCell>): List<ExpectedCiCell> {
    val cells = mutableListOf<ExpectedCiCell>()
    for (module in modules) {
        for (task in module.beforeStageTasks) {
            cells += ExpectedCiCell("${module.id}|linux-x64|beforeStage|$task", module.id, "linux-x64", "beforeStage", task)
        }
        cells += ExpectedCiCell("${module.id}|linux-x64|stageOnce|${module.stageTask}", module.id, "linux-x64", "stageOnce", module.stageTask)
    }
    for (consumer in consumers) {
        cells += ExpectedCiCell(consumer.cellKey, consumer.id, consumer.host, consumer.lane, consumer.task)
    }
    return cells.sortedBy { it.cellKey }
}

/**
 * Verifies exact equality of [expectedCells] and [receipts] across [expectedCommit] and per-module
 * [expectedCandidateDigests]. Rejects missing, skipped, cancelled, duplicate, unexpected, wrong-commit,
 * wrong-digest, failed-assertion, or dirty-cleanup receipts (E7).
 */
fun verifyCiMatrix(
    expectedCells: List<ExpectedCiCell>,
    receipts: List<CiCellReceipt>,
    expectedCommit: String,
    expectedCandidateDigests: Map<String, String>,
): CiMatrixResult {
    require(expectedCells.isNotEmpty()) { "Expected cell roster must not be empty" }
    require(Regex("[0-9a-f]{40}").matches(expectedCommit)) { "Invalid frozen commit" }
    require(expectedCells.all { it.cellKey == "${it.moduleId}|${it.host}|${it.lane}|${it.task}" }) {
        "Expected cell key disagrees with the scheduled module, host, lane or task"
    }
    val expectedMap = expectedCells.associateBy { it.cellKey }
    require(expectedMap.size == expectedCells.size) { "Duplicate cell in expected roster" }

    val findings = mutableListOf<String>()
    var failed = false
    var incomplete = false
    val seen = mutableSetOf<String>()
    val expectedModules = expectedCells.map { it.moduleId }.toSet()
    for (unexpected in (expectedCandidateDigests.keys - expectedModules).sorted()) {
        failed = true
        findings += "UNEXPECTED_CANDIDATE:$unexpected"
    }

    for (receipt in receipts) {
        val expected = expectedMap[receipt.cellKey]
        if (expected == null) {
            failed = true
            findings += "UNEXPECTED_CELL:${receipt.cellKey}"
        } else if (receipt.moduleId != expected.moduleId) {
            failed = true
            findings += "MODULE_MISMATCH:${receipt.cellKey}:${receipt.moduleId}"
        }
        if (!seen.add(receipt.cellKey)) {
            failed = true
            findings += "DUPLICATE_CELL:${receipt.cellKey}"
        }
        if (receipt.commit != expectedCommit) {
            failed = true
            findings += "COMMIT_MISMATCH:${receipt.cellKey}:${receipt.commit}"
        }
        val expectedDigest = expected?.let { expectedCandidateDigests[it.moduleId] }
        if (expectedDigest == null || !digestPattern.matches(expectedDigest) || receipt.candidateDigest != expectedDigest) {
            failed = true
            findings += "CANDIDATE_DIGEST_MISMATCH:${receipt.cellKey}"
        }
        when (receipt.status) {
            "PASS" -> Unit
            "SKIPPED", "CANCELLED", "UNKNOWN", "INCOMPLETE" -> {
                incomplete = true
                findings += "INCOMPLETE_STATUS:${receipt.cellKey}:${receipt.status}"
            }
            else -> {
                failed = true
                findings += "FAILED_STATUS:${receipt.cellKey}:${receipt.status}"
            }
        }
        when (receipt.cleanupStatus) {
            "CLEAN" -> Unit
            "FAILED" -> {
                failed = true
                findings += "CLEANUP_FAILED:${receipt.cellKey}"
            }
            else -> {
                incomplete = true
                findings += "CLEANUP_UNKNOWN:${receipt.cellKey}:${receipt.cleanupStatus}"
            }
        }
    }

    for (missing in (expectedMap.keys - seen).sorted()) {
        incomplete = true
        findings += "MISSING_CELL:$missing"
    }

    val verdict = when {
        failed -> CiVerdict.FAIL
        incomplete -> CiVerdict.INCOMPLETE
        else -> CiVerdict.PASS
    }
    return CiMatrixResult(verdict, expectedMap.size, seen.size, findings.sorted())
}

/**
 * Binds an independently downloaded [directory] to the staged [digest], [commit] and [releaseId].
 * Rejects stale, disposable or relabelled candidates before any readback can be signed.
 * The sealed Gradle readers additionally verify every payload before and after consumption.
 */
fun verifyCandidateIdentity(directory: Path, releaseId: String, commit: String, digest: String) {
    val marker = directory.resolve("commit.json")
    val manifest = directory.resolve("manifest.json")
    require(Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS) && Files.isRegularFile(manifest, LinkOption.NOFOLLOW_LINKS)) {
        "Missing candidate identity for $releaseId"
    }
    val metadata = parseStrictCiJson(Files.readAllBytes(marker)) as Map<*, *>
    val bytes = Files.readAllBytes(manifest)
    val actualDigest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
    require(actualDigest == digest && metadata["candidateDigest"] == digest) { "Manifest digest mismatch for $releaseId" }
    val content = parseStrictCiJson(bytes) as Map<*, *>
    require(metadata["schemaVersion"] == 1L && metadata["official"] == true) { "Unsealed candidate for $releaseId" }
    require(metadata["commit"] == commit && content["commit"] == commit) { "Wrong candidate commit for $releaseId" }
    require(metadata["releaseId"] == releaseId && content["releaseId"] == releaseId) { "Wrong release for $releaseId" }
}

/** Parses a receipt JSON file uploaded by a stage or consumer job. */
fun readReceiptFile(path: Path): CiCellReceipt {
    val obj = parseStrictCiJson(Files.readAllBytes(path)) as Map<*, *>
    return CiCellReceipt(
        cellKey = obj["cellKey"] as String,
        moduleId = obj["moduleId"] as String,
        commit = obj["commit"] as String,
        candidateDigest = obj["candidateDigest"] as String,
        status = obj["status"] as String,
        cleanupStatus = obj["cleanupStatus"] as String,
    )
}

/** Serializes the frozen expected cell roster to compact UTF-8 JSON. */
fun writeExpectedRoster(path: Path, commit: String, cells: List<ExpectedCiCell>) {
    Files.createDirectories(path.toAbsolutePath().parent)
    val payload = linkedMapOf<String, Any?>(
        "schemaVersion" to 1,
        "commit" to commit,
        "cells" to cells.map {
            linkedMapOf<String, Any?>(
                "cellKey" to it.cellKey,
                "moduleId" to it.moduleId,
                "host" to it.host,
                "lane" to it.lane,
                "task" to it.task,
            )
        },
    )
    Files.writeString(path, encodeCiJson(payload) + "\n", StandardCharsets.UTF_8)
}
