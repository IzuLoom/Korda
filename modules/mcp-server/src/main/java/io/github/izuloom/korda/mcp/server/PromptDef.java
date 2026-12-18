package io.github.izuloom.korda.mcp.server;

import io.github.izuloom.korda.mcp.server.internal.ServerChecks;
import java.util.Objects;
import java.util.Set;

/**
 * Immutable definition of an explicitly registered MCP prompt requiring an exact set of named
 * arguments.
 *
 * @param name unique case-sensitive MCP name matching {@code [A-Za-z0-9_.-]{1,128}}
 * @param description bounded UTF-8 prompt description of at most 2048 bytes
 * @param requiredArguments unmodifiable set of at most 16 distinct MCP argument names
 */
public record PromptDef(String name, String description, Set<String> requiredArguments) {

    /**
     * Validates prompt name, description byte length, and argument names, snapshotting
     * {@code requiredArguments} into an unmodifiable set.
     *
     * @throws NullPointerException if any component or argument name element is null
     * @throws IllegalArgumentException if any name, description, or argument count exceeds bounds
     */
    public PromptDef {
        ServerChecks.requireMcpName(name, "name");
        ServerChecks.requireBoundedUtf8(description, "description", ServerChecks.MAX_DESCRIPTION_BYTES, true);
        Objects.requireNonNull(requiredArguments, "requiredArguments");
        Set<String> snapshot = Set.copyOf(requiredArguments);
        if (snapshot.size() > ServerChecks.MAX_PROMPT_ARGS) {
            throw new IllegalArgumentException("requiredArguments must contain at most 16 names");
        }
        for (String arg : snapshot) {
            ServerChecks.requireMcpName(arg, "requiredArgument");
        }
        requiredArguments = snapshot;
    }

    /**
     * Returns only the simple type name so prompt metadata stays redacted in logs.
     *
     * @return the constant string {@code "PromptDef"}
     */
    @Override
    public final String toString() {
        return "PromptDef";
    }
}
