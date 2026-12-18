package io.github.izuloom.korda.harness.adk.internal.skill;

import io.github.izuloom.korda.harness.CallContext;
import io.github.izuloom.korda.harness.Cursor;
import io.github.izuloom.korda.harness.Page;
import io.github.izuloom.korda.harness.SkillBinding;
import io.github.izuloom.korda.harness.SkillSelection;
import io.github.izuloom.korda.harness.SkillSummary;
import io.github.izuloom.korda.harness.Skills;
import io.github.izuloom.korda.harness.adk.internal.AdkChecks;
import io.github.izuloom.korda.skills.Activation;
import io.github.izuloom.korda.skills.Scope;
import io.github.izuloom.korda.skills.SkillCatalog;
import io.github.izuloom.korda.skills.SkillException;
import io.github.izuloom.korda.skills.SkillHeader;
import io.github.izuloom.korda.skills.SkillId;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Read-and-activation bridge projecting a borrowed {@link SkillCatalog} into the HNS {@link Skills}
 * service port (AD-5).
 *
 * <p>Never closes the borrowed {@link SkillCatalog}, never grants tool execution rights upon skill
 * activation, and maps {@link SkillException} failures to safe {@link io.github.izuloom.korda.harness.HarnessException}
 * codes.</p>
 */
public final class SkillBridge implements Skills {
    private final SkillCatalog catalog;
    private final ConcurrentHashMap<ActivationKey, Activation> activations = new ConcurrentHashMap<>();

    /** Constructs a bridge over a borrowed {@link SkillCatalog}. */
    public SkillBridge(SkillCatalog catalog) {
        this.catalog = AdkChecks.requireNonNull(catalog, "catalog");
    }

    /** {@inheritDoc} */
    @Override
    public CompletionStage<Page<SkillSummary>> list(Cursor cursor, CallContext caller) {
        AdkChecks.requireNonNull(cursor, "cursor");
        AdkChecks.requireNonNull(caller, "caller");
        Scope scope = toSkillScope(caller);
        return catalog.discover(scope).handle((headers, err) -> {
            if (err != null) {
                throw mapSkillError(err, caller.requestId());
            }
            List<SkillSummary> summaries = new ArrayList<>(headers.size());
            for (SkillHeader h : headers) {
                SkillId id = h.id();
                ActivationKey ak = new ActivationKey(caller.namespace(), caller.subject(), id);
                Activation live = activations.get(ak);
                long rev = live != null ? live.revision() : 0L;
                SkillSelection sel = new SkillSelection(id.origin(), id.name(), id.version(), h.digest(), rev);
                summaries.add(new SkillSummary(sel, h.description(), live != null));
            }
            return new Page<>(List.copyOf(summaries), Optional.empty(), 0L);
        });
    }

    /** {@inheritDoc} */
    @Override
    public CompletionStage<SkillBinding> activate(SkillSelection selection, CallContext caller) {
        AdkChecks.requireNonNull(selection, "selection");
        AdkChecks.requireNonNull(caller, "caller");
        Scope scope = toSkillScope(caller);
        SkillId id = new SkillId(selection.origin(), selection.name(), selection.version());
        return catalog.resolve(id, selection.digest(), scope)
                .thenCompose(resolved -> catalog.activate(resolved, selection.expectedRevision(), scope))
                .handle((activation, err) -> {
                    if (err != null) {
                        throw mapSkillError(err, caller.requestId());
                    }
                    activations.put(new ActivationKey(
                            caller.namespace(), caller.subject(), id), activation);
                    return new SkillBinding(selection, activation.revision(), caller.grantRevision());
                });
    }

    /** {@inheritDoc} */
    @Override
    public CompletionStage<String> instructions(SkillSelection selection, CallContext caller) {
        AdkChecks.requireNonNull(selection, "selection");
        AdkChecks.requireNonNull(caller, "caller");
        SkillId id = new SkillId(selection.origin(), selection.name(), selection.version());
        Activation live = activations.get(new ActivationKey(
                caller.namespace(), caller.subject(), id));
        if (live == null) {
            return CompletableFuture.failedFuture(
                    AdkChecks.failure("NOT_FOUND", "Skill is not activated for caller", false, caller.requestId()));
        }
        return catalog.read(live, "SKILL.md", toSkillScope(caller)).handle((buf, err) -> {
            if (err != null) {
                throw mapSkillError(err, caller.requestId());
            }
            ByteBuffer dup = buf.asReadOnlyBuffer();
            byte[] bytes = new byte[dup.remaining()];
            dup.get(bytes);
            return new String(bytes, StandardCharsets.UTF_8);
        });
    }

    /** {@inheritDoc} */
    @Override
    public CompletionStage<Long> disable(SkillSelection selection, CallContext caller) {
        AdkChecks.requireNonNull(selection, "selection");
        AdkChecks.requireNonNull(caller, "caller");
        SkillId id = new SkillId(selection.origin(), selection.name(), selection.version());
        return catalog.disable(id, selection.expectedRevision(), toSkillScope(caller)).handle((rev, err) -> {
            if (err != null) {
                throw mapSkillError(err, caller.requestId());
            }
            activations.remove(new ActivationKey(
                    caller.namespace(), caller.subject(), id));
            return rev;
        });
    }

    /** Converts an HNS {@link CallContext} into a {@code skills} {@link Scope}. */
    private static Scope toSkillScope(CallContext caller) {
        return new Scope(
                caller.namespace(),
                caller.subject(),
                caller.scopes(),
                caller.grantRevision());
    }

    /** Maps {@link SkillException} and unexpected failures to safe {@link io.github.izuloom.korda.harness.HarnessException}. */
    private static RuntimeException mapSkillError(Throwable err, String traceId) {
        Throwable cur = err;
        while (cur != null) {
            if (cur instanceof SkillException se) {
                return AdkChecks.failure(se.code().name(), "Skill catalog operation failed", false, traceId);
            }
            cur = cur.getCause();
        }
        return AdkChecks.failure("UNAVAILABLE", "Skill catalog unavailable", false, traceId);
    }

    /** Per-caller activation map key. */
    private record ActivationKey(String namespace, String subject, SkillId skillId) {}
}
