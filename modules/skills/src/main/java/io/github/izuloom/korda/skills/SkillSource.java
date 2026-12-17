package io.github.izuloom.korda.skills;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;

/**
 * Host-supplied read-only SPI backing a {@link SkillCatalog} over immutable skill snapshots.
 *
 * <p>Blocking methods on this interface are invoked solely on the executor passed to
 * {@link SkillCatalogs#open(SkillSource, TrustPolicy, java.util.concurrent.Executor)}. Implementations
 * remain borrowed by the catalog and are never closed by {@link SkillCatalog#close()}. Each stream
 * returned by {@link #open(SkillId, String, String, Scope)} is owned and closed exactly once by the
 * catalog on completion, error, cancellation, or close.
 */
public interface SkillSource {
    /**
     * Enumerates externally pinned skill manifests visible to the given caller scope.
     *
     * <p>Implementations must return at most 128 manifests with distinct skill identities.
     *
     * @param scope authenticated caller scope
     * @return list of manifests available in {@code scope}
     * @throws IOException if the underlying immutable snapshot cannot be listed
     */
    List<Manifest> list(Scope scope) throws IOException;

    /**
     * Opens an immutable resource stream matching the exact skill identity, manifest digest,
     * canonical relative path, and caller scope.
     *
     * <p>File-backed implementations must enforce immutable snapshot or descriptor-relative
     * no-follow semantics and reject unsafe sources with {@link SkillException} carrying
     * {@link SkillError#UNSAFE_SOURCE}.
     *
     * @param id skill package identity
     * @param digest expected 64-character lowercase SHA-256 manifest digest
     * @param path canonical relative path declared in the manifest
     * @param scope authenticated caller scope
     * @return a fresh readable stream positioned at byte zero; the catalog owns and closes it
     * @throws IOException if the entry cannot be opened
     */
    InputStream open(SkillId id, String digest, String path, Scope scope) throws IOException;
}
