package io.github.izuloom.korda.release;

import io.github.izuloom.korda.release.internal.Validation;
import java.util.Map;
import java.util.Objects;

/**
 * One resolved scenario entry pairing its key, normalized effective settings, and per-field
 * provenance origins.
 *
 * <p>{@code origins} contains exactly the eleven {@link Settings} field names mapped to origin
 * tokens {@code defaults}, {@code annotation}, {@code profile}, or {@code override}, optionally
 * suffixed with {@code /level}, {@code /once}, or {@code /absent}. Instances are immutable and
 * thread-safe, with standard component-based {@code equals}, {@code hashCode}, and
 * {@code toString}.
 *
 * @param key resolved scenario key
 * @param effective normalized effective settings
 * @param origins unmodifiable map of all eleven settings field names to provenance tokens
 */
public record Resolved(ScenarioKey key, Settings effective, Map<String, String> origins) {

    /**
     * Validates components, checks all eleven field origins, and copies {@code origins} into an
     * unmodifiable snapshot.
     *
     * @param key resolved scenario key
     * @param effective normalized effective settings
     * @param origins provenance map covering all eleven Settings components
     * @throws NullPointerException if any argument or map entry is null
     * @throws IllegalArgumentException if {@code origins} keys or tokens are invalid
     */
    public Resolved {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(effective, "effective");
        origins = Validation.copyMap(origins, "origins");
        if (!origins.keySet().equals(Validation.SETTINGS_KEYS)) {
            throw new IllegalArgumentException("origins must contain exactly the eleven Settings field names");
        }
        for (Map.Entry<String, String> entry : origins.entrySet()) {
            Validation.requireOriginToken(entry.getValue(), entry.getKey());
        }
    }
}
