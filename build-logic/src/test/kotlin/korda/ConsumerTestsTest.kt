package korda

import groovy.json.JsonOutput
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

private const val runtime = "linux-x86_64"
private const val relative = "native/libmxc_ffi.so"
private const val release = "0.2.0"
private const val nativeRelease = "1.1.0"
private val revision = "a".repeat(40)
private val payload = "controlled fixture bytes".toByteArray()

/** Verify candidate identity tests independently from the installed native toolchains. */
class ConsumerTestsTest {
    /** A Git policy file next to a license must never become a runtime resource registration. */
    @Test
    fun aotInventoryMatchesOnlyPackagedFiles(@TempDir root: File) {
        val included = listOf(
            "META-INF/LICENSE", "META-INF/NOTICE", "META-INF/licenses/vendor/LICENSE",
            "META-INF/korda-mxc/$runtime/runtime.json", "META-INF/korda-mxc/$runtime/$relative"
        )
        val gitFile = "META-INF/licenses/.gitattributes"
        for (name in included + gitFile) {
            val file = root.resolve(name)
            file.parentFile.mkdirs()
            file.writeText("fixture")
        }
        val paths = nativeImageResourcePaths(root.toPath())
        assertEquals(included.toSet(), paths)
        val rows = paths.flatMap { listOf(mapOf("glob" to it), mapOf("glob" to it, "module" to consumerModule)) }
        assertEquals(included.sorted(), verifyNativeImageInventory(included, mapOf("resources" to rows)))
        val extras = rows + mapOf("glob" to gitFile)
        val failure = assertThrows(IllegalStateException::class.java) {
            verifyNativeImageInventory(included, mapOf("resources" to extras))
        }
        assertTrue(failure.message.orEmpty().contains(gitFile))
        for (invalid in listOf(rows.drop(1), rows.dropLast(1), rows + rows.first())) {
            assertThrows(IllegalStateException::class.java) {
                verifyNativeImageInventory(included, mapOf("resources" to invalid))
            }
        }
    }

    @TempDir
    lateinit var scratch: File

    /** Candidate paths support the IDE snapshot and stable versions. */
    @Test
    fun versionsAreRestrictedToPublishedCoordinates() {
        assertTrue(isConsumerVersion("0-SNAPSHOT"))
        assertTrue(isConsumerVersion("0.27.1"))
        listOf("", "../0.2.0", "0.2.0/../../escape", "00.2.0", "0.2.0-snapshot", "0.2")
            .forEach { assertFalse(isConsumerVersion(it), it) }
    }

    /** A valid candidate identifies its exact native resource bytes. */
    @Test
    fun nativeInventoryBindsTheManifestAndSharedLibrary() {
        val (jar, manifestSha) = createJar("complete.jar")
        val checked = inspectConsumerRuntime(jar, release, runtime, relative, nativeRelease, revision)
        assertEquals(ConsumerRuntimeIdentity(manifestSha, consumerHash(payload)), checked)
    }

    /** A stale manifest, modified native bytes, and a wrong source pin are each rejected. */
    @Test
    fun nativeInventoryRejectsMismatchedInputs() {
        val (untrusted, _) = createJar("changed.jar", actualLibrary = "different library".toByteArray())
        val (badIndex, _) = createJar("bad-index.jar", indexDigest = "0".repeat(64))
        val (complete, _) = createJar("complete.jar")
        assertThrows(IllegalStateException::class.java) {
            inspectConsumerRuntime(untrusted, release, runtime, relative, nativeRelease, revision)
        }
        assertThrows(IllegalStateException::class.java) {
            inspectConsumerRuntime(badIndex, release, runtime, relative, nativeRelease, revision)
        }
        assertThrows(IllegalStateException::class.java) {
            inspectConsumerRuntime(complete, release, runtime, relative, nativeRelease, "b".repeat(40))
        }
    }

    /** Preserve generic types, nullable arguments and Java keyword identifiers in generated probes. */
    @Test
    fun generateExhaustiveConsumerReferences() {
        val declarations = scratch.resolve("declarations.json")
        declarations.writeText("""
            {"symbols":[
              {"kind":"type","owner":"io.github.izuloom.korda.mxc.Mxc","signature":"public class Mxc"},
              {"kind":"method","owner":"io.github.izuloom.korda.mxc.Mxc","signature":"public static Map<String, List<Integer>> values(@Nullable Path path, byte[] source)"},
              {"kind":"method","owner":"io.github.izuloom.korda.mxc.MxcOperation","signature":"public T await()"},
              {"kind":"method","owner":"io.github.izuloom.korda.mxc.Mxc","signature":"public void when()"}
            ]}
        """.trimIndent())
        val java = scratch.resolve("java/AllPublicJava.java")
        val kotlin = scratch.resolve("kotlin/AllPublicKotlin.kt")
        assertEquals(4, writeConsumerDeclarations(declarations, java, kotlin))
        assertTrue(java.readText().contains("Map<String, List<Integer>> symbol0001(Path a0, byte[] a1)"))
        assertTrue(java.readText().contains("MxcOperation<Object> receiver"))
        assertTrue(kotlin.readText().contains("a0: Path?, a1: ByteArray): Map<String, List<Int>>"))
        assertTrue(kotlin.readText().contains("MxcOperation<Any>"))
        assertTrue(kotlin.readText().contains("receiver." + Char(96) + "when" + Char(96) + "()"))
    }

    /** Assemble a fake ZIP with the same runtime identity structure as a release candidate. */
    private fun createJar(
        name: String,
        actualLibrary: ByteArray = payload,
        indexDigest: String? = null
    ): Pair<File, String> {
        val jar = scratch.resolve(name)
        val manifest = JsonOutput.toJson(mapOf(
            "sdkVersion" to release,
            "runtimeId" to runtime,
            "nativeVersion" to nativeRelease,
            "upstreamCommit" to revision,
            "files" to listOf(mapOf("path" to relative, "role" to "shared-library", "sha256" to consumerHash(payload)))
        )).toByteArray()
        val manifestSha = consumerHash(manifest)
        val index = JsonOutput.toJson(mapOf("sdkVersion" to release,
            "runtimes" to mapOf(runtime to mapOf("manifestSha256" to (indexDigest ?: manifestSha))))).toByteArray()
        val prefix = "META-INF/korda-mxc/"
        ZipOutputStream(jar.outputStream()).use { archive ->
            mapOf(prefix + "$runtime/runtime.json" to manifest,
                prefix + "$runtime/$relative" to actualLibrary,
                prefix + "expected-runtimes.json" to index).forEach { (path, bytes) ->
                archive.putNextEntry(ZipEntry(path))
                archive.write(bytes)
                archive.closeEntry()
            }
        }
        return jar to manifestSha
    }
}
