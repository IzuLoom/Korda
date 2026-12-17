package io.github.izuloom.korda.workspace;

import java.nio.channels.SeekableByteChannel;
import java.nio.file.Path;

/**
 * Owned, serialized handle to a pinned workspace generation for trusted target-worker operations.
 *
 * <p>Operations on a {@code RootPin} are blocking and serialized. Always close opened channels and
 * then the pin. Closing a pin idempotently closes any remaining channels, invalidates paths, and
 * releases the pin fence once; subsequent operations throw {@link IllegalStateException}.
 */
public interface RootPin extends AutoCloseable {
    /**
     * Returns the absolute host path of an existing authorized directory while this pin remains valid.
     *
     * @param dir logical directory reference within the pinned workspace
     * @param access required access right on {@code dir}
     * @return existing absolute directory path valid only while this pin is open
     * @throws NullPointerException if {@code dir} or {@code access} is null
     * @throws IllegalStateException if this pin has been closed
     * @throws WorkspaceException on policy, safety, expiry, or fence failure
     */
    Path directory(FileRef dir, Access access);

    /**
     * Opens an owned, read-only {@link SeekableByteChannel} positioned at offset zero for an
     * existing regular single-link file.
     *
     * @param file logical file reference with a non-empty segment list
     * @param access requested read right ({@link Access#READ} or {@link Access#EXPORT} only)
     * @return owned read-only channel positioned at offset zero
     * @throws NullPointerException if {@code file} or {@code access} is null
     * @throws IllegalArgumentException if {@code file} has empty segments or {@code access} is neither {@code READ} nor {@code EXPORT}
     * @throws IllegalStateException if this pin has been closed
     * @throws WorkspaceException on policy, safety, expiry, or fence failure
     */
    SeekableByteChannel read(FileRef file, Access access);

    /**
     * Creates a fresh regular file under an existing parent directory and returns an owned,
     * quota-enforcing write-only {@link SeekableByteChannel} positioned at offset zero.
     *
     * @param file logical file reference with a non-empty segment list
     * @return owned write-only channel reserving high-water bytes before each write
     * @throws NullPointerException if {@code file} is null
     * @throws IllegalArgumentException if {@code file} has empty segments
     * @throws IllegalStateException if this pin has been closed
     * @throws WorkspaceException on policy, safety, quota, expiry, or fence failure
     */
    SeekableByteChannel create(FileRef file);

    /**
     * Idempotently closes all channels opened from this pin, invalidates pinned paths, and releases
     * the slot pin fence exactly once.
     */
    @Override
    void close();
}
