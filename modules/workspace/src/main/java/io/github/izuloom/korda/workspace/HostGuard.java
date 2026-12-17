package io.github.izuloom.korda.workspace;

import java.nio.file.Path;
import java.util.List;

/**
 * Host-supplied synchronous policy, identity, safety, quiescence, and directory-persistence guard
 * invoked on the host's bounded I/O executor.
 *
 * <p>There is no permissive default implementation. Any exception thrown during policy evaluation
 * denies access, missing or invalid filesystem identity fails closed with {@code UNSAFE_PATH}, and
 * failed persistence surfaces as {@code STORE_UNAVAILABLE}.
 */
public interface HostGuard {
    /**
     * Revalidates live authorization comparing session authority against the current call and
     * complete grant set.
     *
     * @param authority bound session authority context
     * @param call current attenuated call context
     * @param ref workspace reference being accessed
     * @param grants complete grant list (or empty list for a pre-lookup existence check)
     * @return {@code true} only when live policy permits the operation
     */
    boolean permits(CallContext authority, CallContext call, WorkspaceRef ref, List<Grant> grants);

    /**
     * Returns a stable, non-empty filesystem-plus-object identity string (1 to 256 UTF-8 bytes)
     * for {@code path}, never a raw path string, or fails closed.
     *
     * @param path host filesystem path to identify
     * @return stable opaque filesystem and object identity
     */
    String identity(Path path);

    /**
     * Verifies target-specific containment, link, mount, ACL, and alias constraints for {@code item}
     * beneath {@code root} for the requested {@code access}.
     *
     * @param root validated root boundary
     * @param item target component or leaf path beneath {@code root}
     * @param access requested access right
     * @return {@code true} only when all target-specific safety checks hold
     */
    boolean safe(Path root, Path item, Access access);

    /**
     * Attests that the host currently holds the exclusive external mutation fence for {@code ref}.
     *
     * @param ref workspace generation reference
     * @return {@code true} only while no external writer can mutate the workspace roots
     */
    boolean quiescent(WorkspaceRef ref);

    /**
     * Durably commits directory metadata for {@code directory} on the underlying filesystem.
     *
     * @param directory directory whose metadata must be forced to durable storage
     */
    void persist(Path directory);
}
