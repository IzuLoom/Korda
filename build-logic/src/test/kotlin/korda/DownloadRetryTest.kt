package korda

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Exercises download classification and the configured delays without waiting on the network. */
class DownloadRetryTest {
    /** Two temporary failures are followed by a third attempt with two-minute intervals. */
    @Test
    fun ciRetriesUntilSuccess() {
        val delays = mutableListOf<Long>()
        val attempts = mutableListOf<Int>()
        val result = retryDownload("fixture", ci = true, pause = { delays.add(it) }) {
            attempts.add(it)
            if (it < 3) throw TransientDownloadException("HTTP 429")
            "downloaded"
        }
        assertEquals("downloaded", result)
        assertEquals(listOf(1, 2, 3), attempts)
        assertEquals(listOf(120_000L, 120_000L), delays)
    }

    /** Exhaustion preserves the cause and skips any delay after the final attempt. */
    @Test
    fun retriesStopAfterThreeAttempts() {
        val delays = mutableListOf<Long>()
        val original = TransientDownloadException("HTTP 503")
        val failure = assertThrows(IllegalStateException::class.java) {
            retryDownload("fixture", ci = true, pause = { delays.add(it) }) { throw original }
        }
        assertEquals("Download retries exhausted for fixture", failure.message)
        assertSame(original, failure.cause)
        assertEquals(listOf(120_000L, 120_000L), delays)
    }

    /** Checksum and other permanent errors fail on the first attempt. */
    @Test
    fun verificationFailuresAreNotRetried() {
        val original = IllegalStateException("Incorrect SHA-256")
        val observed = assertThrows(IllegalStateException::class.java) {
            retryDownload("fixture", ci = true, pause = { error("Unexpected retry") }) { throw original }
        }
        assertSame(original, observed)
    }

    /** Native package managers and Git report statuses using different text. */
    @Test
    fun gitAndCargoDistinguishTransientFailures() {
        assertTrue(isTransientDownloadFailure("fatal: The requested URL returned error: 503"))
        assertTrue(isTransientDownloadFailure("failed to get successful HTTP response, got 429"))
        assertTrue(isTransientDownloadFailure("[28] Timeout was reached"))
        assertFalse(isTransientDownloadFailure("fatal: The requested URL returned error: 404"))
        assertFalse(isTransientDownloadFailure("the lock file needs to be updated but --locked was passed"))
    }

    /** A peer closing the TLS stream early is retryable. Certificate and protocol failures are permanent. */
    @Test
    fun distinguishesTruncatedTlsDownloadsFromVerificationFailures() {
        assertTrue(isTransientDownloadFailure(
            "curl: (35) TLS connect error: error:0A000126:SSL routines::unexpected eof while reading",
        ))
        assertFalse(isTransientDownloadFailure("curl: (35) TLS connect error: wrong version number"))
        assertFalse(isTransientDownloadFailure("curl: (60) SSL certificate problem: unable to get local issuer certificate"))
    }

    /** Only a Maven dependency transfer may trigger a retry after that process has failed. */
    @Test
    fun mavenRequiresAnArtifactTransferFailure() {
        assertTrue(isTransientMavenDownloadFailure(
            "Could not transfer artifact test:fixture:pom:1.0 from/to central (https://repo.maven.apache.org/maven2): " +
                "status code: 429, reason phrase: Too Many Requests",
        ))
        assertFalse(isTransientMavenDownloadFailure(
            "Could not transfer artifact test:fixture:pom:1.0 from/to central: status code: 401",
        ))
        assertFalse(isTransientMavenDownloadFailure("Compilation failure: method timed out"))
    }
}
