package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import java.time.Instant;
import java.util.Map;
import java.util.Set;

/**
 * Immutable retrieval query specification supplied to {@link Retrieval} and {@link Retriever}.
 *
 * <p>The requested {@code topK} is bounded to {@code [1, 100]}. The raw {@code query} string is redacted
 * from {@link #toString()} to prevent raw user content leakage into diagnostics.
 *
 * @param query non-blank UTF-8 search query string, redacted in {@link #toString()}
 * @param sources immutable set of candidate source references to search
 * @param scopes immutable set of non-blank authorization or collection scope filters
 * @param filters immutable map of structured query filter key-value pairs
 * @param topK requested result count, within {@code [1, 100]}
 * @param deadline UTC instant by which retrieval must complete
 * @param transferAllowed whether cross-boundary source transfer is permitted for this query
 */
public record QuerySpec(
        String query,
        Set<SourceRef> sources,
        Set<String> scopes,
        Map<String, String> filters,
        int topK,
        Instant deadline,
        boolean transferAllowed) {
    /**
     * Validates non-blank {@code query}, bounds {@code topK} to {@code [1, 100]}, and defensively copies collections.
     *
     * @throws NullPointerException if any component or collection element is null
     * @throws IllegalArgumentException if {@code query} or any scope is blank, {@code filters} is invalid,
     *         or {@code topK} is outside {@code [1, 100]}
     */
    public QuerySpec {
        Validation.requireNonBlank(query, "query");
        sources = Validation.copySet(sources, "sources");
        scopes = Validation.copySet(scopes, "scopes");
        for (String scope : scopes) {
            Validation.requireNonBlank(scope, "scopes element");
        }
        filters = Validation.copyStringMap(filters, "filters");
        Validation.requireRange(topK, 1, 100, "topK");
        Validation.requireNonNull(deadline, "deadline");
    }

    /**
     * Returns a diagnostic string with the raw search query redacted.
     *
     * @return safe string representation omitting the query text
     */
    @Override
    public final String toString() {
        return "QuerySpec[query=<redacted>, sources=" + sources
                + ", scopes=" + scopes
                + ", filters=" + filters
                + ", topK=" + topK
                + ", deadline=" + deadline
                + ", transferAllowed=" + transferAllowed + "]";
    }
}
