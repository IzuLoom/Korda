package io.github.izuloom.korda.device;

import java.util.Objects;
import java.util.Optional;

/**
 * Target selection policy passed to {@link RouteResolver} before approval.
 *
 * <p>{@link Mode#FIXED} requires a present {@code fixed} endpoint. {@link Mode#LOCAL} and
 * {@link Mode#AUTO} require an empty {@code fixed} optional.
 *
 * @param mode routing selection mode
 * @param fixed exact target endpoint when {@code mode == Mode.FIXED}, otherwise empty
 */
public record Selection(Mode mode, Optional<Endpoint> fixed) {
    /**
     * Supported endpoint selection strategies.
     */
    public enum Mode {
        /** Selects the authenticated invoking application incarnation from its host origin lease. */
        LOCAL,
        /** Selects an exact explicitly specified target endpoint. */
        FIXED,
        /** Selects the lexically first authorized endpoint matching the capability before approval. */
        AUTO
    }

    /**
     * Validates non-null components and mode-to-endpoint consistency.
     *
     * @throws NullPointerException if {@code mode} or {@code fixed} is null
     * @throws IllegalArgumentException if {@code fixed} presence disagrees with {@code mode}
     */
    public Selection {
        Objects.requireNonNull(mode, "mode");
        Objects.requireNonNull(fixed, "fixed");
        if (mode == Mode.FIXED) {
            if (fixed.isEmpty()) {
                throw new IllegalArgumentException("FIXED selection requires an explicit target endpoint");
            }
        } else if (fixed.isPresent()) {
            throw new IllegalArgumentException(mode + " selection must not specify a fixed endpoint");
        }
    }

    /**
     * Returns a sanitized type-name representation omitting target endpoint metadata.
     *
     * @return {@code "Selection"}
     */
    @Override
    public final String toString() {
        return "Selection";
    }
}
