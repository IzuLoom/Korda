package io.github.izuloom.korda.workspace.internal;

import io.github.izuloom.korda.workspace.Access;
import io.github.izuloom.korda.workspace.HostGuard;
import io.github.izuloom.korda.workspace.ReleaseResult;
import io.github.izuloom.korda.workspace.WorkspaceRef;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Identity-checked leaf-first workspace tree reaper.
 *
 * <p>Never recursively deletes a tree identified only by name. Verifies host quiescence, exact
 * recorded root identities, absence of unexpected unrecorded roots, and non-symlink descendants,
 * returning {@link ReleaseResult#CLEANUP_PENDING} on any ambiguity, replaced root, link, mount
 * change, or deletion error.
 */
public final class TreeReaper {
    /** Prevents instantiation of this stateless cleanup utility. */
    private TreeReaper() {}

    /**
     * Verifies and deletes only the recorded owned generation tree under
     * {@code slotJobsDir/<generation>}.
     *
     * @param slotJobsDir validated {@code privateBase/jobs/<slotHex>} directory
     * @param generation workspace generation number to clean up
     * @param ref workspace reference for quiescence verification
     * @param recordedIdentities ordered identities recorded in the slot log (0..7 entries)
     * @param guard host guard for identity, safety, quiescence, and directory persistence
     * @param traceId correlation trace ID
     * @return {@link ReleaseResult#RELEASED} only when deletion, persistence, and absence are proved;
     *         otherwise {@link ReleaseResult#CLEANUP_PENDING}
     */
    public static ReleaseResult reap(
            Path slotJobsDir,
            long generation,
            WorkspaceRef ref,
            List<String> recordedIdentities,
            HostGuard guard,
            String traceId) {
        if (!JobTree.isQuiescent(guard, ref)) {
            return ReleaseResult.CLEANUP_PENDING;
        }
        Path jobDir = slotJobsDir.resolve(Long.toString(generation));

        // Case 1: Crash during PREPARING before jobDir identity was recorded.
        if (recordedIdentities.isEmpty()) {
            if (Files.exists(jobDir, LinkOption.NOFOLLOW_LINKS)) {
                return ReleaseResult.CLEANUP_PENDING;
            }
            return ReleaseResult.RELEASED;
        }

        // Case 2: At least jobDir identity was recorded (1..7 identities).
        String expectedJobId = recordedIdentities.get(0);
        int recordedAreas = recordedIdentities.size() - 1;

        try {
            if (!verifyDirectoryIdentity(slotJobsDir, jobDir, expectedJobId, guard, traceId)) {
                return ReleaseResult.CLEANUP_PENDING;
            }

            // Verify every observed child of jobDir matches the exact recorded area prefix.
            Set<String> expectedAreaNames = new HashSet<>();
            for (int i = 0; i < recordedAreas; i++) {
                expectedAreaNames.add(MappingCodec.AREA_SIBLING_NAMES.get(i));
            }
            Set<String> observedNames = new HashSet<>();
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(jobDir)) {
                for (Path entry : ds) {
                    Path fn = entry.getFileName();
                    if (fn == null) {
                        return ReleaseResult.CLEANUP_PENDING;
                    }
                    String name = fn.toString();
                    if (!expectedAreaNames.contains(name)) {
                        // Unrecorded area directory or unexpected child -> ambiguous!
                        return ReleaseResult.CLEANUP_PENDING;
                    }
                    observedNames.add(name);
                }
            }
            if (!observedNames.equals(expectedAreaNames)) {
                // Unexplained missing owned area root -> ambiguous!
                return ReleaseResult.CLEANUP_PENDING;
            }

            // Pre-verify every recorded area root identity before removing anything.
            for (int i = 0; i < recordedAreas; i++) {
                Path areaDir = jobDir.resolve(MappingCodec.AREA_SIBLING_NAMES.get(i));
                String expectedAreaId = recordedIdentities.get(i + 1);
                if (!verifyDirectoryIdentity(jobDir, areaDir, expectedAreaId, guard, traceId)) {
                    return ReleaseResult.CLEANUP_PENDING;
                }
            }

            // Delete each recorded area leaf-first without following links.
            for (int i = recordedAreas - 1; i >= 0; i--) {
                if (!JobTree.isQuiescent(guard, ref)) {
                    return ReleaseResult.CLEANUP_PENDING;
                }
                Path areaDir = jobDir.resolve(MappingCodec.AREA_SIBLING_NAMES.get(i));
                String expectedAreaId = recordedIdentities.get(i + 1);
                if (!verifyDirectoryIdentity(jobDir, areaDir, expectedAreaId, guard, traceId)) {
                    return ReleaseResult.CLEANUP_PENDING;
                }
                if (!deleteDirectoryContentsVerified(areaDir, areaDir, ref, guard, traceId)) {
                    return ReleaseResult.CLEANUP_PENDING;
                }
                if (!verifyDirectoryIdentity(jobDir, areaDir, expectedAreaId, guard, traceId)) {
                    return ReleaseResult.CLEANUP_PENDING;
                }
                Files.delete(areaDir);
                guard.persist(jobDir);
                if (Files.exists(areaDir, LinkOption.NOFOLLOW_LINKS)) {
                    return ReleaseResult.CLEANUP_PENDING;
                }
            }

            // Delete jobDir itself after verifying identity and quiescence again.
            if (!JobTree.isQuiescent(guard, ref)
                    || !verifyDirectoryIdentity(slotJobsDir, jobDir, expectedJobId, guard, traceId)) {
                return ReleaseResult.CLEANUP_PENDING;
            }
            Files.delete(jobDir);
            guard.persist(slotJobsDir);
            if (Files.exists(jobDir, LinkOption.NOFOLLOW_LINKS)) {
                return ReleaseResult.CLEANUP_PENDING;
            }
            return ReleaseResult.RELEASED;
        } catch (Exception ex) {
            return ReleaseResult.CLEANUP_PENDING;
        }
    }

    /**
     * Deletes all regular files and non-symlink subdirectories beneath {@code dir} leaf-first,
     * rejecting any symbolic link, special file, failed safety check, or mutated directory identity
     * without ever traversing an unverified link.
     *
     * @param areaRoot owning area root boundary for {@code guard.safe}
     * @param dir current directory whose children are being deleted
     * @param ref workspace reference for quiescence verification
     * @param guard host guard
     * @param traceId correlation trace ID
     * @return {@code true} if all children were safely verified and deleted
     */
    private static boolean deleteDirectoryContentsVerified(
            Path areaRoot,
            Path dir,
            WorkspaceRef ref,
            HostGuard guard,
            String traceId) {
        List<Path> children = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir)) {
            for (Path entry : ds) {
                children.add(entry);
            }
        } catch (IOException ex) {
            return false;
        }

        for (Path child : children) {
            if (!JobTree.isQuiescent(guard, ref)) {
                return false;
            }
            try {
                BasicFileAttributes attrs = Files.readAttributes(
                        child, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (attrs.isSymbolicLink() || attrs.isOther()) {
                    // Never traverse or blindly remove an unverified link or special node.
                    return false;
                }
                if (!safeQuiet(guard, areaRoot, child, Access.WRITE)) {
                    return false;
                }
                if (attrs.isDirectory()) {
                    String subId = identityQuiet(guard, child);
                    if (subId == null) {
                        return false;
                    }
                    if (!deleteDirectoryContentsVerified(areaRoot, child, ref, guard, traceId)) {
                        return false;
                    }
                    String afterId = identityQuiet(guard, child);
                    if (!subId.equals(afterId) || !safeQuiet(guard, areaRoot, child, Access.WRITE)) {
                        return false;
                    }
                    Files.delete(child);
                    guard.persist(dir);
                } else if (attrs.isRegularFile()) {
                    Files.delete(child);
                } else {
                    return false;
                }
            } catch (Exception ex) {
                return false;
            }
        }
        return true;
    }

    /**
     * Checks that {@code dir} exists as a real non-symlink directory, passes {@code guard.safe},
     * and matches {@code expectedIdentity}.
     *
     * @param parent parent boundary
     * @param dir directory to verify
     * @param expectedIdentity recorded identity string
     * @param guard host guard
     * @param traceId correlation trace ID
     * @return {@code true} only if all checks succeed
     */
    private static boolean verifyDirectoryIdentity(
            Path parent,
            Path dir,
            String expectedIdentity,
            HostGuard guard,
            String traceId) {
        try {
            BasicFileAttributes attrs = Files.readAttributes(
                    dir, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attrs.isDirectory() || attrs.isSymbolicLink() || attrs.isOther()) {
                return false;
            }
            if (!safeQuiet(guard, parent, dir, Access.WRITE)) {
                return false;
            }
            String actual = identityQuiet(guard, dir);
            return expectedIdentity.equals(actual);
        } catch (Exception ex) {
            return false;
        }
    }

    /**
     * Queries {@link HostGuard#safe(Path, Path, Access)} catching any exception as {@code false}.
     *
     * @param guard host guard
     * @param root boundary path
     * @param item target path
     * @param access access right
     * @return {@code true} only when safe returns true without throwing
     */
    private static boolean safeQuiet(HostGuard guard, Path root, Path item, Access access) {
        try {
            return guard.safe(root, item, access);
        } catch (Exception ex) {
            return false;
        }
    }

    /**
     * Queries {@link HostGuard#identity(Path)} catching any exception or invalid identity as null.
     *
     * @param guard host guard
     * @param path path to identify
     * @return validated identity or null
     */
    private static String identityQuiet(HostGuard guard, Path path) {
        try {
            return MappingCodec.validateIdentity(guard.identity(path));
        } catch (Exception ex) {
            return null;
        }
    }
}
