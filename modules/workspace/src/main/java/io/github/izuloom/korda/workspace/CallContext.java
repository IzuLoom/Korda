package io.github.izuloom.korda.workspace;

import io.github.izuloom.korda.workspace.internal.SegmentRules;
import java.time.Instant;
import java.util.Set;

/**
 * Trusted caller metadata carrying subject, bounded opaque scopes, correlation identifiers,
 * earliest UTC deadline, and immutable replay key.
 *
 * <p>An empty scope set confers no rights. Values in this context are references and never prove
 * authority on their own.
 *
 * @param subject opaque nonempty UTF-8 subject identifier (1 to 256 bytes, no controls)
 * @param scopes immutable set of up to 256 opaque scope tokens
 * @param traceId correlation trace identifier (1 to 128 ASCII identifier characters)
 * @param requestId correlation request identifier (1 to 128 ASCII identifier characters)
 * @param deadline earliest UTC deadline at whole millisecond precision
 * @param idempotencyKey immutable replay key (1 to 256 UTF-8 bytes, no controls)
 */
public record CallContext(
        String subject,
        Set<String> scopes,
        String traceId,
        String requestId,
        Instant deadline,
        String idempotencyKey) {
    /**
     * Validates every context field and defensively copies {@code scopes}.
     *
     * @throws NullPointerException if any component or scope entry is null
     * @throws IllegalArgumentException if any field violates token, ID, scope-count, or whole-millisecond rules
     */
    public CallContext {
        SegmentRules.requireOpaqueToken(subject, "subject");
        scopes = SegmentRules.validateAndCopyScopes(scopes);
        SegmentRules.requireId(traceId, "traceId");
        SegmentRules.requireId(requestId, "requestId");
        SegmentRules.requireWholeMillis(deadline, "deadline");
        SegmentRules.requireOpaqueToken(idempotencyKey, "idempotencyKey");
    }

    /**
     * Renders this call context in redacted form without exposing subject, scopes, or keys.
     *
     * @return {@code "CallContext[redacted]"}
     */
    @Override
    public final String toString() {
        return "CallContext[redacted]";
    }
}
