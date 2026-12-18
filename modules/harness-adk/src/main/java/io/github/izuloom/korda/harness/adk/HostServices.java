package io.github.izuloom.korda.harness.adk;

import io.github.izuloom.korda.harness.adk.internal.AdkChecks;

import io.github.izuloom.korda.harness.Artifacts;
import io.github.izuloom.korda.harness.Checkpoints;
import io.github.izuloom.korda.harness.Memories;
import io.github.izuloom.korda.harness.Retrieval;
import io.github.izuloom.korda.harness.TraceSink;
import java.util.Optional;

/**
 * Immutable grouping of optional host-owned service ports injected into {@link HarnessBuilder}.
 *
 * <p>Every present port remains borrowed by the harness and is never closed on shutdown. Absent
 * ports explicitly report {@code UNSUPPORTED}. Supplying a {@link Checkpoints} port never changes
 * {@link io.github.izuloom.korda.harness.Durability#EPHEMERAL} semantics.</p>
 *
 * @param memories optional host memory service port
 * @param retrieval optional host retrieval service port
 * @param artifacts optional host artifact service port
 * @param traces optional nonblocking host trace sink
 * @param checkpoints optional host checkpoint service port
 */
public record HostServices(
        Optional<Memories> memories,
        Optional<Retrieval> retrieval,
        Optional<Artifacts> artifacts,
        Optional<TraceSink> traces,
        Optional<Checkpoints> checkpoints) {

    /**
     * Validates that every {@link Optional} container is non-null synchronously without I/O.
     *
     * @throws NullPointerException if any {@link Optional} component is null
     */
    public HostServices {
        AdkChecks.requireOptional(memories, "memories");
        AdkChecks.requireOptional(retrieval, "retrieval");
        AdkChecks.requireOptional(artifacts, "artifacts");
        AdkChecks.requireOptional(traces, "traces");
        AdkChecks.requireOptional(checkpoints, "checkpoints");
    }
}
