package io.github.izuloom.korda.execution;

import io.github.izuloom.korda.execution.internal.ExecutionCodec;
import io.github.izuloom.korda.execution.internal.Validation;
import io.github.izuloom.korda.workspace.BlobRef;
import io.github.izuloom.korda.workspace.FileRef;
import io.github.izuloom.korda.workspace.WorkspaceRef;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Complete canonical execution request binding identity, workspace generation, command, immutable
 * input snapshots, resource bounds, output policy, declared artifacts, trust mode, and separate
 * queue and run timeouts.
 *
 * @param executionId caller-assigned target-scoped execution identifier
 * @param workspace exact workspace reference and generation bound to this execution
 * @param command immutable command invocation
 * @param inputs immutable map of up to 4096 workspace input file destinations to blob snapshots
 * @param resources requested resource bounds
 * @param output per-channel output retention and overflow policy
 * @param artifacts ordered list of up to 256 declared artifacts under {@code ARTIFACTS}
 * @param mode explicit trust mode ({@link ExecutionMode#LOCAL_TRUSTED} or {@link ExecutionMode#SANDBOX_REQUIRED})
 * @param queueTimeout maximum wait duration in queue (1 ms to 24 h, whole milliseconds)
 * @param runTimeout maximum active run duration (1 ms to 24 h, whole milliseconds)
 */
public record ExecutionSpec(
        ExecutionId executionId,
        WorkspaceRef workspace,
        Command command,
        Map<FileRef, BlobRef> inputs,
        ResourceRequest resources,
        OutputPolicy output,
        List<ArtifactSpec> artifacts,
        ExecutionMode mode,
        Duration queueTimeout,
        Duration runTimeout) {
    /**
     * Validates workspace generation consistency, unique logical destinations and artifact names,
     * collection limits, durations, and the 1 MiB canonical encoding cap, making immutable copies.
     *
     * @throws NullPointerException if any component or collection element is null
     * @throws IllegalArgumentException if any invariant, limit, destination collision, or size bound fails
     */
    public ExecutionSpec {
        Objects.requireNonNull(executionId, "executionId");
        Objects.requireNonNull(workspace, "workspace");
        Objects.requireNonNull(command, "command");
        Objects.requireNonNull(inputs, "inputs");
        Objects.requireNonNull(resources, "resources");
        Objects.requireNonNull(output, "output");
        Objects.requireNonNull(artifacts, "artifacts");
        Objects.requireNonNull(mode, "mode");
        Validation.requireDuration(
                queueTimeout, "queueTimeout", Validation.MIN_DURATION_MILLIS, Validation.MAX_DURATION_MILLIS);
        Validation.requireDuration(
                runTimeout, "runTimeout", Validation.MIN_DURATION_MILLIS, Validation.MAX_DURATION_MILLIS);

        if (!command.cwd().workspace().equals(workspace)) {
            throw new IllegalArgumentException("command cwd workspace must match spec workspace");
        }

        Map<FileRef, BlobRef> copiedInputs = new LinkedHashMap<>(inputs.size());
        Set<String> seenDestinations = new HashSet<>();
        for (Map.Entry<FileRef, BlobRef> entry : inputs.entrySet()) {
            Objects.requireNonNull(entry, "input entry");
            FileRef dest = Objects.requireNonNull(entry.getKey(), "input destination");
            BlobRef blob = Objects.requireNonNull(entry.getValue(), "input blob");
            if (!dest.workspace().equals(workspace)) {
                throw new IllegalArgumentException("input workspace must match spec workspace");
            }
            if (dest.segments().isEmpty()) {
                throw new IllegalArgumentException("input destination must refer to a file, not area root");
            }
            if (!seenDestinations.add(Validation.logicalDestinationKey(dest))) {
                throw new IllegalArgumentException("duplicate logical destination in inputs");
            }
            if (copiedInputs.put(dest, blob) != null) {
                throw new IllegalArgumentException("duplicate input destination");
            }
            if (copiedInputs.size() > Validation.MAX_INPUTS) {
                throw new IllegalArgumentException("inputs count exceeds 4096");
            }
        }
        inputs = Collections.unmodifiableMap(copiedInputs);

        List<ArtifactSpec> copiedArtifacts = new ArrayList<>(artifacts.size());
        Set<String> seenArtifactNames = new HashSet<>(artifacts.size());
        for (ArtifactSpec artifact : artifacts) {
            Objects.requireNonNull(artifact, "artifact");
            if (copiedArtifacts.size() >= Validation.MAX_ARTIFACTS) {
                throw new IllegalArgumentException("artifacts count exceeds 256");
            }
            if (!artifact.source().workspace().equals(workspace)) {
                throw new IllegalArgumentException("artifact workspace must match spec workspace");
            }
            if (!seenArtifactNames.add(artifact.name())) {
                throw new IllegalArgumentException("duplicate artifact logical name");
            }
            if (!seenDestinations.add(Validation.logicalDestinationKey(artifact.source()))) {
                throw new IllegalArgumentException("duplicate logical destination in artifacts");
            }
            copiedArtifacts.add(artifact);
        }
        artifacts = List.copyOf(copiedArtifacts);

        byte[] encoded = ExecutionCodec.encodeSpecComponents(
                executionId, workspace, command, inputs, resources, output, artifacts, mode, queueTimeout, runTimeout);
        if (encoded.length > Validation.MAX_ENCODED_SPEC_BYTES) {
            throw new IllegalArgumentException("encoded ExecutionSpec exceeds 1 MiB");
        }
    }

    /**
     * Renders this execution specification in redacted form.
     *
     * @return {@code "ExecutionSpec[redacted]"}
     */
    @Override
    public final String toString() {
        return "ExecutionSpec[redacted]";
    }
}
