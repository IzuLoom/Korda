package io.github.izuloom.korda.mcp.client.internal;

import io.github.izuloom.korda.mcp.Identity;
import io.github.izuloom.korda.mcp.Profile;
import io.github.izuloom.korda.mcp.client.ChildTarget;
import io.github.izuloom.korda.mcp.client.HttpTarget;
import io.github.izuloom.korda.mcp.client.ServerSpec;
import java.util.Objects;
import java.util.Set;

/**
 * Immutable security partition and peer generation identity created for each {@code connect} call.
 *
 * @param generation unique opaque peer generation token
 * @param origin configured origin identifier
 * @param profile negotiated protocol profile
 * @param domain identity authority domain
 * @param subjectRef identity subject reference
 * @param scopes snapshotted identity scope set
 * @param policyEpoch identity policy epoch
 * @param credentialRef credential reference or approved child spec identifier
 */
public record Partition(
        String generation,
        String origin,
        Profile profile,
        String domain,
        String subjectRef,
        Set<String> scopes,
        long policyEpoch,
        String credentialRef) {

    /** Validates partition fields and snapshots scopes immutably. */
    public Partition {
        Objects.requireNonNull(generation, "generation");
        Objects.requireNonNull(origin, "origin");
        Objects.requireNonNull(profile, "profile");
        Objects.requireNonNull(domain, "domain");
        Objects.requireNonNull(subjectRef, "subjectRef");
        scopes = Set.copyOf(Objects.requireNonNull(scopes, "scopes"));
        Objects.requireNonNull(credentialRef, "credentialRef");
    }

    /**
     * Creates a fresh unique security partition bound to {@code spec}.
     *
     * @param spec caller server specification
     * @return fresh partition with unique generation token
     */
    public static Partition create(ServerSpec spec) {
        Identity id = spec.identity();
        String credRef = switch (spec.transport()) {
            case HttpTarget h -> h.credentialRef();
            case ChildTarget c -> c.approvedSpecId();
        };
        return new Partition(
                ClientChecks.randomToken192(),
                spec.origin(),
                spec.profile(),
                id.domain(),
                id.subjectRef(),
                id.scopes(),
                id.policyEpoch(),
                credRef);
    }

    /** Returns only the simple type name to keep partition details redacted. */
    @Override
    public final String toString() {
        return "Partition";
    }
}
