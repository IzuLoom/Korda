package korda

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.charset.StandardCharsets
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Verifies REL-1 canonical manifest digest, EB-03 crash/contention recovery, E8 hygiene and EB-10 immutability. */
class CandidateReadersTest {
    @TempDir
    lateinit var scratch: Path

    private val license = "MIT License\n".toByteArray(StandardCharsets.UTF_8)
    private val commit = "a".repeat(40)
    private val group = "io.github.izuloom.korda"

    /** A valid digest cannot authorize a different artifact, version, commit or publication layout. */
    @Test
    fun readerRequiresAssignedCoordinatesAndCommit() {
        val version = "0.1.0"
        val candidate = sealCandidate(
            createValidStage("workspace", version), scratch.resolve("sealed"), group,
            "workspace", version, "native", commit, license,
        )
        val opened = openSealedCandidate(candidate.root, candidate.digest)
        assertEquals(candidate, opened.requireIdentity(group, "workspace", version, "native", commit))
        assertThrows(IllegalArgumentException::class.java) {
            opened.requireIdentity("other.group", "workspace", version, "native", commit)
        }
        assertThrows(IllegalArgumentException::class.java) {
            opened.requireIdentity(group, "sandbox", version, "native", commit)
        }
        assertThrows(IllegalArgumentException::class.java) {
            opened.requireIdentity(group, "workspace", "0.2.0", "native", commit)
        }
        assertThrows(IllegalArgumentException::class.java) {
            opened.requireIdentity(group, "workspace", version, "native", "b".repeat(40))
        }
        for (profile in listOf("gradle-host", "platform")) {
            assertThrows(IllegalArgumentException::class.java) {
                opened.requireIdentity(group, "workspace", version, profile, commit)
            }
        }
        val wrongClassifiers = opened.entries.map { it.copy(classifier = "") }
        assertThrows(IllegalArgumentException::class.java) {
            opened.copy(entries = wrongClassifiers).requireIdentity(group, "workspace", version, "native", commit)
        }
    }

    /** A copied publication with renamed files must also declare the selected version in both descriptors. */
    @Test
    fun rejectsStalePomOrGradleMetadataBeforeWritingCompletionRecord() {
        for (extension in listOf("pom", "module")) {
            val stage = createValidStage("workspace", "0.1.0")
            val file = stage.resolve("io/github/izuloom/korda/workspace/0.1.0/workspace-0.1.0.$extension")
            Files.writeString(file, Files.readString(file).replace("0.1.0", "0-SNAPSHOT"))
            val output = scratch.resolve("stale-$extension")
            val failure = assertThrows(IllegalArgumentException::class.java) {
                sealCandidate(stage, output, group, "workspace", "0.1.0", "native", commit, license)
            }
            assertTrue(failure.message.orEmpty().contains("$group:workspace:0.1.0"))
            assertFalse(Files.exists(output.resolve("commit.json")))
        }
    }

    /** Rehashing noncanonical JSON or adding an unlisted top-level file must fail before signing. */
    @Test
    fun rejectsNoncanonicalManifestAndUnexpectedFiles() {
        val candidate = sealCandidate(
            createValidStage("workspace", "0.1.0"), scratch.resolve("sealed"), group,
            "workspace", "0.1.0", "native", commit, license,
        )
        val extra = Files.writeString(candidate.root.resolve("unexpected"), "stale")
        assertThrows(IllegalArgumentException::class.java) { openSealedCandidate(candidate.root, candidate.digest) }
        Files.delete(extra)
        val manifest = candidate.root.resolve("manifest.json")
        val completion = candidate.root.resolve("commit.json")
        val bytes = Files.readAllBytes(manifest) + '\n'.code.toByte()
        val digest = librarySha256(bytes)
        Files.write(manifest, bytes)
        Files.writeString(completion, Files.readString(completion).replace(candidate.digest, digest))
        val failure = assertThrows(IllegalArgumentException::class.java) { openSealedCandidate(candidate.root, digest) }
        assertTrue(failure.message.orEmpty().contains("canonical REL-1"))
    }

    /** Verifies exact REL-1 canonical CandidateSet digest vector from Korda-Design docs/libraries/release.md. */
    @Test
    fun matchesCanonicalRel1ManifestDigestVector() {
        val abcSha = librarySha256("abc".toByteArray(StandardCharsets.UTF_8))
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", abcSha)
        val manifest = canonicalCandidateManifestBytes(
            releaseId = "rel1",
            commit = "a".repeat(40),
            entries = listOf(CandidateFileEntry("x/a/1/a-1.jar", "x:a:1", "", 3L, abcSha)),
        )
        assertEquals(
            "3863eda2cf47a5dbbfb759e4a405c606ae0828eac21bac2d31d4e80d1e86129a",
            librarySha256(manifest),
        )
        val abdSha = librarySha256("abd".toByteArray(StandardCharsets.UTF_8))
        val mutated = canonicalCandidateManifestBytes(
            releaseId = "rel1",
            commit = "a".repeat(40),
            entries = listOf(CandidateFileEntry("x/a/1/a-1.jar", "x:a:1", "", 3L, abdSha)),
        )
        assertEquals(
            "12c90069d51f5648d556c416d9512959378401cda7fac0ad1f4b93d0dd2eb170",
            librarySha256(mutated),
        )
    }

    /** EB-03: interrupted writer states, length/mtime-preserving mutation, and concurrent lane reservation contention. */
    @Test
    fun eb03InterruptedWriterSilentMutationAndExclusiveContention() {
        val staged = createValidStage("workspace", "0.1.0")
        val candOut = scratch.resolve("sealed-ok")
        val sealed = sealCandidate(staged, candOut, "io.github.izuloom.korda", "workspace", "0.1.0", "native", commit, license)

        // 1. Writer dies after first file (only repository/ partial file, no manifest.json or commit.json).
        val crash1 = Files.createDirectories(scratch.resolve("crash-1"))
        Files.createDirectories(crash1.resolve("repository/io/github/izuloom/korda/workspace/0.1.0"))
        Files.writeString(crash1.resolve("repository/io/github/izuloom/korda/workspace/0.1.0/workspace-0.1.0.pom"), "<project/>")
        assertThrows(IllegalArgumentException::class.java) { openSealedCandidate(crash1, sealed.digest) }

        // 2. Writer dies after all payloads, before manifest.json and commit.json.
        val crash2 = Files.createDirectories(scratch.resolve("crash-2"))
        copyDir(sealed.repositoryRoot, crash2.resolve("repository"))
        assertThrows(IllegalArgumentException::class.java) { openSealedCandidate(crash2, sealed.digest) }

        // 3. Writer dies halfway through manifest.json (truncated manifest, no commit.json).
        val crash3 = Files.createDirectories(scratch.resolve("crash-3"))
        copyDir(sealed.repositoryRoot, crash3.resolve("repository"))
        val fullManifest = Files.readAllBytes(sealed.root.resolve("manifest.json"))
        Files.write(crash3.resolve("manifest.json"), fullManifest.copyOf(fullManifest.size / 2))
        assertThrows(IllegalArgumentException::class.java) { openSealedCandidate(crash3, sealed.digest) }

        // 4. Mutate one file without changing its length OR modification time -> rejected by SHA-256 before consumer runs.
        val mutatedDir = scratch.resolve("mutated-same-len-mtime")
        copyDir(sealed.root, mutatedDir)
        val pom = mutatedDir.resolve("repository/io/github/izuloom/korda/workspace/0.1.0/workspace-0.1.0.pom")
        val origMtime: FileTime = Files.getLastModifiedTime(pom)
        val origBytes = Files.readAllBytes(pom)
        val flipped = origBytes.copyOf()
        flipped[flipped.size - 2] = if (flipped[flipped.size - 2] == 'a'.code.toByte()) 'b'.code.toByte() else 'a'.code.toByte()
        Files.write(pom, flipped)
        Files.setLastModifiedTime(pom, origMtime)
        assertEquals(origBytes.size.toLong(), Files.size(pom))
        assertEquals(origMtime, Files.getLastModifiedTime(pom))
        assertThrows(IllegalArgumentException::class.java) { openSealedCandidate(mutatedDir, sealed.digest) }

        // 5. Two concurrent workers competing for one reserved output path -> exactly one owner and one refusal.
        val contended = scratch.resolve("contended-lane")
        val barrier = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val futures = (1..2).map {
                pool.submit(Callable {
                    barrier.await()
                    runCatching { reserveExclusiveDirectory(contended) }
                })
            }
            barrier.countDown()
            val results = futures.map { it.get() }
            assertEquals(1, results.count { it.isSuccess })
            assertEquals(1, results.count { it.exceptionOrNull() is FileAlreadyExistsException })
        } finally {
            pool.shutdownNow()
        }
    }

    /** E8 & EB-10: hygiene faults rejected before signing, default build dir rejected, post-test mutation blocks signing. */
    @Test
    fun e8HygieneAndEb10ImmutabilityControls() {
        // 1. Extra GAV in staging directory -> rejected.
        val extraGav = createValidStage("workspace", "0.1.0")
        val rogue = extraGav.resolve("io/github/izuloom/korda/rogue/0.1.0/rogue-0.1.0.pom")
        Files.createDirectories(rogue.parent)
        Files.writeString(rogue, "<project/>")
        assertThrows(IllegalArgumentException::class.java) {
            sealCandidate(extraGav, scratch.resolve("out-extra"), "io.github.izuloom.korda", "workspace", "0.1.0", "native", commit, license)
        }

        // 2. Missing sources JAR -> rejected.
        val missingSrc = createValidStage("workspace", "0.1.0")
        Files.delete(missingSrc.resolve("io/github/izuloom/korda/workspace/0.1.0/workspace-0.1.0-sources.jar"))
        assertThrows(IllegalArgumentException::class.java) {
            sealCandidate(missingSrc, scratch.resolve("out-nosrc"), "io.github.izuloom.korda", "workspace", "0.1.0", "native", commit, license)
        }

        // 3. Machine path leaked into POM -> rejected.
        val machineLeak = createValidStage("workspace", "0.1.0")
        val leakPom = machineLeak.resolve("io/github/izuloom/korda/workspace/0.1.0/workspace-0.1.0.pom")
        Files.writeString(leakPom, "<project><url>/home/secret-build-machine/workspace</url></project>")
        assertThrows(IllegalArgumentException::class.java) {
            sealCandidate(
                machineLeak, scratch.resolve("out-leak"), "io.github.izuloom.korda", "workspace", "0.1.0",
                "native", commit, license, forbiddenMachinePaths = listOf("/home/secret-build-machine"),
            )
        }

        // 4. Conflicting LICENSE in main JAR -> rejected.
        val badLic = createValidStage("workspace", "0.1.0", licenseBytes = "Apache-2.0\n".toByteArray(StandardCharsets.UTF_8))
        assertThrows(IllegalArgumentException::class.java) {
            sealCandidate(badLic, scratch.resolve("out-lic"), "io.github.izuloom.korda", "workspace", "0.1.0", "native", commit, license)
        }

        // 5. EB-10: candidateIn inside default build directory rejected before execution.
        val validStage = createValidStage("workspace", "0.1.0")
        val defaultBuild = Files.createDirectories(scratch.resolve("module/build"))
        val insideBuild = defaultBuild.resolve("sealed-inside-build")
        val sealedInBuild = sealCandidate(validStage, insideBuild, "io.github.izuloom.korda", "workspace", "0.1.0", "native", commit, license)
        assertThrows(IllegalArgumentException::class.java) {
            openSealedCandidate(sealedInBuild.root, sealedInBuild.digest, requireOfficial = true, forbiddenDefaultBuildDir = defaultBuild)
        }

        // 6. E8/EB-10: mutate one byte after staging -> signing refuses before creating bundle or keyring.
        val validOutside = sealCandidate(validStage, scratch.resolve("sealed-outside"), "io.github.izuloom.korda", "workspace", "0.1.0", "native", commit, license)
        val jar = validOutside.repositoryRoot.resolve("io/github/izuloom/korda/workspace/0.1.0/workspace-0.1.0.jar")
        val bytes = Files.readAllBytes(jar)
        bytes[bytes.size - 1] = (bytes[bytes.size - 1].toInt() xor 0x01).toByte()
        Files.write(jar, bytes)
        val signWork = scratch.resolve("sign-work")
        assertThrows(IllegalArgumentException::class.java) { signAndReadbackCandidate(validOutside, signWork) }
        assertFalse(Files.exists(signWork.resolve("workspace-0.1.0-signed-bundle.zip")))
    }

    /** Creates a five-file fixture for [id] and [version] under a private root using [licenseBytes] verbatim. */
    private fun createValidStage(
        id: String,
        version: String,
        licenseBytes: ByteArray = license,
    ): Path {
        val dir = Files.createTempDirectory(scratch, "stage-$id-")
        val coord = Files.createDirectories(dir.resolve("io/github/izuloom/korda/$id/$version"))
        writeSimpleZip(coord.resolve("$id-$version.jar"), mapOf("META-INF/MANIFEST.MF" to "Manifest-Version: 1.0\r\n\r\n".toByteArray(), "META-INF/LICENSE" to licenseBytes))
        writeSimpleZip(coord.resolve("$id-$version-sources.jar"), mapOf("A.java" to "class A {}".toByteArray()))
        writeSimpleZip(coord.resolve("$id-$version-javadoc.jar"), mapOf("index.html" to "<html/>".toByteArray()))
        Files.writeString(coord.resolve("$id-$version.pom"), "<project><groupId>io.github.izuloom.korda</groupId><artifactId>$id</artifactId><version>$version</version></project>")
        Files.writeString(coord.resolve("$id-$version.module"), """{"formatVersion":"1.1","component":{"group":"io.github.izuloom.korda","module":"$id","version":"$version"}}""")
        return dir
    }

    /** Writes the supplied [entries] to [path], closing the archive before returning. */
    private fun writeSimpleZip(path: Path, entries: Map<String, ByteArray>) {
        ZipOutputStream(Files.newOutputStream(path)).use { zip ->
            for ((name, bytes) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
    }

    /** Copies a fixture tree from [src] to [dst] for independent destructive mutation checks. */
    private fun copyDir(src: Path, dst: Path) {
        Files.walk(src).use { stream ->
            stream.forEach { p ->
                val rel = src.relativize(p)
                val target = dst.resolve(rel)
                if (Files.isDirectory(p)) Files.createDirectories(target) else {
                    Files.createDirectories(target.parent)
                    Files.copy(p, target)
                }
            }
        }
    }
}
