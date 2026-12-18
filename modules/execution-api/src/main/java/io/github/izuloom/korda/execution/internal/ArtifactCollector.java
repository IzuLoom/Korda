package io.github.izuloom.korda.execution.internal;

import io.github.izuloom.korda.execution.ArtifactManifest;
import io.github.izuloom.korda.execution.ArtifactSpec;
import io.github.izuloom.korda.execution.ArtifactStore;
import io.github.izuloom.korda.execution.CallContext;
import io.github.izuloom.korda.execution.Cleanup;
import io.github.izuloom.korda.execution.ExecutionId;
import io.github.izuloom.korda.execution.ExecutionSpec;
import io.github.izuloom.korda.execution.Problem;
import io.github.izuloom.korda.workspace.WorkspaceLease;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * Quiescent artifact collector executing declared {@link ArtifactSpec} exports only after verified
 * {@link Cleanup#CLEAN} proof and preserving strict failure accounting for required products.
 */
public final class ArtifactCollector {
    /** Prevents instantiation of this stateless collector helper. */
    private ArtifactCollector() {}

    /**
     * Collects all declared artifacts in {@code spec} when {@code cleanup == Cleanup.CLEAN},
     * withholding all exports whenever cleanup is pending.
     *
     * @param store durable artifact store port
     * @param spec immutable execution specification
     * @param lease active workspace lease bound to {@code spec.workspace()}
     * @param cleanup verified cleanup disposition
     * @param ctx authorized caller context
     * @param onPublished callback invoked for each durably published manifest
     * @return collection result containing published manifests and any required-artifact failure
     */
    public static CollectionResult collectAll(
            ArtifactStore store,
            ExecutionSpec spec,
            WorkspaceLease lease,
            Cleanup cleanup,
            CallContext ctx,
            Consumer<ArtifactManifest> onPublished) {
        Objects.requireNonNull(store, "store");
        Objects.requireNonNull(spec, "spec");
        Objects.requireNonNull(cleanup, "cleanup");
        Objects.requireNonNull(ctx, "ctx");
        Objects.requireNonNull(onPublished, "onPublished");

        if (spec.artifacts().isEmpty()) {
            return new CollectionResult(List.of(), Optional.empty());
        }
        if (cleanup != Cleanup.CLEAN || lease == null) {
            boolean hasRequired = spec.artifacts().stream().anyMatch(ArtifactSpec::required);
            Optional<Problem> problem = hasRequired
                    ? Optional.of(Errors.of("ARTIFACT_MISSING", ctx.traceId()).problem())
                    : Optional.empty();
            return new CollectionResult(List.of(), problem);
        }

        ExecutionId id = spec.executionId();
        List<ArtifactManifest> published = new ArrayList<>();
        Optional<Problem> firstRequiredFailure = Optional.empty();

        for (ArtifactSpec artifactSpec : spec.artifacts()) {
            try {
                ArtifactManifest manifest = store.collect(id, artifactSpec, lease, ctx)
                        .toCompletableFuture()
                        .join();
                if (manifest == null
                        || !manifest.executionId().equals(id)
                        || !manifest.name().equals(artifactSpec.name())
                        || manifest.blob().length() > artifactSpec.maxBytes()) {
                    throw Errors.of("INTEGRITY_FAILURE", ctx.traceId());
                }
                published.add(manifest);
                onPublished.accept(manifest);
            } catch (Throwable ex) {
                if (artifactSpec.required() && firstRequiredFailure.isEmpty()) {
                    Problem sanitized = Errors.sanitize(ex, "ARTIFACT_MISSING", ctx.traceId()).problem();
                    String code = "ACCESS_DENIED".equals(sanitized.code())
                            || "INTEGRITY_FAILURE".equals(sanitized.code())
                            ? sanitized.code()
                            : "ARTIFACT_MISSING";
                    firstRequiredFailure = Optional.of(Errors.of(code, ctx.traceId()).problem());
                }
            }
        }
        return new CollectionResult(List.copyOf(published), firstRequiredFailure);
    }

    /**
     * Outcome of collecting declared artifacts for one execution.
     *
     * @param manifests durably published artifact manifests
     * @param requiredFailure optional problem when a required artifact could not be collected
     */
    public record CollectionResult(
            List<ArtifactManifest> manifests, Optional<Problem> requiredFailure) {}
}
