package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import java.time.Instant;
import java.util.Set;

/**
 * Host-authenticated caller context carried into every harness operation for authorization,
 * tracing, deadline propagation, and idempotency.
 *
 * <p>Sensitive identity and authorization fields are redacted by {@link #toString()}.</p>
 *
 * @param subject non-blank authenticated subject identifier
 * @param namespace non-blank tenancy or partition namespace
 * @param scopes immutable set of non-blank authorization scopes granted to the caller
 * @param grantRevision nonnegative monotonic grant revision used for reauthorization
 * @param requestId case-sensitive request identifier (1 to 128 ASCII identifier characters)
 * @param traceId case-sensitive distributed trace identifier (1 to 128 ASCII identifier characters)
 * @param deadline UTC instant after which the call must time out
 * @param idempotencyKey case-sensitive caller idempotency key (1 to 128 ASCII identifier characters)
 */
public record CallContext(
        String subject,
        String namespace,
        Set<String> scopes,
        long grantRevision,
        String requestId,
        String traceId,
        Instant deadline,
        String idempotencyKey) {

    /** Validates all caller context fields and defensively copies the scopes set. */
    public CallContext {
        Validation.requireNonBlank(subject, "subject");
        Validation.requireNonBlank(namespace, "namespace");
        scopes = Validation.copySet(scopes, "scopes");
        for (String scope : scopes) {
            Validation.requireNonBlank(scope, "scopes element");
        }
        Validation.requireNonNegative(grantRevision, "grantRevision");
        Validation.requireId(requestId, "requestId");
        Validation.requireId(traceId, "traceId");
        Validation.requireNonNull(deadline, "deadline");
        Validation.requireId(idempotencyKey, "idempotencyKey");
    }

    /**
     * Returns a redacted diagnostic representation that omits subject, scopes, and idempotency key.
     *
     * @return a redacted string summary of this call context
     */
    @Override
    public final String toString() {
        return "CallContext[subject=<redacted>"
                + ", namespace=" + namespace
                + ", scopes=<redacted:" + scopes.size() + ">"
                + ", grantRevision=" + grantRevision
                + ", requestId=" + requestId
                + ", traceId=" + traceId
                + ", deadline=" + deadline
                + ", idempotencyKey=<redacted>]";
    }
}
