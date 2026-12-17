package io.github.izuloom.korda.mcp;

import io.github.izuloom.korda.mcp.internal.ValueChecks;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Immutable terminal result of a tool invocation containing its operational {@link Outcome},
 * ordered content blocks, optional structured JSON object, and optional verified receipt ID.
 *
 * <p>Construction snapshots {@code content} into an unmodifiable list of at most 64 blocks and
 * validates optional field shapes. Serialized size caps (256 KiB), wire block consistency, and
 * declared output schema compliance are enforced by {@link McpValidation#result(ToolDef, ToolResult)}.
 * {@code receiptId} must originate from a verified mapping and never from untrusted content.
 *
 * @param outcome terminal operational outcome
 * @param content ordered list of at most 64 non-null content blocks; may be empty for refusal or unknown
 * @param structuredJson optional raw JSON object payload required on {@link Outcome#SUCCESS} when
 *     an output schema is declared
 * @param receiptId optional verified opaque receipt identifier matching {@code [A-Za-z0-9_-]{1,128}}
 */
public record ToolResult(
        Outcome outcome,
        List<Block> content,
        Optional<String> structuredJson,
        Optional<String> receiptId) {

    /**
     * Validates non-null fields, snapshots {@code content} (at most 64 blocks), and checks optional
     * structured text and receipt identifier shapes.
     *
     * @throws NullPointerException if any component or content element is null
     * @throws IllegalArgumentException if {@code content} exceeds 64 blocks, {@code structuredJson}
     *     is empty or contains an unpaired surrogate, or {@code receiptId} is malformed
     */
    public ToolResult {
        Objects.requireNonNull(outcome, "outcome");
        Objects.requireNonNull(content, "content");
        List<Block> snapshot = List.copyOf(content);
        if (snapshot.size() > ValueChecks.MAX_RESULT_BLOCKS) {
            throw new IllegalArgumentException("content must contain at most 64 blocks");
        }
        Objects.requireNonNull(structuredJson, "structuredJson");
        if (structuredJson.isPresent()) {
            ValueChecks.requireNonEmptyWellFormed(structuredJson.get(), "structuredJson");
        }
        Objects.requireNonNull(receiptId, "receiptId");
        if (receiptId.isPresent()) {
            ValueChecks.requireOpaqueId(receiptId.get(), "receiptId");
        }
        content = snapshot;
    }

    /**
     * Returns only the simple type name so tool outputs and receipts never leak in diagnostics.
     *
     * @return the constant string {@code "ToolResult"}
     */
    @Override
    public final String toString() {
        return "ToolResult";
    }
}
