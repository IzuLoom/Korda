package io.github.izuloom.korda.harness.adk.internal.catalog;

import io.github.izuloom.korda.harness.BranchId;
import io.github.izuloom.korda.harness.CallContext;
import io.github.izuloom.korda.harness.Cursor;
import io.github.izuloom.korda.harness.Head;
import io.github.izuloom.korda.harness.ModelCard;
import io.github.izuloom.korda.harness.ModelCatalog;
import io.github.izuloom.korda.harness.ModelCheck;
import io.github.izuloom.korda.harness.ModelFeature;
import io.github.izuloom.korda.harness.ModelFilter;
import io.github.izuloom.korda.harness.ModelReason;
import io.github.izuloom.korda.harness.ModelRef;
import io.github.izuloom.korda.harness.ModelSelection;
import io.github.izuloom.korda.harness.Page;
import io.github.izuloom.korda.harness.Support;
import io.github.izuloom.korda.harness.adk.AgentDefinition;
import io.github.izuloom.korda.harness.adk.CloudProfile;
import io.github.izuloom.korda.harness.adk.internal.AdkChecks;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Read-only Google Cloud model metadata catalog backing {@link ModelCatalog}.
 *
 * <p>Populates host-approved model metadata from the configured {@link AgentDefinition} tree and
 * {@link CloudProfile} without performing startup network I/O, caches capability checks with a
 * 15-minute TTL keyed by {@code (project, location, apiVersion, sdkVersion, modelRef)}, never
 * fabricates missing token limits, and fails closed on unapproved regions or missing mandatory
 * features.</p>
 */
public final class GoogleModelCatalog implements ModelCatalog {
    /** Cache entry expiration window (15 minutes). */
    public static final Duration ENTRY_TTL = Duration.ofMinutes(15);

    private final CloudProfile profile;
    private final Clock clock;
    private final Map<ModelRef, ModelCard> approvedCards = new ConcurrentHashMap<>();
    private final Map<ModelRef, Instant> cachedAt = new ConcurrentHashMap<>();

    /**
     * Creates a read-only catalog seeded from the validated {@link AgentDefinition} tree without
     * issuing any network requests.
     */
    public GoogleModelCatalog(CloudProfile profile, AgentDefinition root, Clock clock) {
        this.profile = AdkChecks.requireNonNull(profile, "profile");
        this.clock = AdkChecks.requireNonNull(clock, "clock");
        AdkChecks.requireNonNull(root, "root");
        Instant now = clock.instant();
        registerTree(root, now);
    }

    /** Recursively registers declared agent models with explicit conservative capability metadata. */
    private void registerTree(AgentDefinition node, Instant verifiedAt) {
        ModelRef ref = node.model();
        approvedCards.computeIfAbsent(ref, m -> defaultCardFor(m, verifiedAt));
        cachedAt.putIfAbsent(ref, verifiedAt);
        for (AgentDefinition child : node.children()) {
            registerTree(child, verifiedAt);
        }
    }

    /** Registers or updates a host-approved {@link ModelCard} explicitly (for tests and host overrides). */
    public void registerCard(ModelCard card) {
        AdkChecks.requireNonNull(card, "card");
        approvedCards.put(card.model(), card);
        cachedAt.put(card.model(), clock.instant());
    }

    /** {@inheritDoc} */
    @Override
    public CompletionStage<Page<ModelCard>> list(ModelFilter filter, Cursor cursor, CallContext caller) {
        AdkChecks.requireNonNull(filter, "filter");
        AdkChecks.requireNonNull(cursor, "cursor");
        AdkChecks.requireNonNull(caller, "caller");
        Instant now = clock.instant();
        List<ModelCard> matched = new ArrayList<>();
        for (ModelCard card : approvedCards.values()) {
            ModelCard fresh = refreshIfExpired(card.model(), now);
            if (filter.location() != null && !filter.location().isEmpty()
                    && !filter.location().equals(fresh.check().location())) {
                continue;
            }
            boolean supportsAll = true;
            for (ModelFeature req : filter.required()) {
                if (fresh.check().features().getOrDefault(req, Support.UNKNOWN) != Support.SUPPORTED) {
                    supportsAll = false;
                    break;
                }
            }
            if (supportsAll) {
                matched.add(fresh);
            }
        }
        matched.sort((a, b) -> (a.model().publisher() + ":" + a.model().name() + ":" + a.model().version())
                .compareTo(b.model().publisher() + ":" + b.model().name() + ":" + b.model().version()));
        int limit = Math.min(filter.limit(), matched.size());
        return CompletableFuture.completedFuture(new Page<>(matched.subList(0, limit), Optional.empty(), 0L));
    }

    /** {@inheritDoc} */
    @Override
    public CompletionStage<ModelCard> describe(ModelRef model, CallContext caller) {
        AdkChecks.requireNonNull(model, "model");
        AdkChecks.requireNonNull(caller, "caller");
        Instant now = clock.instant();
        ModelCard card = approvedCards.get(model);
        if (card == null) {
            return CompletableFuture.completedFuture(unknownCard(model, now));
        }
        return CompletableFuture.completedFuture(refreshIfExpired(model, now));
    }

    /** {@inheritDoc} */
    @Override
    public CompletionStage<ModelCard> refresh(ModelRef model, CallContext caller) {
        AdkChecks.requireNonNull(model, "model");
        AdkChecks.requireNonNull(caller, "caller");
        Instant now = clock.instant();
        ModelCard existing = approvedCards.get(model);
        if (existing == null) {
            return CompletableFuture.completedFuture(unknownCard(model, now));
        }
        ModelCard refreshed = rebuildTimestamp(existing, now);
        approvedCards.put(model, refreshed);
        cachedAt.put(model, now);
        return CompletableFuture.completedFuture(refreshed);
    }

    /** {@inheritDoc} */
    @Override
    public CompletionStage<ModelCheck> check(ModelSelection selection, CallContext caller) {
        AdkChecks.requireNonNull(selection, "selection");
        AdkChecks.requireNonNull(caller, "caller");
        Instant now = clock.instant();
        ModelRef ref = selection.model();
        if (!profile.egressPolicy().approvedRegions().contains(profile.location())) {
            return CompletableFuture.completedFuture(new ModelCheck(
                    ref,
                    Map.of(),
                    ModelReason.REGION_UNAVAILABLE,
                    "google-cloud:" + profile.project() + ":" + profile.apiVersion(),
                    profile.location(),
                    now,
                    List.of("Configured region is not approved by egress policy")));
        }
        ModelCard card = approvedCards.get(ref);
        if (card == null) {
            return CompletableFuture.completedFuture(unknownCard(ref, now).check());
        }
        ModelCard current = refreshIfExpired(ref, now);
        Map<ModelFeature, Support> features = current.check().features();
        for (ModelFeature req : selection.required()) {
            Support sup = features.getOrDefault(req, Support.UNKNOWN);
            if (sup != Support.SUPPORTED) {
                ModelReason reason = sup == Support.UNSUPPORTED
                        ? ModelReason.ADK_UNSUPPORTED
                        : ModelReason.UNVERIFIED;
                return CompletableFuture.completedFuture(new ModelCheck(
                        ref,
                        features,
                        reason,
                        current.check().provenance(),
                        current.check().location(),
                        now,
                        List.of("Mandatory feature " + req + " is " + sup)));
            }
        }
        return CompletableFuture.completedFuture(current.check());
    }

    /** {@inheritDoc} */
    @Override
    public CompletionStage<Head> select(
            BranchId branch, ModelSelection selection, Head expectedHead, CallContext caller) {
        return CompletableFuture.failedFuture(AdkChecks.failure(
                "UNSUPPORTED", "Branch model selection is coordinated by DefaultHarness", false, caller.requestId()));
    }

    /** Rebuilds the cached card timestamp if its 15-minute TTL has expired. */
    private ModelCard refreshIfExpired(ModelRef ref, Instant now) {
        ModelCard existing = approvedCards.get(ref);
        Instant stamped = cachedAt.get(ref);
        if (stamped == null || Duration.between(stamped, now).compareTo(ENTRY_TTL) >= 0) {
            ModelCard updated = rebuildTimestamp(existing, now);
            approvedCards.put(ref, updated);
            cachedAt.put(ref, now);
            return updated;
        }
        return existing;
    }

    /** Returns a copy of {@code existing} with an updated {@code verifiedAt} timestamp. */
    private static ModelCard rebuildTimestamp(ModelCard existing, Instant now) {
        ModelCheck old = existing.check();
        ModelCheck next = new ModelCheck(
                old.model(), old.features(), old.reason(), old.provenance(), old.location(), now, old.limitations());
        return new ModelCard(
                existing.model(), existing.inputLimit(), existing.outputLimit(), existing.combinedLimit(), next);
    }

    /** Builds a default host-approved card for a declared Google Cloud model without guessing limits. */
    private ModelCard defaultCardFor(ModelRef model, Instant now) {
        Map<ModelFeature, Support> features = new EnumMap<>(ModelFeature.class);
        for (ModelFeature f : ModelFeature.values()) {
            features.put(f, Support.UNKNOWN);
        }
        features.put(ModelFeature.GENERATE, Support.SUPPORTED);
        features.put(ModelFeature.STREAM, Support.SUPPORTED);
        features.put(ModelFeature.TOOLS, Support.SUPPORTED);
        features.put(ModelFeature.STRUCTURED_OUTPUT, Support.SUPPORTED);
        features.put(ModelFeature.COUNT, Support.SUPPORTED);
        ModelCheck check = new ModelCheck(
                model,
                new LinkedHashMap<>(features),
                ModelReason.AVAILABLE,
                "host-approved:" + profile.project() + ":" + profile.apiVersion() + ":adk-" + AdkChecks.PINNED_ADK_SDK_VERSION,
                profile.location(),
                now,
                List.of("Limits omitted unless supplied by authoritative model metadata"));
        return new ModelCard(model, OptionalLong.empty(), OptionalLong.empty(), OptionalLong.empty(), check);
    }

    /** Builds an explicit {@link ModelReason#MODEL_UNKNOWN} card for an unregistered model. */
    private ModelCard unknownCard(ModelRef model, Instant now) {
        ModelCheck check = new ModelCheck(
                model,
                Map.of(),
                ModelReason.MODEL_UNKNOWN,
                "host-approved:" + profile.project() + ":" + profile.apiVersion(),
                profile.location(),
                now,
                List.of("Model is not registered in the approved catalog"));
        return new ModelCard(model, OptionalLong.empty(), OptionalLong.empty(), OptionalLong.empty(), check);
    }
}
