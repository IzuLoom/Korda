package korda

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** EB-02 verification for multi-release JAR floor selection, malformed headers and byte immutability. */
class FloorInspectionTest {
    @TempDir
    lateinit var scratch: Path

    /** Synthesizes base 61, versions/21 65 and versions/25 69; verifies 61/65/69, floor 21 rejection and non-MR fallback. */
    @Test
    fun eb02MultiReleaseSelectionAndFloorEnforcement() {
        val jar = scratch.resolve("mr-valid.jar")
        writeJar(
            jar,
            multiRelease = true,
            entries = listOf(
                "pkg/Demo.class" to classBytes(major = 61),
                "META-INF/versions/21/pkg/Demo.class" to classBytes(major = 65),
                "META-INF/versions/25/pkg/Demo.class" to classBytes(major = 69),
            ),
        )
        val originalSha = streamHashRegularFile(jar).second

        val r17 = inspectJarFloor(jar, 17)
        val r21 = inspectJarFloor(jar, 21)
        val r25 = inspectJarFloor(jar, 25)
        assertTrue(r17.multiRelease)
        assertEquals(61, r17.classes.getValue("pkg/Demo.class").majorVersion)
        assertEquals(65, r21.classes.getValue("pkg/Demo.class").majorVersion)
        assertEquals(69, r25.classes.getValue("pkg/Demo.class").majorVersion)
        assertEquals(originalSha, streamHashRegularFile(jar).second)

        // Set the versions/21 entry to major 69 -> reject floor 21, leave floors 17 and 25 valid.
        val bad21 = scratch.resolve("mr-bad21.jar")
        writeJar(
            bad21,
            multiRelease = true,
            entries = listOf(
                "pkg/Demo.class" to classBytes(major = 61),
                "META-INF/versions/21/pkg/Demo.class" to classBytes(major = 69),
                "META-INF/versions/25/pkg/Demo.class" to classBytes(major = 69),
            ),
        )
        val bad21Sha = streamHashRegularFile(bad21).second
        assertThrows(IllegalArgumentException::class.java) { inspectJarFloor(bad21, 21) }
        assertEquals(61, inspectJarFloor(bad21, 17).classes.getValue("pkg/Demo.class").majorVersion)
        assertEquals(69, inspectJarFloor(bad21, 25).classes.getValue("pkg/Demo.class").majorVersion)
        assertEquals(bad21Sha, streamHashRegularFile(bad21).second)

        // Remove Multi-Release: true -> expect base major 61 in all three floors.
        val nonMr = scratch.resolve("non-mr.jar")
        writeJar(
            nonMr,
            multiRelease = false,
            entries = listOf(
                "pkg/Demo.class" to classBytes(major = 61),
                "META-INF/versions/21/pkg/Demo.class" to classBytes(major = 69),
                "META-INF/versions/25/pkg/Demo.class" to classBytes(major = 69),
            ),
        )
        val nonMrSha = streamHashRegularFile(nonMr).second
        for (floor in listOf(17, 21, 25)) {
            val report = inspectJarFloor(nonMr, floor)
            assertFalse(report.multiRelease)
            assertEquals(61, report.classes.getValue("pkg/Demo.class").majorVersion)
        }
        assertEquals(nonMrSha, streamHashRegularFile(nonMr).second)
    }

    /** Rejects duplicate logical paths, 7-byte headers, bad magic and preview minor 65535 without modifying bytes. */
    @Test
    fun eb02RejectsDuplicatePathsTruncatedHeaderAndPreviewMinor() {
        // 1. Duplicate logical path via aliased version directory (021 vs 21).
        val dupLogical = scratch.resolve("dup-logical.jar")
        writeJar(
            dupLogical,
            multiRelease = true,
            entries = listOf(
                "pkg/Demo.class" to classBytes(major = 61),
                "META-INF/versions/21/pkg/Demo.class" to classBytes(major = 65),
                "META-INF/versions/021/pkg/Demo.class" to classBytes(major = 65),
            ),
        )
        val dupSha = streamHashRegularFile(dupLogical).second
        assertThrows(IllegalArgumentException::class.java) { inspectJarFloor(dupLogical, 21) }
        assertEquals(dupSha, streamHashRegularFile(dupLogical).second)

        // 2. Seven-byte truncated class header.
        val shortJar = scratch.resolve("short.jar")
        writeJar(shortJar, multiRelease = false, entries = listOf("pkg/Short.class" to byteArrayOf(0xCA.toByte(), 0xFE.toByte(), 0xBA.toByte(), 0xBE.toByte(), 0, 0, 0)))
        val shortSha = streamHashRegularFile(shortJar).second
        assertThrows(IllegalArgumentException::class.java) { inspectJarFloor(shortJar, 25) }
        assertEquals(shortSha, streamHashRegularFile(shortJar).second)

        // 3. Preview bytecode minor = 65535.
        val previewJar = scratch.resolve("preview.jar")
        writeJar(previewJar, multiRelease = false, entries = listOf("pkg/Preview.class" to classBytes(major = 69, minor = 65535)))
        val previewSha = streamHashRegularFile(previewJar).second
        assertThrows(IllegalArgumentException::class.java) { inspectJarFloor(previewJar, 25) }
        assertEquals(previewSha, streamHashRegularFile(previewJar).second)

        // 4. Invalid CAFEBABE magic.
        val badMagic = scratch.resolve("bad-magic.jar")
        writeJar(badMagic, multiRelease = false, entries = listOf("pkg/Bad.class" to byteArrayOf(0, 1, 2, 3, 0, 0, 0, 61)))
        val badMagicSha = streamHashRegularFile(badMagic).second
        assertThrows(IllegalArgumentException::class.java) { inspectJarFloor(badMagic, 25) }
        assertEquals(badMagicSha, streamHashRegularFile(badMagic).second)
    }

    private fun classBytes(major: Int, minor: Int = 0): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0xCA.toByte(), 0xFE.toByte(), 0xBA.toByte(), 0xBE.toByte()))
        out.write((minor ushr 8) and 0xFF)
        out.write(minor and 0xFF)
        out.write((major ushr 8) and 0xFF)
        out.write(major and 0xFF)
        return out.toByteArray()
    }

    private fun writeJar(target: Path, multiRelease: Boolean, entries: List<Pair<String, ByteArray>>) {
        val manifest = buildString {
            append("Manifest-Version: 1.0\r\n")
            if (multiRelease) append("Multi-Release: true\r\n")
            append("\r\n")
        }.toByteArray(StandardCharsets.UTF_8)
        ZipOutputStream(Files.newOutputStream(target)).use { zip ->
            zip.putNextEntry(ZipEntry("META-INF/MANIFEST.MF"))
            zip.write(manifest)
            zip.closeEntry()
            for ((name, bytes) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
    }
}
