package korda

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

/** Exercise release acceptance against synthetic data without credentials, external tools or network access. */
class ReleaseControlsTest {
    @TempDir
    lateinit var scratch: Path

    /** Require a canonical stable version and keep the audited bootstrap read only. */
    @Test
    fun refusesInvalidOrImmutableReleaseVersions() {
        assertEquals("0.2.0", stableReleaseVersion("0.2.0"))
        assertEquals("12.34.56", stableReleaseVersion("12.34.56"))
        for (version in listOf("", "0.1.0", "0-SNAPSHOT", "0.2.0-SNAPSHOT", "1.2.3-rc.1", "1.2.3+build",
            "v1.2.3", "1.2", "01.2.3", "1.02.3", "1.2.03", "1.2.3\n", "../1.2.3")) {
            assertThrows(IllegalArgumentException::class.java, { stableReleaseVersion(version) }, version)
        }
    }

    /** A copy keeps the approved digest and changing any one of the four files changes it. */
    @Test
    fun fingerprintsEveryPublishedFile() {
        val original = candidate()
        val digest = original.digest()
        val copy = original.copyTo(scratch.resolve("copied"))
        assertEquals(digest, copy.digest())
        assertEquals(original.fingerprints(), copy.fingerprints())
        for (path in copy.paths) {
            val file = copy.repository.resolve(path)
            val contents = Files.readAllBytes(file)
            file.writeText("A different payload for $path")
            assertNotEquals(digest, copy.digest(), path)
            Files.write(file, contents)
            assertEquals(digest, copy.digest(), path)
        }
    }

    /** Reject missing files and any sidecars or metadata that the consumers did not approve. */
    @Test
    fun requiresExactlyFourMavenArtifacts() {
        val product = candidate()
        val extra = product.mainJar.resolveSibling("maven-metadata.xml")
        extra.writeText("<metadata/>")
        assertThrows(IllegalArgumentException::class.java) { product.fingerprints() }
        Files.delete(extra)
        Files.delete(product.mainJar)
        assertThrows(IllegalArgumentException::class.java) { product.digest() }
    }

    /** A changed candidate must fail before a signing directory or bundle is created. */
    @Test
    fun refusesToStartSigningForChangedBytes() {
        val product = candidate()
        val digest = product.digest()
        product.mainJar.writeText("Changed after consumer validation")
        val bundle = scratch.resolve("rehearsal").resolve("bundle.zip")
        val signing = scratch.resolve("signing")
        assertThrows(IllegalArgumentException::class.java) {
            signRelease(product, digest, bundle, rehearsal = true, workRoot = signing)
        }
        assertFalse(Files.exists(signing))
        assertFalse(Files.exists(bundle.parent))
    }

    /** A valid receipt binds the four artifacts, platform libraries and execution modes on each supported host. */
    @Test
    fun acceptsMatchingReceipts() {
        val product = candidate()
        for (runtime in listOf("linux-x86_64", "macos-aarch64", "windows-x86_64")) {
            verifyReleaseReceipt(product, product.fingerprints(), runtime, identity, receipt(product, runtime))
        }
    }

    /** Fail when receipts substitute a different version, Maven artifact, runtime or set of test results. */
    @Test
    fun rejectsIncompleteOrSubstitutedReceipts() {
        val product = candidate()
        val runtime = "linux-x86_64"
        val record = receipt(product, runtime)
        val files = product.fingerprints()
        val jar = product.mainJar.fileName.toString()
        val changes = mapOf(
            "version" to "0.2.1",
            "runtimeId" to "macos-aarch64",
            "files" to (files + (jar to "3".repeat(64))),
            "javaModes" to listOf("classpath"),
            "nativeImageModes" to listOf("JPMS", "JPMS"),
            "kotlinExecuted" to false,
            "gradleExecuted" to false,
            "runtimeManifestSha256" to "3".repeat(64),
            "loadedNativeSha256" to "3".repeat(64),
        )
        for ((field, value) in changes) {
            assertThrows(IllegalArgumentException::class.java, {
                verifyReleaseReceipt(product, files, runtime, identity, record + (field to value))
            }, field)
        }
        assertThrows(IllegalArgumentException::class.java) {
            verifyReleaseReceipt(product, files, runtime, identity, record - "nativeImageModes")
        }
    }

    /** Desktop C ABI and SDK parity must come from the same embedded library and JAR. */
    @Test
    fun requiresExactDesktopParity() {
        val product = candidate()
        val runtime = "windows-x86_64"
        val record = receipt(product, runtime)
        val files = product.fingerprints()
        assertThrows(IllegalArgumentException::class.java) {
            verifyReleaseReceipt(product, files, runtime, identity, record - "platformParity")
        }
        val original = record.getValue("platformParity") as Map<*, *>
        for (changed in listOf("jarSha256", "librarySha256")) {
            assertThrows(IllegalArgumentException::class.java) {
                verifyReleaseReceipt(product, files, runtime, identity,
                    record + ("platformParity" to (original + (changed to "8".repeat(64)))))
            }
        }
    }

    /** Check that archive inventory rejects a filename outside its logical root. */
    @Test
    fun rejectsUnsafeArchiveEntries() {
        val archive = scratch.resolve("invalid.zip")
        ZipOutputStream(Files.newOutputStream(archive)).use { output ->
            output.putNextEntry(ZipEntry("../outside"))
            output.write("Synthetic fixture".toByteArray())
            output.closeEntry()
        }
        ZipFile(archive.toFile()).use { input ->
            assertThrows(IllegalArgumentException::class.java) { releaseZipFiles(input) }
        }
    }

    /** Create a Maven layout whose four artifact hashes can be checked independently. */
    private fun candidate(): ReleaseArtifacts =
        ReleaseArtifacts(scratch.resolve("candidate"), "io.github.izuloom.korda", "mxc", "0.2.0").also {
            for (path in it.paths) {
                val file = it.repository.resolve(path)
                file.parent.createDirectories()
                file.writeText("Synthetic payload for $path")
            }
        }

    private val identity = mapOf("manifestSha256" to "1".repeat(64), "nativeSha256" to "2".repeat(64))

    /** Describe successful isolated consumers for a fixture runtime. */
    private fun receipt(product: ReleaseArtifacts, runtime: String): Map<String, Any> {
        val hashes = product.fingerprints()
        val modes = listOf("classpath", "JPMS")
        return mapOf(
            "runtimeId" to runtime, "version" to product.version, "files" to hashes,
            "javaModes" to modes, "nativeImageModes" to modes, "kotlinExecuted" to true, "gradleExecuted" to true,
            "runtimeManifestSha256" to identity.getValue("manifestSha256"),
            "loadedNativeSha256" to identity.getValue("nativeSha256"),
            "platformParity" to if (runtime == "linux-x86_64") emptyMap() else mapOf(
                "runtime" to runtime, "jarSha256" to hashes.getValue(product.mainJar.fileName.toString()),
                "librarySha256" to identity.getValue("nativeSha256"),
            ),
        )
    }
}
