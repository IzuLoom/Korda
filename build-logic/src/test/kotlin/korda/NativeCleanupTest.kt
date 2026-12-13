package korda

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.DosFileAttributeView

/** Covers Windows Git pack copies and the order of verification and cleanup failures. */
class NativeCleanupTest {
    /** A scratch checkout can be removed while the read-only source pack stays intact. */
    @Test
    fun deletesReadOnlyPackCopyOnWindows(@TempDir temporary: Path) {
        assumeTrue(System.getProperty("os.name").startsWith("Windows", ignoreCase = true))
        val source = Files.createDirectory(temporary.resolve("original"))
        val pack = Files.writeString(source.resolve("pack-test.rev"), "fixture")
        val attributes = Files.getFileAttributeView(pack, DosFileAttributeView::class.java)
        val scratch = temporary.resolve("snapshot")
        attributes.setReadOnly(true)
        try {
            nativeCopyTree(source, scratch)
            assertTrue(Files.readAttributes(scratch.resolve(pack.fileName), "dos:readonly")["readonly"] == true)
            nativeDeleteTree(scratch)
            assertFalse(Files.exists(scratch))
            assertTrue(attributes.readAttributes().isReadOnly)
        } finally {
            attributes.setReadOnly(false)
            nativeDeleteTree(scratch)
        }
    }

    /** If a check fails, the reported failure retains any following cleanup error. */
    @Test
    fun preservesVerificationFailureWhenCleanupAlsoFails() {
        val primary = IllegalStateException("native evidence failed")
        val cleanup = IOException("cleanup failed")
        val failure = assertThrows(IllegalStateException::class.java) {
            withNativeCleanup(cleanup = { throw cleanup }) { throw primary }
        }
        assertSame(primary, failure)
        assertSame(cleanup, failure.suppressed.single())
    }

    /** If only cleanup fails, report its error instead of marking verification green. */
    @Test
    fun propagatesCleanupFailureWhenVerificationSucceeds() {
        val cleanup = IOException("cleanup failed")
        val failure = assertThrows(IOException::class.java) {
            withNativeCleanup(cleanup = { throw cleanup }) {}
        }
        assertSame(cleanup, failure)
    }
}
