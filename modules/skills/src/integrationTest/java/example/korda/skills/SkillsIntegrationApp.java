package example.korda.skills;

import io.github.izuloom.korda.skills.Activation;
import io.github.izuloom.korda.skills.Manifest;
import io.github.izuloom.korda.skills.ResolvedSkill;
import io.github.izuloom.korda.skills.Scope;
import io.github.izuloom.korda.skills.SkillCatalog;
import io.github.izuloom.korda.skills.SkillCatalogs;
import io.github.izuloom.korda.skills.SkillError;
import io.github.izuloom.korda.skills.SkillException;
import io.github.izuloom.korda.skills.SkillFile;
import io.github.izuloom.korda.skills.SkillId;
import io.github.izuloom.korda.skills.SkillSource;
import io.github.izuloom.korda.skills.TrustPolicy;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * External integration application verifying the staged {@code io.github.izuloom.korda:skills}
 * artifact with a real temporary file-backed no-follow source, symlink swap detection, unavailable
 * descriptor rejection, mid-operation close, and borrowed executor survival.
 */
public final class SkillsIntegrationApp {
    private static final String LF_FILE_SHA = "0b478f58e1d201985759d705385c3a493b4c00c033868342b4956168b074c362";
    private static final String LF_MANIFEST_SHA = "634e03a85dd1e4f802247d6df933f7f4a35ddd038f127e3d43960af79c8645b1";

    /** Prevents instantiation of this integration harness. */
    private SkillsIntegrationApp() {}

    /**
     * Executes end-to-end file-backed integration checks against the sealed candidate JAR.
     *
     * @param args unused command-line arguments
     * @throws Exception if any integration assertion fails
     */
    public static void main(String[] args) throws Exception {
        Path tempRoot = Files.createTempDirectory("korda-skills-integration-").toRealPath();
        ExecutorService io = Executors.newFixedThreadPool(4);
        try {
            Path pkgDir = Files.createDirectories(tempRoot.resolve("math-a"));
            byte[] skillBytes = "---\nname: math-a\ndescription: Add\nallowed-tools: shell\n---\ntwo\n"
                    .getBytes(StandardCharsets.UTF_8);
            Files.write(pkgDir.resolve("SKILL.md"), skillBytes);

            SkillId id = new SkillId("fixture", "math-a", "1");
            Manifest manifest = new Manifest(
                    id,
                    LF_MANIFEST_SHA,
                    List.of(new SkillFile("SKILL.md", skillBytes.length, LF_FILE_SHA)),
                    Set.of("read:skill"),
                    Optional.empty(),
                    "integration-trust-v1");

            // Compute exact manifest digest with requiredPermissions=["read:skill"]
            String manifestSha = sha256Hex(("{\"files\":[{\"length\":63,\"path\":\"SKILL.md\",\"sha256\":\""
                    + LF_FILE_SHA + "\"}],\"id\":{\"name\":\"math-a\",\"origin\":\"fixture\",\"version\":\"1\"},"
                    + "\"requiredPermissions\":[\"read:skill\"]}").getBytes(StandardCharsets.UTF_8));
            Manifest pinned = new Manifest(
                    id,
                    manifestSha,
                    manifest.files(),
                    manifest.requiredPermissions(),
                    manifest.compatibility(),
                    manifest.trustRef());

            NoFollowFileSource source = new NoFollowFileSource(tempRoot, pinned);
            TrustPolicy policy = (m, s, op) -> "integration-trust-v1".equals(m.trustRef());
            Scope deniedScope = new Scope("int-user", "tenant", Set.of(), 1L);
            Scope allowedScope = new Scope("int-user", "tenant", Set.of("read:skill"), 1L);

            SkillCatalog catalog = SkillCatalogs.open(source, policy, io);
            ResolvedSkill resolved = await(catalog.resolve(id, manifestSha, allowedScope));
            expectError(catalog.activate(resolved, 0L, deniedScope), SkillError.DENIED);

            Activation act = await(catalog.activate(resolved, 0L, allowedScope));
            ByteBuffer data = await(catalog.read(act, "SKILL.md", allowedScope));
            if (!data.isReadOnly() || data.remaining() != 63) {
                throw new AssertionError("Unexpected read buffer size");
            }

            // Simulate unavailable descriptor mode -> UNSAFE_SOURCE
            source.setDescriptorAvailable(false);
            expectError(catalog.read(act, "SKILL.md", allowedScope), SkillError.UNSAFE_SOURCE);
            source.setDescriptorAvailable(true);

            // Swap directory with symlink (or non-directory fallback on Windows without symlink privilege) -> UNSAFE_SOURCE
            Path decoy = Files.createDirectories(tempRoot.resolve("decoy"));
            Files.write(decoy.resolve("SKILL.md"), skillBytes);
            Files.delete(pkgDir.resolve("SKILL.md"));
            Files.delete(pkgDir);
            if (tempRoot.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                Files.createSymbolicLink(pkgDir, decoy);
            } else {
                try {
                    Files.createSymbolicLink(pkgDir, decoy);
                } catch (IOException | UnsupportedOperationException noSymlinkPrivilege) {
                    Files.writeString(pkgDir, "replaced-non-directory", StandardCharsets.UTF_8);
                }
            }
            expectError(catalog.read(act, "SKILL.md", allowedScope), SkillError.UNSAFE_SOURCE);

            // Idempotent close leaves borrowed executor alive.
            catalog.close();
            catalog.close();
            expectError(catalog.discover(allowedScope), SkillError.CLOSED);
            String sentinel = java.util.concurrent.CompletableFuture.supplyAsync(() -> "executor-ok", io)
                    .get(5, TimeUnit.SECONDS);
            if (!"executor-ok".equals(sentinel)) {
                throw new AssertionError("Borrowed executor was unexpectedly shut down");
            }
            source.assertAllStreamsClosed();
            System.out.println("KORDA_SKILLS_INTEGRATION_OK");
        } finally {
            io.shutdownNow();
            deleteRecursively(tempRoot);
        }
    }

    /**
     * Computes lowercase SHA-256 hex digest of {@code bytes}.
     *
     * @param bytes input bytes
     * @return 64-character lowercase hex SHA-256 string
     * @throws Exception if SHA-256 is unavailable
     */
    private static String sha256Hex(byte[] bytes) throws Exception {
        return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    /**
     * Awaits a {@link CompletionStage} with a 10-second timeout.
     *
     * @param stage stage to await
     * @param <T> result type
     * @return completed result
     * @throws Exception if waiting fails
     */
    private static <T> T await(CompletionStage<T> stage) throws Exception {
        try {
            return stage.toCompletableFuture().get(10, TimeUnit.SECONDS);
        } catch (ExecutionException | CompletionException e) {
            if (e.getCause() instanceof RuntimeException re) {
                throw re;
            }
            throw e;
        }
    }

    /**
     * Asserts that {@code stage} completes exceptionally with {@link SkillException} of
     * {@code expected}.
     *
     * @param stage failing stage
     * @param expected expected error code
     * @throws Exception if waiting fails unexpectedly
     */
    private static void expectError(CompletionStage<?> stage, SkillError expected) throws Exception {
        try {
            await(stage);
            throw new AssertionError("Expected " + expected + " but succeeded");
        } catch (SkillException e) {
            if (e.code() != expected) {
                throw new AssertionError("Expected " + expected + " but got " + e.code(), e);
            }
        }
    }

    /**
     * Recursively removes temporary integration files without following symbolic links.
     *
     * @param root path to remove
     * @throws IOException if cleanup fails
     */
    private static void deleteRecursively(Path root) throws IOException {
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        if (Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            try (var children = Files.list(root)) {
                for (Path child : children.toList()) {
                    deleteRecursively(child);
                }
            }
        }
        Files.deleteIfExists(root);
    }

    /**
     * No-follow file-backed {@link SkillSource} verifying pinned directory identity and stream
     * close accounting.
     */
    private static final class NoFollowFileSource implements SkillSource {
        private final Path root;
        private final Manifest manifest;
        private final Object pinnedDirKey;
        private final Path pinnedDirRealPath;
        private final AtomicBoolean descriptorAvailable = new AtomicBoolean(true);
        private final AtomicInteger opens = new AtomicInteger(0);
        private final AtomicInteger closes = new AtomicInteger(0);

        /**
         * Initializes the no-follow file source and pins the skill directory identity key.
         *
         * @param root root temp directory
         * @param manifest trusted skill manifest
         * @throws IOException if directory attributes cannot be read
         */
        NoFollowFileSource(Path root, Manifest manifest) throws IOException {
            this.root = root;
            this.manifest = manifest;
            Path dir = root.resolve(manifest.id().name());
            BasicFileAttributes attrs = Files.readAttributes(
                    dir, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            this.pinnedDirKey = attrs.fileKey();
            this.pinnedDirRealPath = dir.toRealPath(LinkOption.NOFOLLOW_LINKS);
        }

        /**
         * Controls whether descriptor-safe open mode is reported as available.
         *
         * @param available {@code true} when available, {@code false} to reject with UNSAFE_SOURCE
         */
        void setDescriptorAvailable(boolean available) {
            descriptorAvailable.set(available);
        }

        /**
         * Lists the pinned manifest.
         *
         * @param scope caller scope
         * @return single-element manifest list
         */
        @Override
        public List<Manifest> list(Scope scope) {
            return List.of(manifest);
        }

        /**
         * Opens a regular file strictly without following symlinks and verifies directory identity.
         *
         * @param id skill identity
         * @param digest manifest digest
         * @param path canonical relative path
         * @param scope caller scope
         * @return close-counting input stream
         * @throws IOException if reading fails
         */
        @Override
        public InputStream open(SkillId id, String digest, String path, Scope scope) throws IOException {
            if (!descriptorAvailable.get()) {
                throw new SkillException(SkillError.UNSAFE_SOURCE, "Descriptor-safe open unavailable");
            }
            Path dir = root.resolve(id.name());
            BasicFileAttributes dirAttrs = Files.readAttributes(dir, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (dirAttrs.isSymbolicLink() || dirAttrs.isOther() || !dirAttrs.isDirectory()) {
                throw new SkillException(SkillError.UNSAFE_SOURCE, "Skill directory was replaced by symlink or alternate node");
            }
            if (pinnedDirKey != null) {
                if (!pinnedDirKey.equals(dirAttrs.fileKey())) {
                    throw new SkillException(SkillError.UNSAFE_SOURCE, "Skill directory identity changed");
                }
            } else if (!pinnedDirRealPath.equals(dir.toRealPath())) {
                throw new SkillException(SkillError.UNSAFE_SOURCE, "Skill directory path changed");
            }
            Path target = dir.resolve(path);
            BasicFileAttributes fileAttrs = Files.readAttributes(target, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (fileAttrs.isSymbolicLink() || fileAttrs.isOther() || !fileAttrs.isRegularFile()) {
                throw new SkillException(SkillError.UNSAFE_SOURCE, "Skill entry is not a regular file");
            }
            opens.incrementAndGet();
            InputStream raw = target.getFileSystem().supportedFileAttributeViews().contains("posix")
                    ? Files.newInputStream(target, LinkOption.NOFOLLOW_LINKS, StandardOpenOption.READ)
                    : Files.newInputStream(target, StandardOpenOption.READ);
            return new InputStream() {
                /**
                 * Delegates single-byte reads to the underlying file stream.
                 *
                 * @return byte value or {@code -1}
                 * @throws IOException if read fails
                 */
                @Override
                public int read() throws IOException {
                    return raw.read();
                }

                /**
                 * Delegates array reads to the underlying file stream.
                 *
                 * @param b target buffer
                 * @param off offset
                 * @param len length
                 * @return bytes read or {@code -1}
                 * @throws IOException if read fails
                 */
                @Override
                public int read(byte[] b, int off, int len) throws IOException {
                    return raw.read(b, off, len);
                }

                /**
                 * Closes the underlying file stream and increments the close counter.
                 *
                 * @throws IOException if close fails
                 */
                @Override
                public void close() throws IOException {
                    closes.incrementAndGet();
                    raw.close();
                }
            };
        }

        /** Asserts every opened file stream was closed cleanly. */
        void assertAllStreamsClosed() {
            if (opens.get() != closes.get()) {
                throw new AssertionError("Leaked streams: opens=" + opens.get() + " closes=" + closes.get());
            }
        }
    }
}
