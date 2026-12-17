package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Immutable bounded outcome returned by a {@link ToolHandler} and projected to the model.
 *
 * <p>{@code modelText} is strictly valid UTF-8 of at most 16 KiB (16,384 bytes). Both {@code value}
 * and {@code modelText} are redacted from {@link #toString()} to avoid leaking user or tool content.
 *
 * @param <O> structured typed tool output value
 * @param status terminal or ambiguous tool outcome status
 * @param value optional structured output value conforming to {@link ToolDefinition#output()}, redacted in {@link #toString()}
 * @param modelText bounded UTF-8 projection for the model (at most 16,384 UTF-8 bytes), redacted in {@link #toString()}
 * @param artifacts immutable list of authorized version-specific artifact identifiers produced by the tool
 * @param sources immutable list of grounded source citations referenced by the tool output
 * @param resources immutable map of non-blank resource metric names to nonnegative consumption amounts
 * @param receiptId optional non-blank external execution receipt identifier
 * @param truncated whether {@code modelText} was truncated to fit its byte budget
 * @param retry retry safety classification governing any subsequent retry policy
 */
public record ToolResult<O>(
        ToolStatus status,
        Optional<O> value,
        String modelText,
        List<ArtifactId> artifacts,
        List<Citation> sources,
        Map<String, Long> resources,
        Optional<String> receiptId,
        boolean truncated,
        RetryClass retry) {
    /**
     * Validates non-null components, enforces valid UTF-8 on {@code modelText}, validates nonnegative
     * resource counters and non-blank {@code receiptId} when present, and defensively copies collections.
     *
     * @throws NullPointerException if any component or collection element/entry is null
     * @throws IllegalArgumentException if {@code modelText} contains unpaired surrogates,
     *         {@code resources} contains blank keys or negative values, or {@code receiptId} is present and blank
     */
    public ToolResult {
        Validation.requireNonNull(status, "status");
        Validation.requireOptional(value, "value");
        Validation.requireUtf8(modelText, "modelText");
        artifacts = Validation.copyList(artifacts, "artifacts");
        sources = Validation.copyList(sources, "sources");
        resources = Validation.copyNonNegativeLongMap(resources, "resources");
        Validation.requireOptional(receiptId, "receiptId");
        receiptId.ifPresent(r -> Validation.requireNonBlank(r, "receiptId"));
        Validation.requireNonNull(retry, "retry");
    }

    /**
     * Returns a diagnostic string with both {@code value} and {@code modelText} redacted.
     *
     * @return safe string representation omitting raw tool output content
     */
    @Override
    public final String toString() {
        return "ToolResult[status=" + status
                + ", value=" + (value.isPresent() ? "<redacted>" : "Optional.empty")
                + ", modelText=<redacted>"
                + ", artifacts=" + artifacts
                + ", sources=" + sources
                + ", resources=" + resources
                + ", receiptId=" + receiptId
                + ", truncated=" + truncated
                + ", retry=" + retry + "]";
    }
}
