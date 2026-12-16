package korda.ci

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * CLI entry point invoked strictly via OS argv (never via shell evaluation) by `.github/ci/title.mjs`
 * and `.github/workflows/libraries.yml`.
 */
fun main(args: Array<String>) {
    require(args.isNotEmpty()) { "Expected subcommand: --select, --freeze-roster, or --verify-matrix" }
    when (args[0]) {
        "--select" -> runSelect(parseFlags(args.drop(1)))
        "--freeze-roster" -> runFreezeRoster(parseFlags(args.drop(1)))
        "--verify-matrix" -> runVerifyMatrix(parseFlags(args.drop(1)))
        else -> throw IllegalArgumentException("Unknown subcommand '${args[0]}'")
    }
}

private fun parseFlags(args: List<String>): Map<String, String> {
    val map = linkedMapOf<String, String>()
    var i = 0
    while (i < args.size) {
        val flag = args[i]
        require(flag.startsWith("--") && i + 1 < args.size) { "Expected --flag value pair at '$flag'" }
        require(flag !in map) { "Duplicate CLI flag '$flag'" }
        map[flag] = args[i + 1]
        i += 2
    }
    return map
}

private fun runSelect(flags: Map<String, String>) {
    val repo = Path.of(requireNotNull(flags["--repo"]) { "Missing --repo" })
    val title = requireNotNull(flags["--title"]) { "Missing --title" }
    val event = requireNotNull(flags["--event"]) { "Missing --event" }
    val base = flags["--base"]?.takeIf { it.isNotEmpty() }
    val head = requireNotNull(flags["--head"]) { "Missing --head" }

    val plan = evaluateGitRepositorySelection(repo, title, event, base, head)
    val payload = linkedMapOf<String, Any?>(
        "active" to plan.active,
        "eventKind" to plan.eventKind,
        "legacyTokens" to plan.legacyTokens,
        "legacyTitle" to plan.legacyTitle,
        "summary" to plan.summary,
        "selectedLibraries" to plan.selectedLibraries,
        "retiredLibraries" to plan.retiredLibraries,
        "requiredLibraries" to plan.requiredLibraries,
        "modules" to plan.modules.map { m ->
            linkedMapOf<String, Any?>(
                "id" to m.id,
                "profile" to m.profile,
                "release" to m.release,
                "beforeStageTasks" to m.beforeStageTasks,
                "stageTask" to m.stageTask,
            )
        },
        "consumers" to plan.consumers.map { c ->
            linkedMapOf<String, Any?>(
                "id" to c.id,
                "host" to c.host,
                "runner" to c.runner,
                "lane" to c.lane,
                "task" to c.task,
                "profile" to c.profile,
                "release" to c.release,
                "cellKey" to c.cellKey,
            )
        },
    )
    println(encodeCiJson(payload))
}

private fun runFreezeRoster(flags: Map<String, String>) {
    val planPath = Path.of(requireNotNull(flags["--plan"]) { "Missing --plan" })
    val commit = requireNotNull(flags["--commit"]) { "Missing --commit" }
    val outPath = Path.of(requireNotNull(flags["--out"]) { "Missing --out" })
    val obj = parseStrictCiJson(Files.readAllBytes(planPath)) as Map<*, *>
    val modules = (obj["modules"] as List<*>).map { m ->
        val row = m as Map<*, *>
        StageModule(
            id = row["id"] as String,
            profile = row["profile"] as String,
            release = (row["release"] as? Long)?.toInt(),
            beforeStageTasks = (row["beforeStageTasks"] as List<*>).map { it as String },
            stageTask = row["stageTask"] as String,
        )
    }
    val consumers = (obj["consumers"] as List<*>).map { c ->
        val row = c as Map<*, *>
        ConsumerCell(
            id = row["id"] as String,
            host = row["host"] as String,
            runner = row["runner"] as String,
            lane = row["lane"] as String,
            task = row["task"] as String,
            profile = row["profile"] as String,
            release = (row["release"] as? Long)?.toInt(),
        )
    }
    val plan = LibrarySelectionPlan(
        active = obj["active"] as Boolean,
        eventKind = obj["eventKind"] as String,
        legacyTokens = emptyList(),
        legacyTitle = null,
        summary = "",
        selectedLibraries = modules.map { it.id },
        retiredLibraries = emptyList(),
        requiredLibraries = emptyList(),
        modules = modules,
        consumers = consumers,
    )
    val cells = buildExpectedRoster(plan)
    writeExpectedRoster(outPath, commit, cells)
    println("Frozen ${cells.size} expected library CI cells for commit $commit.")
}

private fun runVerifyMatrix(flags: Map<String, String>) {
    val rosterPath = Path.of(requireNotNull(flags["--roster"]) { "Missing --roster" })
    val receiptsDir = Path.of(requireNotNull(flags["--receipts"]) { "Missing --receipts" })
    val candidatesDir = Path.of(requireNotNull(flags["--candidates"]) { "Missing --candidates" })
    val rosterObj = parseStrictCiJson(Files.readAllBytes(rosterPath)) as Map<*, *>
    val commit = rosterObj["commit"] as String
    val cells = (rosterObj["cells"] as List<*>).map { item ->
        val row = item as Map<*, *>
        ExpectedCiCell(
            cellKey = row["cellKey"] as String,
            moduleId = row["moduleId"] as String,
            host = row["host"] as String,
            lane = row["lane"] as String,
            task = row["task"] as String,
        )
    }
    val expectedDigests = linkedMapOf<String, String>()
    if (Files.isDirectory(candidatesDir)) {
        Files.list(candidatesDir).use { dirs ->
            dirs.filter { Files.isDirectory(it) }.forEach { dir ->
                val commitFile = dir.resolve("commit.json")
                if (Files.isRegularFile(commitFile)) {
                    val c = parseStrictCiJson(Files.readAllBytes(commitFile)) as Map<*, *>
                    val moduleId = dir.fileName.toString().removePrefix("lib-candidate-")
                    expectedDigests[moduleId] = c["candidateDigest"] as String
                }
            }
        }
    }
    val receipts = mutableListOf<CiCellReceipt>()
    if (Files.isDirectory(receiptsDir)) {
        Files.walk(receiptsDir).use { files ->
            files.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".json") }
                .sorted()
                .forEach { receipts += readReceiptFile(it) }
        }
    }
    val result = verifyCiMatrix(cells, receipts, commit, expectedDigests)
    println(encodeCiJson(linkedMapOf(
        "verdict" to result.verdict.name,
        "expected" to result.expectedCount,
        "seen" to result.seenCount,
        "findings" to result.findings,
    )))
    if (result.verdict != CiVerdict.PASS) {
        System.err.println("Matrix verification ${result.verdict}: ${result.findings.joinToString(", ")}")
        kotlin.system.exitProcess(1)
    }
}
