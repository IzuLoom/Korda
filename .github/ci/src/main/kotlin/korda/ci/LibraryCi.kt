package korda.ci

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * CLI entry point invoked strictly via OS argv (never via shell evaluation) by `.github/ci/title.mjs`
 * and `.github/workflows/libraries.yml`.
 */
fun main(args: Array<String>) {
    require(args.isNotEmpty()) {
        "Expected --select, --freeze-roster, --upstream-order, --write-upstream-inventory, --verify-matrix, --verify-bootstrap or --audit-capacity"
    }
    when (args[0]) {
        "--select" -> runSelect(parseFlags(args.drop(1)))
        "--freeze-roster" -> runFreezeRoster(parseFlags(args.drop(1)))
        "--upstream-order" -> runUpstreamOrder(parseFlags(args.drop(1)))
        "--write-upstream-inventory" -> runWriteUpstreamInventory(parseFlags(args.drop(1)))
        "--verify-matrix" -> runVerifyMatrix(parseFlags(args.drop(1)))
        "--audit-capacity" -> {
            val catalog = loadCiCatalog(Path.of("gradle/korda-library-catalog.json"))
            reportDeferred(auditCapacity(parseFlags(args.drop(1)), currentCapacity(), catalog))
        }
        "--verify-bootstrap" -> {
            val flags = parseFlags(args.drop(1))
            val catalog = loadCiCatalog(Path.of("gradle/korda-library-catalog.json"))
            val fixture = catalog.getValue("workspace")
            val deferred = deferredReaders(flags["--readers"] ?: "success", stageModule(fixture), bootstrap = true)
            verifyBootstrapReceipts(fixture, Path.of(flags.getValue("--receipts")), flags.getValue("--digest"), deferred.keys)
            reportDeferred(deferred)
        }
        else -> throw IllegalArgumentException("Unknown subcommand '${args[0]}'")
    }
}

/** Parses [args] as flag-value pairs and rejects missing or duplicate option values. */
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

/** Prints title scopes and their module assignments for the Git event identified by [flags]. */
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
        "consumers" to plan.consumers.map(::consumerPayload),
    )
    println(encodeCiJson(payload))
}

/** Encodes one [cell] for use in a GitHub Actions include matrix. */
private fun consumerPayload(cell: ConsumerCell): Map<String, Any?> = linkedMapOf(
    "id" to cell.id,
    "host" to cell.host,
    "runner" to cell.runner,
    "lane" to cell.lane,
    "task" to cell.task,
    "profile" to cell.profile,
    "release" to cell.release,
    "cellKey" to cell.cellKey,
)

/** Reopens the checked-out registry and fails if [flags] name an absent or disabled producer. */
private fun selectedModule(flags: Map<String, String>): StageModule {
    val id = requireNotNull(flags["--module"]) { "Missing --module" }
    val gradle = Path.of(flags["--repo"] ?: ".").resolve("gradle")
    val catalog = loadCiCatalog(gradle.resolve("korda-library-catalog.json"))
    val enabled = parseEnabledRegistry(Files.readAllBytes(gradle.resolve("korda-libraries.json")), catalog)
    require(id in enabled) { "Disabled library $id" }
    return stageModule(catalog.getValue(id))
}

/** Writes the per-module host matrix and expected receipt roster before executing the tasks in [flags]. */
private fun runFreezeRoster(flags: Map<String, String>) {
    val module = selectedModule(flags)
    val commit = requireNotNull(flags["--commit"]) { "Missing --commit" }
    require(Regex("[0-9a-f]{40}").matches(commit)) { "Invalid frozen commit" }
    val outPath = Path.of(requireNotNull(flags["--out"]) { "Missing --out" })
    val matrixPath = Path.of(requireNotNull(flags["--matrix"]) { "Missing --matrix" })
    val consumers = consumerCellsFor(module)
    val cells = buildExpectedRoster(listOf(module), consumers)
    writeExpectedRoster(outPath, commit, cells)
    Files.writeString(matrixPath, encodeCiJson(consumers.map(::consumerPayload)), StandardCharsets.UTF_8)
    println("Frozen ${cells.size} expected library CI cells for commit $commit.")
}

/** Prints comma-separated topological enabled non-public Korda upstream IDs for the module in [flags]. */
private fun runUpstreamOrder(flags: Map<String, String>) {
    val id = requireNotNull(flags["--module"]) { "Missing --module" }
    val gradle = Path.of(flags["--repo"] ?: ".").resolve("gradle")
    val catalog = loadCiCatalog(gradle.resolve("korda-library-catalog.json"))
    val enabled = parseEnabledRegistry(Files.readAllBytes(gradle.resolve("korda-libraries.json")), catalog).toSet()
    require(id in enabled) { "Disabled library $id" }
    val publicInv = parseStrictCiJson(Files.readAllBytes(gradle.resolve("korda-public-inventory.json"))) as Map<*, *>
    val publicIds = (publicInv["artifacts"] as List<*>).map { ((it as Map<*, *>)["id"] as String) }.toSet()
    println(upstreamStagingOrder(id, catalog, enabled, publicIds).joinToString(","))
}

/** Writes a strict Inventory Schema v1 JSON file for locally staged upstream modules in [flags]. */
private fun runWriteUpstreamInventory(flags: Map<String, String>) {
    val repoRoot = Path.of(flags["--repo"] ?: ".")
    val upstreamRepo = Path.of(requireNotNull(flags["--upstream-repo"]) { "Missing --upstream-repo" })
    val source = requireNotNull(flags["--source"]) { "Missing --source" }
    require(Regex("[0-9a-f]{40}").matches(source)) { "Invalid --source commit SHA" }
    val version = requireNotNull(flags["--version"]) { "Missing --version" }
    val modules = requireNotNull(flags["--modules"]) { "Missing --modules" }
        .split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinct().sorted()
    require(modules.isNotEmpty()) { "Empty --modules list" }
    val outPath = Path.of(requireNotNull(flags["--out"]) { "Missing --out" })
    val artifacts = modules.map { id ->
        val baseline = repoRoot.resolve("modules/$id/src/test/resources/contracts/abi-baseline.abi")
        val abiSha = if (Files.isRegularFile(baseline)) {
            val normalized = Files.readAllLines(baseline, StandardCharsets.UTF_8)
                .map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n", postfix = "\n")
            java.util.HexFormat.of().formatHex(
                java.security.MessageDigest.getInstance("SHA-256").digest(normalized.toByteArray(StandardCharsets.UTF_8)),
            )
        } else {
            ""
        }
        val coordDir = upstreamRepo.resolve("io/github/izuloom/korda/$id/$version")
        require(Files.isDirectory(coordDir)) { "Missing staged upstream directory $coordDir" }
        val files = mutableListOf<Map<String, Any?>>()
        Files.walk(coordDir).use { stream ->
            stream.filter { Files.isRegularFile(it) }.forEach { file ->
                val rel = upstreamRepo.relativize(file).joinToString("/") { it.toString() }
                val bytes = Files.readAllBytes(file)
                val sha = java.util.HexFormat.of().formatHex(
                    java.security.MessageDigest.getInstance("SHA-256").digest(bytes),
                )
                files += linkedMapOf("path" to rel, "bytes" to bytes.size.toLong(), "sha256" to sha)
            }
        }
        if (id == "release-gradle-plugin") {
            val markerDir = upstreamRepo.resolve(
                "io/github/izuloom/korda/release-verification/io.github.izuloom.korda.release-verification.gradle.plugin/$version",
            )
            if (Files.isDirectory(markerDir)) {
                Files.walk(markerDir).use { stream ->
                    stream.filter { Files.isRegularFile(it) }.forEach { file ->
                        val rel = upstreamRepo.relativize(file).joinToString("/") { it.toString() }
                        val bytes = Files.readAllBytes(file)
                        val sha = java.util.HexFormat.of().formatHex(
                            java.security.MessageDigest.getInstance("SHA-256").digest(bytes),
                        )
                        files += linkedMapOf("path" to rel, "bytes" to bytes.size.toLong(), "sha256" to sha)
                    }
                }
            }
        }
        files.sortBy { it["path"] as String }
        linkedMapOf<String, Any?>(
            "id" to id,
            "version" to version,
            "abiSha256" to abiSha,
            "files" to files,
        )
    }
    val inv = linkedMapOf<String, Any?>(
        "schema" to 1,
        "source" to source,
        "artifacts" to artifacts,
    )
    Files.createDirectories(outPath.parent)
    Files.writeString(outPath, encodeCiJson(inv) + "\n", StandardCharsets.UTF_8)
}

/** Rejects cross-revision, partial or duplicate results in the downloaded artifacts selected by [flags]. */
private fun runVerifyMatrix(flags: Map<String, String>) {
    val module = selectedModule(flags)
    val commit = requireNotNull(flags["--commit"]) { "Missing --commit" }
    val version = requireNotNull(flags["--version"]) { "Missing --version" }
    val digest = requireNotNull(flags["--digest"]) { "Missing --digest" }
    val rosterPath = Path.of(requireNotNull(flags["--roster"]) { "Missing --roster" })
    val receiptsDir = Path.of(requireNotNull(flags["--receipts"]) { "Missing --receipts" })
    val candidateDir = Path.of(requireNotNull(flags["--candidate"]) { "Missing --candidate" })
    val rosterObj = parseStrictCiJson(Files.readAllBytes(rosterPath)) as Map<*, *>
    require(rosterObj["schemaVersion"] == 1L && rosterObj["commit"] == commit) { "Wrong roster schema or commit" }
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
    require(cells == buildExpectedRoster(listOf(module), consumerCellsFor(module))) { "Roster differs from catalog" }
    verifyCandidateIdentity(candidateDir, "${module.id}-$version", commit, digest)
    val receipts = mutableListOf<CiCellReceipt>()
    if (Files.isDirectory(receiptsDir)) {
        Files.walk(receiptsDir).use { files ->
            files.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".json") }
                .sorted()
                .forEach { receipts += readReceiptFile(it) }
        }
    }
    val deferred = deferredReaders(flags["--readers"] ?: "success", module, bootstrap = false)
    val result = verifyCiMatrix(cells.filterNot { it.cellKey in deferred }, receipts, commit, mapOf(module.id to digest))
    println(encodeCiJson(linkedMapOf(
        "verdict" to result.verdict.name,
        "expected" to result.expectedCount,
        "seen" to result.seenCount,
        "deferred" to deferred.keys.sorted(),
        "findings" to result.findings,
    )))
    check(result.verdict == CiVerdict.PASS) {
        "Matrix verification ${result.verdict}: ${result.findings.joinToString(", ")}"
    }
    reportDeferred(deferred)
}
