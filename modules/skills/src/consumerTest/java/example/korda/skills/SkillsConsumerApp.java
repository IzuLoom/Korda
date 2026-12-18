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
import io.github.izuloom.korda.skills.SkillHeader;
import io.github.izuloom.korda.skills.SkillId;
import io.github.izuloom.korda.skills.SkillOperation;
import io.github.izuloom.korda.skills.SkillSource;
import io.github.izuloom.korda.skills.TrustPolicy;
import io.github.izuloom.korda.skills.Verification;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Standalone external Java consumer verifying the published {@code io.github.izuloom.korda:skills}
 * public API on JVM floor 25, JDK 27, and GraalVM 25 Native Image without importing any internal or
 * YAML parser classes.
 */
public final class SkillsConsumerApp {
    private static final String EXPECTED_LF_SHA = "0b478f58e1d201985759d705385c3a493b4c00c033868342b4956168b074c362";
    private static final String EXPECTED_CRLF_SHA = "d30e01606c360c01eda386681be033bcb56e338b63f7ea92eb240ea93c991111";
    private static final String EXPECTED_LF_MANIFEST = "634e03a85dd1e4f802247d6df933f7f4a35ddd038f127e3d43960af79c8645b1";
    private static final String EXPECTED_CRLF_MANIFEST = "4f117faf55e7bd6e39145b837a7ccc50bbc2d8b3c8db81865362699286cacc0d";

    /** Prevents instantiation of this command-line consumer probe. */
    private SkillsConsumerApp() {}

    /**
     * Executes deterministic SK-D01, SK-D02, SK-D03, SK-D04, and SK-R01 public-API verification
     * cases against the staged candidate artifact.
     *
     * @param args unused command-line arguments
     * @throws Exception if any contract assertion fails
     */
    public static void main(String[] args) throws Exception {
        verifySkD01AndSkR01(false);
        verifySkD01AndSkR01(true);
        verifySkD02MalformedRejections();
        verifySkD03ForgedAndRevokedHandles();
        verifySkD04ConcurrentActivationRace();
        System.out.println("KORDA_SKILLS_CONSUMER_OK");
    }

    /**
     * Verifies SK-D01 exact byte lengths/hashes and SK-R01 header-only discovery, activation,
     * read-only body delivery, compatibility mismatch, and grant revision isolation.
     *
     * @param crlf whether to test the CRLF (69-byte) or LF (63-byte) vector
     * @throws Exception if verification fails
     */
    private static void verifySkD01AndSkR01(boolean crlf) throws Exception {
        String sep = crlf ? "\r\n" : "\n";
        byte[] skillBytes = (String.join(sep,
                "---",
                "name: math-a",
                "description: Add",
                "allowed-tools: shell",
                "---",
                "two") + sep).getBytes(StandardCharsets.UTF_8);
        int expectedLen = crlf ? 69 : 63;
        int expectedHdr = crlf ? 64 : 59;
        String expectedFileSha = crlf ? EXPECTED_CRLF_SHA : EXPECTED_LF_SHA;
        String expectedManifestSha = crlf ? EXPECTED_CRLF_MANIFEST : EXPECTED_LF_MANIFEST;
        require(skillBytes.length == expectedLen, "Unexpected SK-D01 byte length");
        require(sha256Hex(skillBytes).equals(expectedFileSha), "Unexpected SK-D01 file SHA-256");

        SkillId id = new SkillId("fixture", "math-a", "1");
        Manifest manifest = new Manifest(
                id,
                expectedManifestSha,
                List.of(new SkillFile("SKILL.md", skillBytes.length, expectedFileSha)),
                Set.of(),
                Optional.empty(),
                "external-sig-v1");
        Scope scope = new Scope("consumer", "prod", Set.of(), 1L);

        CountingSource source = new CountingSource(manifest, Map.of("SKILL.md", skillBytes), expectedHdr);
        TrustPolicy policy = (m, s, op) -> m.trustRef().equals("external-sig-v1");
        ExecutorService io = Executors.newFixedThreadPool(2);
        try (SkillCatalog catalog = SkillCatalogs.open(source, policy, io)) {
            List<SkillHeader> headers = await(catalog.discover(scope));
            require(headers.size() == 1, "Expected 1 header");
            require(headers.get(0).description().equals("Add"), "Unexpected description");
            require(source.lastBytesRead() == expectedHdr, "Discovery over-read body bytes");

            source.disableSentinel();
            Verification ver = await(catalog.verify(id, scope));
            require(ver.verifiedBytes() == expectedLen && ver.verifiedFiles() == 1, "Unexpected verification counts");

            ResolvedSkill resolved = await(catalog.resolve(id, expectedManifestSha, scope));
            Activation act = await(catalog.activate(resolved, 0L, scope));
            require(act.revision() == 1L, "Expected revision 1");

            ByteBuffer buf = await(catalog.read(act, "SKILL.md", scope));
            require(buf.isReadOnly() && buf.remaining() == expectedLen, "Unexpected read buffer");
            byte[] observed = new byte[buf.remaining()];
            buf.get(observed);
            String body = new String(observed, expectedHdr, observed.length - expectedHdr, StandardCharsets.UTF_8);
            require(body.equals("two" + sep), "Unexpected projected body");

            // Grant revision change must invalidate reads on old handle.
            Scope nextGrant = new Scope("consumer", "prod", Set.of(), 2L);
            expectError(catalog.read(act, "SKILL.md", nextGrant), SkillError.DENIED);
            source.assertBalancedCloses();
        } finally {
            io.shutdownNow();
        }

        // SK-R01 compatibility mismatch -> INCOMPATIBLE on activate
        byte[] compatBytes = ("---\nname: math-a\ndescription: Add\ncompatibility: java-25\n---\ntwo\n")
                .getBytes(StandardCharsets.UTF_8);
        String compatFileSha = sha256Hex(compatBytes);
        String mismatchManifestSha = sha256Hex(("{\"files\":[{\"length\":" + compatBytes.length
                + ",\"path\":\"SKILL.md\",\"sha256\":\"" + compatFileSha
                + "\"}],\"id\":{\"name\":\"math-a\",\"origin\":\"fixture\",\"version\":\"1\"},\"requiredPermissions\":[]}")
                .getBytes(StandardCharsets.UTF_8));
        Manifest mismatchManifest = new Manifest(
                id,
                mismatchManifestSha,
                List.of(new SkillFile("SKILL.md", compatBytes.length, compatFileSha)),
                Set.of(),
                Optional.empty(),
                "external-sig-v1");
        CountingSource mismatchSrc = new CountingSource(mismatchManifest, Map.of("SKILL.md", compatBytes), -1);
        ExecutorService io2 = Executors.newSingleThreadExecutor();
        try (SkillCatalog catalog = SkillCatalogs.open(mismatchSrc, policy, io2)) {
            ResolvedSkill rs = await(catalog.resolve(id, mismatchManifestSha, scope));
            expectError(catalog.activate(rs, 0L, scope), SkillError.INCOMPATIBLE);
            mismatchSrc.assertBalancedCloses();
        } finally {
            io2.shutdownNow();
        }
    }

    /**
     * Verifies SK-D02 duplicate key, anchor/alias, and explicit tag rejections from external caller.
     *
     * @throws Exception if verification fails
     */
    private static void verifySkD02MalformedRejections() throws Exception {
        SkillId id = new SkillId("fixture", "math-a", "1");
        Scope scope = new Scope("consumer", "prod", Set.of(), 1L);
        List<String> badHeaders = List.of(
                "---\nname: math-a\ndescription: Add\ndescription: Dup\n---\nbody\n",
                "---\nname: &a math-a\ndescription: *a\n---\nbody\n",
                "---\nname: math-a\ndescription: !!str Add\n---\nbody\n"
        );
        ExecutorService io = Executors.newSingleThreadExecutor();
        try {
            for (String raw : badHeaders) {
                byte[] bytes = raw.getBytes(StandardCharsets.UTF_8);
                String fsha = sha256Hex(bytes);
                String msha = sha256Hex(("{\"files\":[{\"length\":" + bytes.length
                        + ",\"path\":\"SKILL.md\",\"sha256\":\"" + fsha
                        + "\"}],\"id\":{\"name\":\"math-a\",\"origin\":\"fixture\",\"version\":\"1\"},\"requiredPermissions\":[]}")
                        .getBytes(StandardCharsets.UTF_8));
                Manifest m = new Manifest(id, msha, List.of(new SkillFile("SKILL.md", bytes.length, fsha)), Set.of(), Optional.empty(), "sig");
                CountingSource src = new CountingSource(m, Map.of("SKILL.md", bytes), -1);
                try (SkillCatalog cat = SkillCatalogs.open(src, (mm, s, op) -> true, io)) {
                    expectError(cat.discover(scope), SkillError.MALFORMED);
                    src.assertBalancedCloses();
                }
            }
        } finally {
            io.shutdownNow();
        }
    }

    /**
     * Verifies SK-D03 forged activation rejection, disable revocation, and undeclared file denial.
     *
     * @throws Exception if verification fails
     */
    private static void verifySkD03ForgedAndRevokedHandles() throws Exception {
        byte[] bytes = "---\nname: math-a\ndescription: Add\nallowed-tools: shell\n---\ntwo\n".getBytes(StandardCharsets.UTF_8);
        SkillId id = new SkillId("fixture", "math-a", "1");
        Manifest m = new Manifest(
                id, EXPECTED_LF_MANIFEST, List.of(new SkillFile("SKILL.md", bytes.length, EXPECTED_LF_SHA)),
                Set.of(), Optional.empty(), "sig");
        Scope scope = new Scope("consumer", "prod", Set.of(), 1L);
        CountingSource src = new CountingSource(m, Map.of("SKILL.md", bytes), -1);
        ExecutorService io = Executors.newFixedThreadPool(2);
        try (SkillCatalog cat = SkillCatalogs.open(src, (mm, s, op) -> true, io)) {
            ResolvedSkill rs = await(cat.resolve(id, EXPECTED_LF_MANIFEST, scope));
            Activation real = await(cat.activate(rs, 0L, scope));
            Activation forged = new Activation(real.id(), real.digest(), real.revision(), real.scopeDigest());
            expectError(cat.read(forged, "SKILL.md", scope), SkillError.DENIED);
            expectError(cat.read(real, "undeclared.txt", scope), SkillError.DENIED);
            Scope rotated = new Scope(scope.subject(), scope.namespace(), scope.permissions(), scope.grantRevision() + 1);
            require(!await(cat.inspect(id, rotated)).active(), "A changed grant must not inherit activation");
            expectError(cat.read(real, "SKILL.md", rotated), SkillError.DENIED);
            long rev = await(cat.disable(id, 1L, scope));
            require(rev == 2L, "Expected disabled revision 2");
            expectError(cat.read(real, "SKILL.md", scope), SkillError.DENIED);
            Activation next = await(cat.activate(rs, rev, scope));
            require(!next.scopeDigest().equals(real.scopeDigest()), "Reissued activation reused its scope digest");
            require(ByteBuffer.wrap(bytes).equals(await(cat.read(next, "SKILL.md", scope))), "Reactivation lost data");
            src.assertBalancedCloses();
        } finally {
            io.shutdownNow();
        }
    }

    /**
     * Verifies SK-D04 concurrent activation race yielding exactly one winner and 15 conflicts.
     *
     * @throws Exception if verification fails
     */
    private static void verifySkD04ConcurrentActivationRace() throws Exception {
        byte[] bytes = "---\nname: math-a\ndescription: Add\nallowed-tools: shell\n---\ntwo\n".getBytes(StandardCharsets.UTF_8);
        SkillId id = new SkillId("fixture", "math-a", "1");
        Manifest m = new Manifest(
                id, EXPECTED_LF_MANIFEST, List.of(new SkillFile("SKILL.md", bytes.length, EXPECTED_LF_SHA)),
                Set.of(), Optional.empty(), "sig");
        Scope scope = new Scope("consumer", "prod", Set.of(), 1L);
        CountingSource src = new CountingSource(m, Map.of("SKILL.md", bytes), -1);
        ExecutorService io = Executors.newFixedThreadPool(8);
        try (SkillCatalog cat = SkillCatalogs.open(src, (mm, s, op) -> true, io)) {
            ResolvedSkill rs = await(cat.resolve(id, EXPECTED_LF_MANIFEST, scope));
            int contenders = 16;
            CountDownLatch ready = new CountDownLatch(contenders);
            CountDownLatch go = new CountDownLatch(1);
            AtomicInteger winners = new AtomicInteger(0);
            AtomicInteger conflicts = new AtomicInteger(0);
            List<Thread> threads = new ArrayList<>(contenders);
            for (int i = 0; i < contenders; i++) {
                Thread t = new Thread(() -> {
                    ready.countDown();
                    try {
                        go.await(5, TimeUnit.SECONDS);
                        Activation a = await(cat.activate(rs, 0L, scope));
                        if (a.revision() == 1L) {
                            winners.incrementAndGet();
                        }
                    } catch (SkillException e) {
                        if (e.code() == SkillError.CONFLICT) {
                            conflicts.incrementAndGet();
                        } else {
                            throw e;
                        }
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                });
                threads.add(t);
                t.start();
            }
            require(ready.await(5, TimeUnit.SECONDS), "Threads failed to reach barrier");
            go.countDown();
            for (Thread t : threads) {
                t.join(10_000);
            }
            require(winners.get() == 1 && conflicts.get() == contenders - 1,
                    "Unexpected race outcome: winners=" + winners.get() + " conflicts=" + conflicts.get());
            src.assertBalancedCloses();
        } finally {
            io.shutdownNow();
        }
    }

    /**
     * Computes lowercase SHA-256 hex digest of {@code bytes}.
     *
     * @param bytes input bytes
     * @return lowercase 64-character SHA-256 hex string
     * @throws Exception if SHA-256 is unavailable
     */
    private static String sha256Hex(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    /**
     * Awaits completion of {@code stage} with a 10-second timeout.
     *
     * @param stage stage to await
     * @param <T> result type
     * @return completed result
     * @throws Exception if waiting fails or stage completes with a non-runtime exception
     */
    private static <T> T await(CompletionStage<T> stage) throws Exception {
        try {
            return stage.toCompletableFuture().get(10, TimeUnit.SECONDS);
        } catch (ExecutionException | CompletionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            throw e;
        }
    }

    /**
     * Asserts that {@code stage} fails with {@link SkillException} carrying {@code expected}.
     *
     * @param stage failing stage
     * @param expected expected error code
     * @throws Exception if waiting fails unexpectedly
     */
    private static void expectError(CompletionStage<?> stage, SkillError expected) throws Exception {
        try {
            await(stage);
            throw new AssertionError("Expected SkillError." + expected + " but succeeded");
        } catch (SkillException e) {
            require(e.code() == expected, "Expected " + expected + " but got " + e.code());
        }
    }

    /**
     * Fails fast with an {@link AssertionError} when {@code condition} is false.
     *
     * @param condition predicate that must hold
     * @param message failure message
     */
    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    /**
     * Minimal close-counting in-memory {@link SkillSource} for external consumer verification.
     */
    private static final class CountingSource implements SkillSource {
        private final Manifest manifest;
        private final Map<String, byte[]> files;
        private final AtomicInteger opens = new AtomicInteger(0);
        private final AtomicInteger closes = new AtomicInteger(0);
        private volatile int sentinelOffset;
        private volatile int lastReadCount;

        /**
         * Creates a consumer test source serving one manifest.
         *
         * @param manifest pinned manifest
         * @param files map of canonical relative paths to exact bytes
         * @param sentinelOffset byte index that must not be read, or {@code -1}
         */
        CountingSource(Manifest manifest, Map<String, byte[]> files, int sentinelOffset) {
            this.manifest = manifest;
            this.files = files;
            this.sentinelOffset = sentinelOffset;
        }

        /** Disables the body-byte sentinel after header-only discovery checks complete. */
        void disableSentinel() {
            this.sentinelOffset = -1;
        }

        /**
         * Returns the byte count consumed by the most recently closed stream.
         *
         * @return byte count read
         */
        int lastBytesRead() {
            return lastReadCount;
        }

        /**
         * Lists the configured manifest.
         *
         * @param scope authenticated caller scope
         * @return single-element manifest list
         */
        @Override
        public List<Manifest> list(Scope scope) {
            return List.of(manifest);
        }

        /**
         * Opens a close-counting stream over the requested path.
         *
         * @param id skill identity
         * @param digest expected manifest digest
         * @param path canonical relative path
         * @param scope caller scope
         * @return close-counting stream
         * @throws IOException if the entry is absent
         */
        @Override
        public InputStream open(SkillId id, String digest, String path, Scope scope) throws IOException {
            byte[] data = files.get(path);
            if (data == null) {
                throw new IOException("Missing path");
            }
            opens.incrementAndGet();
            int limit = this.sentinelOffset;
            ByteArrayInputStream delegate = new ByteArrayInputStream(data);
            return new InputStream() {
                private int count;

                /**
                 * Reads one byte while enforcing the optional body sentinel.
                 *
                 * @return byte value or {@code -1}
                 * @throws IOException if sentinel is violated
                 */
                @Override
                public int read() throws IOException {
                    if (limit >= 0 && count >= limit) {
                        throw new IOException("Over-read past header boundary");
                    }
                    int b = delegate.read();
                    if (b >= 0) {
                        count++;
                    }
                    return b;
                }

                /**
                 * Records byte count and close invocation.
                 *
                 * @throws IOException if delegate close fails
                 */
                @Override
                public void close() throws IOException {
                    lastReadCount = count;
                    closes.incrementAndGet();
                    delegate.close();
                }
            };
        }

        /** Asserts every opened stream was closed exactly once. */
        void assertBalancedCloses() {
            require(opens.get() == closes.get(), "Unbalanced streams: opens=" + opens.get() + " closes=" + closes.get());
        }
    }
}
