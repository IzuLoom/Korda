package io.github.izuloom.korda.skills;

import io.github.izuloom.korda.skills.internal.Catalog;
import java.util.Objects;
import java.util.concurrent.Executor;

/**
 * Static factory entry point for opening isolated {@link SkillCatalog} instances.
 */
public final class SkillCatalogs {
    /** Prevents instantiation of this static factory class. */
    private SkillCatalogs() {
        throw new AssertionError("No instances");
    }

    /**
     * Opens a new {@link SkillCatalog} borrowing the supplied source, trust policy, and I/O
     * executor.
     *
     * <p>All arguments are borrowed and remain host-owned: closing the returned catalog never
     * closes {@code source} or shuts down {@code io}. Each activation uses a fresh issuer nonce.
     * Handles are valid only with the issuing catalog and the original authorization snapshot.
     *
     * @param source host-supplied read-only skill snapshot source
     * @param trust host-supplied trust and provenance policy
     * @param io bounded executor on which all blocking source operations execute
     * @return a new open {@link SkillCatalog}
     * @throws NullPointerException if any argument is null
     */
    public static SkillCatalog open(SkillSource source, TrustPolicy trust, Executor io) {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(trust, "trust");
        Objects.requireNonNull(io, "io");
        return new Catalog(source, trust, io);
    }
}
