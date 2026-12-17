package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import io.github.izuloom.korda.harness.usage.ContextBudget;
import io.github.izuloom.korda.harness.usage.ContextComponent;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Immutable prepared request context snapshot recording included components, exclusions, digests,
 * grant revision, and optional measured token budget.
 *
 * @param id the unique snapshot identifier
 * @param query the context query from which this snapshot was built
 * @param requestDigest lowercase SHA-256 hex digest of the canonical request payload
 * @param components immutable ordered list of context components included or evaluated
 * @param exclusionReasons immutable ordered list of non-blank reasons explaining excluded items
 * @param grantRevision nonnegative caller grant revision bound at preparation time
 * @param catalogDigest lowercase SHA-256 hex digest of the active tool and model catalog view
 * @param preparedAt UTC instant when this snapshot was prepared
 * @param budget optional measured token budget for this exact snapshot
 */
public record ContextSnapshot(
        SnapshotId id,
        ContextQuery query,
        String requestDigest,
        List<ContextComponent> components,
        List<String> exclusionReasons,
        long grantRevision,
        String catalogDigest,
        Instant preparedAt,
        Optional<ContextBudget> budget) {

    /** Validates all snapshot fields, digests, and defensively copies lists synchronously. */
    public ContextSnapshot {
        Validation.requireNonNull(id, "id");
        Validation.requireNonNull(query, "query");
        Validation.requireSha256(requestDigest, "requestDigest");
        components = Validation.copyList(components, "components");
        exclusionReasons = Validation.copyList(exclusionReasons, "exclusionReasons");
        for (String reason : exclusionReasons) {
            Validation.requireNonBlank(reason, "exclusionReasons element");
        }
        Validation.requireNonNegative(grantRevision, "grantRevision");
        Validation.requireSha256(catalogDigest, "catalogDigest");
        Validation.requireNonNull(preparedAt, "preparedAt");
        Validation.requireOptional(budget, "budget");
    }
}
