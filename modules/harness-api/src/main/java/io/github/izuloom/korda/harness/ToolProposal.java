package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import java.time.Instant;
import java.util.Map;
import java.util.Set;

/**
 * Immutable effect proposal produced by {@link ToolPreparation} and persisted alongside approval requests.
 *
 * <p>Enforces HNS-01 bounds synchronously: {@code ref} is a 1–128 ASCII identifier, {@code planDigest},
 * {@code policyDigest}, and up to 256 {@code inputs} entries are lowercase SHA-256 hex digests,
 * {@code ceilings} holds at most 32 named nonnegative limits, and {@code safeDiff} is at most 1024 UTF-8 bytes.
 *
 * @param ref scoped opaque 1–128 ASCII identifier for the prepared operation
 * @param planDigest lowercase 64-character SHA-256 hex digest of the planned effect
 * @param policyDigest lowercase 64-character SHA-256 hex digest of the evaluated policy
 * @param inputs immutable set of at most 256 lowercase SHA-256 hex input content digests
 * @param ceilings immutable map of at most 32 non-blank resource ceiling names to nonnegative limits
 * @param expiresAt UTC expiry instant for the proposal
 * @param safeDiff sanitized UTF-8 display summary of at most 1024 bytes
 */
public record ToolProposal(
        String ref,
        String planDigest,
        String policyDigest,
        Set<String> inputs,
        Map<String, Long> ceilings,
        Instant expiresAt,
        String safeDiff) {
    /**
     * Validates identifier, SHA-256 digests, collection cardinality limits, nonnegative ceilings, and 1024-byte {@code safeDiff}.
     *
     * @throws NullPointerException if any component or collection element/entry is null
     * @throws IllegalArgumentException if {@code ref} is not a valid ID, any digest is not lowercase SHA-256,
     *         {@code inputs} exceeds 256 entries, {@code ceilings} exceeds 32 entries or has negative values,
     *         or {@code safeDiff} exceeds 1024 UTF-8 bytes or contains unpaired surrogates
     */
    public ToolProposal {
        Validation.requireId(ref, "ref");
        Validation.requireSha256(planDigest, "planDigest");
        Validation.requireSha256(policyDigest, "policyDigest");
        inputs = Validation.copySet(inputs, "inputs");
        if (inputs.size() > 256) {
            throw new IllegalArgumentException("inputs must contain at most 256 digests");
        }
        for (String digest : inputs) {
            Validation.requireSha256(digest, "inputs element");
        }
        ceilings = Validation.copyNonNegativeLongMap(ceilings, "ceilings");
        if (ceilings.size() > 32) {
            throw new IllegalArgumentException("ceilings must contain at most 32 entries");
        }
        Validation.requireNonNull(expiresAt, "expiresAt");
        Validation.requireUtf8MaxBytes(safeDiff, 1024, "safeDiff");
    }
}
