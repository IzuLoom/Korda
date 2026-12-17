package korda.ci

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.nio.file.Path

/** Checks GitHub's runner assignment evidence independently of consumer result files. */
class HostedCapacityTest {
    private val catalog = loadCiCatalog(Path.of("../../gradle/korda-library-catalog.json"))
    private val module = stageModule(catalog.getValue("workspace"))
    private val cells = consumerCellsFor(module)
    private val head = "a".repeat(40)
    private val failure = mapOf(
        "annotation_level" to "failure",
        "message" to "The job was not acquired by Runner of type hosted even after multiple attempts",
    )
    private val unassigned = mapOf(
        "conclusion" to "failure", "runner_id" to 0L, "runner_name" to "", "steps" to emptyList<Any>(),
    )

    /** Builds the exact reusable workflow job names, including the distinct E4 Linux runner label. */
    private fun jobs(bootstrap: Boolean, finalCheck: Boolean): List<Map<String, Any>> {
        val prefix = if (bootstrap) "Check shared Gradle build logic" else "Headless library (workspace)"

        /** Models a completed, assigned job before applying a single fault to the response. */
        fun job(id: Long, name: String, label: String = "ubuntu-24.04") = mapOf(
            "name" to "$prefix / $name", "id" to id, "run_id" to 81L, "run_attempt" to 2L, "head_sha" to head,
            "labels" to listOf(label), "status" to "completed", "conclusion" to "success",
            "runner_id" to id + 100L, "runner_name" to "runner-$id", "steps" to listOf(mapOf("name" to "Checkout")),
        )

        val hosts = mapOf("linux-x64" to "Linux X64", "macos-arm64" to "macOS ARM64", "windows-x64" to "Windows X64")
        return buildList {
            cells.forEachIndexed { index, cell ->
                val name = if (bootstrap) "E4 ${cell.task.substringAfterLast(':')} (${hosts.getValue(cell.host)})"
                    else "Consume (${cell.host} / ${cell.lane})"
                val label = if (bootstrap && cell.host == "linux-x64") "ubuntu-24.04" else cell.runner
                add(job(index + 1L, name, label))
            }
            if (bootstrap) {
                add(job(51, "Check conventions and seal the E4 fixture"))
                if (finalCheck) add(job(52, "Verify all 15 E4 results"))
            } else {
                add(job(51, "Freeze library matrix roster"))
                add(job(52, "Stage once", "ubuntu-26.04"))
                if (finalCheck) add(job(53, "Verify complete library matrix and signed readback"))
            }
        }
    }

    /** Defers one unassigned native job per host, preserving the exact cell and Actions job IDs. */
    @Test
    fun onlyConfirmedUnassignedReadersAreDeferred() {
        for (bootstrap in listOf(true, false)) for (finalCheck in listOf(false, true)) {
            val expected = cells.withIndex().filter { it.value.lane == "nativeTest" }
                .associate { it.value.cellKey to it.index + 1L }
            assertEquals(3, expected.size)
            val pending = unassigned + ("conclusion" to if (finalCheck) "cancelled" else "failure")
            val rows = jobs(bootstrap, finalCheck).map { if ((it["id"] as Long) in expected.values) it + pending else it }
            val capacity = HostedCapacity(81, 2, head, rows.reversed()) { id ->
                require(id in expected.values)
                listOf(failure)
            }
            assertEquals(expected, capacity.deferred(module, bootstrap, finalCheck))
        }
    }

    /** Actions can expose a cancelled REST job as an abandoned matrix in the needs context. */
    @Test
    fun abandonedMatrixNeedsEvidenceForEveryInterruption() {
        for (bootstrap in listOf(true, false)) {
            val rows = jobs(bootstrap, finalCheck = false).toMutableList()
            rows[0] = rows[0] + unassigned + ("conclusion" to "cancelled")
            val capacity = HostedCapacity(81, 2, head, rows) { listOf(failure) }
            val selected = deferredReaders("abandoned", module, bootstrap) { capacity }
            assertEquals(mapOf(cells.first().cellKey to 1L), selected)
            assertThrows(IllegalArgumentException::class.java) {
                deferredReaders("skipped", module, bootstrap) { capacity }
            }
            rows[1] = rows[1] + ("conclusion" to "failure")
            assertThrows(IllegalArgumentException::class.java) {
                deferredReaders("abandoned", module, bootstrap) { capacity }
            }
        }
    }

    /** One valid deferral cannot mask a second failed workflow, an omitted module or a failed readback. */
    @Test
    fun callerRequiresEachAffectedWorkflowToExplainItsResult() {
        val flags = mapOf("--build" to "cancelled", "--libraries" to "failure", "--modules" to """["workspace"]""")
        val bootstrap = jobs(true, true).toMutableList()
        val library = jobs(false, true).map { it + ("id" to (it["id"] as Long) + 1000) }.toMutableList()
        /** Captures the two workflow groups as a single attempt with the GitHub capacity notice. */
        fun snapshot() = HostedCapacity(81, 2, head, bootstrap + library) {
            listOf(failure, mapOf("annotation_level" to "notice", "message" to "Capacity constraints"))
        }
        val cancelled = unassigned + ("conclusion" to "cancelled")
        bootstrap[0] = bootstrap[0] + cancelled
        assertThrows(IllegalArgumentException::class.java) { auditCapacity(flags, snapshot(), catalog) }
        library[0] = library[0] + cancelled
        val key = cells.first().cellKey
        assertEquals(mapOf("E4|$key" to 1L, key to 1001L), auditCapacity(flags, snapshot(), catalog))
        val abandoned = flags + mapOf("--build" to "abandoned", "--libraries" to "abandoned")
        assertEquals(mapOf("E4|$key" to 1L, key to 1001L), auditCapacity(abandoned, snapshot(), catalog))
        assertThrows(IllegalArgumentException::class.java) {
            auditCapacity(flags + ("--modules" to """["workspace","sandbox"]"""), snapshot(), catalog)
        }
        library[library.lastIndex] = library.last() + ("conclusion" to "failure")
        assertThrows(IllegalArgumentException::class.java) { auditCapacity(flags, snapshot(), catalog) }
    }

    /** A missing or duplicated job, wrong run identity or any evidence of execution blocks deferral. */
    @Test
    fun rejectsIncompleteOrContradictoryEvidence() {
        for (bootstrap in listOf(true, false)) {
            val rows = jobs(bootstrap, finalCheck = true)
            val reader = rows.first() + unassigned

            /** Requires rejection of the supplied job roster and its annotation response. */
            fun reject(jobs: List<Map<String, Any>>, annotations: List<Map<String, String>> = listOf(failure)) {
                assertThrows(IllegalArgumentException::class.java) {
                    HostedCapacity(81, 2, head, jobs) { annotations }.deferred(module, bootstrap, finalCheck = true)
                }
            }

            val rest = rows.drop(1)
            reject(rest)
            reject(listOf(reader, reader) + rest.drop(1))
            reject(listOf(reader) + rest.dropLast(1))
            for (index in cells.size..rows.lastIndex) {
                reject(rows.mapIndexed { i, job -> if (i == index) job + unassigned else job })
            }
            for (change in listOf(
                "id" to 2L, "run_id" to 82L, "run_attempt" to 1L, "head_sha" to "b".repeat(40),
                "name" to "Unrelated workflow", "labels" to listOf("self-hosted"),
                "status" to "in_progress", "runner_id" to 100L, "runner_name" to "assigned",
                "steps" to listOf(mapOf("name" to "Checkout")),
            )) reject(listOf(reader + change) + rest)
            reject(listOf(reader + ("conclusion" to "cancelled")) + rest, emptyList())
            reject(listOf(reader) + rest, emptyList())
            reject(listOf(reader) + rest, listOf(failure + ("annotation_level" to "notice")))
            reject(listOf(reader) + rest, listOf(failure + ("message" to "A test failed")))
            reject(listOf(reader) + rest, listOf(failure, failure + ("message" to "A test failed")))
        }
    }
}
