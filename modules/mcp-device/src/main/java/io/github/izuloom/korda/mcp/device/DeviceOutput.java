package io.github.izuloom.korda.mcp.device;

import io.github.izuloom.korda.mcp.Block;
import io.github.izuloom.korda.mcp.Outcome;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Immutable wire output carrier for {@code mcp.invoke} v1 carrying the terminal MCP
 * {@link Outcome}, snapshotted content {@link Block} list, optional structured JSON object, and
 * optional verified opaque receipt identifier.
 *
 * <p>Encoded in declaration order ({@code outcome}, {@code content}, optional
 * {@code structuredJson}, optional {@code receiptId}) omitting absent optionals. {@link #toString()}
 * returns only {@code "DeviceOutput"}.
 *
 * @param outcome terminal MCP operational outcome
 * @param content unmodifiable list of 0..64 non-null content blocks
 * @param structuredJson optional non-empty JSON object string matching declared output schema
 * @param receiptId optional verified opaque receipt ID matching {@code [A-Za-z0-9_-]{1,128}}
 */
public record DeviceOutput(
        Outcome outcome,
        List<Block> content,
        Optional<String> structuredJson,
        Optional<String> receiptId) {

    /** Maximum permitted content blocks per result. */
    private static final int MAX_BLOCKS = 64;

    /**
     * Validates non-null fields, defensively snapshots {@code content}, and checks optional field
     * shapes synchronously before I/O.
     *
     * @throws NullPointerException if any component or content element is null
     * @throws IllegalArgumentException if {@code content} exceeds 64 blocks or an optional field
     *     is malformed
     */
    public DeviceOutput {
        Objects.requireNonNull(outcome, "outcome");
        Objects.requireNonNull(content, "content");
        List<Block> snapshot = List.copyOf(content);
        if (snapshot.size() > MAX_BLOCKS) {
            throw new IllegalArgumentException("content must contain at most 64 blocks");
        }
        Objects.requireNonNull(structuredJson, "structuredJson");
        if (structuredJson.isPresent()) {
            DeviceInput.validateNonEmptyScalarUnicode(structuredJson.get(), "structuredJson");
        }
        Objects.requireNonNull(receiptId, "receiptId");
        if (receiptId.isPresent()) {
            DeviceInput.validateOpaqueId(receiptId.get(), "receiptId");
        }
        content = snapshot;
    }

    /**
     * Returns only the simple type name so tool results and receipts never leak in diagnostics.
     *
     * @return the constant string {@code "DeviceOutput"}
     */
    @Override
    public final String toString() {
        return "DeviceOutput";
    }
}
