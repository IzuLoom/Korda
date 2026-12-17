package io.github.izuloom.korda.release;

import io.github.izuloom.korda.release.internal.Validation;
import io.github.izuloom.korda.release.internal.integrity.Snapshot;
import java.nio.file.Path;
import java.util.List;

/**
 * Immutable sealed release candidate inventory binding release identifier, full Git commit, sorted
 * exact payload entries, and content-bound canonical SHA-256 digest.
 *
 * <p>Instances are immutable and thread-safe, with standard component-based {@code equals},
 * {@code hashCode}, and {@code toString}.
 *
 * @param releaseId stable release identifier matching REL-1.1 identifier syntax
 * @param commit full lowercase 40- or 64-hex Git commit identifier
 * @param entries nonempty unmodifiable list of file entries strictly sorted by path
 * @param digest lowercase 64-hex SHA-256 of the canonical candidate payload excluding itself
 */
public record CandidateSet(String releaseId, String commit, List<FileEntry> entries, String digest) {

    /**
     * Validates release identifier, commit hash, nonempty strictly sorted entries, and candidate
     * digest, copying {@code entries} into an unmodifiable list.
     *
     * @param releaseId stable release identifier
     * @param commit lowercase 40- or 64-hex commit identifier
     * @param entries nonempty strictly path-sorted file entries
     * @param digest lowercase 64-hex canonical candidate digest
     * @throws NullPointerException if any argument or entry is null
     * @throws IllegalArgumentException if any field is malformed or entries are empty, unsorted,
     *     or contain duplicate paths
     */
    public CandidateSet {
        Validation.requireIdentifier(releaseId, "releaseId");
        Validation.requireCommit(commit, "commit");
        entries = Validation.copyList(entries, "entries");
        if (entries.isEmpty()) {
            throw new IllegalArgumentException("entries must not be empty");
        }
        for (int i = 1; i < entries.size(); i++) {
            String prev = entries.get(i - 1).path();
            String cur = entries.get(i).path();
            if (Validation.compareUtf8(prev, cur) >= 0) {
                throw new IllegalArgumentException(
                        "entries must be strictly sorted by path with no duplicates: " + prev + " vs " + cur);
            }
        }
        Validation.requireSha256(digest, "digest");
    }

    /**
     * Performs blocking read-only verification on the caller worker over {@code root}, comparing
     * every regular file and claimed entry without following symbolic links, rejecting missing,
     * unexpected, aliased, or mismatched files, and sealing the canonical candidate digest.
     *
     * <p>Every opened handle is owned and closed by this method. Changing file identity, changing
     * file length during streaming, or unreadable files throw {@link java.io.UncheckedIOException}.
     *
     * @param releaseId stable release identifier
     * @param commit full lowercase 40- or 64-hex commit identifier
     * @param root existing immutable payload directory containing only the expected files
     * @param expected nonempty list of expected file entries (sorted canonically in the result)
     * @return sealed immutable {@code CandidateSet} with computed canonical digest
     * @throws NullPointerException if any argument or expected entry is null
     * @throws IllegalArgumentException if inputs are invalid, files are missing or unexpected,
     *     links or aliases exist, or any size or digest mismatches
     * @throws java.io.UncheckedIOException if files are unreadable or mutate during verification
     */
    public static CandidateSet manifest(
            String releaseId, String commit, Path root, List<FileEntry> expected) {
        return Snapshot.manifest(releaseId, commit, root, expected);
    }
}
