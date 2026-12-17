package consumer;

import io.github.izuloom.korda.workspace.Access;
import io.github.izuloom.korda.workspace.Area;
import io.github.izuloom.korda.workspace.CallContext;
import io.github.izuloom.korda.workspace.FileRef;
import io.github.izuloom.korda.workspace.Grant;
import io.github.izuloom.korda.workspace.HostGuard;
import io.github.izuloom.korda.workspace.LocalWorkspaces;
import io.github.izuloom.korda.workspace.ReleaseMode;
import io.github.izuloom.korda.workspace.ReleaseResult;
import io.github.izuloom.korda.workspace.RootPin;
import io.github.izuloom.korda.workspace.TargetRef;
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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Self-contained standalone example demonstrating how a host opens {@link LocalWorkspaces},
 * recovers, acquires a workspace lease, pins it to create and export an artifact, renews, and
 * discards it cleanly.
 */
public final class WorkspaceConsumer {
    private static final String EXAMPLE_POLICY = "2".repeat(64);

    /** Prevents instantiation. */
    private WorkspaceConsumer() {}

    /**
     * Runs the complete workspace lifecycle example against a temporary private base directory.
     *
     * @param args unused arguments
     * @throws Exception if any example step fails
     */
    public static void main(String[] args) throws Exception {
        Path base = Files.createTempDirectory("korda-ws-example-").toRealPath();
        if (base.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            Files.setPosixFilePermissions(base, PosixFilePermissions.fromString("rwx------"));
        }
        ExecutorService io = Executors.newFixedThreadPool(2);
        try {
            TargetRef target = new TargetRef("example-dev", "example-app", "inst-1");
            WorkspaceRef ref = new WorkspaceRef(target, "demo-ws", 1L);
            Clock utc = Clock.systemUTC();
            Instant deadline = Instant.ofEpochMilli(utc.millis() + 300_000L);
            CallContext authority = new CallContext("example-user", Set.of("workspace:use"), "ex-t1", "ex-r1", deadline, "ex-auth");

            Grant artifactsGrant = new Grant(
                    new FileRef(ref, Area.ARTIFACTS, List.of()),
                    Set.of(Access.READ, Access.WRITE, Access.EXPORT));
            WorkspaceRequest request = new WorkspaceRequest(
                    ref, List.of(artifactsGrant), Duration.ofSeconds(120), 1024L, EXAMPLE_POLICY);

            try (WorkspaceHost host = LocalWorkspaces.open(base, target, new ExampleGuard(), utc, System::nanoTime, io)) {
                host.recover().toCompletableFuture().join();
                Workspaces sessions = host.sessions(authority);

                CallContext acq = new CallContext("example-user", Set.of("workspace:use"), "ex-t2", "ex-r2", deadline, "ex-acq-1");
                WorkspaceLease lease = sessions.acquire(request, acq).toCompletableFuture().join();
                WorkspaceView view = sessions.describe(ref, acq).toCompletableFuture().join();
                if (!view.mappingDigest().equals(lease.mappingDigest())) {
                    throw new AssertionError("Example mapping digest mismatch");
                }

                FileRef report = new FileRef(ref, Area.ARTIFACTS, List.of("result.txt"));
                try (RootPin pin = host.resolver().pin(lease, acq).toCompletableFuture().join()) {
                    try (SeekableByteChannel out = pin.create(report)) {
                        out.write(ByteBuffer.wrap("example-ok".getBytes(StandardCharsets.UTF_8)));
                    }
                    try (SeekableByteChannel in = pin.read(report, Access.EXPORT)) {
                        ByteBuffer buf = ByteBuffer.allocate(32);
                        int n = in.read(buf);
                        String text = new String(buf.array(), 0, n, StandardCharsets.UTF_8);
                        if (!"example-ok".equals(text)) {
                            throw new AssertionError("Unexpected exported payload: " + text);
                        }
                    }
                }

                ReleaseResult result = sessions.release(lease.id(), ReleaseMode.DISCARD).toCompletableFuture().join();
                if (result != ReleaseResult.RELEASED) {
                    throw new AssertionError("Expected RELEASED, saw " + result);
                }
                System.out.println("WORKSPACE_EXAMPLE_OK:" + lease.mappingDigest());
            }
        } finally {
            io.shutdownNow();
            if (Files.exists(base)) {
                try (var walk = Files.walk(base)) {
                    for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                        Files.deleteIfExists(p);
                    }
                }
            }
        }
    }

    /** HostGuard implementation illustrating required identity, safety, quiescence, and persist callbacks. */
    private static final class ExampleGuard implements HostGuard {
        /** Creates an example guard. */
        private ExampleGuard() {}

        /** Authorizes matching subjects with non-empty scopes. */
        @Override
        public boolean permits(CallContext authority, CallContext call, WorkspaceRef ref, List<Grant> grants) {
            return authority.subject().equals(call.subject()) && !call.scopes().isEmpty();
        }

        /** Returns the filesystem object key without exposing paths. */
        @Override
        public String identity(Path path) {
            try {
                BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                Object fk = attrs.fileKey();
                return fk != null ? "ex:" + fk : "ex-path:" + path.toRealPath(LinkOption.NOFOLLOW_LINKS);
            } catch (IOException ex) {
                throw new IllegalStateException("identity failed", ex);
            }
        }

        /** Ensures {@code item} stays inside {@code root} without symlinks. */
        @Override
        public boolean safe(Path root, Path item, Access access) {
            return item.toAbsolutePath().normalize().startsWith(root.toAbsolutePath().normalize())
                    && !Files.isSymbolicLink(item);
        }

        /** Reports exclusive host fence held for the example process. */
        @Override
        public boolean quiescent(WorkspaceRef ref) {
            return true;
        }

        /** Forces directory metadata via {@link FileChannel#force(boolean)} on POSIX filesystems. */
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
