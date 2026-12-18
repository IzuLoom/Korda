package io.github.izuloom.korda.execution;

import io.github.izuloom.korda.execution.internal.Validation;
import java.time.Instant;
import java.util.Set;

/**
 * Trusted domain-local caller metadata carrying subject, bounded opaque scopes, correlation
 * identifiers, UTC absolute deadline, and replay key.
 *
 * <p>An empty scope set confers no permission. Values are mapped by value from trusted host
 * context and carry no bearer credential string.
 *
 * @param subject nonempty opaque UTF-8 subject identifier (1 to 256 bytes, no controls)
 * @param scopes immutable set of up to 256 opaque scope tokens
 * @param traceId correlation trace identifier (1 to 128 ASCII identifier characters)
 * @param requestId correlation request identifier (1 to 128 ASCII identifier characters)
 * @param deadline absolute UTC operation deadline at whole millisecond precision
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
     * @throws IllegalArgumentException if any field violates token, ID, scope count, or whole-millisecond rules
     */
    public CallContext {
        Validation.requireOpaqueToken(subject, "subject");
        scopes = Validation.validateAndCopyScopes(scopes);
        Validation.requireId(traceId, "traceId");
        Validation.requireId(requestId, "requestId");
        Validation.requireWholeMillis(deadline, "deadline");
        Validation.requireOpaqueToken(idempotencyKey, "idempotencyKey");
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
