package korda

import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.net.http.HttpTimeoutException

private val retryableDownloadStatus = setOf(408, 429, 500, 502, 503, 504)
private val remoteStatus = Regex(
    """(?:returned error|status code(?: was)?|http(?: error)?(?:/[0-9.]+)?|, got)\s*[:=]?\s*(\d{3})\b""",
    RegexOption.IGNORE_CASE,
)
private val connectionFailure = Regex(
    "timed out|timeout was reached|could not resolve host|temporary failure in name resolution|" +
        "connection reset|connection refused|connection aborted|early EOF|remote end hung up unexpectedly|" +
        "stream error in the HTTP/2 framing layer|unexpected EOF while reading",
    RegexOption.IGNORE_CASE,
)

/** Signals that a transfer can be repeated without retrying verification or other work. */
internal class TransientDownloadException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

/** Recognizes temporary HTTP errors from a read-only request. */
internal fun isTransientDownloadStatus(code: Int): Boolean = code in retryableDownloadStatus

/** Recognizes temporary network failures reported by a command that downloads files. */
internal fun isTransientDownloadFailure(diagnostics: String): Boolean =
    remoteStatus.findAll(diagnostics).any { isTransientDownloadStatus(it.groupValues[1].toInt()) } ||
        connectionFailure.containsMatchIn(diagnostics)

/** Recognizes network I/O errors without treating local filesystem or TLS errors as temporary. */
internal fun isTransientDownloadIoFailure(failure: IOException): Boolean = when (failure) {
    is EOFException, is ConnectException, is SocketTimeoutException, is HttpTimeoutException, is UnknownHostException -> true
    is SocketException -> connectionFailure.containsMatchIn(failure.message.orEmpty())
    else -> failure.cause is EOFException
}

/** Checks only Maven transport errors so compilation failures pass through unchanged. */
internal fun isTransientMavenDownloadFailure(diagnostics: String): Boolean =
    diagnostics.lineSequence().any {
        it.contains("Could not transfer artifact", ignoreCase = true) && isTransientDownloadFailure(it)
    }

/** Selects the two-minute delay used by CI while preserving the short local delay. */
private fun ciDownloadRetries(): Boolean = System.getenv("CI").equals("true", ignoreCase = true)

/** Repeats a read-only transfer up to twice after an explicitly transient failure. */
internal fun <T> retryDownload(
    description: String,
    ci: Boolean = ciDownloadRetries(),
    pause: (Long) -> Unit = Thread::sleep,
    transfer: (Int) -> T,
): T {
    var attempt = 1
    while (true) {
        try {
            return transfer(attempt)
        } catch (failure: TransientDownloadException) {
            if (attempt == 3) throw IllegalStateException("Download retries exhausted for $description", failure)
            val delaySeconds = if (ci) 120L else attempt.toLong()
            System.err.println("Download failed for $description. Retrying in $delaySeconds seconds (attempt ${attempt + 1}/3).")
            pause(delaySeconds * 1000)
            attempt++
        }
    }
}

/** Reports a failed read-only native fetch with the subprocess's original diagnostics. */
internal fun NativeResult.requireDownloadSuccess(description: String) {
    if (code == 0) return
    val diagnostics = "$stdout\n$stderr"
    val message = "$description failed ($code)\n${diagnostics.takeLast(10000)}"
    if (isTransientDownloadFailure(diagnostics)) throw TransientDownloadException(message)
    error(message)
}
