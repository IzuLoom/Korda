package io.github.izuloom.korda.skills;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.CompletionStage;

/**
 * Thread-safe asynchronous catalog for discovering, inspecting, verifying, resolving, activating,
 * disabling, and reading pinned skill packages.
 *
 * <p>Invalid local arguments fail synchronously with {@link NullPointerException} or
 * {@link IllegalArgumentException}. I/O, policy, integrity, concurrency, and limit failures
 * complete the returned stage exceptionally with {@link SkillException}. Concurrent {@link #close()}
 * is idempotent, invalidates live activations, interrupts owned reads, and rejects further work
 * with {@link SkillError#CLOSED}.
 */
public interface SkillCatalog extends AutoCloseable {
    /**
     * Discovers authorized skill headers visible to {@code scope} without reading instruction
     * bodies.
     *
     * <p>Manifests denied by {@link TrustPolicy} are omitted without opening any source streams.
     * Returned headers are sorted by origin, name, and version.
     *
     * @param scope authenticated caller scope
     * @return stage completing with an immutable sorted list of authorized skill headers
     * @throws NullPointerException if {@code scope} is null
     */
    CompletionStage<List<SkillHeader>> discover(Scope scope);

    /**
     * Inspects the progressive-disclosure header of one skill without reading its instruction body.
     *
     * <p>Absent or unauthorized skills complete exceptionally with {@link SkillError#NOT_FOUND}.
     *
     * @param id skill identity to inspect
     * @param scope authenticated caller scope
     * @return stage completing with the skill header snapshot
     * @throws NullPointerException if {@code id} or {@code scope} is null
     */
    CompletionStage<SkillHeader> inspect(SkillId id, Scope scope);

    /**
     * Streams and verifies every pinned file declared in the manifest of {@code id}.
     *
     * @param id skill identity to verify
     * @param scope authenticated caller scope
     * @return stage completing with the full-package {@link Verification} receipt
     * @throws NullPointerException if {@code id} or {@code scope} is null
     */
    CompletionStage<Verification> verify(SkillId id, Scope scope);

    /**
     * Resolves and verifies {@code id} pinned to the exact expected manifest {@code digest}.
     *
     * @param id skill identity to resolve
     * @param digest expected 64-character lowercase SHA-256 manifest digest
     * @param scope authenticated caller scope
     * @return stage completing with the immutable {@link ResolvedSkill} snapshot
     * @throws NullPointerException if any argument is null
     * @throws IllegalArgumentException if {@code digest} is not 64 lowercase hexadecimal characters
     */
    CompletionStage<ResolvedSkill> resolve(SkillId id, String digest, Scope scope);

    /**
     * Verifies and atomically activates {@code skill} for {@code scope}, incrementing the per-scope
     * revision from {@code expectedRevision} to {@code expectedRevision + 1}.
     *
     * <p>Stale revisions fail with {@link SkillError#CONFLICT} without mutating catalog state.
     *
     * @param skill resolved skill snapshot to activate
     * @param expectedRevision expected current per-scope revision starting from zero
     * @param scope authenticated caller scope
     * @return stage completing with an issuer-bound live {@link Activation}
     * @throws NullPointerException if {@code skill} or {@code scope} is null
     * @throws IllegalArgumentException if {@code expectedRevision} is negative
     */
    CompletionStage<Activation> activate(ResolvedSkill skill, long expectedRevision, Scope scope);

    /**
     * Atomically disables {@code id} for {@code scope}, incrementing the per-scope revision from
     * {@code expectedRevision} to {@code expectedRevision + 1} and immediately invalidating active
     * handles.
     *
     * <p>Stale revisions fail with {@link SkillError#CONFLICT}.
     *
     * @param id skill identity to disable
     * @param expectedRevision expected current per-scope revision starting from zero
     * @param scope authenticated caller scope
     * @return stage completing with the new incremented revision
     * @throws NullPointerException if {@code id} or {@code scope} is null
     * @throws IllegalArgumentException if {@code expectedRevision} is negative
     */
    CompletionStage<Long> disable(SkillId id, long expectedRevision, Scope scope);

    /**
     * Reads and verifies a declared resource under a live issuer-bound {@code activation},
     * reauthorizing before returning a fresh read-only {@link ByteBuffer}.
     *
     * <p>Cancelled observers and reads racing a winning disable or close receive zero bytes.
     *
     * @param activation live issuer-bound activation handle
     * @param relativePath canonical relative path declared in the activated manifest
     * @param scope authenticated caller scope matching the activation grant
     * @return stage completing with a fresh read-only buffer containing exact verified file bytes
     * @throws NullPointerException if any argument is null
     * @throws IllegalArgumentException if {@code relativePath} is noncanonical
     */
    CompletionStage<ByteBuffer> read(Activation activation, String relativePath, Scope scope);

    /**
     * Idempotently closes this catalog, rejecting further operations with
     * {@link SkillError#CLOSED}, invalidating all live activations, and closing/interrupting owned
     * streams without closing borrowed host sources or executors.
     */
    @Override
    void close();
}
