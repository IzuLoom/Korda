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
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Self-contained standalone example demonstrating how a host opens {@link LocalWorkspaces},
 * recovers, acquires a workspace lease, pins it to create and export an artifact, renews, and
 * discards it cleanly.
 *
 * <p>This demonstration runs a single trusted writer against a fresh, disposable directory.
 * For a real host supply a platform guard with durable object IDs, mount and ACL checks,
 * an external mutation fence and a verified directory flush. Keep the control store on disk
 * across restarts and retain pending cleanup for reconciliation.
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
        try (ExecutorService io = Executors.newFixedThreadPool(2)) {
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

            HostGuard guard = new ExampleGuard(authority, request);
            try (WorkspaceHost host = LocalWorkspaces.open(base, target, guard, utc, System::nanoTime, io)) {
                host.recover().toCompletableFuture().join();
                Workspaces sessions = host.sessions(authority);

                CallContext acq = new CallContext("example-user", Set.of("workspace:use"), "ex-t2", "ex-r2", deadline, "ex-acq-1");
                WorkspaceLease lease = sessions.acquire(request, acq).toCompletableFuture().join();
                try {
                    CallContext renew = new CallContext(authority.subject(), authority.scopes(),
                            "ex-t3", "ex-r3", deadline, "ex-renew-1");
                    WorkspaceLease current = sessions.renew(lease.id(), Duration.ofSeconds(180), renew)
                            .toCompletableFuture().join();
                    WorkspaceView view = sessions.describe(ref, renew).toCompletableFuture().join();
                    if (!view.mappingDigest().equals(lease.mappingDigest()) || !view.expiresAt().equals(current.expiresAt())) {
                        throw new AssertionError("Inconsistent lease view");
                    }
                    try (RootPin pin = host.resolver().pin(current, renew).toCompletableFuture().join()) {
                        writeAndExport(pin, new FileRef(ref, Area.ARTIFACTS, List.of("result.txt")));
                    }
                } finally {
                    ReleaseResult result = sessions.release(lease.id(), ReleaseMode.DISCARD).toCompletableFuture().join();
                    if (result != ReleaseResult.RELEASED) {
                        throw new IllegalStateException("Workspace requires reconciliation");
                    }
                }
                System.out.println("WORKSPACE_EXAMPLE_OK:" + lease.mappingDigest());
            }
        } finally {
            if (Files.exists(base)) {
                try (var walk = Files.walk(base)) {
                    for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                        Files.deleteIfExists(p);
                    }
                }
            }
        }
    }

    /**
     * Writes and verifies the complete payload, accounting for partial channel transfers.
     *
     * @param pin caller-owned live pin
     * @param report new file under the authorized artifacts subtree
     * @throws IOException if the channel fails or the export does not match
     */
    private static void writeAndExport(RootPin pin, FileRef report) throws IOException {
        ByteBuffer payload = StandardCharsets.UTF_8.encode("example-ok");
        try (SeekableByteChannel out = pin.create(report)) {
            while (payload.hasRemaining()) {
                out.write(payload);
            }
        }
        payload.rewind();
        try (SeekableByteChannel in = pin.read(report, Access.EXPORT)) {
            ByteBuffer exported = ByteBuffer.allocate(payload.remaining() + 1);
            while (exported.hasRemaining() && in.read(exported) != -1) {
                // Read one byte past the expected length to detect trailing data.
            }
            if (!payload.equals(exported.flip())) {
                throw new IOException("Unexpected export content");
            }
        }
    }

    /** Fixture scoped to the one known request, with no external process or untrusted writer. */
    private static final class ExampleGuard implements HostGuard {
        private final CallContext session;
        private final WorkspaceRequest request;
        private final ConcurrentHashMap<Path, UUID> disposableIds = new ConcurrentHashMap<>();

        /**
         * Restricts the fixture to the caller and grants authorized by the application.
         *
         * @param session authenticated session
         * @param request approved workspace and grants
         */
        private ExampleGuard(CallContext session, WorkspaceRequest request) {
            this.session = session;
            this.request = request;
        }

        /** Permits lookups and exact grant checks for the authorized example session. */
        @Override
        public boolean permits(CallContext authority, CallContext call, WorkspaceRef ref, List<Grant> grants) {
            return session.equals(authority) && session.subject().equals(call.subject())
                    && session.scopes().equals(call.scopes()) && request.ref().equals(ref)
                    && (grants.isEmpty() || request.grants().equals(grants));
        }

        /**
         * Uses the provider's object key when available. The synthetic IDs for providers lacking
         * keys are confined to this single-use fixture and cannot support recovery or replacement.
         */
        @Override
        public String identity(Path path) {
            try {
                BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                Object fk = attrs.fileKey();
                return fk != null ? "ex:" + fk : "demo:" + disposableIds.computeIfAbsent(path, p -> UUID.randomUUID());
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
            return request.ref().equals(ref);
        }

        /** Forces POSIX directory metadata. This disposable run makes no durability claim elsewhere. */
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
