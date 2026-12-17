package korda.ci

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

/** Verifies E7 closed-set parallel matrix verification across multiple modules and three operating systems. */
class LibraryMatrixVerifierTest {
    private val catalog: Map<String, CiCatalogEntry> by lazy {
        loadCiCatalog(Path.of("../../gradle/korda-library-catalog.json").normalize())
    }

    private val legacyScopes = setOf("ci", "build", "doc", "all")

    /** A trimmed matrix, a duplicate from another directory and a stale digest must fail the final E4 gate. */
    @Test
    fun e4RequiresAllHostAndTaskReceipts(@TempDir root: Path) {
        val workspace = catalog.getValue("workspace")
        val digest = "a".repeat(64)
        val tasks = listOf("checkConsumers", "checkCompatibility", "checkExamples", "integrationTest", "nativeTest")
        for (host in listOf("linux-x64", "windows-x64", "macos-arm64")) {
            for (task in tasks) {
                val directory = Files.createDirectory(root.resolve("bootstrap-receipt.$host.$task"))
                Files.writeString(directory.resolve("$task.verified"), digest)
            }
        }
        verifyBootstrapReceipts(workspace, root, digest)
        val marker = root.resolve("bootstrap-receipt.macos-arm64.integrationTest/integrationTest.verified")
        val deferred = setOf("workspace|macos-arm64|integration|:workspace:integrationTest")
        assertThrows(IllegalArgumentException::class.java) { verifyBootstrapReceipts(workspace, root, digest, deferred) }
        val duplicate = Files.copy(marker, root.resolve(marker.fileName))
        assertThrows(IllegalArgumentException::class.java) { verifyBootstrapReceipts(workspace, root, digest) }
        Files.delete(duplicate)
        Files.delete(marker)
        assertThrows(IllegalArgumentException::class.java) { verifyBootstrapReceipts(workspace, root, digest) }
        verifyBootstrapReceipts(workspace, root, digest, deferred)
        assertThrows(IllegalArgumentException::class.java) {
            verifyBootstrapReceipts(workspace, root, digest, setOf("workspace|windows-x64|integration|:workspace:integrationTest"))
        }
        val other = root.resolve("bootstrap-receipt.linux-x64.nativeTest/nativeTest.verified")
        Files.writeString(other, "f".repeat(64))
        assertThrows(IllegalArgumentException::class.java) { verifyBootstrapReceipts(workspace, root, digest, deferred) }
        Files.writeString(other, digest)
        Files.writeString(marker, "b".repeat(64))
        assertThrows(IllegalArgumentException::class.java) { verifyBootstrapReceipts(workspace, root, digest) }
    }

    /** E7: two unrelated IDs x three hosts; duplicate selector deduplicated; cancelled, omitted or wrong-commit sets fail. */
    @Test
    fun e7MultiModuleThreeHostMatrixAndFaultControls() {
        val enabled = listOf("device-contracts", "workspace")
        val plan = evaluateLibrarySelection(
            "[lib-workspace][lib-device-contracts][lib-workspace] Parallel check",
            "pull_request",
            enabled,
            enabled,
            emptyMap(),
            catalog,
            listOf(
                ChangedPath("modules/workspace/src/A.java", "modules/workspace/src/A.java"),
                ChangedPath("modules/device-contracts/src/B.java", "modules/device-contracts/src/B.java"),
            ),
            legacyScopes,
        )
        val roster = buildExpectedRoster(plan)
        // Each module has 3 beforeStage + 1 stageOnce + (3 hosts * 5 lanes) = 19 cells -> 38 total unique cells.
        assertEquals(38, roster.size)
        assertEquals(roster.size, roster.map { it.cellKey }.toSet().size)

        val commit = "a".repeat(40)
        val digests = mapOf("workspace" to "1".repeat(64), "device-contracts" to "2".repeat(64))
        val goodReceipts = roster.map { cell ->
            CiCellReceipt(
                cellKey = cell.cellKey,
                moduleId = cell.moduleId,
                commit = commit,
                candidateDigest = digests.getValue(cell.moduleId),
                status = "PASS",
                cleanupStatus = "CLEAN",
            )
        }

        // Valid complete set (even in reverse order) passes.
        val valid = verifyCiMatrix(roster, goodReceipts.reversed(), commit, digests)
        assertEquals(CiVerdict.PASS, valid.verdict)
        assertTrue(valid.findings.isEmpty())

        // Fault 1: cancel a required job -> INCOMPLETE (cannot pass).
        val cancelled = goodReceipts.mapIndexed { idx, r -> if (idx == 0) r.copy(status = "CANCELLED") else r }
        assertEquals(CiVerdict.INCOMPLETE, verifyCiMatrix(roster, cancelled, commit, digests).verdict)

        // Fault 2: omit one report -> INCOMPLETE (cannot pass).
        val omitted = goodReceipts.drop(1)
        val omittedRes = verifyCiMatrix(roster, omitted, commit, digests)
        assertEquals(CiVerdict.INCOMPLETE, omittedRes.verdict)
        assertTrue(omittedRes.findings.any { it.startsWith("MISSING_CELL:") })

        // Fault 3: duplicate one report replacing another (same count!) -> FAIL.
        val duplicated = listOf(goodReceipts[1]) + goodReceipts.drop(1)
        val dupRes = verifyCiMatrix(roster, duplicated, commit, digests)
        assertEquals(CiVerdict.FAIL, dupRes.verdict)
        assertTrue(dupRes.findings.any { it.startsWith("DUPLICATE_CELL:") })

        // Fault 4: receipt from a different commit -> FAIL.
        val wrongCommit = goodReceipts.mapIndexed { idx, r -> if (idx == 5) r.copy(commit = "b".repeat(40)) else r }
        val commitRes = verifyCiMatrix(roster, wrongCommit, commit, digests)
        assertEquals(CiVerdict.FAIL, commitRes.verdict)
        assertTrue(commitRes.findings.any { it.startsWith("COMMIT_MISMATCH:") })

        // Fault 5: failed cleanup -> FAIL.
        val dirty = goodReceipts.mapIndexed { idx, r -> if (idx == 3) r.copy(cleanupStatus = "FAILED") else r }
        assertEquals(CiVerdict.FAIL, verifyCiMatrix(roster, dirty, commit, digests).verdict)

        val substituted = goodReceipts.map { receipt ->
            receipt.copy(moduleId = "workspace", candidateDigest = digests.getValue("workspace"))
        }
        val wrongModule = verifyCiMatrix(roster, substituted, commit, digests)
        assertEquals(CiVerdict.FAIL, wrongModule.verdict)
        assertTrue(wrongModule.findings.any { it.startsWith("MODULE_MISMATCH:") })
        val changedDigest = digests + ("workspace" to "0".repeat(64))
        assertEquals(CiVerdict.FAIL, verifyCiMatrix(roster, goodReceipts, commit, changedDigest).verdict)
        val unexpected = digests + ("sandbox" to "0".repeat(64))
        assertEquals(CiVerdict.FAIL, verifyCiMatrix(roster, goodReceipts, commit, unexpected).verdict)
        val skipped = goodReceipts.map { it.copy(status = "SKIPPED") }
        assertEquals(CiVerdict.INCOMPLETE, verifyCiMatrix(roster, skipped, commit, digests).verdict)
        val noCleanup = goodReceipts.map { it.copy(cleanupStatus = "UNKNOWN") }
        assertEquals(CiVerdict.INCOMPLETE, verifyCiMatrix(roster, noCleanup, commit, digests).verdict)
    }

    /**
     * Replays the workflow CLI in [root], including downloads in separate artifact directories.
     * A substituted producer digest, commit, release, incomplete roster or duplicate report must block readback.
     */
    @Test
    fun verifyDownloadedReceiptsAndCandidateIdentity(@TempDir root: Path) {
        val gradle = Files.createDirectories(root.resolve("gradle"))
        Files.copy(Path.of("../../gradle/korda-library-catalog.json"), gradle.resolve("korda-library-catalog.json"))
        Files.writeString(gradle.resolve("korda-libraries.json"), """{"schema":1,"enabled":["workspace"]}""")
        val commit = "a".repeat(40)
        val roster = root.resolve("roster.json")
        val matrix = root.resolve("consumers.json")
        val selection = arrayOf("--repo", root.toString(), "--module", "workspace", "--commit", commit)
        main(arrayOf("--freeze-roster", *selection, "--out", roster.toString(), "--matrix", matrix.toString()))
        assertEquals(15, (parseStrictCiJson(Files.readAllBytes(matrix)) as List<*>).size)

        val candidate = Files.createDirectory(root.resolve("candidate"))
        val manifest = """{"releaseId":"workspace-0.1.0","commit":"$commit","entries":[]}"""
        Files.writeString(candidate.resolve("manifest.json"), manifest)
        val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(manifest.toByteArray()))
        val marker = candidate.resolve("commit.json")
        val metadata = encodeCiJson(mapOf(
            "schemaVersion" to 1, "official" to true, "candidateDigest" to digest,
            "releaseId" to "workspace-0.1.0", "commit" to commit, "entryCount" to 0,
        ))
        Files.writeString(marker, metadata)
        val receipts = Files.createDirectory(root.resolve("receipts"))
        val module = stageModule(catalog.getValue("workspace"))
        val cells = buildExpectedRoster(listOf(module), consumerCellsFor(module))
        assertEquals(19, cells.size)
        val reports = cells.mapIndexed { i, cell ->
            val output = Files.createDirectory(receipts.resolve("artifact-$i")).resolve("result.json")
            Files.writeString(output, encodeCiJson(mapOf(
                "cellKey" to cell.cellKey, "moduleId" to module.id, "commit" to commit,
                "candidateDigest" to digest, "status" to "PASS", "cleanupStatus" to "CLEAN",
            )))
        }
        val args = arrayOf(
            "--verify-matrix", *selection, "--version", "0.1.0", "--digest", digest,
            "--candidate", candidate.toString(), "--receipts", receipts.toString(), "--roster", roster.toString(),
        )
        main(args)
        for ((source, replacement) in listOf(
            commit to "b".repeat(40), "workspace-0.1.0" to "workspace-0.2.0", digest to "0".repeat(64), "true" to "false",
        )) {
            Files.writeString(marker, metadata.replace(source, replacement))
            assertThrows(IllegalArgumentException::class.java) { main(args) }
        }
        Files.writeString(marker, metadata)
        Files.writeString(candidate.resolve("manifest.json"), "$manifest\n")
        assertThrows(IllegalArgumentException::class.java) { main(args) }
        Files.writeString(candidate.resolve("manifest.json"), manifest)
        writeExpectedRoster(roster, commit, cells.drop(1))
        assertThrows(IllegalArgumentException::class.java) { main(args) }
        writeExpectedRoster(roster, commit, cells)
        val duplicate = Files.createDirectory(receipts.resolve("another")).resolve("result.json")
        Files.copy(reports.first(), duplicate)
        val failure = assertThrows(IllegalStateException::class.java) { main(args) }
        assertTrue(failure.message.orEmpty().contains("DUPLICATE_CELL"))
        Files.delete(duplicate)
        Files.delete(reports.first())
        val omitted = assertThrows(IllegalStateException::class.java) { main(args) }
        assertTrue(omitted.message.orEmpty().contains("MISSING_CELL"))
    }
}
