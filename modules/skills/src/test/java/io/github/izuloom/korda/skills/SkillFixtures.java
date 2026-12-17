package io.github.izuloom.korda.skills;

import io.github.izuloom.korda.skills.internal.SkillValidation;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

/**
 * Deterministic test fixtures for Korda skills verification, including exact SK-D01 byte builders,
 * close-counting in-memory snapshot sources, and a descriptor-safe file-backed test source.
 */
final class SkillFixtures {
    /** Exact SK-D01 LF SKILL.md SHA-256 digest from HNS-01. */
    static final String SK_D01_LF_FILE_SHA = "0b478f58e1d201985759d705385c3a493b4c00c033868342b4956168b074c362";

    /** Exact SK-D01 CRLF SKILL.md SHA-256 digest from HNS-01. */
    static final String SK_D01_CRLF_FILE_SHA = "d30e01606c360c01eda386681be033bcb56e338b63f7ea92eb240ea93c991111";

    /** Exact SK-D01 LF manifest digest from HNS-01. */
    static final String SK_D01_LF_MANIFEST_SHA = "634e03a85dd1e4f802247d6df933f7f4a35ddd038f127e3d43960af79c8645b1";

    /** Exact SK-D01 CRLF manifest digest from HNS-01. */
    static final String SK_D01_CRLF_MANIFEST_SHA = "4f117faf55e7bd6e39145b837a7ccc50bbc2d8b3c8db81865362699286cacc0d";

    /** Canonical SK-D01 skill identity. */
    static final SkillId MATH_A_ID = new SkillId("fixture", "math-a", "1");

    /** Default authenticated scope with empty extra permissions at grant revision 1. */
    static final Scope DEFAULT_SCOPE = new Scope("alice", "ns", Set.of(), 1L);

    /** Permissive trust policy used by baseline fixture tests. */
    static final TrustPolicy ALLOW_ALL = (manifest, scope, op) -> true;

    /** Prevents instantiation of this static fixture helper class. */
    private SkillFixtures() {
        throw new AssertionError("No instances");
    }

    /**
     * Builds the exact SK-D01 {@code SKILL.md} bytes joined with LF or CRLF plus a trailing break.
     *
     * @param crlf {@code true} for CRLF (69 bytes), {@code false} for LF (63 bytes)
     * @return exact UTF-8 bytes
     */
    static byte[] skD01SkillMdBytes(boolean crlf) {
        String sep = crlf ? "\r\n" : "\n";
        String content = String.join(sep,
                "---",
                "name: math-a",
                "description: Add",
                "allowed-tools: shell",
                "---",
                "two") + sep;
        return content.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Builds a signed/pinned {@link Manifest} with its exact RFC 8785 canonical digest computed
     * from the supplied file map.
     *
     * @param id skill identity
     * @param files map of canonical relative paths to exact raw bytes
     * @param requiredPermissions required permissions set
     * @param compatibility optional compatibility constraint
     * @param trustRef external provenance reference
     * @return pinned manifest matching the supplied files
     */
    static Manifest buildManifest(
            SkillId id,
            Map<String, byte[]> files,
            Set<String> requiredPermissions,
            Optional<String> compatibility,
            String trustRef) {
        List<SkillFile> skillFiles = new ArrayList<>(files.size());
        for (Map.Entry<String, byte[]> entry : files.entrySet()) {
            byte[] bytes = entry.getValue();
            skillFiles.add(new SkillFile(entry.getKey(), bytes.length, SkillValidation.sha256Hex(bytes)));
        }
        String placeholder = "0".repeat(64);
        Manifest draft = new Manifest(id, placeholder, skillFiles, requiredPermissions, compatibility, trustRef);
        String canonicalDigest = SkillValidation.computeManifestDigest(draft);
        return new Manifest(id, canonicalDigest, skillFiles, requiredPermissions, compatibility, trustRef);
    }

    /**
     * Computes a canonical manifest digest directly from an already-constructed manifest's fields.
     *
     * @param id skill identity
     * @param files pinned files list
     * @param requiredPermissions required permissions set
     * @param compatibility optional compatibility string
     * @param trustRef provenance reference
     * @return manifest whose digest equals its RFC 8785 canonical hash
     */
    static Manifest withComputedDigest(
            SkillId id,
            List<SkillFile> files,
            Set<String> requiredPermissions,
            Optional<String> compatibility,
            String trustRef) {
        Manifest draft = new Manifest(id, "0".repeat(64), files, requiredPermissions, compatibility, trustRef);
        String digest = SkillValidation.computeManifestDigest(draft);
        return new Manifest(id, digest, files, requiredPermissions, compatibility, trustRef);
    }

    /**
     * Awaits a {@link CompletionStage} with a bounded timeout, unwrapping completion exceptions.
     *
     * @param stage asynchronous catalog stage
     * @param <T> expected result type
     * @return completed result value
     */
    static <T> T await(CompletionStage<T> stage) {
        try {
            return stage.toCompletableFuture().get(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            Throwable cause = e;
            while (cause instanceof CompletionException || cause instanceof java.util.concurrent.ExecutionException) {
                if (cause.getCause() == null) {
                    break;
                }
                cause = cause.getCause();
            }
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            throw new RuntimeException(cause);
        }
    }

    /**
     * Awaits a stage expected to fail with a {@link SkillException} carrying {@code expectedCode}.
     *
     * @param stage failing stage
     * @param expectedCode expected stable error code
     * @return observed {@link SkillException}
     */
    static SkillException expectSkillError(CompletionStage<?> stage, SkillError expectedCode) {
        try {
            await(stage);
            throw new AssertionError("Expected SkillException(" + expectedCode + ") but stage succeeded");
        } catch (SkillException e) {
            if (e.code() != expectedCode) {
                throw new AssertionError("Expected SkillError." + expectedCode + " but got " + e.code() + ": " + e.getMessage(), e);
            }
            return e;
        }
    }

    /**
     * Stream wrapper tracking exact byte reads, body-sentinel violations, and exact-once closes.
     */
    static final class CloseCountingStream extends InputStream {
        private final InputStream delegate;
        private final AtomicInteger totalClosedCounter;
        private final AtomicInteger perStreamCloses = new AtomicInteger(0);
        private final AtomicLong bytesRead = new AtomicLong(0);
        private final int failAtByteIndex;
        private final AtomicBoolean sentinelTripped = new AtomicBoolean(false);

        /**
         * Wraps {@code delegate} and optionally trips a failing sentinel at {@code failAtByteIndex}.
         *
         * @param delegate underlying stream
         * @param totalClosedCounter shared close counter incremented on every {@link #close()} call
         * @param failAtByteIndex zero-based byte index that must never be read, or {@code -1}
         */
        CloseCountingStream(InputStream delegate, AtomicInteger totalClosedCounter, int failAtByteIndex) {
            this.delegate = delegate;
            this.totalClosedCounter = totalClosedCounter;
            this.failAtByteIndex = failAtByteIndex;
        }

        /**
         * Reads one byte while enforcing the optional no-over-read sentinel.
         *
         * @return byte value or {@code -1} at EOF
         * @throws IOException if the underlying stream fails or the sentinel is tripped
         */
        @Override
        public int read() throws IOException {
            if (failAtByteIndex >= 0 && bytesRead.get() >= failAtByteIndex) {
                sentinelTripped.set(true);
                throw new IOException("Body sentinel tripped at byte " + bytesRead.get());
            }
            int b = delegate.read();
            if (b >= 0) {
                bytesRead.incrementAndGet();
            }
            return b;
        }

        /**
         * Reads up to {@code len} bytes while enforcing the optional no-over-read sentinel.
         *
         * @param b target buffer
         * @param off destination offset
         * @param len maximum bytes to read
         * @return bytes read or {@code -1} at EOF
         * @throws IOException if the underlying stream fails or the sentinel is tripped
         */
        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (failAtByteIndex >= 0 && bytesRead.get() + len > failAtByteIndex) {
                sentinelTripped.set(true);
                throw new IOException("Bulk over-read tripped body sentinel");
            }
            int n = delegate.read(b, off, len);
            if (n > 0) {
                bytesRead.addAndGet(n);
            }
            return n;
        }

        /**
         * Closes the underlying stream and records both total and per-stream close counts.
         *
         * @throws IOException if closing the delegate fails
         */
        @Override
        public void close() throws IOException {
            perStreamCloses.incrementAndGet();
            totalClosedCounter.incrementAndGet();
            delegate.close();
        }

        /**
         * Returns the number of times this individual stream was closed.
         *
         * @return per-stream close count
         */
        int closeCount() {
            return perStreamCloses.get();
        }

        /**
         * Returns the total number of bytes consumed from this stream.
         *
         * @return total bytes read
         */
        long bytesRead() {
            return bytesRead.get();
        }

        /**
         * Returns whether the body no-over-read sentinel was tripped.
         *
         * @return {@code true} if the sentinel byte was touched
         */
        boolean sentinelTripped() {
            return sentinelTripped.get();
        }
    }

    /**
     * Sealed in-memory {@link SkillSource} tracking every opened stream and supporting custom
     * stream factories for adversarial testing.
     */
    static final class MemorySkillSource implements SkillSource {
        private final List<Manifest> manifests;
        private final Map<String, byte[]> entries = new ConcurrentHashMap<>();
        private final List<CloseCountingStream> openedStreams = Collections.synchronizedList(new ArrayList<>());
        private final AtomicInteger opens = new AtomicInteger(0);
        private final AtomicInteger closes = new AtomicInteger(0);
        private volatile int bodySentinelOffset = -1;
        private volatile Function<String, InputStream> customStreamFactory;

        /**
         * Constructs an in-memory source serving a single package.
         *
         * @param manifest pinned manifest
         * @param files exact file bytes keyed by canonical relative path
         */
        MemorySkillSource(Manifest manifest, Map<String, byte[]> files) {
            this(List.of(manifest), Map.of(manifest.id(), files));
        }

        /**
         * Constructs an in-memory source serving multiple packages.
         *
         * @param manifests list of manifests returned by {@link #list(Scope)}
         * @param filesBySkill map of skill ID to canonical path/bytes entries
         */
        MemorySkillSource(List<Manifest> manifests, Map<SkillId, Map<String, byte[]>> filesBySkill) {
            this.manifests = List.copyOf(manifests);
            for (Map.Entry<SkillId, Map<String, byte[]>> pkg : filesBySkill.entrySet()) {
                for (Map.Entry<String, byte[]> file : pkg.getValue().entrySet()) {
                    entries.put(key(pkg.getKey(), file.getKey()), file.getValue().clone());
                }
            }
        }

        /**
         * Configures a zero-based byte index at which opened streams fail if read.
         *
         * @param offset byte offset of the first forbidden byte, or {@code -1} to disable
         */
        void setBodySentinelOffset(int offset) {
            this.bodySentinelOffset = offset;
        }

        /**
         * Installs a custom stream factory overriding default byte-array streams for testing.
         *
         * @param factory function mapping relative path to an {@link InputStream}, or {@code null}
         */
        void setCustomStreamFactory(Function<String, InputStream> factory) {
            this.customStreamFactory = factory;
        }

        /**
         * Replaces stored bytes for a path to simulate post-manifest mutation or corruption.
         *
         * @param id target skill identity
         * @param path canonical relative path
         * @param replacement replacement raw bytes
         */
        void putRawBytes(SkillId id, String path, byte[] replacement) {
            entries.put(key(id, path), replacement.clone());
        }

        /**
         * Returns the immutable list of configured manifests.
         *
         * @param scope authenticated caller scope
         * @return list of manifests
         */
        @Override
        public List<Manifest> list(Scope scope) {
            return manifests;
        }

        /**
         * Opens a close-counting stream for the requested skill entry.
         *
         * @param id skill identity
         * @param digest expected manifest digest
         * @param path canonical relative path
         * @param scope caller scope
         * @return close-counting input stream
         * @throws IOException if the entry is missing
         */
        @Override
        public InputStream open(SkillId id, String digest, String path, Scope scope) throws IOException {
            opens.incrementAndGet();
            Function<String, InputStream> factory = this.customStreamFactory;
            InputStream raw;
            if (factory != null) {
                raw = factory.apply(path);
            } else {
                byte[] data = entries.get(key(id, path));
                if (data == null) {
                    throw new IOException("Missing entry");
                }
                raw = new ByteArrayInputStream(data);
            }
            CloseCountingStream wrapped = new CloseCountingStream(raw, closes, bodySentinelOffset);
            openedStreams.add(wrapped);
            return wrapped;
        }

        /**
         * Returns the total number of {@link #open} invocations.
         *
         * @return open count
         */
        int openCount() {
            return opens.get();
        }

        /**
         * Returns the total number of {@code close()} invocations across all opened streams.
         *
         * @return total close count
         */
        int closeCount() {
            return closes.get();
        }

        /**
         * Returns an immutable snapshot of all close-counting streams created by this source.
         *
         * @return snapshot list of opened streams
         */
        List<CloseCountingStream> streams() {
            synchronized (openedStreams) {
                return List.copyOf(openedStreams);
            }
        }

        /**
         * Asserts that every opened stream has been closed exactly once.
         */
        void assertEveryStreamClosedOnce() {
            List<CloseCountingStream> snapshot = streams();
            if (opens.get() != closes.get()) {
                throw new AssertionError("Expected opens (" + opens.get() + ") == closes (" + closes.get() + ")");
            }
            for (CloseCountingStream s : snapshot) {
                if (s.closeCount() != 1) {
                    throw new AssertionError("Expected exact-once close, got " + s.closeCount());
                }
            }
        }

        /**
         * Builds a lookup key for one skill file entry.
         *
         * @param id skill identity
         * @param path relative path
         * @return composite map key
         */
        private static String key(SkillId id, String path) {
            return id.origin() + "|" + id.name() + "|" + id.version() + "|" + path;
        }
    }

    /**
     * Descriptor-safe file-backed {@link SkillSource} test fixture enforcing no-follow directory
     * traversal, directory name matching, object identity verification, and fail-closed rejection
     * when descriptor-safe mode is unavailable.
     */
    static final class DescriptorSafeFileSource implements SkillSource {
        private final Path rootDir;
        private final Map<SkillId, Manifest> manifests = new LinkedHashMap<>();
        private final Map<SkillId, Object> pinnedDirKeys = new LinkedHashMap<>();
        private final AtomicBoolean descriptorModeAvailable = new AtomicBoolean(true);
        private final AtomicInteger opens = new AtomicInteger(0);
        private final AtomicInteger closes = new AtomicInteger(0);

        /**
         * Creates a descriptor-safe file source rooted at {@code rootDir}.
         *
         * @param rootDir temporary root directory containing per-skill subdirectories
         */
        DescriptorSafeFileSource(Path rootDir) {
            this.rootDir = rootDir;
        }

        /**
         * Registers an immutable skill directory under {@code rootDir/<id.name()>} and pins its
         * directory file identity key.
         *
         * @param manifest trusted manifest for the skill
         * @throws IOException if the directory cannot be inspected
         */
        void registerSkill(Manifest manifest) throws IOException {
            Path skillDir = rootDir.resolve(manifest.id().name());
            BasicFileAttributes attrs = Files.readAttributes(skillDir, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attrs.isDirectory() || attrs.isSymbolicLink() || attrs.fileKey() == null) {
                throw new SkillException(SkillError.UNSAFE_SOURCE, "Skill package directory is unsafe or lacks file key");
            }
            manifests.put(manifest.id(), manifest);
            pinnedDirKeys.put(manifest.id(), attrs.fileKey());
        }

        /**
         * Toggles simulated host descriptor-safe capability availability. When disabled, opens fail
         * closed with {@link SkillError#UNSAFE_SOURCE} without falling back to unchecked path I/O.
         *
         * @param available {@code true} to allow descriptor-safe reads, {@code false} to reject
         */
        void setDescriptorModeAvailable(boolean available) {
            descriptorModeAvailable.set(available);
        }

        /**
         * Returns the registered manifests.
         *
         * @param scope authenticated caller scope
         * @return immutable list of manifests
         */
        @Override
        public List<Manifest> list(Scope scope) {
            return List.copyOf(manifests.values());
        }

        /**
         * Opens a regular file using no-follow checks on every path component and verifies the
         * package directory identity has not been replaced with a symlink or alternate directory.
         *
         * @param id skill identity
         * @param digest expected manifest digest
         * @param path canonical relative path
         * @param scope authenticated caller scope
         * @return close-counting stream over the verified file
         * @throws IOException if opening the verified file fails
         */
        @Override
        public InputStream open(SkillId id, String digest, String path, Scope scope) throws IOException {
            if (!descriptorModeAvailable.get()) {
                throw new SkillException(SkillError.UNSAFE_SOURCE, "Descriptor-safe no-follow open is unavailable");
            }
            Object expectedDirKey = pinnedDirKeys.get(id);
            if (expectedDirKey == null) {
                throw new IOException("Unregistered skill");
            }
            Path skillDir = rootDir.resolve(id.name());
            BasicFileAttributes dirAttrs = Files.readAttributes(skillDir, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (dirAttrs.isSymbolicLink() || !dirAttrs.isDirectory() || !expectedDirKey.equals(dirAttrs.fileKey())) {
                throw new SkillException(SkillError.UNSAFE_SOURCE, "Skill directory replaced or symlinked");
            }

            Path current = skillDir;
            String[] segments = path.split("/");
            for (int i = 0; i < segments.length; i++) {
                current = current.resolve(segments[i]);
                BasicFileAttributes segAttrs = Files.readAttributes(current, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (segAttrs.isSymbolicLink()) {
                    throw new SkillException(SkillError.UNSAFE_SOURCE, "Symbolic link encountered during traversal");
                }
                if (i < segments.length - 1 && !segAttrs.isDirectory()) {
                    throw new SkillException(SkillError.UNSAFE_SOURCE, "Non-directory parent segment");
                }
                if (i == segments.length - 1 && !segAttrs.isRegularFile()) {
                    throw new SkillException(SkillError.UNSAFE_SOURCE, "Target entry is not a regular file");
                }
            }

            // Re-verify real path containment under the pinned directory and open without following links.
            Path realRoot = skillDir.toRealPath();
            Path realTarget = current.toRealPath();
            if (!realTarget.startsWith(realRoot)) {
                throw new SkillException(SkillError.UNSAFE_SOURCE, "Resolved path escapes skill root");
            }
            opens.incrementAndGet();
            InputStream raw = Files.newInputStream(current, LinkOption.NOFOLLOW_LINKS, StandardOpenOption.READ);
            return new CloseCountingStream(raw, closes, -1);
        }

        /**
         * Asserts that every opened file stream has been closed exactly once.
         */
        void assertEveryStreamClosedOnce() {
            if (opens.get() != closes.get()) {
                throw new AssertionError("Expected opens (" + opens.get() + ") == closes (" + closes.get() + ")");
            }
        }
    }
}
