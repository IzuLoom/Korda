package io.github.izuloom.korda.signalr.internal.runtime.session;

import io.github.izuloom.korda.signalr.HubException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;

/**
 * Canonical SR-RUN wire error strings and safe public {@link HubException} message filtering.
 * Never exposes stack traces, infrastructure exceptions, claims, identifiers, or peer error text.
 */
final class HubErrorMessages {

    /** Wire error when a target name does not match any registered hub method. */
    static final String UNKNOWN_TARGET = "Unknown hub method.";

    /** Wire error when a unary invocation hits a stream target or a stream invocation hits a unary target. */
    static final String MODE_MISMATCH = "Invocation mode mismatch.";

    /** Wire error when a live invocation ID or upload stream ID collides with an existing active identifier. */
    static final String IDENTIFIER_IN_USE = "Identifier already in use.";

    /** Wire error when argument count, upload count, or argument codec decoding fails. */
    static final String INVALID_ARGUMENTS = "Invalid hub arguments.";

    /** Wire error when invocation authorization returns false, throws, or sees a stale identity revision. */
    static final String INVOCATION_DENIED = "Invocation denied.";

    /** Wire error when bounded session capacity or application executor admission is exhausted. */
    static final String HUB_BUSY = "Hub is busy.";

    /** Wire error when a unary invocation is cancelled via CancelInvocation before completion. */
    static final String INVOCATION_CANCELLED = "Invocation cancelled.";

    /** Generic wire error for unexpected handler, codec, publisher, or oversized HubException failures. */
    static final String INVOCATION_FAILED = "Hub invocation failed.";

    /** Generic wire Close error text for fatal protocol, internal, timeout, overload, or init failures. */
    static final String CONNECTION_ERROR_CLOSE = "Connection closed with an error.";

    /** Maximum UTF-8 byte length permitted for an explicit public {@link HubException} wire message. */
    static final int MAX_HUB_EXCEPTION_UTF8_BYTES = 1_024;

    /** Prevents instantiation of this static error-string utility. */
    private HubErrorMessages() {}

    /**
     * Maps an application handler or stream failure to its sanitized SignalR wire error string.
     * Only an explicit {@link HubException} carrying a non-empty single-line message of at most
     * 1,024 UTF-8 bytes is forwarded; every other throwable maps to {@link #INVOCATION_FAILED}.
     *
     * @param throwable raw failure thrown or signaled by application code
     * @return sanitized non-empty wire error string
     */
    static String wireErrorForThrowable(Throwable throwable) {
        Throwable current = unwrap(throwable);
        if (current instanceof HubException hubException) {
            String message = hubException.getMessage();
            if (isSafeWireHubExceptionMessage(message)) {
                return message;
            }
        }
        return INVOCATION_FAILED;
    }

    /**
     * Unwraps {@link CompletionException} and {@link ExecutionException} layers to inspect the root cause.
     *
     * @param throwable possibly wrapped failure
     * @return unwrapped cause, or {@code throwable} if unwrapped
     */
    static Throwable unwrap(Throwable throwable) {
        Throwable current = throwable;
        while ((current instanceof CompletionException || current instanceof ExecutionException)
                && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    /**
     * Validates that a {@link HubException} message is non-empty, single-line, control-free, valid Unicode
     * scalars, and at most 1,024 UTF-8 bytes.
     *
     * @param message candidate exception message
     * @return {@code true} if safe to emit on the wire
     */
    private static boolean isSafeWireHubExceptionMessage(String message) {
        if (message == null || message.isEmpty()) {
            return false;
        }
        int len = message.length();
        for (int i = 0; i < len; i++) {
            char c = message.charAt(i);
            if (c == '\r' || c == '\n' || c == '\u0085' || c == '\u2028' || c == '\u2029'
                    || Character.isISOControl(c)) {
                return false;
            }
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= len || !Character.isLowSurrogate(message.charAt(i + 1))) {
                    return false;
                }
                i++;
            } else if (Character.isLowSurrogate(c)) {
                return false;
            }
        }
        return message.getBytes(StandardCharsets.UTF_8).length <= MAX_HUB_EXCEPTION_UTF8_BYTES;
    }
}
