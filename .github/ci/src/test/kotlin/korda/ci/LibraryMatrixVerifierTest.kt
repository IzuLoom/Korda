package korda.ci

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Path

/** Verifies E7 closed-set parallel matrix verification across multiple modules and three operating systems. */
class LibraryMatrixVerifierTest {
    private val catalog: Map<String, CiCatalogEntry> by lazy {
        loadCiCatalog(Path.of("../../gradle/korda-library-catalog.json").normalize())
    }

    private val legacyScopes = setOf("ci", "build", "doc", "all")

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
    }
}
