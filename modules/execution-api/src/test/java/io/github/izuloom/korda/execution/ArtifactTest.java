package io.github.izuloom.korda.execution;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.execution.internal.ArtifactCollector;
import io.github.izuloom.korda.execution.internal.Errors;
import io.github.izuloom.korda.execution.internal.ExecutionCodec;
import io.github.izuloom.korda.execution.journal.TestClock;
import io.github.izuloom.korda.execution.journal.TestFixtures;
import io.github.izuloom.korda.workspace.Access;
import io.github.izuloom.korda.workspace.Area;
import io.github.izuloom.korda.workspace.BlobRef;
import io.github.izuloom.korda.workspace.FileRef;
import io.github.izuloom.korda.workspace.Grant;
import io.github.izuloom.korda.workspace.HostGuard;
import io.github.izuloom.korda.workspace.LocalWorkspaces;
import io.github.izuloom.korda.workspace.ReleaseMode;
import io.github.izuloom.korda.workspace.RootPin;
import io.github.izuloom.korda.workspace.WorkspaceHost;
import io.github.izuloom.korda.workspace.WorkspaceLease;
import io.github.izuloom.korda.workspace.WorkspaceRef;
import io.github.izuloom.korda.workspace.WorkspaceRequest;
import io.github.izuloom.korda.workspace.Workspaces;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Quiescent workspace artifact collection, post-release readability, symlink/generation/expiry/
 * revocation rejection, 64 KiB mid-stream revocation, and opaque storage metadata tests (XA-K, XA-O).
 */
class ArtifactTest {
    private static final Instant T0 = Instant.ofEpochMilli(1_700_000_000_000L);

    /** Verifies XA-K & XA-O export of {@code "abc"}, post-workspace-release read, symlink rejection, revocation mid-read, and opaque storage. */
    @Test
    void artifactExportSurvivesWorkspaceReleaseAndEnforcesSecurityGuardsMatchXaK(@TempDir Path dir) throws Exception {
        Path wsBase = dir.resolve("ws-root");
        Files.createDirectories(wsBase);
        if (wsBase.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            Files.setPosixFilePermissions(wsBase, PosixFilePermissions.fromString("rwx------"));
        }
        Path storeDir = dir.resolve("art-store");
        Files.createDirectories(storeDir);

        TestClock clock = new TestClock(T0);
        ExecutorService io = Executors.newCachedThreadPool();
        try (WorkspaceHost wsHost = LocalWorkspaces.open(
                wsBase.toRealPath(), TestFixtures.TARGET, new TestHostGuard(), clock, clock, io)) {
            wsHost.recover().toCompletableFuture().join();

            io.github.izuloom.korda.workspace.CallContext wsCtx =
                    new io.github.izuloom.korda.workspace.CallContext(
                            "alice", Set.of("ws:all"), "tr-w1", "rq-w1", T0.plusSeconds(300), "k-ws");
            Workspaces sessions = wsHost.sessions(wsCtx);
            WorkspaceRequest req = new WorkspaceRequest(
                    TestFixtures.WORKSPACE,
                    List.of(
                            new Grant(new FileRef(TestFixtures.WORKSPACE, Area.WORKSPACE, List.of()), Set.of(Access.READ, Access.WRITE)),
                            new Grant(new FileRef(TestFixtures.WORKSPACE, Area.ARTIFACTS, List.of()), Set.of(Access.READ, Access.WRITE, Access.EXPORT))),
                    Duration.ofSeconds(120),
                    262_144L,
                    TestFixtures.POLICY_DIGEST);
            WorkspaceLease lease = sessions.acquire(req, wsCtx).toCompletableFuture().join();

            FileRef resultRef = new FileRef(TestFixtures.WORKSPACE, Area.ARTIFACTS, List.of("reports", "result.xml"));
            FileRef bigRef = new FileRef(TestFixtures.WORKSPACE, Area.ARTIFACTS, List.of("reports", "big.bin"));
            FileRef linkRef = new FileRef(TestFixtures.WORKSPACE, Area.ARTIFACTS, List.of("reports", "escape.xml"));
            byte[] bigPayload = new byte[131_072];
            for (int i = 0; i < bigPayload.length; i++) {
                bigPayload[i] = (byte) (i & 0xFF);
            }

            try (RootPin pin = wsHost.resolver().pin(lease, wsCtx).toCompletableFuture().join()) {
                Path artRoot = pin.directory(new FileRef(TestFixtures.WORKSPACE, Area.ARTIFACTS, List.of()), Access.WRITE);
                Path reportsDir = Files.createDirectories(artRoot.resolve("reports"));
                try (SeekableByteChannel ch = pin.create(resultRef)) {
                    ch.write(ByteBuffer.wrap("abc".getBytes(StandardCharsets.US_ASCII)));
                }
                try (SeekableByteChannel ch = pin.create(bigRef)) {
                    ch.write(ByteBuffer.wrap(bigPayload));
                }
                Path outside = dir.resolve("outside-secret.txt");
                Files.writeString(outside, "SECRET");
                Files.createSymbolicLink(reportsDir.resolve("escape.xml"), outside);
            }

            DurableTestArtifactStore artStore = new DurableTestArtifactStore(wsHost, wsCtx, storeDir, clock);
            CallContext execCtx = TestFixtures.fullContext("alice", T0, "k-art");

            // 1. Export "abc" and verify exact digest ba7816bf...
            ArtifactSpec resSpec = new ArtifactSpec("result", resultRef, "application/xml", 1024L, true);
            ArtifactManifest m1 = artStore.collect(TestFixtures.EXEC_E9, resSpec, lease, execCtx).toCompletableFuture().join();
            assertEquals(TestFixtures.ABC_SHA256, m1.blob().digest());
            assertEquals(3L, m1.blob().length());
            assertFalse(m1.origin().contains(wsBase.toString()));

            // Verify durable manifest bytes contain NO raw host path or file:// URL (XA-O).
            byte[] manifestBytes = ExecutionCodec.encodeManifest(m1);
            String rawText = new String(manifestBytes, StandardCharsets.UTF_8);
            assertFalse(rawText.contains(wsBase.toString()));
            assertFalse(rawText.contains("file://"));

            // 2. Collect 128 KiB artifact to test 64 KiB boundary revocation (XA-O).
            ArtifactSpec bigSpec = new ArtifactSpec("big", bigRef, "application/octet-stream", 262_144L, true);
            ArtifactManifest mBig = artStore.collect(TestFixtures.EXEC_E9, bigSpec, lease, execCtx).toCompletableFuture().join();

            // 3. Reject symlink switch, wrong generation, and missing required product!
            ArtifactSpec linkSpec = new ArtifactSpec("escape", linkRef, "application/xml", 1024L, true);
            assertThrows(CompletionException.class,
                    () -> artStore.collect(TestFixtures.EXEC_E9, linkSpec, lease, execCtx).toCompletableFuture().join());

            WorkspaceRef wrongGenWs = new WorkspaceRef(TestFixtures.TARGET, "w-8", 99L);
            ArtifactSpec wrongGenSpec = new ArtifactSpec(
                    "wrong-gen", new FileRef(wrongGenWs, Area.ARTIFACTS, List.of("reports", "result.xml")), "application/xml", 1024L, true);
            assertExecCode(() -> artStore.collect(TestFixtures.EXEC_E9, wrongGenSpec, lease, execCtx).toCompletableFuture().join(),
                    "STALE_WORKSPACE");

            // ArtifactCollector withholds ALL exports when Cleanup is CLEANUP_PENDING!
            ExecutionSpec specWithReq = new ExecutionSpec(
                    TestFixtures.EXEC_E9, TestFixtures.WORKSPACE,
                    new Command(new ToolRef("echo", TestFixtures.TOOL_DIGEST), List.of(),
                            new FileRef(TestFixtures.WORKSPACE, Area.WORKSPACE, List.of()),
                            Map.of(), InputMode.CLOSED, Optional.empty()),
                    Map.of(), TestFixtures.EMPTY_RESOURCES, new OutputPolicy(1024L, Overflow.GAP),
                    List.of(resSpec), ExecutionMode.SANDBOX_REQUIRED, Duration.ofSeconds(30), Duration.ofMinutes(5));
            List<ArtifactManifest> publishedEvents = new ArrayList<>();
            ArtifactCollector.CollectionResult withheld = ArtifactCollector.collectAll(
                    artStore, specWithReq, lease, Cleanup.CLEANUP_PENDING, execCtx, publishedEvents::add);
            assertTrue(withheld.manifests().isEmpty());
            assertTrue(publishedEvents.isEmpty());
            assertEquals("ARTIFACT_MISSING", withheld.requiredFailure().orElseThrow().code());

            // 4. Release the workspace; verify exported "abc" remains readable under separate authority (XA-K)!
            sessions.release(lease.id(), ReleaseMode.DISCARD).toCompletableFuture().join();
            CallContext readerCtx = new CallContext(
                    "reader-2", Set.of("art:read"), "tr-r2", "rq-r2", T0.plusSeconds(300), "k-r2");
            try (InputStream in = artStore.open(m1.artifactId(), m1.version(), 0L, readerCtx).toCompletableFuture().join()) {
                assertEquals("abc", new String(in.readAllBytes(), StandardCharsets.US_ASCII));
            }

            // 5. Revoke manifest after a 64 KiB read -> second 64 KiB range MUST fail!
            try (InputStream bigIn = artStore.open(mBig.artifactId(), mBig.version(), 0L, readerCtx).toCompletableFuture().join()) {
                byte[] first64k = bigIn.readNBytes(65_536);
                assertEquals(65_536, first64k.length);
                artStore.expire(mBig.artifactId(), mBig.version(), execCtx).toCompletableFuture().join();
                assertThrows(IOException.class, () -> bigIn.readNBytes(65_536));
            }

            // Expired version rejects fresh open!
            assertExecCode(() -> artStore.open(mBig.artifactId(), mBig.version(), 0L, readerCtx).toCompletableFuture().join(),
                    "ACCESS_DENIED");
        } finally {
            io.shutdownNow();
        }
    }

    /** Asserts that {@code call} fails with {@link ExecutionException} carrying {@code code}. */
    private static void assertExecCode(Runnable call, String code) {
        Throwable ex = assertThrows(Throwable.class, call::run);
        Throwable root = ex instanceof CompletionException && ex.getCause() != null ? ex.getCause() : ex;
        assertTrue(root instanceof ExecutionException, "Expected ExecutionException, got " + root);
        assertEquals(code, ((ExecutionException) root).problem().code());
    }

    /** Test HostGuard rejecting symbolic links and path escapes. */
    private static final class TestHostGuard implements HostGuard {
        /** Creates a test HostGuard. */
        private TestHostGuard() {}

        /** Permits matching subjects. */
        @Override
        public boolean permits(
                io.github.izuloom.korda.workspace.CallContext s,
                io.github.izuloom.korda.workspace.CallContext c,
                WorkspaceRef r,
                List<Grant> g) {
            return s.subject().equals(c.subject());
        }

        /** Computes file identity without following symlinks. */
        @Override
        public String identity(Path path) {
            try {
                BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                return attrs.fileKey() != null ? attrs.fileKey().toString() : path.toRealPath(LinkOption.NOFOLLOW_LINKS).toString();
            } catch (IOException ex) {
                throw new IllegalStateException(ex);
            }
        }

        /** Rejects symlinks and paths outside {@code root}. */
        @Override
        public boolean safe(Path root, Path target, Access access) {
            return target.normalize().startsWith(root.normalize()) && !Files.isSymbolicLink(target);
        }

        /** Reports workspace quiescent. */
        @Override
        public boolean quiescent(WorkspaceRef ref) {
            return true;
        }

        /** No-op persist hook. */
        @Override
        public void persist(Path path) {}
    }

    /** Durable test {@link ArtifactStore} enforcing generation checks, symlink safety, expiry, and 64 KiB revocation checks. */
    private static final class DurableTestArtifactStore implements ArtifactStore {
        private final WorkspaceHost wsHost;
        private final io.github.izuloom.korda.workspace.CallContext wsCtx;
        private final Path storeDir;
        private final Clock utc;
        private final Map<String, ArtifactManifest> manifests = new ConcurrentHashMap<>();
        private final Map<String, Path> blobs = new ConcurrentHashMap<>();
        private final Set<String> expiredKeys = ConcurrentHashMap.newKeySet();

        /** Creates a durable test artifact store backed by {@code wsHost} and {@code storeDir}. */
        private DurableTestArtifactStore(
                WorkspaceHost wsHost,
                io.github.izuloom.korda.workspace.CallContext wsCtx,
                Path storeDir,
                Clock utc) {
            this.wsHost = wsHost;
            this.wsCtx = wsCtx;
            this.storeDir = storeDir;
            this.utc = utc;
        }

        /** Collects one declared regular file under matching lease generation into private opaque storage. */
        @Override
        public CompletionStage<ArtifactManifest> collect(
                ExecutionId id, ArtifactSpec spec, WorkspaceLease lease, CallContext ctx) {
            if (!spec.source().workspace().equals(lease.ref())) {
                return CompletableFuture.failedFuture(Errors.of("STALE_WORKSPACE", ctx.traceId()));
            }
            try (RootPin pin = wsHost.resolver().pin(lease, wsCtx).toCompletableFuture().join();
                 SeekableByteChannel ch = pin.read(spec.source(), Access.EXPORT)) {
                long size = ch.size();
                if (size > spec.maxBytes()) {
                    return CompletableFuture.failedFuture(Errors.of("INTEGRITY_FAILURE", ctx.traceId()));
                }
                ByteBuffer buf = ByteBuffer.allocate((int) size);
                while (buf.hasRemaining() && ch.read(buf) >= 0) {
                    // Read full file
                }
                byte[] copy = buf.array();
                String digest = ExecutionCodec.sha256Hex(copy);
                String artId = "art-" + spec.name();
                String key = artId + ":1";
                Path blobPath = storeDir.resolve(digest + ".blob");
                Files.write(blobPath, copy);
                blobs.put(key, blobPath);
                ArtifactManifest manifest = new ArtifactManifest(
                        artId,
                        1L,
                        id,
                        spec.name(),
                        spec.mediaType(),
                        new BlobRef("sha256", digest, copy.length),
                        "opaque-store",
                        "auth-" + artId,
                        Instant.ofEpochMilli(utc.millis()).plusSeconds(600),
                        true);
                manifests.put(key, manifest);
                return CompletableFuture.completedFuture(manifest);
            } catch (Throwable ex) {
                return CompletableFuture.failedFuture(ex);
            }
        }

        /** Lists collected manifests ordered by name then version. */
        @Override
        public CompletionStage<List<ArtifactManifest>> list(ExecutionId id, CallContext ctx) {
            List<ArtifactManifest> out = manifests.values().stream()
                    .filter(m -> m.executionId().equals(id))
                    .sorted(Comparator.comparing(ArtifactManifest::name).thenComparingLong(ArtifactManifest::version))
                    .toList();
            return CompletableFuture.completedFuture(out);
        }

        /** Opens a revocation-checked stream checking live validity at every 64 KiB boundary. */
        @Override
        public CompletionStage<InputStream> open(String id, long version, long offset, CallContext ctx) {
            String key = id + ":" + version;
            ArtifactManifest m = manifests.get(key);
            if (m == null || expiredKeys.contains(key)) {
                return CompletableFuture.failedFuture(Errors.of("ACCESS_DENIED", ctx.traceId()));
            }
            try {
                byte[] all = Files.readAllBytes(blobs.get(key));
                if (offset < 0L || offset > all.length) {
                    return CompletableFuture.failedFuture(Errors.of("INVALID_SPEC", ctx.traceId()));
                }
                InputStream checked = new InputStream() {
                    private int pos = (int) offset;
                    private int sinceLastCheck;

                    /** Reads one byte with 64 KiB boundary revocation check. */
                    @Override
                    public int read() throws IOException {
                        if (sinceLastCheck >= 65_536) {
                            checkNotRevoked();
                            sinceLastCheck = 0;
                        }
                        if (pos >= all.length) {
                            return -1;
                        }
                        sinceLastCheck++;
                        return all[pos++] & 0xFF;
                    }

                    /** Reads a slice bounded to at most 64 KiB per revocation check. */
                    @Override
                    public int read(byte[] b, int off, int len) throws IOException {
                        checkNotRevoked();
                        if (pos >= all.length) {
                            return -1;
                        }
                        int step = Math.min(len, Math.min(65_536, all.length - pos));
                        System.arraycopy(all, pos, b, off, step);
                        pos += step;
                        return step;
                    }

                    /** Fails with IOException if the manifest was revoked mid-stream. */
                    private void checkNotRevoked() throws IOException {
                        if (expiredKeys.contains(key)) {
                            throw new IOException("artifact version revoked");
                        }
                    }
                };
                return CompletableFuture.completedFuture(checked);
            } catch (IOException ex) {
                return CompletableFuture.failedFuture(ex);
            }
        }

        /** Exports an immutable version blob ref. */
        @Override
        public CompletionStage<BlobRef> export(String id, long version, FileRef to, CallContext ctx) {
            ArtifactManifest m = manifests.get(id + ":" + version);
            return m == null
                    ? CompletableFuture.failedFuture(Errors.of("NOT_FOUND", ctx.traceId()))
                    : CompletableFuture.completedFuture(m.blob());
        }

        /** Idempotently expires an immutable artifact version. */
        @Override
        public CompletionStage<Void> expire(String id, long version, CallContext ctx) {
            expiredKeys.add(id + ":" + version);
            return CompletableFuture.completedFuture(null);
        }
    }
}
