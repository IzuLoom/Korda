package io.github.izuloom.korda.signalr;

import io.github.izuloom.korda.signalr.internal.binding.ValueChecks;

/**
 * Application exception carrying an explicitly approved public single-line error message safe to transmit to clients.
 */
public final class HubException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /**
     * Constructs a hub exception with a safe, non-empty, single-line message.
     *
     * @param safeMessage non-null, non-empty single-line message containing only Unicode scalar values and no control characters
     * @throws NullPointerException if {@code safeMessage} is null
     * @throws IllegalArgumentException if {@code safeMessage} is empty, multi-line, or contains control characters or unpaired surrogates
     */
    public HubException(String safeMessage) {
        super(ValueChecks.requireSafeSingleLineMessage(safeMessage, "safeMessage"));
    }
}
