package io.github.izuloom.korda.execution;

import io.github.izuloom.korda.execution.internal.Validation;

/**
 * Immutable catalog tool reference binding a registered tool identifier to its content digest.
 *
 * <p>Tool references never carry raw filesystem paths or PATH search tokens.
 *
 * @param toolId registered catalog tool identifier (1 to 128 ASCII identifier characters)
 * @param digest 64-character lowercase hexadecimal SHA-256 content digest
 */
public record ToolRef(String toolId, String digest) {
    /**
     * Validates the tool identifier and lowercase SHA-256 content digest.
     *
     * @throws NullPointerException if {@code toolId} or {@code digest} is null
     * @throws IllegalArgumentException if {@code toolId} or {@code digest} is malformed
     */
    public ToolRef {
        Validation.requireId(toolId, "toolId");
        Validation.requireHex64(digest, "digest");
    }

    /**
     * Renders this tool reference in redacted form.
     *
     * @return {@code "ToolRef[redacted]"}
     */
    @Override
    public final String toString() {
        return "ToolRef[redacted]";
    }
}
