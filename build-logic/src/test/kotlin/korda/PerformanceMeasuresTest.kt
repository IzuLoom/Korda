package korda

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** Covers process exit between checking liveness and sampling Linux launcher resources. */
internal class PerformanceMeasuresTest {
    /** Distinguish a vanished process from an empty sample, including lazy directory iteration. */
    @Test
    fun exitEndsSampling() {
        val fd = "/proc/123/fd"
        for (failure in listOf(NoSuchFileException(fd), FileSystemException(fd, null, "No such process"),
            IOException("No such process"))) {
            assertNull(readProcSample<Long> { throw failure })
            assertNull(readProcSample<Long> { throw UncheckedIOException(failure) })
        }
        assertEquals(0L, readProcSample { 0L })
    }

    /** Preserve access-denied accounting and propagate unexpected reader failures. */
    @Test
    fun otherFailuresAreNotProcessExit() {
        for (failure in listOf(AccessDeniedException("/proc/123/fd"), IOException("Input/output error"),
            FileSystemException("/proc/123/status", null, "Too many open files"))) {
            assertSame(failure, assertThrows(IOException::class.java) { readProcSample<Long> { throw failure } })
            assertSame(failure, assertThrows(IOException::class.java) {
                readProcSample<Long> { throw UncheckedIOException(failure) }
            })
        }
    }

    /** Reap a real child after opening its status file but before the first read. */
    @Test
    @EnabledOnOs(OS.LINUX)
    fun childExitsBetweenOpenAndRead() {
        val child = ProcessBuilder("/bin/cat").start()
        val proc = Path.of("/proc", child.pid().toString())
        try {
            Files.newInputStream(proc.resolve("status")).use { status ->
                child.outputStream.close()
                check(child.waitFor(5, TimeUnit.SECONDS))
                assertEquals(0, child.exitValue())
                assertNull(readProcSample { status.read() })
                assertNull(readProcSample { Files.list(proc.resolve("fd")).use { it.count() } })
            }
        } finally {
            if (child.isAlive) child.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
        }
    }
}
