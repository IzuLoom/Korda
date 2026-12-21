package korda

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

/** Exercise release controls using a local, deterministic pair of synthetic Maven publications. */
class SignalrReleaseTest {
    @TempDir
    lateinit var scratch: Path

    /** Keep 0.1.0 available for SignalR and protect the historical MXC publication. */
    @Test
    fun scopesTheBootstrapRuleToTheProduct() {
        assertEquals("0.1.0", stableReleaseVersion("0.1.0", "signalr"))
        assertThrows(IllegalArgumentException::class.java) { stableReleaseVersion("0.1.0", "mxc") }
        for (version in listOf("0.1.0-sr." + "a".repeat(40), "0-SNAPSHOT", "v0.1.0", "0.1.00", "../0.1.0")) {
            assertThrows(IllegalArgumentException::class.java) { stableReleaseVersion(version, "signalr") }
        }
    }

    /** Neither a missing source nor a missing annotation may fall back to the current checkout. */
    @Test
    fun requiresBothGitIdentities() {
        val source = "a".repeat(40)
        val annotation = "b".repeat(40)
        assertEquals(source, signalrReleaseSource(source, annotation))
        for (invalid in listOf(null, "", "HEAD", "v0.1.0", "a".repeat(39), "z".repeat(40))) {
            assertThrows(IllegalArgumentException::class.java) { signalrReleaseSource(invalid, annotation) }
            assertThrows(IllegalArgumentException::class.java) { signalrReleaseSource(source, invalid) }
        }
    }

    /** The fixture's independent compact JSON digest puts signalr-spring/ before signalr/ in ASCII order. */
    @Test
    fun bindsEveryFileToTheApprovedPathDigest() {
        val root = repository()
        val expected = "16cdc3142d1be5a25bd7de4b46a4f5d07dd6375f72ade56dcb57ac09314f41ec"
        val release = verifySignalrCandidate(root, "0.1.0", expected)
        assertEquals(10, release.paths.size)
        assertEquals(expected, release.copyTo(scratch.resolve("snapshot")).digest())
        assertThrows(IllegalArgumentException::class.java) { verifySignalrCandidate(root, "0.1.0", "") }
        for (path in release.paths) {
            val file = root.resolve(path)
            file.writeText("Changed after qualification")
            assertThrows(IllegalArgumentException::class.java) { verifySignalrCandidate(root, "0.1.0", expected) }
            Files.delete(file)
            assertThrows(IllegalArgumentException::class.java) { verifySignalrCandidate(root, "0.1.0", null) }
            file.writeText(path)
        }
        root.resolve("maven-metadata.xml").writeText("<metadata/>")
        assertThrows(IllegalArgumentException::class.java) { verifySignalrCandidate(root, "0.1.0", null) }
    }

    /** Classify both publications together and reject even one changed file in an otherwise complete release. */
    @Test
    fun distinguishesMissingPartialPublishedAndConflictingReleases() {
        val release = verifySignalrCandidate(repository(), "0.1.0", null)
        val output = scratch.resolve("readback")
        val hashes = release.fingerprints()

        /** Serve a selected set of fixture files without making any external request. */
        fun fetch(paths: Collection<String>): PublicReleaseState =
            readReleaseFiles(release, output, hashes) { path, file ->
                if (path in paths) file.writeText(path)
                path in paths
            }

        assertEquals(PublicReleaseState.MISSING, fetch(emptyList()))
        assertEquals(PublicReleaseState.PARTIAL, fetch(release.paths.filter { "/signalr/" in it }))
        assertEquals(PublicReleaseState.PARTIAL, fetch(release.paths.drop(1)))
        assertEquals(PublicReleaseState.PUBLISHED, fetch(release.paths))
        assertEquals(release.digest(), release.at(output).digest())
        assertThrows(IllegalArgumentException::class.java) {
            readReleaseFiles(release, output, hashes) { path, file ->
                file.writeText(if (path.endsWith("signalr-spring-0.1.0.module")) "Changed" else path)
                true
            }
        }
    }

    /** Create exactly ten files, each containing its unprefixed repository-relative path as UTF-8 text. */
    private fun repository(): Path {
        val root = scratch.resolve("candidate")
        for (module in listOf("signalr", "signalr-spring")) {
            for (suffix in listOf(".jar", "-sources.jar", "-javadoc.jar", ".pom", ".module")) {
                val path = "io/github/izuloom/korda/$module/0.1.0/$module-0.1.0$suffix"
                val file = root.resolve(path)
                file.parent.createDirectories()
                file.writeText(path)
            }
        }
        return root
    }
}
