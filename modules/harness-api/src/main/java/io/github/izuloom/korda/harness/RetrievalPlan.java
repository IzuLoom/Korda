package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import java.util.List;

/**
 * Immutable authorized execution plan for a retrieval query produced by {@link Retrieval#plan(QuerySpec, CallContext)}.
 *
 * <p>Binds the original {@link QuerySpec}, the authorized source list, the SHA-256 policy digest, and
 * the grant revision evaluated when the plan was constructed.
 *
 * @param query validated retrieval query specification
 * @param authorizedSources immutable ordered list of sources authorized for this query
 * @param policyDigest lowercase 64-character SHA-256 hex digest of the active retrieval policy
 * @param grantRevision nonnegative caller grant revision evaluated during planning
 */
public record RetrievalPlan(
        QuerySpec query,
        List<SourceRef> authorizedSources,
        String policyDigest,
        long grantRevision) {
    /**
     * Validates non-null components, lowercase SHA-256 {@code policyDigest}, nonnegative {@code grantRevision},
     * and defensively copies {@code authorizedSources}.
     *
     * @throws NullPointerException if {@code query}, {@code authorizedSources}, any element, or {@code policyDigest} is null
     * @throws IllegalArgumentException if {@code policyDigest} is not valid SHA-256 hex or {@code grantRevision} is negative
     */
    public RetrievalPlan {
        Validation.requireNonNull(query, "query");
        authorizedSources = Validation.copyList(authorizedSources, "authorizedSources");
        Validation.requireSha256(policyDigest, "policyDigest");
        Validation.requireNonNegative(grantRevision, "grantRevision");
    }
}
