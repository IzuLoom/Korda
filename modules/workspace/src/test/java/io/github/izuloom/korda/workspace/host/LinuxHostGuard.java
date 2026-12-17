package io.github.izuloom.korda.workspace.host;

import io.github.izuloom.korda.workspace.Access;
import io.github.izuloom.korda.workspace.CallContext;
import io.github.izuloom.korda.workspace.Grant;
import io.github.izuloom.korda.workspace.HostGuard;
import io.github.izuloom.korda.workspace.WorkspaceRef;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Concrete Linux x64 {@link HostGuard} test adapter implementing real device/inode/mount identity
 * checks, symlink and hard-link rejection, POSIX permission verification, and real directory
 * {@link FileChannel#force(boolean)} persistence, plus explicit hooks for controlled fault injection.
 */
public final class LinuxHostGuard implements HostGuard {
    /** Functional policy predicate matching {@link HostGuard#permits}. */
    @FunctionalInterface
    public interface PolicyCheck {
        /**
         * Evaluates live authorization for the supplied call and grants.
         *
         * @param authority bound session authority
         * @param call current call context
         * @param ref workspace reference
         * @param grants full grant list or empty lookup list
         * @return {@code true} if permitted
         */
        boolean check(CallContext authority, CallContext call, WorkspaceRef ref, List<Grant> grants);
    }

    private final AtomicReference<PolicyCheck> policy;
    private final AtomicBoolean quiescentFlag = new AtomicBoolean(true);
    private final AtomicReference<Predicate<WorkspaceRef>> quiescentPredicate = new AtomicReference<>();
    private final AtomicReference<Consumer<Path>> persistHook = new AtomicReference<>();
    private final AtomicReference<Predicate<Path>> extraSafeCheck = new AtomicReference<>();

    /**
     * Creates a strict Linux host guard with default policy requiring non-empty scopes and matching
     * subject.
     */
    public LinuxHostGuard() {
        this.policy = new AtomicReference<>((authority, call, ref, grants) ->
                authority.subject().equals(call.subject()) && !call.scopes().isEmpty());
    }

    /**
     * Installs a custom live policy predicate for authorization testing.
     *
     * @param check policy check predicate
     */
    public void setPolicy(PolicyCheck check) {
        this.policy.set(Objects.requireNonNull(check, "check"));
    }

    /**
     * Controls whether {@link #quiescent(WorkspaceRef)} reports the exclusive mutation fence as held.
     *
     * @param held {@code true} when the host holds the exclusive fence
     */
    public void setQuiescent(boolean held) {
        this.quiescentFlag.set(held);
        this.quiescentPredicate.set(null);
    }

    /**
     * Installs a per-workspace quiescence predicate.
     *
     * @param predicate quiescence predicate
     */
    public void setQuiescentPredicate(Predicate<WorkspaceRef> predicate) {
        this.quiescentPredicate.set(predicate);
    }

    /**
     * Installs an optional hook invoked before real directory fsync in {@link #persist(Path)}.
     *
     * @param hook optional hook (may throw to simulate persistence failure or synchronize a barrier)
     */
    public void setPersistHook(Consumer<Path> hook) {
        this.persistHook.set(hook);
    }

    /**
     * Installs an optional extra safety predicate invoked during {@link #safe(Path, Path, Access)}.
     *
     * @param check optional safety predicate
     */
    public void setExtraSafeCheck(Predicate<Path> check) {
        this.extraSafeCheck.set(check);
    }

    /**
     * Evaluates the configured live policy predicate.
     *
     * @param authority bound session authority
     * @param call current call context
     * @param ref workspace reference
     * @param grants complete grant list or empty lookup list
     * @return {@code true} if permitted
     */
    @Override
    public boolean permits(CallContext authority, CallContext call, WorkspaceRef ref, List<Grant> grants) {
        return policy.get().check(authority, call, ref, grants);
    }

    /**
     * Computes a stable filesystem-plus-object identity from {@code FileStore}, {@code unix:dev},
     * and {@code unix:ino} without returning any raw path.
     *
     * @param path existing host path
     * @return opaque stable identity string
     */
    @Override
    public String identity(Path path) {
        Objects.requireNonNull(path, "path");
        try {
            BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attrs.isSymbolicLink() || attrs.isOther()) {
                throw new IllegalStateException("refusing symlink or special file identity");
            }
            FileStore store = Files.getFileStore(path);
            Object dev = Files.getAttribute(path, "unix:dev", LinkOption.NOFOLLOW_LINKS);
            Object ino = Files.getAttribute(path, "unix:ino", LinkOption.NOFOLLOW_LINKS);
            int storeHash = Objects.hash(store.name(), store.type());
            return "linux:" + Integer.toHexString(storeHash) + ":" + dev + ":" + ino;
        } catch (IOException ex) {
            throw new IllegalStateException("unable to inspect path identity", ex);
        }
    }

    /**
     * Verifies containment, absence of symlinks from {@code root} to {@code item}, matching device
     * and {@link FileStore} (detecting mounts), single hard link for regular files, and absence of
     * group/other write permissions.
     *
     * @param root validated root boundary
     * @param item target path beneath {@code root}
     * @param access requested access right
     * @return {@code true} if all Linux safety invariants hold
     */
    @Override
    public boolean safe(Path root, Path item, Access access) {
        Objects.requireNonNull(root, "root");
        Objects.requireNonNull(item, "item");
        Objects.requireNonNull(access, "access");
        Predicate<Path> extra = extraSafeCheck.get();
        if (extra != null && !extra.test(item)) {
            return false;
        }
        try {
            Path normRoot = root.toAbsolutePath().normalize();
            Path normItem = item.toAbsolutePath().normalize();
            if (!normItem.startsWith(normRoot)) {
                return false;
            }
            // Verify every component from root through item has no symlinks and stays on same dev/store.
            Object rootDev = Files.getAttribute(normRoot, "unix:dev", LinkOption.NOFOLLOW_LINKS);
            FileStore rootStore = Files.getFileStore(normRoot);

            Path current = normRoot;
            if (Files.isSymbolicLink(current)) {
                return false;
            }
            Path rel = normRoot.relativize(normItem);
            if (!normRoot.equals(normItem)) {
                for (Path part : rel) {
                    current = current.resolve(part);
                    if (Files.isSymbolicLink(current)) {
                        return false;
                    }
                    if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                        Object curDev = Files.getAttribute(current, "unix:dev", LinkOption.NOFOLLOW_LINKS);
                        if (!Objects.equals(rootDev, curDev) || !rootStore.equals(Files.getFileStore(current))) {
                            return false;
                        }
                    }
                }
            }

            if (Files.exists(normItem, LinkOption.NOFOLLOW_LINKS)) {
                BasicFileAttributes attrs = Files.readAttributes(
                        normItem, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (attrs.isSymbolicLink() || attrs.isOther()) {
                    return false;
                }
                if (attrs.isRegularFile()) {
                    Object nlink = Files.getAttribute(normItem, "unix:nlink", LinkOption.NOFOLLOW_LINKS);
                    if (nlink instanceof Number n && n.intValue() != 1) {
                        return false;
                    }
                }
                Set<PosixFilePermission> perms = Files.getPosixFilePermissions(normItem, LinkOption.NOFOLLOW_LINKS);
                if (perms.contains(PosixFilePermission.GROUP_WRITE)
                        || perms.contains(PosixFilePermission.OTHERS_WRITE)) {
                    return false;
                }
            }
            return true;
        } catch (Exception ex) {
            return false;
        }
    }

    /**
     * Reports whether this host guard attests exclusive quiescence for {@code ref}.
     *
     * @param ref workspace reference
     * @return {@code true} if the exclusive fence is held
     */
    @Override
    public boolean quiescent(WorkspaceRef ref) {
        Objects.requireNonNull(ref, "ref");
        Predicate<WorkspaceRef> pred = quiescentPredicate.get();
        if (pred != null) {
            return pred.test(ref);
        }
        return quiescentFlag.get();
    }

    /**
     * Invokes any configured persistence hook and then forces real directory metadata via
     * {@link FileChannel#force(boolean)}.
     *
     * @param directory directory path to persist
     */
    @Override
    public void persist(Path directory) {
        Objects.requireNonNull(directory, "directory");
        Consumer<Path> hook = persistHook.get();
        if (hook != null) {
            hook.accept(directory);
        }
        try (FileChannel ch = FileChannel.open(directory, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            ch.force(true);
        } catch (IOException ex) {
            throw new IllegalStateException("directory fsync failed", ex);
        }
    }
}
