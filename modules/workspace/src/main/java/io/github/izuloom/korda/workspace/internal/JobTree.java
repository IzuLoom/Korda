package io.github.izuloom.korda.workspace.internal;

import io.github.izuloom.korda.workspace.Access;
import io.github.izuloom.korda.workspace.HostGuard;
import io.github.izuloom.korda.workspace.WorkspaceException;
import io.github.izuloom.korda.workspace.WorkspaceRef;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.DirectoryStream;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.text.Normalizer;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * Low-level target filesystem primitives enforcing private owner-only permissions, symlink-free
 * ancestor chains, exact Unicode spelling verification (alias and collision detection),
 * single-link regular-file checks, and descriptor-relative {@link SecureDirectoryStream} opens
 * with fail-closed attested-fence fallback.
 */
public final class JobTree {
    private static final Set<PosixFilePermission> OWNER_DIR_PERMS =
            PosixFilePermissions.fromString("rwx------");
    private static final Set<PosixFilePermission> OWNER_FILE_PERMS =
            PosixFilePermissions.fromString("rw-------");

    /** Prevents instantiation of this stateless filesystem utility. */
    private JobTree() {}

    /**
     * Verifies that {@code path} and every existing ancestor component up to the filesystem root
     * contain no symbolic links.
     *
     * @param path absolute path to check
     * @param traceId correlation trace ID
     */
    public static void requireNoSymlinkAncestors(Path path, String traceId) {
        Objects.requireNonNull(path, "path");
        if (!path.isAbsolute()) {
            throw WorkspaceException.of("UNSAFE_PATH", traceId);
        }
        Path current = path.getRoot();
        if (current == null) {
            throw WorkspaceException.of("UNSAFE_PATH", traceId);
        }
        for (Path part : path) {
            current = current.resolve(part);
            if (Files.isSymbolicLink(current)) {
                throw WorkspaceException.of("UNSAFE_PATH", traceId);
            }
        }
    }

    /**
     * Verifies that {@code dir} exists as a real non-symlink directory and on POSIX filesystems
     * has no group or other write permissions (and optionally requires strict {@code rwx------}).
     *
     * @param dir directory to inspect
     * @param strictOwnerOnly {@code true} to forbid all group and other bits (used for {@code control/})
     * @param traceId correlation trace ID
     */
    public static void requirePrivateDirectory(Path dir, boolean strictOwnerOnly, String traceId) {
        requireNoSymlinkAncestors(dir, traceId);
        try {
            BasicFileAttributes attrs = Files.readAttributes(dir, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attrs.isDirectory() || attrs.isSymbolicLink()) {
                throw WorkspaceException.of("UNSAFE_PATH", traceId);
            }
            if (supportsPosix(dir.getFileSystem())) {
                Set<PosixFilePermission> perms = Files.getPosixFilePermissions(dir, LinkOption.NOFOLLOW_LINKS);
                if (strictOwnerOnly) {
                    if (!OWNER_DIR_PERMS.equals(perms)) {
                        throw WorkspaceException.of("UNSAFE_PATH", traceId);
                    }
                } else {
                    if (perms.contains(PosixFilePermission.GROUP_WRITE)
                            || perms.contains(PosixFilePermission.OTHERS_WRITE)) {
                        throw WorkspaceException.of("UNSAFE_PATH", traceId);
                    }
                }
            }
        } catch (WorkspaceException ex) {
            throw ex;
        } catch (Exception ex) {
            throw WorkspaceException.of("UNSAFE_PATH", traceId);
        }
    }

    /**
     * Creates a single fresh directory with owner-only permissions under an existing validated
     * parent, failing if it already exists or if any symlink is encountered.
     *
     * @param dir fresh directory path to create
     * @param traceId correlation trace ID
     */
    public static void createPrivateDirectory(Path dir, String traceId) {
        try {
            if (supportsPosix(dir.getFileSystem())) {
                FileAttribute<Set<PosixFilePermission>> attr = PosixFilePermissions.asFileAttribute(OWNER_DIR_PERMS);
                Files.createDirectory(dir, attr);
            } else {
                Files.createDirectory(dir);
            }
        } catch (Exception ex) {
            throw WorkspaceException.of("STORE_UNAVAILABLE", traceId);
        }
    }

    /**
     * Ensures {@code dir} exists as a private owner-only directory, creating it if absent.
     *
     * @param dir directory path
     * @param traceId correlation trace ID
     */
    public static void ensurePrivateDirectory(Path dir, String traceId) {
        if (Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
            requirePrivateDirectory(dir, true, traceId);
            return;
        }
        createPrivateDirectory(dir, traceId);
    }

    /**
     * Opens a {@link FileChannel} with {@code NOFOLLOW_LINKS} on POSIX filesystems, or validates
     * non-symlink attributes immediately before opening on non-POSIX filesystems (such as Windows)
     * that reject {@code LinkOption.NOFOLLOW_LINKS} on channel open.
     *
     * @param file target file path
     * @param options requested open options (without {@code NOFOLLOW_LINKS})
     * @param attrs optional file attributes for creation
     * @return opened {@link FileChannel}
     * @throws IOException if opening fails or the target is a symbolic link or reparse point
     */
    public static FileChannel openNoFollow(
            Path file,
            Set<java.nio.file.OpenOption> options,
            FileAttribute<?>... attrs) throws IOException {
        if (supportsPosix(file.getFileSystem())) {
            java.util.Set<java.nio.file.OpenOption> posixOpts = new java.util.LinkedHashSet<>(options);
            posixOpts.add(LinkOption.NOFOLLOW_LINKS);
            return FileChannel.open(file, posixOpts, attrs);
        }
        if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            BasicFileAttributes existing = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (existing.isSymbolicLink() || existing.isOther()) {
                throw new IOException("Symbolic link or reparse point forbidden: " + file);
            }
        }
        return FileChannel.open(file, options, attrs);
    }

    /**
     * Opens a brand-new private file with {@code CREATE_NEW}, {@code WRITE}, and
     * {@code NOFOLLOW_LINKS} and owner-only permissions on POSIX filesystems.
     *
     * @param file target file path
     * @return open writable {@link FileChannel}
     * @throws IOException if file creation fails
     */
    public static FileChannel openNewPrivateFile(Path file) throws IOException {
        Set<java.nio.file.OpenOption> opts = Set.of(
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE);
        if (supportsPosix(file.getFileSystem())) {
            FileAttribute<Set<PosixFilePermission>> attr = PosixFilePermissions.asFileAttribute(OWNER_FILE_PERMS);
            return openNoFollow(file, opts, attr);
        }
        return openNoFollow(file, opts);
    }

    /**
     * Queries {@link HostGuard#identity(Path)} and validates the returned identity, mapping any
     * exception or invalid value to {@code UNSAFE_PATH}.
     *
     * @param guard host guard
     * @param path path to identify
     * @param traceId correlation trace ID
     * @return validated opaque identity string
     */
    public static String requireIdentity(HostGuard guard, Path path, String traceId) {
        try {
            String id = guard.identity(path);
            return MappingCodec.validateIdentity(id);
        } catch (Exception ex) {
            throw WorkspaceException.of("UNSAFE_PATH", traceId);
        }
    }

    /**
     * Queries {@link HostGuard#safe(Path, Path, Access)} and fails closed with {@code UNSAFE_PATH}
     * on {@code false} or any exception.
     *
     * @param guard host guard
     * @param root validated root boundary
     * @param item candidate component or leaf path
     * @param access requested access right
     * @param traceId correlation trace ID
     */
    public static void requireSafe(HostGuard guard, Path root, Path item, Access access, String traceId) {
        boolean ok;
        try {
            ok = guard.safe(root, item, access);
        } catch (Exception ex) {
            throw WorkspaceException.of("UNSAFE_PATH", traceId);
        }
        if (!ok) {
            throw WorkspaceException.of("UNSAFE_PATH", traceId);
        }
    }

    /**
     * Queries {@link HostGuard#quiescent(WorkspaceRef)} failing closed on {@code false} or
     * exceptions.
     *
     * @param guard host guard
     * @param ref workspace reference
     * @return {@code true} only when the guard attests exclusive quiescence
     */
    public static boolean isQuiescent(HostGuard guard, WorkspaceRef ref) {
        try {
            return guard.quiescent(ref);
        } catch (Exception ex) {
            return false;
        }
    }

    /**
     * Resolves an existing directory within {@code areaRoot} by walking one component at a time
     * without following symlinks, verifying exact directory entry spellings and {@code guard.safe}.
     *
     * @param areaRoot validated area root path
     * @param areaIdentity recorded area root identity
     * @param segments logical NFC segments (may be empty for the area root itself)
     * @param access requested access right
     * @param ref workspace reference for quiescence checks
     * @param guard host guard
     * @param traceId correlation trace ID
     * @return validated existing absolute directory path
     */
    public static Path resolveExistingDirectory(
            Path areaRoot,
            String areaIdentity,
            List<String> segments,
            Access access,
            WorkspaceRef ref,
            HostGuard guard,
            String traceId) {
        if (!isQuiescent(guard, ref)) {
            throw WorkspaceException.of("UNSAFE_PATH", traceId);
        }
        if (!requireIdentity(guard, areaRoot, traceId).equals(areaIdentity)) {
            throw WorkspaceException.of("UNSAFE_PATH", traceId);
        }
        requireSafe(guard, areaRoot, areaRoot, access, traceId);

        Path current = areaRoot;
        try (DirectoryStream<Path> rootStream = Files.newDirectoryStream(areaRoot)) {
            if (rootStream instanceof SecureDirectoryStream<Path> sds) {
                SecureDirectoryStream<Path> active = sds;
                boolean ownsActive = false;
                try {
                    for (String seg : segments) {
                        requireUniqueExactEntry(active, seg, traceId);
                        Path nextPath = current.resolve(seg);
                        requireDirectoryNoFollow(nextPath, traceId);
                        requireSafe(guard, areaRoot, nextPath, access, traceId);
                        SecureDirectoryStream<Path> child = active.newDirectoryStream(
                                Path.of(seg), LinkOption.NOFOLLOW_LINKS);
                        if (ownsActive) {
                            active.close();
                        }
                        active = child;
                        ownsActive = true;
                        current = nextPath;
                    }
                } finally {
                    if (ownsActive) {
                        active.close();
                    }
                }
            } else {
                // Provider lacks SecureDirectoryStream: require attested exclusive quiescence and revalidate chain.
                current = walkWithoutSecureStream(areaRoot, areaIdentity, segments, access, ref, guard, traceId);
            }
        } catch (WorkspaceException ex) {
            throw ex;
        } catch (Exception ex) {
            throw WorkspaceException.of("UNSAFE_PATH", traceId);
        }
        if (!isQuiescent(guard, ref) || !requireIdentity(guard, areaRoot, traceId).equals(areaIdentity)) {
            throw WorkspaceException.of("UNSAFE_PATH", traceId);
        }
        return current.toAbsolutePath();
    }

    /**
     * Opens a regular single-link file for read-only access at offset zero using descriptor-relative
     * {@link SecureDirectoryStream} traversal where available, or fails closed unless attested
     * exclusive ancestry holds across the full operation.
     *
     * @param areaRoot validated area root path
     * @param areaIdentity recorded area root identity
     * @param segments non-empty logical path segments
     * @param access {@link Access#READ} or {@link Access#EXPORT}
     * @param ref workspace reference
     * @param guard host guard
     * @param traceId correlation trace ID
     * @return opened read-only channel and verified leaf identity
     */
    public static OpenedFile openForRead(
            Path areaRoot,
            String areaIdentity,
            List<String> segments,
            Access access,
            WorkspaceRef ref,
            HostGuard guard,
            String traceId) {
        if (segments.isEmpty()) {
            throw new IllegalArgumentException("file segments must be non-empty");
        }
        if (!isQuiescent(guard, ref)) {
            throw WorkspaceException.of("UNSAFE_PATH", traceId);
        }
        if (!requireIdentity(guard, areaRoot, traceId).equals(areaIdentity)) {
            throw WorkspaceException.of("UNSAFE_PATH", traceId);
        }
        requireSafe(guard, areaRoot, areaRoot, access, traceId);

        List<String> parentSegs = segments.subList(0, segments.size() - 1);
        String leaf = segments.get(segments.size() - 1);
        Path current = areaRoot;

        try (DirectoryStream<Path> rootStream = Files.newDirectoryStream(areaRoot)) {
            if (rootStream instanceof SecureDirectoryStream<Path> sds) {
                SecureDirectoryStream<Path> active = sds;
                boolean ownsActive = false;
                try {
                    for (String seg : parentSegs) {
                        requireUniqueExactEntry(active, seg, traceId);
                        Path nextPath = current.resolve(seg);
                        requireDirectoryNoFollow(nextPath, traceId);
                        requireSafe(guard, areaRoot, nextPath, access, traceId);
                        SecureDirectoryStream<Path> child = active.newDirectoryStream(
                                Path.of(seg), LinkOption.NOFOLLOW_LINKS);
                        if (ownsActive) {
                            active.close();
                        }
                        active = child;
                        ownsActive = true;
                        current = nextPath;
                    }
                    requireUniqueExactEntry(active, leaf, traceId);
                    Path leafPath = current.resolve(leaf);
                    requireRegularSingleLink(leafPath, traceId);
                    requireSafe(guard, areaRoot, leafPath, access, traceId);
                    String beforeId = requireIdentity(guard, leafPath, traceId);
                    SeekableByteChannel ch = active.newByteChannel(
                            Path.of(leaf),
                            Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS));
                    try {
                        String afterId = requireIdentity(guard, leafPath, traceId);
                        if (!beforeId.equals(afterId)
                                || !requireIdentity(guard, areaRoot, traceId).equals(areaIdentity)
                                || !isQuiescent(guard, ref)) {
                            ch.close();
                            throw WorkspaceException.of("UNSAFE_PATH", traceId);
                        }
                        ch.position(0L);
                        return new OpenedFile(ch, leafPath, beforeId);
                    } catch (WorkspaceException ex) {
                        closeQuietly(ch);
                        throw ex;
                    } catch (Exception ex) {
                        closeQuietly(ch);
                        throw WorkspaceException.of("UNSAFE_PATH", traceId);
                    }
                } finally {
                    if (ownsActive) {
                        active.close();
                    }
                }
            } else {
                // Provider lacks SecureDirectoryStream: require attested exclusive quiescence before and after.
                Path parentPath = walkWithoutSecureStream(areaRoot, areaIdentity, parentSegs, access, ref, guard, traceId);
                requireUniqueExactEntryInPath(parentPath, leaf, traceId);
                Path leafPath = parentPath.resolve(leaf);
                requireRegularSingleLink(leafPath, traceId);
                requireSafe(guard, areaRoot, leafPath, access, traceId);
                String beforeId = requireIdentity(guard, leafPath, traceId);
                if (!isQuiescent(guard, ref)) {
                    throw WorkspaceException.of("UNSAFE_PATH", traceId);
                }
                Set<java.nio.file.OpenOption> readOpts = supportsPosix(leafPath.getFileSystem())
                        ? Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)
                        : Set.of(StandardOpenOption.READ);
                SeekableByteChannel ch = Files.newByteChannel(leafPath, readOpts);
                try {
                    String afterId = requireIdentity(guard, leafPath, traceId);
                    if (!beforeId.equals(afterId)
                            || !requireIdentity(guard, areaRoot, traceId).equals(areaIdentity)
                            || !isQuiescent(guard, ref)) {
                        ch.close();
                        throw WorkspaceException.of("UNSAFE_PATH", traceId);
                    }
                    // Revalidate the entire chain after open when SecureDirectoryStream is absent.
                    walkWithoutSecureStream(areaRoot, areaIdentity, parentSegs, access, ref, guard, traceId);
                    ch.position(0L);
                    return new OpenedFile(ch, leafPath, beforeId);
                } catch (WorkspaceException ex) {
                    closeQuietly(ch);
                    throw ex;
                } catch (Exception ex) {
                    closeQuietly(ch);
                    throw WorkspaceException.of("UNSAFE_PATH", traceId);
                }
            }
        } catch (WorkspaceException ex) {
            throw ex;
        } catch (Exception ex) {
            throw WorkspaceException.of("UNSAFE_PATH", traceId);
        }
    }

    /**
     * Creates a brand-new regular file under an existing validated parent directory using
     * {@code CREATE_NEW} and {@code NOFOLLOW_LINKS}, rejecting any existing file or spelling alias.
     *
     * @param areaRoot validated area root path
     * @param areaIdentity recorded area root identity
     * @param segments non-empty logical path segments
     * @param ref workspace reference
     * @param guard host guard
     * @param traceId correlation trace ID
     * @return opened write-only channel and verified leaf identity
     */
    public static OpenedFile openForCreate(
            Path areaRoot,
            String areaIdentity,
            List<String> segments,
            WorkspaceRef ref,
            HostGuard guard,
            String traceId) {
        if (segments.isEmpty()) {
            throw new IllegalArgumentException("file segments must be non-empty");
        }
        if (!isQuiescent(guard, ref)) {
            throw WorkspaceException.of("UNSAFE_PATH", traceId);
        }
        if (!requireIdentity(guard, areaRoot, traceId).equals(areaIdentity)) {
            throw WorkspaceException.of("UNSAFE_PATH", traceId);
        }
        requireSafe(guard, areaRoot, areaRoot, Access.WRITE, traceId);

        List<String> parentSegs = segments.subList(0, segments.size() - 1);
        String leaf = segments.get(segments.size() - 1);
        Path current = areaRoot;

        try (DirectoryStream<Path> rootStream = Files.newDirectoryStream(areaRoot)) {
            if (rootStream instanceof SecureDirectoryStream<Path> sds) {
                SecureDirectoryStream<Path> active = sds;
                boolean ownsActive = false;
                try {
                    for (String seg : parentSegs) {
                        requireUniqueExactEntry(active, seg, traceId);
                        Path nextPath = current.resolve(seg);
                        requireDirectoryNoFollow(nextPath, traceId);
                        requireSafe(guard, areaRoot, nextPath, Access.WRITE, traceId);
                        SecureDirectoryStream<Path> child = active.newDirectoryStream(
                                Path.of(seg), LinkOption.NOFOLLOW_LINKS);
                        if (ownsActive) {
                            active.close();
                        }
                        active = child;
                        ownsActive = true;
                        current = nextPath;
                    }
                    requireNoConflictingEntry(active, leaf, traceId);
                    Path leafPath = current.resolve(leaf);
                    requireSafe(guard, areaRoot, leafPath, Access.WRITE, traceId);
                    SeekableByteChannel ch = openCreateNewRelative(active, current.getFileSystem(), leaf);
                    try {
                        guard.persist(current);
                        requireRegularSingleLink(leafPath, traceId);
                        requireSafe(guard, areaRoot, leafPath, Access.WRITE, traceId);
                        String leafId = requireIdentity(guard, leafPath, traceId);
                        if (!requireIdentity(guard, areaRoot, traceId).equals(areaIdentity)
                                || !isQuiescent(guard, ref)) {
                            ch.close();
                            throw WorkspaceException.of("UNSAFE_PATH", traceId);
                        }
                        ch.position(0L);
                        return new OpenedFile(ch, leafPath, leafId);
                    } catch (WorkspaceException ex) {
                        closeQuietly(ch);
                        throw ex;
                    } catch (Exception ex) {
                        closeQuietly(ch);
                        throw WorkspaceException.of("STORE_UNAVAILABLE", traceId);
                    }
                } finally {
                    if (ownsActive) {
                        active.close();
                    }
                }
            } else {
                Path parentPath = walkWithoutSecureStream(areaRoot, areaIdentity, parentSegs, Access.WRITE, ref, guard, traceId);
                requireNoConflictingEntryInPath(parentPath, leaf, traceId);
                Path leafPath = parentPath.resolve(leaf);
                requireSafe(guard, areaRoot, leafPath, Access.WRITE, traceId);
                if (!isQuiescent(guard, ref)) {
                    throw WorkspaceException.of("UNSAFE_PATH", traceId);
                }
                SeekableByteChannel ch = openNewPrivateFile(leafPath);
                try {
                    guard.persist(parentPath);
                    requireRegularSingleLink(leafPath, traceId);
                    requireSafe(guard, areaRoot, leafPath, Access.WRITE, traceId);
                    String leafId = requireIdentity(guard, leafPath, traceId);
                    if (!requireIdentity(guard, areaRoot, traceId).equals(areaIdentity)
                            || !isQuiescent(guard, ref)) {
                        ch.close();
                        throw WorkspaceException.of("UNSAFE_PATH", traceId);
                    }
                    walkWithoutSecureStream(areaRoot, areaIdentity, parentSegs, Access.WRITE, ref, guard, traceId);
                    ch.position(0L);
                    return new OpenedFile(ch, leafPath, leafId);
                } catch (WorkspaceException ex) {
                    closeQuietly(ch);
                    throw ex;
                } catch (Exception ex) {
                    closeQuietly(ch);
                    throw WorkspaceException.of("STORE_UNAVAILABLE", traceId);
                }
            }
        } catch (WorkspaceException ex) {
            throw ex;
        } catch (Exception ex) {
            throw WorkspaceException.of("UNSAFE_PATH", traceId);
        }
    }

    /**
     * Opens a new private file relative to a {@link SecureDirectoryStream} with {@code CREATE_NEW},
     * {@code WRITE}, and {@code NOFOLLOW_LINKS}.
     *
     * @param dir open secure directory stream
     * @param fs target filesystem
     * @param leaf leaf filename
     * @return opened write-only channel
     * @throws IOException if creation fails
     */
    private static SeekableByteChannel openCreateNewRelative(
            SecureDirectoryStream<Path> dir,
            FileSystem fs,
            String leaf) throws IOException {
        Set<java.nio.file.OpenOption> opts = Set.of(
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS);
        if (supportsPosix(fs)) {
            FileAttribute<Set<PosixFilePermission>> attr = PosixFilePermissions.asFileAttribute(OWNER_FILE_PERMS);
            return dir.newByteChannel(Path.of(leaf), opts, attr);
        }
        return dir.newByteChannel(Path.of(leaf), opts);
    }

    /**
     * Fallback component-by-component traversal used only when the filesystem provider does not
     * support {@link SecureDirectoryStream}; requires {@link HostGuard#quiescent(WorkspaceRef)}
     * throughout.
     *
     * @param areaRoot area root path
     * @param areaIdentity recorded area root identity
     * @param segments directory segments to walk
     * @param access requested access right
     * @param ref workspace reference
     * @param guard host guard
     * @param traceId correlation trace ID
     * @return validated target directory path
     */
    private static Path walkWithoutSecureStream(
            Path areaRoot,
            String areaIdentity,
            List<String> segments,
            Access access,
            WorkspaceRef ref,
            HostGuard guard,
            String traceId) {
        if (!isQuiescent(guard, ref)) {
            throw WorkspaceException.of("UNSAFE_PATH", traceId);
        }
        if (!requireIdentity(guard, areaRoot, traceId).equals(areaIdentity)) {
            throw WorkspaceException.of("UNSAFE_PATH", traceId);
        }
        Path current = areaRoot;
        for (String seg : segments) {
            if (!isQuiescent(guard, ref)) {
                throw WorkspaceException.of("UNSAFE_PATH", traceId);
            }
            requireUniqueExactEntryInPath(current, seg, traceId);
            current = current.resolve(seg);
            requireDirectoryNoFollow(current, traceId);
            requireSafe(guard, areaRoot, current, access, traceId);
        }
        return current;
    }

    /**
     * Verifies via a fresh directory listing on {@code parent} that exactly one entry matches
     * {@code segment} (even case-insensitively or under NFC normalization) and that its exact
     * spelling equals {@code segment}.
     *
     * @param parent parent directory path
     * @param segment expected NFC segment name
     * @param traceId correlation trace ID
     */
    private static void requireUniqueExactEntryInPath(Path parent, String segment, String traceId) {
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(parent)) {
            requireUniqueExactEntry(ds, segment, traceId);
        } catch (WorkspaceException ex) {
            throw ex;
        } catch (Exception ex) {
            throw WorkspaceException.of("UNSAFE_PATH", traceId);
        }
    }

    /**
     * Scans {@code stream} (or reopens its listing via a copy-safe iteration) to verify that
     * {@code segment} exists with an exact scalar spelling and zero case or normalization aliases.
     *
     * <p>Note: A {@link SecureDirectoryStream} can only be iterated once; callers must pass a
     * fresh stream or reopen if needed. Here we open a fresh sibling check stream on {@code parent}
     * when needed, or scan once on non-reused streams. To keep {@link SecureDirectoryStream}
     * reusable across hops without exhausting its iterator, this helper checks via the stream's
     * entry scan only on freshly opened streams—actually Java's {@code SecureDirectoryStream}
     * allows {@code newDirectoryStream}/{@code newByteChannel} even after iteration! Let's verify
     * safely by iterating once per hop on the current stream before moving to the child.
     *
     * @param stream open directory stream on the current directory
     * @param segment expected NFC segment name
     * @param traceId correlation trace ID
     */
    private static void requireUniqueExactEntry(DirectoryStream<Path> stream, String segment, String traceId) {
        int exactMatches = 0;
        int equivalentMatches = 0;
        String lowerTarget = segment.toLowerCase(Locale.ROOT);
        for (Path entry : stream) {
            Path fn = entry.getFileName();
            if (fn == null) {
                continue;
            }
            String actual = fn.toString();
            if (segment.equals(actual)) {
                exactMatches++;
                equivalentMatches++;
            } else if (isAliasCollision(actual, segment, lowerTarget)) {
                equivalentMatches++;
            }
        }
        if (exactMatches != 1 || equivalentMatches != 1) {
            throw WorkspaceException.of("UNSAFE_PATH", traceId);
        }
    }

    /**
     * Verifies that no entry in {@code parent} collides with {@code segment} exactly,
     * case-insensitively, or under NFC normalization.
     *
     * @param parent parent directory path
     * @param segment fresh filename to create
     * @param traceId correlation trace ID
     */
    private static void requireNoConflictingEntryInPath(Path parent, String segment, String traceId) {
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(parent)) {
            requireNoConflictingEntry(ds, segment, traceId);
        } catch (WorkspaceException ex) {
            throw ex;
        } catch (Exception ex) {
            throw WorkspaceException.of("UNSAFE_PATH", traceId);
        }
    }

    /**
     * Verifies that no entry in {@code stream} collides with {@code segment} exactly,
     * case-insensitively, or under NFC normalization.
     *
     * @param stream open directory stream
     * @param segment fresh filename to create
     * @param traceId correlation trace ID
     */
    private static void requireNoConflictingEntry(DirectoryStream<Path> stream, String segment, String traceId) {
        String lowerTarget = segment.toLowerCase(Locale.ROOT);
        for (Path entry : stream) {
            Path fn = entry.getFileName();
            if (fn == null) {
                continue;
            }
            String actual = fn.toString();
            if (segment.equals(actual) || isAliasCollision(actual, segment, lowerTarget)) {
                throw WorkspaceException.of("UNSAFE_PATH", traceId);
            }
        }
    }

    /**
     * Detects whether {@code actual} collides with {@code expected} under case-folding or NFC
     * normalization.
     *
     * @param actual directory entry filename
     * @param expected validated NFC segment
     * @param lowerExpected {@code expected.toLowerCase(Locale.ROOT)}
     * @return {@code true} if {@code actual} is a case or normalization alias
     */
    private static boolean isAliasCollision(String actual, String expected, String lowerExpected) {
        if (actual.toLowerCase(Locale.ROOT).equals(lowerExpected)) {
            return true;
        }
        String nfcActual = Normalizer.normalize(actual, Normalizer.Form.NFC);
        return nfcActual.equals(expected) || nfcActual.toLowerCase(Locale.ROOT).equals(lowerExpected);
    }

    /**
     * Verifies that {@code path} is an existing real directory and not a symbolic link.
     *
     * @param path candidate directory path
     * @param traceId correlation trace ID
     */
    public static void requireDirectoryNoFollow(Path path, String traceId) {
        try {
            BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attrs.isDirectory() || attrs.isSymbolicLink() || attrs.isOther()) {
                throw WorkspaceException.of("UNSAFE_PATH", traceId);
            }
        } catch (WorkspaceException ex) {
            throw ex;
        } catch (Exception ex) {
            throw WorkspaceException.of("UNSAFE_PATH", traceId);
        }
    }

    /**
     * Verifies that {@code path} is a regular file (not symlink, directory, pipe, device, or
     * junction) with link count 1 when the filesystem exposes {@code unix:nlink}.
     *
     * @param path candidate file path
     * @param traceId correlation trace ID
     */
    public static void requireRegularSingleLink(Path path, String traceId) {
        try {
            BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attrs.isRegularFile() || attrs.isSymbolicLink() || attrs.isDirectory() || attrs.isOther()) {
                throw WorkspaceException.of("UNSAFE_PATH", traceId);
            }
            if (path.getFileSystem().supportedFileAttributeViews().contains("unix")) {
                Object nlink = Files.getAttribute(path, "unix:nlink", LinkOption.NOFOLLOW_LINKS);
                if (nlink instanceof Number n && n.intValue() != 1) {
                    throw WorkspaceException.of("UNSAFE_PATH", traceId);
                }
            }
        } catch (WorkspaceException ex) {
            throw ex;
        } catch (Exception ex) {
            throw WorkspaceException.of("UNSAFE_PATH", traceId);
        }
    }

    /**
     * Returns whether {@code fs} supports POSIX file attribute views.
     *
     * @param fs filesystem instance
     * @return {@code true} if {@code "posix"} is supported
     */
    public static boolean supportsPosix(FileSystem fs) {
        return fs.supportedFileAttributeViews().contains("posix");
    }

    /**
     * Closes a channel suppressing any secondary {@link IOException}.
     *
     * @param channel channel to close
     */
    public static void closeQuietly(SeekableByteChannel channel) {
        if (channel != null) {
            try {
                channel.close();
            } catch (IOException ignored) {
                // Best-effort cleanup on failure path.
            }
        }
    }

    /**
     * Result of opening a validated file under a pinned root.
     *
     * @param channel opened underlying byte channel positioned at zero
     * @param path resolved host path
     * @param identity verified leaf filesystem identity
     */
    public record OpenedFile(SeekableByteChannel channel, Path path, String identity) {}
}
