package io.github.izuloom.korda.skills;

import io.github.izuloom.korda.skills.internal.SkillValidation;
import java.util.Objects;

/**
 * Unchecked exception signaling a stable, sanitized skill catalog failure.
 *
 * <p>Use {@link #getMessage()} for the sanitized diagnostic text. Messages must contain only safe
 * identifiers and error summaries and must never include source paths, scripts, or tokens.
 */
public final class SkillException extends RuntimeException {
    private static final long serialVersionUID = 1L;
    /** Stable failure category identifying the cause of this skill error. */
    private final SkillError code;

    /**
     * Constructs a skill exception with a stable error code and sanitized diagnostic message.
     *
     * @param code non-null stable error category
     * @param safeMessage nonblank sanitized diagnostic message excluding paths, scripts, and tokens
     * @throws NullPointerException if {@code code} or {@code safeMessage} is null
     * @throws IllegalArgumentException if {@code safeMessage} is blank or contains NUL or unpaired
     *     surrogates
     */
    public SkillException(SkillError code, String safeMessage) {
        super(SkillValidation.requireSafeMessage(safeMessage));
        this.code = Objects.requireNonNull(code, "code");
    }

    /**
     * Returns the stable {@link SkillError} category for this failure.
     *
     * @return the non-null error category
     */
    public SkillError code() {
        return code;
    }
}
