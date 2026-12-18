package io.github.izuloom.korda.mcp.server;

import io.github.izuloom.korda.mcp.server.internal.ServerChecks;

/**
 * Immutable prompt message carrying an untrusted plain-text payload attributed to either
 * {@code user} or {@code assistant}.
 *
 * @param role exact lowercase role ({@code user} or {@code assistant})
 * @param text well-formed UTF-8 plain text of at most 65536 bytes before wire escaping
 */
public record Message(String role, String text) {

    /**
     * Validates the exact lowercase role and UTF-8 text byte budget.
     *
     * @throws NullPointerException if {@code role} or {@code text} is null
     * @throws IllegalArgumentException if {@code role} is neither {@code user} nor {@code assistant},
     *     or if {@code text} contains unpaired surrogates or exceeds 65536 UTF-8 bytes
     */
    public Message {
        ServerChecks.requirePromptRole(role);
        ServerChecks.requireBoundedUtf8(text, "text", ServerChecks.MAX_MESSAGE_TEXT_BYTES, true);
    }

    /**
     * Returns only the simple type name so prompt message text never leaks into logs.
     *
     * @return the constant string {@code "Message"}
     */
    @Override
    public final String toString() {
        return "Message";
    }
}
