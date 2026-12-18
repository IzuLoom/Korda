package io.github.izuloom.korda.execution;

import io.github.izuloom.korda.execution.internal.Validation;
import io.github.izuloom.korda.workspace.BlobRef;
import io.github.izuloom.korda.workspace.FileRef;
import io.github.izuloom.korda.workspace.WorkspaceRef;
import java.time.Instant;
import java.util.Objects;

/**
 * Immutable specification for a multipart blob transfer bound to a workspace generation, transfer
 * direction, non-directory logical destination, expected blob digest/length (up to 1 TiB), and
 * expiry.
 *
 * @param workspace exact workspace reference and generation
 * @param direction transfer direction ({@link Direction#UPLOAD} or {@link Direction#DOWNLOAD})
 * @param file non-directory logical file reference within {@code workspace}
 * @param blob expected immutable content digest and byte length ({@code 0..1 TiB})
 * @param expiresAt UTC transfer expiry instant in whole milliseconds
 */
public record TransferSpec(
        WorkspaceRef workspace,
        Direction direction,
        FileRef file,
        BlobRef blob,
        Instant expiresAt) {
    /**
     * Validates non-null fields, matching workspace generation, non-directory file path, 1 TiB
     * length cap, and whole-millisecond expiry.
     *
     * @throws NullPointerException if any component is null
     * @throws IllegalArgumentException if workspace mismatches, {@code file} is an area root, length exceeds 1 TiB, or expiry precision fails
     */
    public TransferSpec {
        Objects.requireNonNull(workspace, "workspace");
        Objects.requireNonNull(direction, "direction");
        Objects.requireNonNull(file, "file");
        Objects.requireNonNull(blob, "blob");
        Validation.requireWholeMillis(expiresAt, "expiresAt");
        if (!file.workspace().equals(workspace)) {
            throw new IllegalArgumentException("file workspace must match transfer workspace");
        }
        if (file.segments().isEmpty()) {
            throw new IllegalArgumentException("file must not refer to an area root directory");
        }
        if (blob.length() > Validation.MAX_OBJECT_BYTES) {
            throw new IllegalArgumentException("blob length exceeds 1 TiB");
        }
    }

    /**
     * Renders this transfer specification in redacted form.
     *
     * @return {@code "TransferSpec[redacted]"}
     */
    @Override
    public final String toString() {
        return "TransferSpec[redacted]";
    }
}
