package io.github.izuloom.korda.harness.internal.data;

import io.github.izuloom.korda.harness.AgentDriver;
import io.github.izuloom.korda.harness.CallContext;
import io.github.izuloom.korda.harness.Cursor;
import io.github.izuloom.korda.harness.Page;
import io.github.izuloom.korda.harness.SkillBinding;
import io.github.izuloom.korda.harness.SkillSelection;
import io.github.izuloom.korda.harness.SkillSummary;
import io.github.izuloom.korda.harness.Skills;
import io.github.izuloom.korda.harness.StoreScope;
import io.github.izuloom.korda.harness.internal.CanonicalJson;
import io.github.izuloom.korda.harness.internal.Validation;
import io.github.izuloom.korda.harness.internal.store.ScopeChecks;
import java.time.Clock;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Policy-enforcing {@link Skills} projection wrapper around an optional host-supplied skill catalog port.
 *
 * <p>Tracks active bindings and revocations per partition so disabling a skill immediately blocks
 * subsequent instruction reads and invalidates context snapshots referencing it.</p>
 */
public final class SkillProjection implements Skills {
    private final Optional<Skills> delegate;
    private final AgentDriver driver;
    private final Clock clock;
    private final String app;
    private final ConcurrentHashMap<String, ActiveRecord> activeSkills = new ConcurrentHashMap<>();

    /**
     * Creates a policy-enforcing {@link SkillProjection}.
     *
     * @param delegate optional host-provided skills port
     * @param driver trusted agent driver for authorization
     * @param clock borrowed UTC clock
     * @param app configured application identifier
     */
    public SkillProjection(Optional<Skills> delegate, AgentDriver driver, Clock clock, String app) {
        this.delegate = Validation.requireOptional(delegate, "delegate");
        this.driver = Validation.requireNonNull(driver, "driver");
        this.clock = Validation.requireNonNull(clock, "clock");
        this.app = Validation.requireNonBlank(app, "app");
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<Page<SkillSummary>> list(Cursor cursor, CallContext caller) {
        Validation.requireNonNull(cursor, "cursor");
        Validation.requireNonNull(caller, "caller");
        if (delegate.isEmpty()) {
            return ScopeChecks.failedStage("UNSUPPORTED", "Skills port is not configured", false, caller.traceId());
        }
        return ScopeChecks.authorize(driver, clock, "Skills.list", app, Map.of("cursor", cursor.value()), caller)
                .thenCompose(scope -> delegate.get().list(cursor, caller));
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<SkillBinding> activate(SkillSelection selection, CallContext caller) {
        Validation.requireNonNull(selection, "selection");
        Validation.requireNonNull(caller, "caller");
        if (delegate.isEmpty()) {
            return ScopeChecks.failedStage("UNSUPPORTED", "Skills port is not configured", false, caller.traceId());
        }
        return ScopeChecks.authorize(driver, clock, "Skills.activate", app, encodeSelection(selection), caller)
                .thenCompose(scope -> delegate.get().activate(selection, caller).thenApply(binding -> {
                    activeSkills.put(
                            skillKey(scope, selection),
                            new ActiveRecord(selection.digest(), binding.revision(), binding.grantRevision(), true));
                    return binding;
                }));
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<String> instructions(SkillSelection selection, CallContext caller) {
        Validation.requireNonNull(selection, "selection");
        Validation.requireNonNull(caller, "caller");
        if (delegate.isEmpty()) {
            return ScopeChecks.failedStage("UNSUPPORTED", "Skills port is not configured", false, caller.traceId());
        }
        return ScopeChecks.authorize(driver, clock, "Skills.instructions", app, encodeSelection(selection), caller)
                .thenCompose(scope -> {
                    ActiveRecord rec = activeSkills.get(skillKey(scope, selection));
                    if (rec != null && (!rec.active()
                            || !rec.digest().equals(selection.digest())
                            || rec.grantRevision() != caller.grantRevision())) {
                        return ScopeChecks.failedStage(
                                "DENIED", "Skill is disabled or bound to a different digest or grant revision",
                                false, caller.traceId());
                    }
                    return delegate.get().instructions(selection, caller).thenApply(body -> {
                        ActiveRecord after = activeSkills.get(skillKey(scope, selection));
                        if (after != null && !after.active()) {
                            throw ScopeChecks.exception("DENIED", "Skill was disabled before delivery", false, caller.traceId());
                        }
                        return Validation.requireUtf8(body, "skill instructions");
                    });
                });
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<Long> disable(SkillSelection selection, CallContext caller) {
        Validation.requireNonNull(selection, "selection");
        Validation.requireNonNull(caller, "caller");
        if (delegate.isEmpty()) {
            return ScopeChecks.failedStage("UNSUPPORTED", "Skills port is not configured", false, caller.traceId());
        }
        return ScopeChecks.authorize(driver, clock, "Skills.disable", app, encodeSelection(selection), caller)
                .thenCompose(scope -> delegate.get().disable(selection, caller).thenApply(newRev -> {
                    activeSkills.put(
                            skillKey(scope, selection),
                            new ActiveRecord(selection.digest(), newRev, caller.grantRevision(), false));
                    return newRev;
                }));
    }

    /**
     * Checks whether a skill selection has been explicitly disabled or superseded by a newer revision or grant.
     *
     * @param scope authenticated store scope
     * @param selection skill selection
     * @param grantRevision current caller grant revision
     * @return {@code true} if explicitly revoked or stale
     */
    public boolean isRevoked(StoreScope scope, SkillSelection selection, long grantRevision) {
        ActiveRecord rec = activeSkills.get(skillKey(scope, selection));
        if (rec == null) {
            return false;
        }
        return !rec.active() || !rec.digest().equals(selection.digest()) || rec.grantRevision() != grantRevision;
    }

    /**
     * Returns whether an external {@link Skills} provider is configured.
     *
     * @return {@code true} if configured
     */
    public boolean isEnabled() {
        return delegate.isPresent();
    }

    /**
     * Builds the canonical lookup key for a skill within a partition.
     *
     * @param scope store scope
     * @param selection skill selection
     * @return composite key
     */
    private static String skillKey(StoreScope scope, SkillSelection selection) {
        return ScopeChecks.partitionDigest(scope) + ":"
                + CanonicalJson.encodeStringArray(selection.origin(), selection.name(), selection.version());
    }

    /**
     * Encodes a {@link SkillSelection} into a canonical map for authorization hashing.
     *
     * @param s skill selection
     * @return canonical map
     */
    private static Map<String, Object> encodeSelection(SkillSelection s) {
        return Map.of(
                "origin", s.origin(),
                "name", s.name(),
                "version", s.version(),
                "digest", s.digest(),
                "expectedRevision", Long.toString(s.expectedRevision()));
    }

    /** Locally tracked skill activation state. */
    private record ActiveRecord(String digest, long revision, long grantRevision, boolean active) {}
}
