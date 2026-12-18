package io.github.izuloom.korda.sandbox;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * Immutable versioned durable control record stored in a {@link LeaseJournal}.
 *
 * <p>Requires {@code revision >= 1}, consistent {@code id} across {@code status} and optional
 * {@code receipt}, immutable {@code creationFingerprint}, and a 64-character lowercase hex
 * {@code launchIntentDigest} once a launch intent has been committed.
 *
 * @param id opaque sandbox lease identifier
 * @param revision positive monotone CAS revision ({@code >= 1})
 * @param status committed lifecycle status snapshot for {@code id}
 * @param hostBuild opaque host build fingerprint bound to this reservation
 * @param decisionDigest 64-character lowercase hex SHA-256 digest of the issued policy decision
 * @param owner opaque owner nonce of the process currently fenced as authority
 * @param groupIdentity verified host group identity (or preallocated reservation key while {@link Phase#PLANNED})
 * @param creationFingerprint 64-character lowercase hex immutable creation fingerprint
 * @param launchIntentDigest optional 64-character lowercase hex launch intent digest
 * @param heartbeat UTC millisecond instant of the last recorded heartbeat or transition
 * @param receipt optional committed cleanup receipt for {@code id}
 */
public record LeaseEntry(
        String id,
        long revision,
        Status status,
        String hostBuild,
        String decisionDigest,
        String owner,
        String groupIdentity,
        String creationFingerprint,
        Optional<String> launchIntentDigest,
        Instant heartbeat,
        Optional<CleanupReceipt> receipt) {

    /**
     * Validates identifiers, positive revision, cross-field sandbox ID consistency, digests, and
     * whole-millisecond heartbeat precision.
     *
     * @throws NullPointerException if any component is null
     * @throws IllegalArgumentException if revision, identifiers, digests, or ID consistency fail
     */
    public LeaseEntry {
        SandboxValidation.requireId(id, "id");
        if (revision < 1L) {
            throw new IllegalArgumentException("lease revision must be >= 1");
        }
        Objects.requireNonNull(status, "status");
        if (!id.equals(status.sandboxId())) {
            throw new IllegalArgumentException("status.sandboxId must match LeaseEntry.id");
        }
        SandboxValidation.requireId(hostBuild, "hostBuild");
        SandboxValidation.requireHex64(decisionDigest, "decisionDigest");
        SandboxValidation.requireId(owner, "owner");
        SandboxValidation.requireId(groupIdentity, "groupIdentity");
        SandboxValidation.requireHex64(creationFingerprint, "creationFingerprint");
        Objects.requireNonNull(launchIntentDigest, "launchIntentDigest");
        if (launchIntentDigest.isPresent()) {
            SandboxValidation.requireHex64(launchIntentDigest.get(), "launchIntentDigest");
        }
        SandboxValidation.requireWholeMillis(heartbeat, "heartbeat");
        Objects.requireNonNull(receipt, "receipt");
        if (receipt.isPresent() && !id.equals(receipt.get().sandboxId())) {
            throw new IllegalArgumentException("receipt.sandboxId must match LeaseEntry.id");
        }
    }

    /**
     * Renders this lease entry in redacted form.
     *
     * @return {@code "LeaseEntry[redacted]"}
     */
    @Override
    public final String toString() {
        return "LeaseEntry[redacted]";
    }
}
