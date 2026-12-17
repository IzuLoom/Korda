package io.github.izuloom.korda.release.internal.integrity;

import io.github.izuloom.korda.release.internal.Validation;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Objects;

/**
 * No-follow filesystem utilities enforcing REL-1.3 boundary guarantees: rejecting symbolic links,
 * hard-link aliases, reparse points, path escapes, file-identity swaps during reads, oversized
 * reads before allocation, and non-exclusive writes.
 */
public final class SecureFiles {

    /** Maximum permitted bytes for a structured external report (32 MiB). */
    public static final long MAX_REPORT_BYTES = 32L * 1024L * 1024L;

    /** Maximum permitted bytes for a single context attachment (16 MiB). */
    public static final long MAX_ATTACHMENT_BYTES = 16L * 1024L * 1024L;

    /** Maximum permitted total payload bytes across a candidate inventory (4 GiB). */
    public static final long MAX_CANDIDATE_TOTAL_BYTES = 4L * 1024L * 1024L * 1024L;

    /** Maximum permitted files in a candidate inventory. */
    public static final int MAX_CANDIDATE_FILES = 10_000;

    private static final int BUFFER_SIZE = 64 * 1024;
    private static final HexFormat LOWER_HEX = HexFormat.of();

    /** Prevents instantiation of this stateless filesystem security utility. */
    private SecureFiles() {}

    /**
     * Immutable streaming hash result for a verified regular file.
     *
     * @param size exact byte count read
     * @param sha256 lowercase 64-hex SHA-256 digest
     * @param fileKey platform file key observed at open and close (may be null on non-POSIX FS)
     */
    public record FileHash(long size, String sha256, Object fileKey) {
        /**
         * Validates nonnegativity of size and SHA-256 syntax.
         *
         * @param size byte count
         * @param sha256 lowercase 64-hex digest
         * @param fileKey optional filesystem identity key
         */
        public FileHash {
            if (size < 0L) {
                throw new IllegalArgumentException("size must be nonnegative");
            }
            Validation.requireSha256(sha256, "sha256");
        }
    }

    /**
     * Immutable bounded file read result pairing raw bytes, length, and SHA-256 digest.
     *
     * @param bytes exact file bytes
     * @param size exact byte length
     * @param sha256 lowercase 64-hex SHA-256 digest
     */
    public record HashedBytes(byte[] bytes, long size, String sha256) {
        /**
         * Validates bytes array, length agreement, and digest syntax.
         *
         * @param bytes raw file bytes
         * @param size byte length
         * @param sha256 lowercase 64-hex SHA-256 digest
         */
        public HashedBytes {
            Objects.requireNonNull(bytes, "bytes");
            if (size != bytes.length) {
                throw new IllegalArgumentException("size does not match bytes length");
            }
            Validation.requireSha256(sha256, "sha256");
        }
    }

    /**
     * Rejects any symbolic link in {@code path} or any of its existing ancestor directories.
     *
     * @param path absolute or relative path to inspect
     * @throws IOException if any existing component is a symbolic link
     */
    public static void requireNoSymlinkAncestors(Path path) throws IOException {
        Objects.requireNonNull(path, "path");
        Path abs = path.toAbsolutePath().normalize();
        Path root = abs.getRoot();
        if (root == null) {
            throw new IOException("Path has no filesystem root: " + path);
        }
        Path cur = root;
        for (Path part : abs) {
            cur = cur.resolve(part);
            if (Files.exists(cur, LinkOption.NOFOLLOW_LINKS)) {
                BasicFileAttributes attrs = Files.readAttributes(cur, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (attrs.isSymbolicLink() || attrs.isOther()) {
                    throw new IOException("Symbolic link or reparse point forbidden in path: " + cur);
                }
            }
        }
    }

    /**
     * Validates that {@code dir} is an existing, non-symlink directory with no symbolic ancestors.
     *
     * @param dir directory path
     * @param name label for diagnostics
     * @return canonical real path of the verified directory
     * @throws IOException if {@code dir} does not exist, is not a directory, or contains symlinks
     */
    public static Path requireExistingDirectory(Path dir, String name) throws IOException {
        Objects.requireNonNull(dir, name);
        requireNoSymlinkAncestors(dir);
        Path abs = dir.toAbsolutePath().normalize();
        BasicFileAttributes attrs = Files.readAttributes(abs, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attrs.isDirectory() || attrs.isSymbolicLink() || attrs.isOther()) {
            throw new IOException(name + " is not a regular directory: " + abs);
        }
        return abs.toRealPath(LinkOption.NOFOLLOW_LINKS);
    }

    /**
     * Validates that {@code dir} is an existing, empty, non-symlink directory with no symbolic
     * ancestors.
     *
     * @param dir directory path
     * @param name label for diagnostics
     * @return canonical real path of the verified empty directory
     * @throws IOException if {@code dir} does not exist, is symbolic, or contains any entries
     */
    public static Path requireEmptyDirectory(Path dir, String name) throws IOException {
        Path real = requireExistingDirectory(dir, name);
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(real)) {
            if (stream.iterator().hasNext()) {
                throw new IOException(name + " must be empty: " + real);
            }
        }
        return real;
    }

    /**
     * Resolves a validated relative POSIX path under {@code realRoot}, checking every intermediate
     * segment for symbolic links or escape outside {@code realRoot}.
     *
     * @param realRoot verified canonical root directory
     * @param relativePosix validated relative POSIX path
     * @return resolved path under {@code realRoot}
     * @throws IOException if any segment is a symbolic link or escapes {@code realRoot}
     */
    public static Path resolveUnderRoot(Path realRoot, String relativePosix) throws IOException {
        Validation.requireRelativePosixPath(relativePosix, "relativePosix");
        Path cur = realRoot;
        String[] segments = relativePosix.split("/", -1);
        for (String seg : segments) {
            cur = cur.resolve(seg);
            if (Files.exists(cur, LinkOption.NOFOLLOW_LINKS)) {
                BasicFileAttributes attrs = Files.readAttributes(cur, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (attrs.isSymbolicLink() || attrs.isOther()) {
                    throw new IOException("Symbolic link or reparse point forbidden: " + cur);
                }
            }
        }
        Path norm = cur.normalize();
        if (!norm.startsWith(realRoot)) {
            throw new IOException("Path escapes root: " + relativePosix);
        }
        return norm;
    }

    /**
     * Verifies POSIX hard-link count is 1 when supported by the underlying filesystem.
     *
     * @param file regular file path
     * @throws IOException if the file has multiple hard-link aliases
     */
    public static void requireNoHardLinkAlias(Path file) throws IOException {
        try {
            Object nlink = Files.getAttribute(file, "unix:nlink", LinkOption.NOFOLLOW_LINKS);
            if (nlink instanceof Number n && n.longValue() > 1L) {
                throw new IOException("Hard-link alias forbidden (nlink=" + n.longValue() + "): " + file);
            }
        } catch (UnsupportedOperationException | IllegalArgumentException ignored) {
            // Non-POSIX filesystem without unix:nlink attribute.
        }
    }

    /**
     * Streams a pinned regular file without following symbolic links, rejecting oversized files
     * before reading past {@code maxBytes} and verifying unchanged file identity and length at
     * close.
     *
     * @param file file path to stream
     * @param maxBytes maximum permitted byte count
     * @return verified {@link FileHash}
     * @throws IOException if the file is missing, symbolic, hard-linked, oversized, unreadable, or
     *     mutates during reading
     */
    public static FileHash streamHashRegularFile(Path file, long maxBytes) throws IOException {
        Objects.requireNonNull(file, "file");
        requireNoSymlinkAncestors(file);
        BasicFileAttributes before = readRegularAttributes(file);
        requireNoHardLinkAlias(file);
        if (before.size() > maxBytes) {
            throw new IOException("File exceeds maximum size limit (" + maxBytes + "): " + file);
        }
        MessageDigest md = CanonicalDigest.newSha256();
        long total = 0L;
        try (FileChannel ch = openNoFollowRead(file)) {
            long openSize = ch.size();
            if (openSize > maxBytes) {
                throw new IOException("File exceeds maximum size limit (" + maxBytes + "): " + file);
            }
            ByteBuffer buf = ByteBuffer.allocate(BUFFER_SIZE);
            while (true) {
                buf.clear();
                int n = ch.read(buf);
                if (n < 0) {
                    break;
                }
                if (n == 0) {
                    continue;
                }
                total += n;
                if (total > maxBytes) {
                    throw new IOException("File grew beyond maximum size limit (" + maxBytes + "): " + file);
                }
                md.update(buf.array(), 0, n);
            }
            if (ch.size() != total || total != before.size()) {
                throw new IOException("File length changed during verification: " + file);
            }
        }
        verifyUnchangedAfterRead(file, before, total);
        return new FileHash(total, LOWER_HEX.formatHex(md.digest()), before.fileKey());
    }

    /**
     * Reads a bounded regular file into memory while streaming SHA-256 without following links,
     * rejecting oversized files before allocation and verifying unchanged file identity at close.
     *
     * @param file regular file path
     * @param maxBytes maximum permitted byte count
     * @return verified {@link HashedBytes}
     * @throws IOException if the file is missing, symbolic, hard-linked, oversized, unreadable, or
     *     mutates during reading
     */
    public static HashedBytes readAndHashRegularFile(Path file, long maxBytes) throws IOException {
        Objects.requireNonNull(file, "file");
        requireNoSymlinkAncestors(file);
        BasicFileAttributes before = readRegularAttributes(file);
        requireNoHardLinkAlias(file);
        if (before.size() > maxBytes) {
            throw new IOException("File exceeds maximum size limit (" + maxBytes + "): " + file);
        }
        MessageDigest md = CanonicalDigest.newSha256();
        int initialCap = (int) Math.min(Math.max(before.size(), 256L), 1024L * 1024L);
        ByteArrayOutputStream baos = new ByteArrayOutputStream(initialCap);
        long total = 0L;
        try (FileChannel ch = openNoFollowRead(file)) {
            long openSize = ch.size();
            if (openSize > maxBytes) {
                throw new IOException("File exceeds maximum size limit (" + maxBytes + "): " + file);
            }
            ByteBuffer buf = ByteBuffer.allocate(BUFFER_SIZE);
            while (true) {
                buf.clear();
                int n = ch.read(buf);
                if (n < 0) {
                    break;
                }
                if (n == 0) {
                    continue;
                }
                total += n;
                if (total > maxBytes) {
                    throw new IOException("File grew beyond maximum size limit (" + maxBytes + "): " + file);
                }
                md.update(buf.array(), 0, n);
                baos.write(buf.array(), 0, n);
            }
            if (ch.size() != total || total != before.size()) {
                throw new IOException("File length changed during read: " + file);
            }
        }
        verifyUnchangedAfterRead(file, before, total);
        return new HashedBytes(baos.toByteArray(), total, LOWER_HEX.formatHex(md.digest()));
    }

    /**
     * Atomically publishes {@code content} to a brand-new destination {@code output} using a
     * private owner-only temporary sibling, file sync, create-only atomic link/promotion, and
     * parent directory sync. Existing destinations (including symbolic links) fail with
     * {@link FileAlreadyExistsException} without altering preexisting bytes.
     *
     * @param output fresh, absent destination file path
     * @param content exact UTF-8 or binary bytes to publish
     * @throws IOException if {@code output} already exists, parent has symlinks, or atomic
     *     create-only promotion fails
     */
    public static void writeAtomicallyCreateNew(Path output, byte[] content) throws IOException {
        Objects.requireNonNull(output, "output");
        Objects.requireNonNull(content, "content");
        Path absOut = output.toAbsolutePath().normalize();
        Path parent = absOut.getParent();
        if (parent == null) {
            throw new IOException("Output path has no parent directory: " + absOut);
        }
        requireNoSymlinkAncestors(parent);
        if (!Files.exists(parent, LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectories(parent);
        }
        requireExistingDirectory(parent, "output parent");
        if (Files.exists(absOut, LinkOption.NOFOLLOW_LINKS)) {
            throw new FileAlreadyExistsException("Refusing to overwrite existing output: " + absOut);
        }

        Path tmp = createPrivateTempFile(parent, ".korda-rel-", ".tmp");
        boolean linked = false;
        try {
            try (FileChannel ch = FileChannel.open(
                    tmp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                ByteBuffer buf = ByteBuffer.wrap(content);
                while (buf.hasRemaining()) {
                    ch.write(buf);
                }
                ch.force(true);
            }
            // Prefer POSIX hardlink create-new: atomically publishes iff destination is still absent.
            try {
                Files.createLink(absOut, tmp);
                linked = true;
            } catch (UnsupportedOperationException ex) {
                // Fallback for filesystems without hardlink support: exclusive lockfile + ATOMIC_MOVE.
                Path lockFile = parent.resolve("." + absOut.getFileName() + ".lock");
                try (FileChannel lock = FileChannel.open(
                        lockFile, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                    lock.force(false);
                    if (Files.exists(absOut, LinkOption.NOFOLLOW_LINKS)) {
                        throw new FileAlreadyExistsException("Output created concurrently: " + absOut);
                    }
                    Files.move(tmp, absOut, StandardCopyOption.ATOMIC_MOVE);
                    linked = true;
                } finally {
                    Files.deleteIfExists(lockFile);
                }
            }
            fsyncDirectory(parent);
        } finally {
            // Always clean up only our owned temporary file.
            Files.deleteIfExists(tmp);
            if (!linked) {
                // Do not touch absOut if another writer owned or created it.
            }
        }
    }

    /**
     * Reads non-followed attributes and verifies the path is a regular file (not directory,
     * symlink, or special/reparse file).
     *
     * @param file path to inspect
     * @return regular file attributes
     * @throws IOException if the file does not exist or is not a plain regular file
     */
    private static BasicFileAttributes readRegularAttributes(Path file) throws IOException {
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new NoSuchFileException("Missing file: " + file);
        }
        BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attrs.isRegularFile() || attrs.isSymbolicLink() || attrs.isOther()) {
            throw new IOException("Not a plain regular file: " + file);
        }
        return attrs;
    }

    /**
     * Opens a read-only {@link FileChannel} without following symbolic links when supported.
     *
     * @param file regular file path
     * @return open read-only file channel
     * @throws IOException if opening fails or the file is a symbolic link
     */
    private static FileChannel openNoFollowRead(Path file) throws IOException {
        try {
            return FileChannel.open(file, new OpenOption[] {StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS});
        } catch (UnsupportedOperationException ex) {
            return FileChannel.open(file, StandardOpenOption.READ);
        }
    }

    /**
     * Re-checks non-followed file attributes after streaming to detect file replacement, symlink
     * swaps, or concurrent length modification.
     *
     * @param file file path
     * @param before attributes captured prior to opening
     * @param bytesRead total bytes streamed
     * @throws IOException if the file identity, type, size, or modification time changed
     */
    private static void verifyUnchangedAfterRead(Path file, BasicFileAttributes before, long bytesRead)
            throws IOException {
        BasicFileAttributes after = readRegularAttributes(file);
        requireNoHardLinkAlias(file);
        if (after.size() != bytesRead || after.size() != before.size()) {
            throw new IOException("File size changed during read: " + file);
        }
        if (before.fileKey() != null && !Objects.equals(before.fileKey(), after.fileKey())) {
            throw new IOException("File identity swapped during read: " + file);
        }
        if (!Objects.equals(before.lastModifiedTime(), after.lastModifiedTime())) {
            throw new IOException("File modified during read: " + file);
        }
    }

    /**
     * Creates a private owner-only temporary file in {@code parent}.
     *
     * @param parent directory receiving the temporary file
     * @param prefix filename prefix
     * @param suffix filename suffix
     * @return created private temporary file path
     * @throws IOException if creation fails
     */
    private static Path createPrivateTempFile(Path parent, String prefix, String suffix) throws IOException {
        try {
            FileAttribute<?> perms = PosixFilePermissions.asFileAttribute(
                    PosixFilePermissions.fromString("rw-------"));
            return Files.createTempFile(parent, prefix, suffix, perms);
        } catch (UnsupportedOperationException ex) {
            return Files.createTempFile(parent, prefix, suffix);
        }
    }

    /**
     * Forces directory metadata to stable storage on filesystems that support directory channels.
     *
     * @param dir parent directory to sync
     */
    private static void fsyncDirectory(Path dir) {
        try (FileChannel ch = FileChannel.open(dir, StandardOpenOption.READ)) {
            ch.force(true);
        } catch (IOException | UnsupportedOperationException ignored) {
            // Directory fsync is best-effort on filesystems that reject opening directories as channels.
        }
    }

    /**
     * Wraps an {@link IOException} into an {@link UncheckedIOException}.
     *
     * @param message diagnostic message
     * @param ex cause I/O exception
     * @return unchecked wrapper exception
     */
    public static UncheckedIOException unchecked(String message, IOException ex) {
        return new UncheckedIOException(message, ex);
    }
}
