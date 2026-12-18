package korda.ci

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/**
 * Verifies EB-04, EB-06, and real temporary-Git path attribution, rename, deletion, shared-lock
 * routing, and shell-safety of the Kotlin CI scope router.
 */
class LibraryScopeTest {
    private val repoCatalog: Map<String, CiCatalogEntry> by lazy {
        loadCiCatalog(Path.of("../../gradle/korda-library-catalog.json").normalize())
    }

    private val legacyScopes = setOf(
        "ci", "doc", "build", "release",
        "mxc", "mxc-native", "mxc-tests", "mxc-aot", "mxc-package", "mxc-doc",
        "mxc-perf-linux", "mxc-perf-macos", "mxc-perf-windows", "mxc-perf",
        "mxc-ci", "mxc-release", "mxc-all", "all",
    )

    /** EB-04: rename across enabled modules selects both; single-module title fails; duplicate paths yield one key. */
    @Test
    fun eb04RenameDuplicateSharedLockAndEventIsolation() {
        val enabled = listOf("sandbox", "workspace")
        val renameAcross = listOf(ChangedPath("modules/workspace/src/A.java", "modules/sandbox/src/A.java"))

        val singleFail = assertThrows(IllegalArgumentException::class.java) {
            evaluateLibrarySelection(
                "[lib-workspace] Move helper", "pull_request",
                enabled, enabled, emptyMap(), repoCatalog, renameAcross, legacyScopes,
            )
        }
        assertTrue(singleFail.message.orEmpty().contains("[lib-sandbox]"))

        // Legacy [all] alone cannot conceal a library edit.
        assertThrows(IllegalArgumentException::class.java) {
            evaluateLibrarySelection(
                "[all] Conceal rename", "pull_request",
                enabled, enabled, emptyMap(), repoCatalog, renameAcross, legacyScopes,
            )
        }

        // Covering both modules with duplicate path and duplicate scope yields exactly one scheduling key per cell.
        val repeated = renameAcross + renameAcross
        val plan = evaluateLibrarySelection(
            "[lib-workspace][lib-sandbox][lib-workspace] Move helper", "pull_request",
            enabled, enabled, emptyMap(), repoCatalog, repeated, legacyScopes,
        )
        assertTrue(plan.active)
        assertEquals(listOf("sandbox", "workspace"), plan.selectedLibraries)
        assertEquals(listOf("sandbox", "workspace"), plan.requiredLibraries)
        assertEquals(plan.consumers.size, plan.consumers.map { it.cellKey }.toSet().size)
        assertEquals(2 * 3 * 5, plan.consumers.size)
        assertNull(plan.legacyTitle)

        // Shared lock change selects both enabled modules and requires [build].
        val lockChange = listOf(ChangedPath("gradle/libs.versions.toml", "gradle/libs.versions.toml"))
        assertThrows(IllegalArgumentException::class.java) {
            evaluateLibrarySelection(
                "[build][lib-workspace] Update lock", "pull_request",
                enabled, enabled, emptyMap(), repoCatalog, lockChange, legacyScopes,
            )
        }
        val lockPlan = evaluateLibrarySelection(
            "[build][lib-all] Update lock", "pull_request",
            enabled, enabled, emptyMap(), repoCatalog, lockChange, legacyScopes,
        )
        assertEquals(listOf("sandbox", "workspace"), lockPlan.selectedLibraries)
        assertEquals(listOf("sandbox", "workspace"), lockPlan.requiredLibraries)

        // Empty required library set is valid only for proven unrelated changes.
        val unrelated = evaluateLibrarySelection(
            "[doc] Update README", "pull_request",
            enabled, enabled, emptyMap(), repoCatalog,
            listOf(ChangedPath("README.md", "README.md")), legacyScopes,
        )
        assertFalse(unrelated.active)
        assertEquals(emptyList<String>(), unrelated.requiredLibraries)

        // Truncated diff, unknown module, unregistered selector and unowned path each fail closed.
        assertThrows(IllegalArgumentException::class.java) {
            evaluateLibrarySelection(
                "[doc] Truncated", "pull_request", enabled, enabled, emptyMap(), repoCatalog,
                emptyList(), legacyScopes, diffTruncated = true,
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            evaluateLibrarySelection(
                "[lib-all] Unknown module", "pull_request", enabled, enabled, emptyMap(), repoCatalog,
                listOf(ChangedPath(null, "modules/does-not-exist/build.gradle.kts")), legacyScopes,
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            evaluateLibrarySelection(
                "[unregistered] Test", "pull_request", enabled, enabled, emptyMap(), repoCatalog,
                emptyList(), legacyScopes,
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            evaluateLibrarySelection(
                "[doc] Unowned file", "pull_request", enabled, enabled, emptyMap(), repoCatalog,
                listOf(ChangedPath(null, "scratch/unowned.txt")), legacyScopes,
            )
        }

        // Shell metacharacters in title summary remain inert strings.
        val shellTitle = evaluateLibrarySelection(
            "[doc] Fix $(exit 1) `id` \"quoted\" ; rm -rf /", "push",
            enabled, enabled, emptyMap(), repoCatalog,
            listOf(ChangedPath("README.md", "README.md")), legacyScopes,
        )
        assertEquals("push", shellTitle.eventKind)
        assertEquals("[doc] Fix $(exit 1) `id` \"quoted\" ; rm -rf /", shellTitle.legacyTitle)
    }

    /** EB-06: combined MXC + library selection keeps MXC and library matrices disjoint; tests rename/add/delete. */
    @Test
    fun eb06CombinedMxcAndLibraryMatrixRouting() {
        val enabled = listOf("sandbox", "workspace")
        val wsEdit = listOf(ChangedPath("modules/workspace/src/main/java/A.java", "modules/workspace/src/main/java/A.java"))
        val combined = evaluateLibrarySelection(
            "[mxc-aot][lib-workspace] Test", "pull_request",
            enabled, enabled, emptyMap(), repoCatalog, wsEdit, legacyScopes,
        )
        assertEquals("[mxc-aot] Test", combined.legacyTitle)
        assertEquals(listOf("workspace"), combined.selectedLibraries)
        assertTrue(combined.consumers.all { it.id == "workspace" && !it.task.startsWith(":mxc:") })

        // Touch both modules and repeat with [lib-all].
        val bothEdits = listOf(
            ChangedPath("modules/workspace/src/A.java", "modules/workspace/src/A.java"),
            ChangedPath(null, "modules/sandbox/src/B.java"),
        )
        val both = evaluateLibrarySelection(
            "[lib-all] Touch both", "pull_request",
            enabled, enabled, emptyMap(), repoCatalog, bothEdits, legacyScopes,
        )
        assertEquals(listOf("sandbox", "workspace"), both.selectedLibraries)
        assertEquals(2, both.modules.size)
        assertEquals(2 * 3 * 5, both.consumers.size)

        // Missing bracket, disabled ID, or [lib-workspace] alone for both paths fails.
        assertThrows(IllegalArgumentException::class.java) {
            evaluateLibrarySelection("lib-workspace Test", "pull_request", enabled, enabled, emptyMap(), repoCatalog, wsEdit, legacyScopes)
        }
        assertThrows(IllegalArgumentException::class.java) {
            evaluateLibrarySelection("[lib-execution-api] Disabled", "pull_request", enabled, enabled, emptyMap(), repoCatalog, wsEdit, legacyScopes)
        }
        assertThrows(IllegalArgumentException::class.java) {
            evaluateLibrarySelection("[lib-workspace] Incomplete", "pull_request", enabled, enabled, emptyMap(), repoCatalog, bothEdits, legacyScopes)
        }

        // Deletion / retirement requires explicit retirement record and never schedules a build of the deleted module.
        val retireChanges = listOf(
            ChangedPath("modules/sandbox/build.gradle.kts", null),
            ChangedPath("gradle/korda-libraries.json", "gradle/korda-libraries.json"),
            ChangedPath("gradle/korda-library-retirements.json", "gradle/korda-library-retirements.json"),
        )
        assertThrows(IllegalArgumentException::class.java) {
            evaluateLibrarySelection(
                "[build][lib-sandbox] Remove without retirement", "pull_request",
                listOf("sandbox", "workspace"), listOf("workspace"), emptyMap(), repoCatalog, retireChanges, legacyScopes,
            )
        }
        val retiredPlan = evaluateLibrarySelection(
            "[build][lib-sandbox] Retire sandbox", "pull_request",
            listOf("sandbox", "workspace"), listOf("workspace"),
            mapOf("sandbox" to CiRetirementRecord("sandbox", "0.1.0", "Retired in favor of replacement")),
            repoCatalog, retireChanges, legacyScopes,
        )
        assertEquals(listOf("sandbox"), retiredPlan.retiredLibraries)
        assertFalse(retiredPlan.active)
        assertEquals(emptyList<StageModule>(), retiredPlan.modules)
    }

    /** Runs Git in [repo] and includes the diagnostic output on failure. */
    private fun gitIn(repo: Path, args: Array<out String>): String {
        val proc = ProcessBuilder(listOf("git", "-C", repo.toString()) + args).redirectErrorStream(true).start()
        val output = proc.inputStream.bufferedReader().readText()
        assertEquals(0, proc.waitFor(), "git ${args.joinToString(" ")} failed:\n$output")
        return output.trim()
    }

    /** Real temporary Git repo test verifying rename, deletion, missing base failure and distinct PR vs push diffing. */
    @Test
    fun realGitRepositoryRenameDeleteAndMissingBase(@TempDir repo: Path) {
        /** Runs Git in this test's isolated repository. */
        fun git(vararg args: String): String = gitIn(repo, args)

        git("init", "-q", "-b", "next")
        git("config", "user.name", "CI Test")
        git("config", "user.email", "ci@example.invalid")
        git("config", "commit.gpgsign", "false")

        Files.createDirectories(repo.resolve("gradle"))
        Files.createDirectories(repo.resolve(".github/ci"))
        Files.createDirectories(repo.resolve("modules/workspace/src"))
        Files.createDirectories(repo.resolve("modules/sandbox/src"))
        Files.copy(Path.of("../../gradle/korda-library-catalog.json").normalize(), repo.resolve("gradle/korda-library-catalog.json"))
        Files.copy(Path.of("../../.github/ci/scopes.json").normalize(), repo.resolve(".github/ci/scopes.json"))
        Files.writeString(repo.resolve("gradle/korda-libraries.json"), """{"schema":1,"enabled":["sandbox","workspace"]}""")
        Files.writeString(repo.resolve("gradle/korda-library-retirements.json"), """{"schema":1,"retired":[]}""")
        Files.writeString(repo.resolve("modules/workspace/src/Alpha.java"), "class Alpha {}\n")
        Files.writeString(repo.resolve("modules/sandbox/src/Beta.java"), "class Beta {}\n")
        git("add", ".")
        git("commit", "-qm", "base")
        val baseSha = git("rev-parse", "HEAD")

        // Rename across modules on a branch.
        git("checkout", "-qb", "feature")
        git("mv", "modules/workspace/src/Alpha.java", "modules/sandbox/src/AlphaMoved.java")
        git("commit", "-qm", "rename across modules")
        val headSha = git("rev-parse", "HEAD")

        // Single-module title must fail on real git rename.
        assertThrows(IllegalArgumentException::class.java) {
            evaluateGitRepositorySelection(repo, "[lib-sandbox] Move alpha", "pull_request", baseSha, headSha)
        }
        val ok = evaluateGitRepositorySelection(repo, "[lib-all] Move alpha", "pull_request", baseSha, headSha)
        assertEquals(listOf("sandbox", "workspace"), ok.selectedLibraries)
        assertEquals("pull_request", ok.eventKind)

        val pushOk = evaluateGitRepositorySelection(repo, "[lib-all] Move alpha", "push", baseSha, headSha)
        assertEquals("push", pushOk.eventKind)

        // A copy has no deletion side in a --name-only diff. Both owners must still be selected.
        Files.createDirectories(repo.resolve("modules/workspace/src"))
        Files.copy(repo.resolve("modules/sandbox/src/Beta.java"), repo.resolve("modules/workspace/src/Beta.java"))
        git("add", ".")
        git("commit", "-qm", "copy an unchanged source")
        val copySha = git("rev-parse", "HEAD")
        for (event in listOf("pull_request", "merged")) {
            assertThrows(IllegalArgumentException::class.java) {
                evaluateGitRepositorySelection(repo, "[lib-workspace] Copy", event, headSha, copySha)
            }
            val copy = evaluateGitRepositorySelection(repo, "[lib-all] Copy", event, headSha, copySha)
            assertEquals(listOf("sandbox", "workspace"), copy.requiredLibraries)
        }

        git("rm", "modules/workspace/src/Beta.java")
        git("commit", "-qm", "delete a source")
        val deleted = evaluateGitRepositorySelection(repo, "[lib-workspace] Delete", "merged", copySha, "HEAD")
        assertEquals(listOf("workspace"), deleted.requiredLibraries)

        // Missing base commit must fail closed.
        assertThrows(IllegalArgumentException::class.java) {
            evaluateGitRepositorySelection(repo, "[lib-all] Missing base", "pull_request", "deadbeef".repeat(5), headSha)
        }
    }

    /** A deletion must rely on an earlier reviewed public version and ABI, even alongside a surviving producer. */
    @Test
    fun retirementUsesBaseInventoryAndSkipsDeletedBuild(@TempDir repo: Path) {
        /** Runs Git in this test's isolated repository. */
        fun git(vararg args: String): String = gitIn(repo, args)
        git("init", "-q", "-b", "next")
        git("config", "user.name", "CI Test")
        git("config", "user.email", "ci@example.invalid")
        git("config", "commit.gpgsign", "false")
        for (file in listOf("gradle/korda-library-catalog.json", ".github/ci/scopes.json")) {
            Files.createDirectories(repo.resolve(file).parent)
            Files.copy(Path.of("../..").resolve(file), repo.resolve(file))
        }
        val registry = repo.resolve("gradle/korda-libraries.json")
        Files.writeString(registry, """{"schema":1,"enabled":["sandbox","workspace"]}""")
        val baseline = repo.resolve("modules/sandbox/src/test/resources/contracts/abi-baseline.abi")
        Files.createDirectories(baseline.parent)
        val abi = "public final class Example {\n}\n"
        Files.writeString(baseline, abi)
        val sha = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(abi.toByteArray()))
        git("add", ".")
        git("commit", "-qm", "Review baseline")
        val source = git("rev-parse", "HEAD")
        val inventory = repo.resolve("gradle/korda-public-inventory.json")
        val files = listOf("-javadoc.jar", "-sources.jar", ".jar", ".module", ".pom").joinToString(",") {
            """{"path":"io/github/izuloom/korda/sandbox/0.1.0/sandbox-0.1.0$it","bytes":10,"sha256":"${"1".repeat(64)}"}"""
        }
        val public = """{"schema":1,"source":"$source","artifacts":[{"id":"sandbox","version":"0.1.0","abiSha256":"$sha","files":[$files]}]}"""
        Files.writeString(inventory, public.replace(sha, "f".repeat(64)))
        git("add", ".")
        git("commit", "-qm", "Record incorrect digest")
        val wrong = git("rev-parse", "HEAD")
        Files.writeString(inventory, public)
        git("commit", "-qam", "Verify public readback")
        val base = git("rev-parse", "HEAD")
        git("rm", "-qr", "modules/sandbox")
        Files.writeString(registry, """{"schema":1,"enabled":["workspace"]}""")
        val retirements = repo.resolve("gradle/korda-library-retirements.json")
        val record = """{"schema":1,"retired":[{"id":"sandbox","lastPublicVersion":"0.1.0","reason":"Replaced"}]}"""
        Files.writeString(retirements, record)
        git("add", ".")
        git("commit", "-qm", "Retire sandbox")
        val title = "[build][lib-all] Retire sandbox"
        for (event in listOf("pull_request", "merged")) {
            for (unverified in listOf(source, wrong)) {
                assertThrows(IllegalArgumentException::class.java) {
                    evaluateGitRepositorySelection(repo, title, event, unverified, "HEAD")
                }
            }
            val mixed = evaluateGitRepositorySelection(repo, title, event, base, "HEAD")
            assertEquals(listOf("workspace"), mixed.modules.map { it.id })
            val single = evaluateGitRepositorySelection(repo, "[build][lib-sandbox] Retire", event, base, "HEAD")
            assertEquals(listOf("sandbox"), single.retiredLibraries)
            assertFalse(single.active)
        }
        Files.writeString(retirements, record.replace("0.1.0", "0.1.1"))
        git("commit", "-qam", "Claim unknown version")
        assertThrows(IllegalArgumentException::class.java) {
            evaluateGitRepositorySelection(repo, title, "merged", base, "HEAD")
        }
    }

    /** Rejects a truncated Git status, unpaired rename, lost terminator or suppressed status token. */
    @Test
    fun incompleteGitRecordsCannotHideAChangedPath() {
        for (record in listOf("D\u0000", "R100\u0000old\u0000", "C100\u0000old\u0000new", "X\u0000old\u0000")) {
            assertThrows(IllegalArgumentException::class.java) { parseGitChanges(record.toByteArray()) }
        }
        assertEquals(listOf(ChangedPath(null, "a\nb")), parseGitChanges("A\u0000a\nb\u0000".toByteArray()))
    }

    /** Exercises every catalog profile and checks that the per-module matrix preserves the full roster. */
    @Test
    fun fullCatalogPartitionsIntoIndependentPerModuleMatrices() {
        val enabled = repoCatalog.keys.sorted()
        val plan = evaluateLibrarySelection(
            "[ci][lib-all] Adjust workflow", "merged", enabled, enabled, emptyMap(), repoCatalog,
            listOf(ChangedPath(null, ".github/workflows/libraries.yml")), legacyScopes,
        )
        assertEquals(enabled, plan.requiredLibraries)
        assertEquals(enabled, plan.modules.map { it.id })
        assertEquals(plan.consumers, plan.modules.flatMap(::consumerCellsFor))
        for (module in plan.modules) {
            val cells = consumerCellsFor(module)
            assertEquals(15, cells.size)
            assertEquals(3, cells.map { it.host }.distinct().size)
            assertEquals(19, buildExpectedRoster(listOf(module), cells).size)
            val expected = when (module.profile) {
                "platform" -> "alignmentTest"
                "ai-jvm" -> "aiJvmTest"
                else -> "nativeTest"
            }
            assertEquals(3, cells.count { it.task == ":${module.id}:$expected" })
        }
    }

    /** Computes topological local upstream staging order from acceptClosure while excluding public artifacts. */
    @Test
    fun upstreamStagingOrderResolvesTopologicalNonPublicAcceptClosure() {
        val enabled = setOf(
            "device-contracts", "device-client-jdk", "device-spring-boot-starter",
            "execution-api", "harness-adk", "harness-api",
            "mcp-client", "mcp-core", "mcp-device", "mcp-server",
            "release-gradle-plugin", "release-verification", "release-verification-junit",
            "sandbox", "skills", "workspace",
        )
        val publicIds = setOf("mxc")
        assertEquals(emptyList<String>(), upstreamStagingOrder("workspace", repoCatalog, enabled, publicIds))
        assertEquals(listOf("workspace"), upstreamStagingOrder("sandbox", repoCatalog, enabled, publicIds))
        assertEquals(listOf("device-contracts", "mcp-core"), upstreamStagingOrder("mcp-device", repoCatalog, enabled, publicIds))
        assertEquals(listOf("harness-api", "skills"), upstreamStagingOrder("harness-adk", repoCatalog, enabled, publicIds))
        assertEquals(
            listOf("release-verification", "release-verification-junit"),
            upstreamStagingOrder("release-gradle-plugin", repoCatalog, enabled, publicIds),
        )
        assertEquals(
            listOf("release-verification-junit"),
            upstreamStagingOrder("release-gradle-plugin", repoCatalog, enabled, publicIds + "release-verification"),
        )
        assertThrows(IllegalArgumentException::class.java) {
            upstreamStagingOrder("release-gradle-plugin", repoCatalog, enabled - "release-verification-junit", publicIds)
        }
    }
}
