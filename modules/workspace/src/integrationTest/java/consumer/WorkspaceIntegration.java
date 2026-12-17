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
import io.github.izuloom.korda.workspace.WorkspaceException;
import io.github.izuloom.korda.workspace.WorkspaceHost;
import io.github.izuloom.korda.workspace.WorkspaceLease;
import io.github.izuloom.korda.workspace.WorkspaceRef;
import io.github.izuloom.korda.workspace.WorkspaceRequest;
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
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Standalone external integration probe executed against the sealed {@code workspace} candidate JAR.
 * Exercises multi-slot isolation, replay conflict detection, symlink refusal, grant attenuation,
 * restart recovery revocation, and exclusive lock cleanup.
 */
public final class WorkspaceIntegration {
    private static final String POLICY = "3".repeat(64);

    /** Prevents instantiation. */
    private WorkspaceIntegration() {}

    /**
     * Runs external integration assertions against the published workspace API.
     *
     * @param args unused arguments
     * @throws Exception if any integration assertion fails
     */
    public static void main(String[] args) throws Exception {
        Path base = Files.createTempDirectory("korda-ws-int-").toRealPath();
        Path outside = Files.createTempDirectory("korda-ws-sentinel-").toRealPath();
        if (base.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            Files.setPosixFilePermissions(base, PosixFilePermissions.fromString("rwx------"));
            Files.setPosixFilePermissions(outside, PosixFilePermissions.fromString("rwx------"));
        }
        Path sentinel = outside.resolve("secret.txt");
        Files.writeString(sentinel, "UNTOUCHED", StandardCharsets.UTF_8);

        ExecutorService io = Executors.newFixedThreadPool(4);
        try {
            TargetRef target = new TargetRef("int-dev", "int-app", "int-1");
            IntegrationGuard guard = new IntegrationGuard();
            Clock utc = Clock.systemUTC();
            Instant deadline = Instant.ofEpochMilli(utc.millis() + 300_000L);
            CallContext auth = new CallContext("int-user", Set.of("ws:rw"), "int-t1", "int-r1", deadline, "int-auth");

            WorkspaceRef ref1 = new WorkspaceRef(target, "ws-int-a", 1L);
            WorkspaceRef ref2 = new WorkspaceRef(target, "ws-int-b", 1L);
            Grant parentRw = new Grant(new FileRef(ref1, Area.WORKSPACE, List.of()), Set.of(Access.READ, Access.WRITE));
            Grant childRo = new Grant(new FileRef(ref1, Area.WORKSPACE, List.of("ro")), Set.of(Access.READ));

            WorkspaceLease lease1;
            try (WorkspaceHost host = LocalWorkspaces.open(base, target, guard, utc, System::nanoTime, io)) {
                // Pre-recovery calls must throw IllegalStateException
                try {
                    host.sessions(auth);
                    throw new AssertionError("Pre-recovery sessions() succeeded");
                } catch (IllegalStateException expected) {
                    // Expected
                }
                host.recover().toCompletableFuture().join();
                Workspaces sessions = host.sessions(auth);

                WorkspaceRequest req1 = new WorkspaceRequest(
                        ref1, List.of(parentRw, childRo), Duration.ofSeconds(60), 128L, POLICY);
                CallContext k1 = new CallContext("int-user", Set.of("ws:rw"), "int-t2", "int-r2", deadline, "shared-key");
                lease1 = sessions.acquire(req1, k1).toCompletableFuture().join();

                // Same key on a different slot MUST fail IDEMPOTENCY_CONFLICT!
                WorkspaceRequest req2 = new WorkspaceRequest(
                        ref2,
                        List.of(new Grant(new FileRef(ref2, Area.WORKSPACE, List.of()), Set.of(Access.READ))),
                        Duration.ofSeconds(60),
                        128L,
                        POLICY);
                try {
                    sessions.acquire(req2, k1).toCompletableFuture().join();
                    throw new AssertionError("Cross-slot idempotency conflict was not detected");
                } catch (CompletionException expected) {
                    require(expected.getCause() instanceof WorkspaceException we
                            && "IDEMPOTENCY_CONFLICT".equals(we.code()),
                            "Expected IDEMPOTENCY_CONFLICT");
                }

                // Symlink escape and narrower read-only subtree attenuation
                try (RootPin pin = host.resolver().pin(lease1, k1).toCompletableFuture().join()) {
                    Path workDir = pin.directory(new FileRef(ref1, Area.WORKSPACE, List.of()), Access.WRITE);
                    Path roDir = Files.createDirectory(workDir.resolve("ro"));
                    require(Files.isDirectory(roDir), "ro dir creation failed");
                    try {
                        pin.create(new FileRef(ref1, Area.WORKSPACE, List.of("ro", "denied.txt")));
                        throw new AssertionError("Narrower read-only grant allowed create");
                    } catch (WorkspaceException denied) {
                        require("ACCESS_DENIED".equals(denied.code()), "Expected ACCESS_DENIED on ro subtree");
                    }

                    boolean symlinkCreated = false;
                    if (workDir.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                        Files.createSymbolicLink(workDir.resolve("escape"), sentinel);
                        symlinkCreated = true;
                    } else {
                        try {
                            Files.createSymbolicLink(workDir.resolve("escape"), sentinel);
                            symlinkCreated = true;
                        } catch (IOException | UnsupportedOperationException noSymlinkPrivilege) {
                            // Windows runners without SeCreateSymbolicLinkPrivilege cannot create symlinks.
                        }
                    }
                    if (symlinkCreated) {
                        try {
                            pin.read(new FileRef(ref1, Area.WORKSPACE, List.of("escape")), Access.READ);
                            throw new AssertionError("Symlink escape allowed read");
                        } catch (WorkspaceException unsafe) {
                            require("UNSAFE_PATH".equals(unsafe.code()), "Expected UNSAFE_PATH on symlink");
                        }
                        Files.delete(workDir.resolve("escape"));
                    }

                    try (SeekableByteChannel out = pin.create(new FileRef(ref1, Area.WORKSPACE, List.of("ok.txt")))) {
                        out.write(ByteBuffer.wrap("integration".getBytes(StandardCharsets.UTF_8)));
                    }
                }
                // Close host WITHOUT releasing lease1 -> restart recovery must revoke & clean!
            }

            // Reopen in fresh host: active lease1 is revoked & cleaned, gen 2 succeeds, sentinel untouched!
            try (WorkspaceHost reopened = LocalWorkspaces.open(base, target, guard, utc, System::nanoTime, io)) {
                reopened.recover().toCompletableFuture().join();
                Workspaces sessions = reopened.sessions(auth);
                WorkspaceRef ref1Gen2 = new WorkspaceRef(target, "ws-int-a", 2L);
                WorkspaceRequest reqGen2 = new WorkspaceRequest(
                        ref1Gen2,
                        List.of(new Grant(new FileRef(ref1Gen2, Area.WORKSPACE, List.of()), Set.of(Access.READ, Access.WRITE))),
                        Duration.ofSeconds(60),
                        128L,
                        POLICY);
                CallContext k2 = new CallContext("int-user", Set.of("ws:rw"), "int-t3", "int-r3", deadline, "gen2-key");
                WorkspaceLease lease2 = sessions.acquire(reqGen2, k2).toCompletableFuture().join();
                require(lease2.ref().generation() == 2L, "Expected generation 2");
                require(sessions.release(lease2.id(), ReleaseMode.DISCARD).toCompletableFuture().join() == ReleaseResult.RELEASED,
                        "Expected RELEASED");
            }
            require("UNTOUCHED".equals(Files.readString(sentinel, StandardCharsets.UTF_8)), "Sentinel modified");
            System.out.println("WORKSPACE_INTEGRATION_OK:" + lease1.mappingDigest());
        } finally {
            io.shutdownNow();
            deleteTree(base);
            deleteTree(outside);
        }
    }

    /** Throws {@link AssertionError} if {@code condition} is false. */
    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    /** Recursively removes a temporary directory tree. */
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

    /** Strict host guard used by the external integration probe. */
    private static final class IntegrationGuard implements HostGuard {
        private final AtomicBoolean quiescent = new AtomicBoolean(true);

        /** Creates an integration guard. */
        private IntegrationGuard() {}

        /** Authorizes matching subjects with non-empty scopes. */
        @Override
        public boolean permits(CallContext authority, CallContext call, WorkspaceRef ref, List<Grant> grants) {
            return authority.subject().equals(call.subject()) && !call.scopes().isEmpty();
        }

        /** Computes a stable non-path filesystem identity. */
        @Override
        public String identity(Path path) {
            try {
                BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (attrs.isSymbolicLink()) {
                    throw new IllegalStateException("symlink forbidden");
                }
                Object fk = attrs.fileKey();
                return fk != null ? "int:" + fk : "int-path:" + path.toRealPath(LinkOption.NOFOLLOW_LINKS);
            } catch (IOException ex) {
                throw new IllegalStateException("identity failed", ex);
            }
        }

        /** Verifies containment and absence of symlinks. */
        @Override
        public boolean safe(Path root, Path item, Access access) {
            return item.toAbsolutePath().normalize().startsWith(root.toAbsolutePath().normalize())
                    && !Files.isSymbolicLink(item);
        }

        /** Reports exclusive quiescence status. */
        @Override
        public boolean quiescent(WorkspaceRef ref) {
            return quiescent.get();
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
