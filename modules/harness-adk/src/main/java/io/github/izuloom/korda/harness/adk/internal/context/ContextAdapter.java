package io.github.izuloom.korda.harness.adk.internal.context;

import com.google.adk.summarizer.EventsCompactionConfig;
import io.github.izuloom.korda.harness.CallContext;
import io.github.izuloom.korda.harness.ContextPolicy;
import io.github.izuloom.korda.harness.ContextSnapshot;
import io.github.izuloom.korda.harness.ModelCard;
import io.github.izuloom.korda.harness.ModelCatalog;
import io.github.izuloom.korda.harness.SnapshotId;
import io.github.izuloom.korda.harness.adk.internal.AdkChecks;
import io.github.izuloom.korda.harness.usage.BudgetCalculator;
import io.github.izuloom.korda.harness.usage.BudgetInput;
import io.github.izuloom.korda.harness.usage.ContextBudget;
import io.github.izuloom.korda.harness.usage.ContextComponent;
import io.github.izuloom.korda.harness.usage.Count;
import io.github.izuloom.korda.harness.usage.CountState;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Context budget measurement and policy-bounded compaction adapter (AD-4).
 *
 * <p>Measures context snapshots strictly through {@link BudgetCalculator#calculate(BudgetInput)}
 * using catalog-documented model limits without guessing missing limits. Provides the canonical
 * ADK {@link EventsCompactionConfig} (interval {@code 8}, overlap {@code 1}) when compaction is
 * enabled with a metered summarizer.</p>
 */
public final class ContextAdapter {
    /** Default ADK compaction turn interval per ADK-01. */
    public static final int DEFAULT_COMPACTION_INTERVAL = 8;

    /** Default ADK compaction turn overlap per ADK-01. */
    public static final int DEFAULT_COMPACTION_OVERLAP = 1;

    private final ModelCatalog catalog;
    private final Clock clock;

    /** Constructs a context adapter backed by {@code catalog} and {@code clock}. */
    public ContextAdapter(ModelCatalog catalog, Clock clock) {
        this.catalog = AdkChecks.requireNonNull(catalog, "catalog");
        this.clock = AdkChecks.requireNonNull(clock, "clock");
    }

    /**
     * Builds the canonical ADK {@link EventsCompactionConfig} for an enabled interval compaction
     * policy (8 completed turns, overlap 1).
     */
    public static EventsCompactionConfig defaultCompactionConfig() {
        return new EventsCompactionConfig(DEFAULT_COMPACTION_INTERVAL, DEFAULT_COMPACTION_OVERLAP);
    }

    /**
     * Measures the token budget of {@code snapshot} using {@link BudgetCalculator} against the
     * catalog's documented model limits.
     */
    public CompletionStage<ContextBudget> measure(ContextSnapshot snapshot, CallContext caller) {
        AdkChecks.requireNonNull(snapshot, "snapshot");
        AdkChecks.requireNonNull(caller, "caller");
        return catalog.describe(snapshot.query().model().model(), caller)
                .thenApply(card -> calculateBudget(snapshot, card, clock.instant()));
    }

    /**
     * Compacts {@code snapshot} according to {@code policy} by removing optional low-priority
     * components (never dropping protected system/current-input entries) when compaction is
     * authorized and leaving history intact if compaction is disabled.
     */
    public CompletionStage<ContextSnapshot> compact(
            ContextSnapshot snapshot, ContextPolicy policy, CallContext caller) {
        AdkChecks.requireNonNull(snapshot, "snapshot");
        AdkChecks.requireNonNull(policy, "policy");
        AdkChecks.requireNonNull(caller, "caller");
        if (!policy.allowCompaction()) {
            return CompletableFuture.completedFuture(snapshot);
        }
        List<ContextComponent> kept = new ArrayList<>();
        List<String> exclusions = new ArrayList<>(snapshot.exclusionReasons());
        for (ContextComponent comp : snapshot.components()) {
            if ("RETRIEVAL".equals(comp.kind()) || "OPTIONAL".equals(comp.kind())) {
                exclusions.add("compacted:" + comp.refId());
            } else {
                kept.add(comp);
            }
        }
        String compactedDigest = AdkChecks.sha256Utf8(
                AdkChecks.toJcs(List.of(snapshot.requestDigest(), policy.version(), kept.size())));
        return catalog.describe(snapshot.query().model().model(), caller).thenApply(card -> {
            ContextSnapshot next = new ContextSnapshot(
                    new SnapshotId("snap_" + AdkChecks.randomBase64Url(12)),
                    snapshot.query(),
                    compactedDigest,
                    kept,
                    exclusions,
                    snapshot.grantRevision(),
                    snapshot.catalogDigest(),
                    clock.instant(),
                    Optional.empty());
            ContextBudget budget = calculateBudget(next, card, clock.instant());
            return new ContextSnapshot(
                    next.id(),
                    next.query(),
                    next.requestDigest(),
                    next.components(),
                    next.exclusionReasons(),
                    next.grantRevision(),
                    next.catalogDigest(),
                    next.preparedAt(),
                    Optional.of(budget));
        });
    }

    /** Runs pure {@link BudgetCalculator#calculate(BudgetInput)} using documented model limits. */
    private static ContextBudget calculateBudget(ContextSnapshot snapshot, ModelCard card, Instant now) {
        long estimated = 0L;
        boolean allKnown = !snapshot.components().isEmpty();
        for (ContextComponent c : snapshot.components()) {
            if (!c.included()) {
                continue;
            }
            if (c.estimatedTokens().value().isPresent()) {
                estimated = Math.addExact(estimated, c.estimatedTokens().value().getAsLong());
            } else {
                allKnown = false;
            }
        }
        Count preparedInput = allKnown
                ? new Count(OptionalLong.of(estimated), CountState.ESTIMATED, "ContextAdapter", now, Optional.empty())
                : new Count(OptionalLong.empty(), CountState.UNKNOWN, "ContextAdapter", now, Optional.of("unmeasured component"));
        Count inputLimit = limitCount(card.inputLimit(), "inputLimit", now);
        Count outputLimit = limitCount(card.outputLimit(), "outputLimit", now);
        Count combinedLimit = limitCount(card.combinedLimit(), "combinedLimit", now);
        ContextPolicy policy = snapshot.query().policy();
        BudgetInput input = new BudgetInput(
                card.model(),
                snapshot.query().head(),
                inputLimit,
                outputLimit,
                combinedLimit,
                false,
                policy.reservedOutput(),
                policy.safetyMargin(),
                preparedInput,
                Optional.empty(),
                snapshot.components(),
                snapshot.requestDigest(),
                snapshot.requestDigest(),
                now,
                policy.hardLimit());
        return BudgetCalculator.calculate(input);
    }

    /** Converts an optional documented model limit into a {@link Count}. */
    private static Count limitCount(OptionalLong limit, String name, Instant now) {
        if (limit.isPresent()) {
            return new Count(limit, CountState.CONFIRMED, "ModelCard", now, Optional.empty());
        }
        return new Count(OptionalLong.empty(), CountState.UNKNOWN, "ModelCard", now, Optional.of(name + " undocumented"));
    }
}
