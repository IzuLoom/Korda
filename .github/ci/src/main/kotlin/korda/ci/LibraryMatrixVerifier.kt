package korda.ci

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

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
fun buildExpectedRoster(plan: LibrarySelectionPlan): List<ExpectedCiCell> {
    val cells = mutableListOf<ExpectedCiCell>()
    for (module in plan.modules) {
        for (task in module.beforeStageTasks) {
            val lane = task.substringAfterLast(':')
            cells += ExpectedCiCell("${module.id}|linux-x64|beforeStage|$task", module.id, "linux-x64", "beforeStage", task)
        }
        cells += ExpectedCiCell("${module.id}|linux-x64|stageOnce|${module.stageTask}", module.id, "linux-x64", "stageOnce", module.stageTask)
    }
    for (consumer in plan.consumers) {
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
    val expectedMap = expectedCells.associateBy { it.cellKey }
    require(expectedMap.size == expectedCells.size) { "Duplicate cell in expected roster" }

    val findings = mutableListOf<String>()
    var failed = false
    var incomplete = false
    val seen = mutableSetOf<String>()

    for (receipt in receipts) {
        val expected = expectedMap[receipt.cellKey]
        if (expected == null) {
            failed = true
            findings += "UNEXPECTED_CELL:${receipt.cellKey}"
        }
        if (!seen.add(receipt.cellKey)) {
            failed = true
            findings += "DUPLICATE_CELL:${receipt.cellKey}"
        }
        if (receipt.commit != expectedCommit) {
            failed = true
            findings += "COMMIT_MISMATCH:${receipt.cellKey}:${receipt.commit}"
        }
        val expectedDigest = expectedCandidateDigests[receipt.moduleId]
        if (expectedDigest == null || receipt.candidateDigest != expectedDigest) {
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
    Files.createDirectories(path.parent)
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
