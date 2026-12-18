package io.github.izuloom.korda.execution;

import io.github.izuloom.korda.workspace.BlobRef;
import io.github.izuloom.korda.workspace.FileRef;
import io.github.izuloom.korda.workspace.WorkspaceLease;
import java.io.InputStream;
import java.util.List;
import java.util.concurrent.CompletionStage;

/**
 * Asynchronous durable artifact store port for collecting declared artifacts from quiescent
 * workspaces, listing versions, streaming authorized range reads, exporting into workspaces, and
 * expiring immutable versions.
 */
public interface ArtifactStore {
    /**
     * Copies a declared regular file from a quiescent pinned workspace once, freezes its checksum,
     * and atomically publishes an immutable {@link ArtifactManifest} version.
     *
     * @param id owning execution identifier
     * @param spec declared artifact specification
     * @param lease active workspace lease bound to the execution's workspace generation
     * @param ctx trusted caller context with export and read authority
     * @return stage completing with the published {@link ArtifactManifest}
     */
    CompletionStage<ArtifactManifest> collect(
            ExecutionId id, ArtifactSpec spec, WorkspaceLease lease, CallContext ctx);

    /**
     * Returns an immutable authorized list of artifact manifests for {@code id} ordered by logical
     * name then ascending version.
     *
     * @param id owning execution identifier
     * @param ctx trusted caller context
     * @return stage completing with the ordered manifest list
     */
    CompletionStage<List<ArtifactManifest>> list(ExecutionId id, CallContext ctx);

    /**
     * Opens a caller-owned stream for immutable artifact version {@code (id, version)} starting at
     * {@code offset} (0 through length) under live authorization. Caller closes the stream.
     *
     * @param id opaque artifact identifier
     * @param version strictly positive artifact version
     * @param offset nonnegative byte start offset
     * @param ctx trusted caller context
     * @return stage completing with a caller-owned {@link InputStream}
     */
    CompletionStage<InputStream> open(String id, long version, long offset, CallContext ctx);

    /**
     * Atomically exports immutable artifact version {@code (id, version)} into destination
     * {@code to} after checking source authority, target generation, and quota.
     *
     * @param id opaque artifact identifier
     * @param version strictly positive artifact version
     * @param to logical workspace destination reference
     * @param ctx trusted caller context
     * @return stage completing with the exported {@link BlobRef}
     */
    CompletionStage<BlobRef> export(String id, long version, FileRef to, CallContext ctx);

    /**
     * Idempotently seals artifact version {@code (id, version)} against further reads without
     * mutating released workspaces.
     *
     * @param id opaque artifact identifier
     * @param version strictly positive artifact version
     * @param ctx trusted caller context
     * @return stage completing when expiration is durable
     */
    CompletionStage<Void> expire(String id, long version, CallContext ctx);
}
