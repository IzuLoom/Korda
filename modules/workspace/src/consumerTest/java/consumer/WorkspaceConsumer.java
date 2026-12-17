package consumer;

import io.github.izuloom.korda.workspace.Access;
import io.github.izuloom.korda.workspace.Area;
import io.github.izuloom.korda.workspace.BlobRef;
import io.github.izuloom.korda.workspace.CallContext;
import io.github.izuloom.korda.workspace.FileRef;
import io.github.izuloom.korda.workspace.Grant;
import io.github.izuloom.korda.workspace.HostGuard;
import io.github.izuloom.korda.workspace.LocalWorkspaces;
import io.github.izuloom.korda.workspace.ReleaseMode;
import io.github.izuloom.korda.workspace.ReleaseResult;
import io.github.izuloom.korda.workspace.RootPin;
import io.github.izuloom.korda.workspace.TargetRef;
import io.github.izuloom.korda.workspace.WorkspaceException;
import io.github.izuloom.korda.workspace.WorkspaceHost;
import io.github.izuloom.korda.workspace.WorkspaceLease;
import io.github.izuloom.korda.workspace.WorkspaceRef;
import io.github.izuloom.korda.workspace.WorkspaceRequest;
import io.github.izuloom.korda.workspace.WorkspaceView;
import io.github.izuloom.korda.workspace.Workspaces;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Standalone external Java consumer exercising the published {@code workspace} JAR across Maven,
 * Gradle module-metadata, Gradle POM-only, JVM 25, JDK 27, and GraalVM Native Image lanes.
 */
public final class WorkspaceConsumer {
    private static final String POLICY_DIGEST = "1".repeat(64);
    private static final String ABC_SHA256 = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";

    /** Prevents instantiation. */
    private WorkspaceConsumer() {}

    /**
     * Exercises value validation, redacted rendering, host open, recovery, acquire, describe, pin,
     * quota-enforced create, read, renew, discard release, quarantine retention across reopen, and
     * clean shutdown from an isolated external classpath.
     *
     * @param args unused command-line arguments
     * @throws Exception if any contract assertion fails
     */
    public static void main(String[] args) throws Exception {
        // 1. Validate value types, redaction, and WS-B rejection
        TargetRef target = new TargetRef("pc-2", "worker", "i-4");
        WorkspaceRef ref12 = new WorkspaceRef(target, "w-8", 12L);
        BlobRef blob = new BlobRef("sha256", ABC_SHA256, 3L);
        require("BlobRef[redacted]".equals(blob.toString()), "BlobRef toString not redacted");
        require("TargetRef[redacted]".equals(target.toString()), "TargetRef toString not redacted");

        try {
            new FileRef(ref12, Area.WORKSPACE, List.of(".."));
            throw new AssertionError("Traversal segment was accepted");
        } catch (IllegalArgumentException expected) {
            // Expected WS-B rejection
        }

        WorkspaceException ex = WorkspaceException.of("UNSAFE_PATH", "trace-c1");
        require("UNSAFE_PATH".equals(ex.code()) && "trace-c1".equals(ex.traceId()) && ex.getCause() == null,
                "WorkspaceException sanitization failed");

        // 2. Real end-to-end host lifecycle on a private temp directory
        Path base = Files.createTempDirectory("korda-ws-consumer-").toRealPath();
        if (base.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            Files.setPosixFilePermissions(base, PosixFilePermissions.fromString("rwx------"));
        }
        ExecutorService io = Executors.newFixedThreadPool(2);
        try {
            HostGuard guard = new ConsumerHostGuard();
            Clock utc = Clock.systemUTC();
            Instant deadline = Instant.ofEpochMilli(utc.millis() + 300_000L);
            CallContext auth = new CallContext("consumer-u1", Set.of("ws:all"), "tr-1", "rq-1", deadline, "k-auth");

            Grant workGrant = new Grant(
                    new FileRef(ref12, Area.WORKSPACE, List.of()),
                    Set.of(Access.READ, Access.WRITE, Access.EXECUTE));
            Grant artGrant = new Grant(
                    new FileRef(ref12, Area.ARTIFACTS, List.of()),
                    Set.of(Access.READ, Access.WRITE, Access.EXPORT));
            WorkspaceRequest req12 = new WorkspaceRequest(
                    ref12, List.of(workGrant, artGrant), Duration.ofSeconds(60), 4L, POLICY_DIGEST);

            WorkspaceLease lease12;
            try (WorkspaceHost host = LocalWorkspaces.open(base, target, guard, utc, System::nanoTime, io)) {
                host.recover().toCompletableFuture().join();
                Workspaces sessions = host.sessions(auth);

                CallContext acqCtx = new CallContext("consumer-u1", Set.of("ws:all"), "tr-2", "rq-2", deadline, "k-acq-12");
                lease12 = sessions.acquire(req12, acqCtx).toCompletableFuture().join();
                require("WorkspaceLease[redacted]".equals(lease12.toString()), "Lease toString not redacted");

                // Idempotent replay returns identical lease
                WorkspaceLease replay = sessions.acquire(req12, acqCtx).toCompletableFuture().join();
                require(lease12.equals(replay), "Replay did not return identical lease");

                // Describe returns complete grants
                WorkspaceView view = sessions.describe(ref12, acqCtx).toCompletableFuture().join();
                require(view.grants().size() == 2 && view.mappingDigest().equals(lease12.mappingDigest()),
                        "Describe view mismatch");

                // Pin, create with quota=4 enforcement, read back
                FileRef file = new FileRef(ref12, Area.WORKSPACE, List.of("hello.txt"));
                try (RootPin pin = host.resolver().pin(lease12, acqCtx).toCompletableFuture().join()) {
                    Path dir = pin.directory(new FileRef(ref12, Area.WORKSPACE, List.of()), Access.WRITE);
                    require(Files.isDirectory(dir), "Pinned directory missing");
                    try (SeekableByteChannel wch = pin.create(file)) {
                        int written = wch.write(ByteBuffer.wrap("abc".getBytes(StandardCharsets.US_ASCII)));
                        require(written == 3, "Expected 3 bytes written");
                        try {
                            wch.write(ByteBuffer.wrap("de".getBytes(StandardCharsets.US_ASCII)));
                            throw new AssertionError("Quota exceeded write succeeded");
                        } catch (WorkspaceException limit) {
                            require("LIMIT_EXCEEDED".equals(limit.code()), "Expected LIMIT_EXCEEDED");
                        }
                    }
                    try (SeekableByteChannel rch = pin.read(file, Access.READ)) {
                        ByteBuffer buf = ByteBuffer.allocate(3);
                        require(rch.read(buf) == 3, "Expected 3 bytes read");
                        require("abc".equals(new String(buf.array(), StandardCharsets.US_ASCII)), "Read content mismatch");
                    }
                }

                // Renew then DISCARD release
                CallContext renewCtx = new CallContext("consumer-u1", Set.of("ws:all"), "tr-3", "rq-3", deadline, "k-ren-12");
                WorkspaceLease renewed = sessions.renew(lease12.id(), Duration.ofSeconds(120), renewCtx)
                        .toCompletableFuture().join();
                require(!renewed.expiresAt().isBefore(lease12.expiresAt()), "Renew did not extend expiry");

                ReleaseResult released = sessions.release(lease12.id(), ReleaseMode.DISCARD).toCompletableFuture().join();
                require(released == ReleaseResult.RELEASED, "Expected RELEASED");

                // Acquire generation 13 and QUARANTINE
                WorkspaceRef ref13 = new WorkspaceRef(target, "w-8", 13L);
                WorkspaceRequest req13 = new WorkspaceRequest(
                        ref13,
                        List.of(new Grant(new FileRef(ref13, Area.WORKSPACE, List.of()), Set.of(Access.READ, Access.WRITE))),
                        Duration.ofSeconds(60),
                        16L,
                        POLICY_DIGEST);
                CallContext acq13 = new CallContext("consumer-u1", Set.of("ws:all"), "tr-4", "rq-4", deadline, "k-acq-13");
                WorkspaceLease lease13 = sessions.acquire(req13, acq13).toCompletableFuture().join();
                ReleaseResult qRes = sessions.release(lease13.id(), ReleaseMode.QUARANTINE).toCompletableFuture().join();
                require(qRes == ReleaseResult.CLEANUP_PENDING, "Expected CLEANUP_PENDING on QUARANTINE");
            }

            // Reopen and confirm quarantine cannot auto-clear (gen 14 rejected with BUSY)
            try (WorkspaceHost reopened = LocalWorkspaces.open(base, target, guard, utc, System::nanoTime, io)) {
                reopened.recover().toCompletableFuture().join();
                Workspaces sessions = reopened.sessions(auth);
                WorkspaceRef ref14 = new WorkspaceRef(target, "w-8", 14L);
                WorkspaceRequest req14 = new WorkspaceRequest(
                        ref14,
                        List.of(new Grant(new FileRef(ref14, Area.WORKSPACE, List.of()), Set.of(Access.READ))),
                        Duration.ofSeconds(60),
                        16L,
                        POLICY_DIGEST);
                CallContext acq14 = new CallContext("consumer-u1", Set.of("ws:all"), "tr-5", "rq-5", deadline, "k-acq-14");
                try {
                    sessions.acquire(req14, acq14).toCompletableFuture().join();
                    throw new AssertionError("Quarantined slot admitted successor generation");
                } catch (CompletionException expected) {
                    require(expected.getCause() instanceof WorkspaceException we && "BUSY".equals(we.code()),
                            "Expected BUSY on quarantined slot");
                }
            }
            System.out.println("WORKSPACE_CONSUMER_OK:" + lease12.mappingDigest());
        } finally {
            io.shutdownNow();
            deleteTree(base);
        }
    }

    /** Throws {@link AssertionError} if {@code condition} is false. */
    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    /** Recursively removes the disposable consumer temp directory after host shutdown. */
    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (var walk = Files.walk(root)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }

    /** Minimal strict host guard for external consumer verification. */
    private static final class ConsumerHostGuard implements HostGuard {
        /** Creates a strict consumer guard. */
        private ConsumerHostGuard() {}

        /** Permits calls whose subject matches session authority with non-empty scopes. */
        @Override
        public boolean permits(CallContext authority, CallContext call, WorkspaceRef ref, List<Grant> grants) {
            return authority.subject().equals(call.subject()) && !call.scopes().isEmpty();
        }

        /** Returns a stable filesystem-object identity derived from basic file key attributes. */
        @Override
        public String identity(Path path) {
            try {
                BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (attrs.isSymbolicLink()) {
                    throw new IllegalStateException("symlink forbidden");
                }
                Object fk = attrs.fileKey();
                return fk != null ? "fk:" + fk : "path:" + path.toRealPath(LinkOption.NOFOLLOW_LINKS);
            } catch (IOException ex) {
                throw new IllegalStateException("identity failed", ex);
            }
        }

        /** Rejects symlinks and paths escaping {@code root}. */
        @Override
        public boolean safe(Path root, Path item, Access access) {
            Path nr = root.toAbsolutePath().normalize();
            Path ni = item.toAbsolutePath().normalize();
            return ni.startsWith(nr) && !Files.isSymbolicLink(ni);
        }

        /** Attests exclusive host quiescence during single-owner consumer execution. */
        @Override
        public boolean quiescent(WorkspaceRef ref) {
            return true;
        }

        /** Forces directory metadata via a read-only {@link FileChannel} on POSIX filesystems. */
        @Override
        public void persist(Path directory) {
            if (!directory.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                return;
            }
            try (FileChannel ch = FileChannel.open(directory, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                ch.force(true);
            } catch (IOException ex) {
                throw new IllegalStateException("persist failed", ex);
            }
        }
    }
}
