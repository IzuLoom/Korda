package io.github.izuloom.korda.harness;

import java.io.InputStream;
import java.util.concurrent.CompletionStage;

/**
 * Scoped service for managing immutable, content-verified artifact versions.
 *
 * <p>Operations reauthorize the caller on every access, resolve exact version-specific artifact IDs,
 * verify content digests before disclosing bytes, and transfer ownership of streams returned by
 * {@link #open(ArtifactId, CallContext)} to the caller.</p>
 */
public interface Artifacts {

    /**
     * Binds an already staged and verified blob into a new immutable artifact version.
     *
     * @param draft the artifact metadata and blob reference
     * @param caller the authenticated caller context
     * @return a completion stage yielding the committed artifact version
     */
    CompletionStage<ArtifactVersion> createVersion(ArtifactDraft draft, CallContext caller);

    /**
     * Retrieves metadata for an exact artifact version.
     *
     * @param id the version-specific artifact identifier
     * @param caller the authenticated caller context
     * @return a completion stage yielding the artifact version metadata
     */
    CompletionStage<ArtifactVersion> describe(ArtifactId id, CallContext caller);

    /**
     * Lists authorized artifact versions associated with a run.
     *
     * @param id the run identifier
     * @param cursor the pagination cursor, or empty cursor for the first page
     * @param caller the authenticated caller context
     * @return a completion stage yielding a page of artifact versions
     */
    CompletionStage<Page<ArtifactVersion>> list(RunId id, Cursor cursor, CallContext caller);

    /**
     * Opens a digest-verified byte stream for an exact artifact version.
     *
     * <p>The caller owns and must close the returned {@link InputStream}.</p>
     *
     * @param id the version-specific artifact identifier
     * @param caller the authenticated caller context
     * @return a completion stage yielding the verified input stream
     */
    CompletionStage<InputStream> open(ArtifactId id, CallContext caller);

    /**
     * Applies host retention policy to prevent premature deletion of an artifact version.
     *
     * @param id the version-specific artifact identifier
     * @param expectedRevision the expected nonnegative revision for compare-and-set
     * @param caller the authenticated caller context
     * @return a completion stage yielding the retention receipt
     */
    CompletionStage<ArtifactReceipt> retain(ArtifactId id, long expectedRevision, CallContext caller);

    /**
     * Revokes access to an artifact version and schedules asynchronous storage cleanup.
     *
     * @param id the version-specific artifact identifier
     * @param expectedRevision the expected nonnegative revision for compare-and-set
     * @param caller the authenticated caller context
     * @return a completion stage yielding the deletion receipt
     */
    CompletionStage<ArtifactReceipt> delete(ArtifactId id, long expectedRevision, CallContext caller);
}
