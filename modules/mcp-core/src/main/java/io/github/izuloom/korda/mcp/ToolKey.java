package io.github.izuloom.korda.mcp;

import io.github.izuloom.korda.mcp.internal.ValueChecks;

/**
 * Immutable compound key pinning a tool's authenticated origin, exact case-sensitive name, and
 * immutable version.
 *
 * <p>For unversioned upstream tools, {@code version} is the lowercase hex SHA-256 of the framed
 * UTF-8 input and output schema pair (each prefixed with its unsigned 32-bit big-endian byte
 * count, with four zero bytes for an absent output schema). Tools must never be resolved by name
 * alone.
 *
 * @param origin opaque origin identifier matching {@code [A-Za-z0-9_-]{1,128}}
 * @param name exact case-sensitive tool name matching {@code [A-Za-z0-9_.-]{1,128}}
 * @param version immutable non-blank version token matching {@code [A-Za-z0-9_.-]{1,128}}
 */
public record ToolKey(String origin, String name, String version) {

    /**
     * Validates that origin, name, and version are non-null and conform to identifier constraints.
     *
     * @throws NullPointerException if any component is null
     * @throws IllegalArgumentException if any component is empty, too long, or contains invalid characters
     */
    public ToolKey {
        ValueChecks.requireOpaqueId(origin, "origin");
        ValueChecks.requireToolName(name, "name");
        ValueChecks.requireToolName(version, "version");
    }

    /**
     * Returns only the simple type name to prevent leaking tool metadata in diagnostic text.
     *
     * @return the constant string {@code "ToolKey"}
     */
    @Override
    public final String toString() {
        return "ToolKey";
    }
}
