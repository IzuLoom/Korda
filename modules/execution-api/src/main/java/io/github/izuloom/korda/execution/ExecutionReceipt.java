package io.github.izuloom.korda.execution;

import io.github.izuloom.korda.execution.internal.Validation;
import io.github.izuloom.korda.workspace.WorkspaceRef;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;

/**
 * Durable terminal execution receipt capturing process outcome, independent cleanup status, both
 * output channel end records, resource summaries, published artifacts, and evidence digests.
 *
 * <p>Revision starts at 1. Subsequent cleanup revisions preserve the original process outcome and
 * exit facts.
 *
 * @param receiptId stable receipt identifier
 * @param revision strictly positive receipt revision starting at 1
 * @param executionId owning execution identifier
 * @param specDigest canonical SHA-256 digest of the executed specification
 * @param workspace workspace reference and generation bound to this execution
 * @param policyDigest SHA-256 digest of the governing admission policy
 * @param startedAt optional UTC start instant (absent for never-started executions)
 * @param endedAt UTC end instant in whole milliseconds
 * @param outcome terminal process outcome
 * @param exitCode optional process exit code (absent when never started or signaled)
 * @param signal optional positive termination signal (absent when never started or exited with code)
 * @param output immutable map containing both {@link Channel#STDOUT} and {@link Channel#STDERR} end records
 * @param summary immutable list of aggregated resource samples
 * @param artifacts immutable list of published artifact manifests owned by {@code executionId}
 * @param cleanup orthogonal cleanup disposition
 * @param problem optional sanitized failure problem
 * @param evidenceDigest SHA-256 digest binding terminal evidence
 */
public record ExecutionReceipt(
        String receiptId,
        long revision,
        ExecutionId executionId,
        String specDigest,
        WorkspaceRef workspace,
        String policyDigest,
        Optional<Instant> startedAt,
        Instant endedAt,
        Outcome outcome,
        OptionalInt exitCode,
        OptionalInt signal,
        Map<Channel, ChannelEnd> output,
        List<ResourceSample> summary,
        List<ArtifactManifest> artifacts,
        Cleanup cleanup,
        Optional<Problem> problem,
        String evidenceDigest) {
    /**
     * Validates receipt identifiers, digests, timestamps, exit/start consistency, complete channel
     * map, artifact ownership, and defensively copies collections.
     *
     * @throws NullPointerException if any component or collection element is null
     * @throws IllegalArgumentException if any invariant fails
     */
    public ExecutionReceipt {
        Validation.requireId(receiptId, "receiptId");
        if (revision <= 0L) {
            throw new IllegalArgumentException("revision must be positive");
        }
        Objects.requireNonNull(executionId, "executionId");
        Validation.requireHex64(specDigest, "specDigest");
        Objects.requireNonNull(workspace, "workspace");
        Validation.requireHex64(policyDigest, "policyDigest");
        Objects.requireNonNull(startedAt, "startedAt");
        Validation.requireWholeMillis(endedAt, "endedAt");
        if (startedAt.isPresent()) {
            Instant start = Validation.requireWholeMillis(startedAt.get(), "startedAt");
            if (start.isAfter(endedAt)) {
                throw new IllegalArgumentException("startedAt cannot be after endedAt");
            }
        }
        Objects.requireNonNull(outcome, "outcome");
        Objects.requireNonNull(exitCode, "exitCode");
        Objects.requireNonNull(signal, "signal");
        if (signal.isPresent() && signal.getAsInt() <= 0) {
            throw new IllegalArgumentException("signal must be positive");
        }
        if (exitCode.isPresent() && signal.isPresent()) {
            throw new IllegalArgumentException("exitCode and signal are mutually exclusive");
        }
        if (startedAt.isEmpty() && (exitCode.isPresent() || signal.isPresent())) {
            throw new IllegalArgumentException("never-started receipt cannot carry exitCode or signal");
        }
        output = Validation.validateAndCopyChannelMap(output, "output");
        Objects.requireNonNull(summary, "summary");
        List<ResourceSample> copiedSummary = new ArrayList<>(summary.size());
        for (ResourceSample sample : summary) {
            copiedSummary.add(Objects.requireNonNull(sample, "summary element"));
        }
        summary = List.copyOf(copiedSummary);
        Objects.requireNonNull(artifacts, "artifacts");
        List<ArtifactManifest> copiedArtifacts = new ArrayList<>(artifacts.size());
        for (ArtifactManifest artifact : artifacts) {
            Objects.requireNonNull(artifact, "artifact element");
            if (!artifact.executionId().equals(executionId)) {
                throw new IllegalArgumentException("artifact executionId must match receipt executionId");
            }
            copiedArtifacts.add(artifact);
        }
        artifacts = List.copyOf(copiedArtifacts);
        Objects.requireNonNull(cleanup, "cleanup");
        Objects.requireNonNull(problem, "problem");
        Validation.requireHex64(evidenceDigest, "evidenceDigest");
    }

    /**
     * Renders this execution receipt in redacted form.
     *
     * @return {@code "ExecutionReceipt[redacted]"}
     */
    @Override
    public final String toString() {
        return "ExecutionReceipt[redacted]";
    }
}
