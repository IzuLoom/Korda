package io.github.izuloom.korda.workspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.workspace.host.LinuxHostGuard;
import io.github.izuloom.korda.workspace.internal.JobTree;
import io.github.izuloom.korda.workspace.internal.LeaseCoordinator;
import io.github.izuloom.korda.workspace.internal.LocalWorkspaceHost;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.spi.FileSystemProvider;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * End-to-end integration tests covering WS-K: mailbox 64-entry saturation and slot isolation,
 * concurrent close races with pending recover/release/channel, zero resource leakage at handoff,
 * and sanitized exception/view redaction against synthetic credential and path markers.
 */
final class WorkspaceIntegrationTest {
    private static final TargetRef TARGET = new TargetRef("pc-2", "worker", "i-4");
    private static final String POLICY = "1".repeat(64);
    private static final long NOW = 1_800_000_000_000L;

    /**
     * Verifies WS-K: filling one slot mailbox with 64 queued tasks behind an active barrier causes
     * the 65th submission to fail with BUSY while an unrelated slot progresses immediately.
     */
    @Test
    void wsKMailboxBackpressureAndSlotIsolation(@TempDir Path tmp) throws Exception {
        Path base = createPrivateDir(tmp.resolve("ws-k-queue"));
        LinuxHostGuard guard = new LinuxHostGuard();
        ExecutorService io = Executors.newFixedThreadPool(4);

        LocalWorkspaceHost localHost;
        try (WorkspaceHost host = LocalWorkspaces.open(base, TARGET, guard, fixedClock(NOW), new AtomicLong()::get, io)) {
            localHost = (LocalWorkspaceHost) host;
            host.recover().toCompletableFuture().join();
            CallContext auth = new CallContext("u1", Set.of("ws"), "t0", "r0", Instant.ofEpochMilli(NOW + 600_000L), "k0");
            Workspaces sessions = host.sessions(auth);

            CountDownLatch slotABlocked = new CountDownLatch(1);
            CountDownLatch releaseSlotA = new CountDownLatch(1);
            AtomicBoolean blockA = new AtomicBoolean(true);
            guard.setPolicy((a, c, r, grants) -> {
                if ("slot-a".equals(r.workspaceId()) && blockA.compareAndSet(true, false)) {
                    slotABlocked.countDown();
                    try {
                        releaseSlotA.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    }
                }
                return a.subject().equals(c.subject()) && !c.scopes().isEmpty();
            });

            WorkspaceRef refA = new WorkspaceRef(TARGET, "slot-a", 1L);
            CompletionStage<WorkspaceView> activeA = sessions.describe(refA,
                    new CallContext("u1", Set.of("ws"), "ta-0", "ra-0", Instant.ofEpochMilli(NOW + 600_000L), "ka-0"));
            assertTrue(slotABlocked.await(10, TimeUnit.SECONDS));

            // Queue exactly 64 operations behind the active blocked operation on slot-a
            List<CompletionStage<WorkspaceView>> queued = new ArrayList<>();
            for (int i = 1; i <= 64; i++) {
                queued.add(sessions.describe(refA,
                        new CallContext("u1", Set.of("ws"), "ta-" + i, "ra-" + i, Instant.ofEpochMilli(NOW + 600_000L), "ka-" + i)));
            }

            // 65th queued operation on slot-a MUST be rejected immediately with BUSY!
            CompletionException busy = assertThrows(CompletionException.class,
                    () -> sessions.describe(refA,
                            new CallContext("u1", Set.of("ws"), "ta-65", "ra-65", Instant.ofEpochMilli(NOW + 600_000L), "ka-65"))
                            .toCompletableFuture().join());
            assertEquals("BUSY", assertWorkspace(busy.getCause()).code());

            // Meanwhile unrelated slot-b progresses cleanly!
            WorkspaceRef refB = new WorkspaceRef(TARGET, "slot-b", 1L);
            WorkspaceLease leaseB = sessions.acquire(simpleRequest(refB, 4096L),
                    new CallContext("u1", Set.of("ws"), "tb-1", "rb-1", Instant.ofEpochMilli(NOW + 600_000L), "kb-1"))
                    .toCompletableFuture().join();
            assertEquals(refB, leaseB.ref());

            releaseSlotA.countDown();
            assertThrows(CompletionException.class, () -> activeA.toCompletableFuture().join());
            for (CompletionStage<WorkspaceView> q : queued) {
                assertThrows(CompletionException.class, () -> q.toCompletableFuture().join());
            }

            assertEquals(ReleaseResult.RELEASED, sessions.release(leaseB.id(), ReleaseMode.DISCARD).toCompletableFuture().join());
        } finally {
            io.shutdownNow();
        }
        LeaseCoordinator.RuntimeCounters counters = localHost.coordinator().counters();
        assertEquals(0, counters.openPins());
        assertEquals(0, counters.openChannels());
        assertEquals(0, counters.queuedOperations());
        assertEquals(0, counters.activeActors());
    }

    /**
     * Verifies WS-K: racing close against pending recover, release, and a held channel leaves zero
     * open pins/channels/actors/locks and releases the exclusive base lock cleanly.
     */
    @Test
    void wsKCloseRacesZeroLeaksAndRedactedDiagnostics(@TempDir Path tmp) throws Exception {
        // 1. Race close() against pending recover() -> close wins against reopening and releases lock!
        Path baseRec = createPrivateDir(tmp.resolve("ws-k-rec-race"));
        LinuxHostGuard guardRec = new LinuxHostGuard();
        ExecutorService io1 = Executors.newFixedThreadPool(2);
        try {
            // Bootstrap base first
            try (WorkspaceHost init = LocalWorkspaces.open(baseRec, TARGET, guardRec, fixedClock(NOW), new AtomicLong()::get, io1)) {
                init.recover().toCompletableFuture().join();
            }
            CountDownLatch inRecover = new CountDownLatch(1);
            CountDownLatch resumeRecover = new CountDownLatch(1);
            Executor slowIo = task -> io1.execute(() -> {
                inRecover.countDown();
                try {
                    resumeRecover.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
                task.run();
            });
            WorkspaceHost host = LocalWorkspaces.open(baseRec, TARGET, guardRec, fixedClock(NOW), new AtomicLong()::get, slowIo);
            CompletableFuture<Void> recFuture = host.recover().toCompletableFuture();
            assertTrue(inRecover.await(10, TimeUnit.SECONDS));

            CompletableFuture<Void> closeFuture = CompletableFuture.runAsync(host::close);
            // Allow close() to enter CLOSING then unblock recovery worker
            Thread.sleep(50);
            resumeRecover.countDown();
            closeFuture.join();
            host.close(); // idempotent second close

            CompletionException recEx = assertThrows(CompletionException.class, recFuture::join);
            assertEquals("CLOSED", assertWorkspace(recEx.getCause()).code());

            // Fresh owner immediately acquires the base lock!
            try (WorkspaceHost fresh = LocalWorkspaces.open(baseRec, TARGET, guardRec, fixedClock(NOW), new AtomicLong()::get, io1)) {
                fresh.recover().toCompletableFuture().join();
            }
        } finally {
            io1.shutdownNow();
        }

        // 2. Race close() with held channel + revoke permissions and verify zero marker leakage!
        String secretCred = "SECRET_CREDENTIAL_MARKER_9911";
        String pathMarker = "SECRET_PATH_MARKER_8822";
        Path baseMain = createPrivateDir(tmp.resolve("ws-k-" + pathMarker));
        LinuxHostGuard guard = new LinuxHostGuard();
        ExecutorService io2 = Executors.newFixedThreadPool(3);
        try {
            WorkspaceHost host = LocalWorkspaces.open(baseMain, TARGET, guard, fixedClock(NOW), new AtomicLong()::get, io2);
            host.recover().toCompletableFuture().join();

            CallContext auth = new CallContext(
                    secretCred, Set.of("scope-" + secretCred), "trace-k1", "req-k1",
                    Instant.ofEpochMilli(NOW + 600_000L), "key-" + secretCred);
            Workspaces sessions = host.sessions(auth);
            WorkspaceRef ref = new WorkspaceRef(TARGET, "w-k", 1L);
            WorkspaceLease lease = sessions.acquire(simpleRequest(ref, 4096L), auth).toCompletableFuture().join();
            WorkspaceView view = sessions.describe(ref, auth).toCompletableFuture().join();

            // Verify redaction on all returned value objects
            for (Object obj : List.of(auth, lease, view, ref, TARGET, lease.id())) {
                String rendered = obj.toString();
                assertFalse(rendered.contains(secretCred), "Leaked credential in " + rendered);
                assertFalse(rendered.contains(pathMarker), "Leaked path marker in " + rendered);
                assertFalse(rendered.contains(lease.id().value()), "Leaked lease token in " + rendered);
            }

            // Create file then open pin + channel, revoke permissions, inspect sanitized exceptions
            RootPin pin = host.resolver().pin(lease, auth).toCompletableFuture().join();
            FileRef f = new FileRef(ref, Area.WORKSPACE, List.of("data.txt"));
            try (SeekableByteChannel wch = pin.create(f)) {
                wch.write(ByteBuffer.wrap("hello".getBytes(StandardCharsets.UTF_8)));
            }
            SeekableByteChannel heldRead = pin.read(f, Access.READ);

            // Revoke permissions immediately before describe, read, and renew
            guard.setPolicy((a, c, r, grants) -> false);
            WorkspaceException descEx = assertWorkspace(assertThrows(CompletionException.class,
                    () -> sessions.describe(ref, auth).toCompletableFuture().join()).getCause());
            WorkspaceException renewEx = assertWorkspace(assertThrows(CompletionException.class,
                    () -> sessions.renew(lease.id(), Duration.ofSeconds(10), auth).toCompletableFuture().join()).getCause());
            WorkspaceException readEx = assertThrows(WorkspaceException.class,
                    () -> heldRead.read(ByteBuffer.allocate(5)));

            for (WorkspaceException ex : List.of(descEx, renewEx, readEx)) {
                assertEquals("ACCESS_DENIED", ex.code());
                assertEquals("ACCESS_DENIED", ex.getMessage());
                assertEquals("trace-k1", ex.traceId());
                assertFalse(ex.toString().contains(secretCred));
                assertFalse(ex.toString().contains(pathMarker));
                assertFalse(ex.toString().contains(baseMain.toString()));
            }

            // Close host while pin/channel lifecycle completes -> zero leaks & fresh owner can open!
            host.close();
            host.close();
            LeaseCoordinator.RuntimeCounters counters = ((LocalWorkspaceHost) host).coordinator().counters();
            assertEquals(0, counters.openPins());
            assertEquals(0, counters.openChannels());
            assertEquals(0, counters.queuedOperations());
            assertEquals(0, counters.activeActors());

            // Fresh owner obtains exclusive lock immediately
            guard.setPolicy((a, c, r, grants) -> true);
            try (WorkspaceHost reopened = LocalWorkspaces.open(baseMain, TARGET, guard, fixedClock(NOW), new AtomicLong()::get, io2)) {
                reopened.recover().toCompletableFuture().join();
            }
        } finally {
            io2.shutdownNow();
        }
    }

    /**
     * Verifies fallback behavior when a directory provider lacks {@link java.nio.file.SecureDirectoryStream}:
     * attested exclusive quiescence permits verified access, whereas absent fence fails with UNSAFE_PATH.
     */
    @Test
    void wsEAndWsJFallbackWithoutSecureDirectoryStream(@TempDir Path tmp) throws Exception {
        Path root = createPrivateDir(tmp.resolve("non-sds-area"));
        Path item = root.resolve("item.txt");
        Files.writeString(item, "fallback-data", StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(item, PosixFilePermissions.fromString("rw-------"));
        LinuxHostGuard guard = new LinuxHostGuard();
        String rootId = guard.identity(root);
        WorkspaceRef ref = new WorkspaceRef(TARGET, "w-nosds", 1L);

        // Wrap root Path in a delegating non-SecureDirectoryStream FileSystemProvider view
        Path wrappedRoot = NonSecureFsHelper.wrap(root);

        // Without fence -> MUST refuse with UNSAFE_PATH before opening leaf!
        guard.setQuiescent(false);
        assertEquals("UNSAFE_PATH", assertThrows(WorkspaceException.class,
                () -> JobTree.openForRead(wrappedRoot, rootId, List.of("item.txt"), Access.READ, ref, guard, "trace-fb")).code());

        // With attested exclusive fence -> succeeds and reads exact bytes!
        guard.setQuiescent(true);
        JobTree.OpenedFile opened = JobTree.openForRead(
                wrappedRoot, rootId, List.of("item.txt"), Access.READ, ref, guard, "trace-fb2");
        try (SeekableByteChannel ch = opened.channel()) {
            ByteBuffer buf = ByteBuffer.allocate(32);
            int n = ch.read(buf);
            assertEquals("fallback-data", new String(buf.array(), 0, n, StandardCharsets.UTF_8));
        }
    }

    /** Creates a simple read/write request. */
    private static WorkspaceRequest simpleRequest(WorkspaceRef ref, long quota) {
        Grant work = new Grant(new FileRef(ref, Area.WORKSPACE, List.of()), Set.of(Access.READ, Access.WRITE));
        return new WorkspaceRequest(ref, List.of(work), Duration.ofSeconds(600), quota, POLICY);
    }

    /** Creates a private 0700 directory. */
    private static Path createPrivateDir(Path dir) throws IOException {
        return Files.createDirectory(dir, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    }

    /** Builds a fixed UTC clock. */
    private static Clock fixedClock(long epochMillis) {
        return Clock.fixed(Instant.ofEpochMilli(epochMillis), ZoneOffset.UTC);
    }

    /** Asserts that {@code t} is a {@link WorkspaceException}. */
    private static WorkspaceException assertWorkspace(Throwable t) {
        assertTrue(t instanceof WorkspaceException, "Expected WorkspaceException, saw " + t);
        return (WorkspaceException) t;
    }

    /**
     * Minimal delegating Path/FileSystem/Provider wrapper whose {@code newDirectoryStream} returns a
     * plain {@link DirectoryStream} (NOT {@link java.nio.file.SecureDirectoryStream}) so fallback
     * fence enforcement can be tested directly on Linux.
     */
    private static final class NonSecureFsHelper {
        /** Prevents instantiation. */
        private NonSecureFsHelper() {}

        /**
         * Wraps {@code delegate} in a {@link Path} whose provider omits {@code SecureDirectoryStream}.
         *
         * @param delegate real filesystem path
         * @return wrapped path delegating all NIO operations except non-secure directory streams
         */
        private static Path wrap(Path delegate) {
            FileSystemProvider realProv = delegate.getFileSystem().provider();
            FileSystemProvider noSdsProv = new PlainDirProvider(realProv);
            FileSystem noSdsFs = new PlainDirFileSystem(delegate.getFileSystem(), noSdsProv);
            return new PlainDirPath(delegate, noSdsFs);
        }

        /** Provider delegating every method while unwrapping {@link PlainDirPath} and hiding SecureDirectoryStream. */
        private static final class PlainDirProvider extends FileSystemProvider {
            private final FileSystemProvider real;

            /** Wraps {@code real}. */
            private PlainDirProvider(FileSystemProvider real) {
                this.real = real;
            }

            /** Unwraps a {@link PlainDirPath} to its underlying path. */
            private static Path unwrap(Path p) {
                return p instanceof PlainDirPath pdp ? pdp.delegate : p;
            }

            /** Returns the underlying URI scheme. */
            @Override
            public String getScheme() {
                return real.getScheme();
            }

            /** Delegates newFileSystem. */
            @Override
            public FileSystem newFileSystem(java.net.URI uri, java.util.Map<String, ?> env) throws IOException {
                return real.newFileSystem(uri, env);
            }

            /** Delegates getFileSystem. */
            @Override
            public FileSystem getFileSystem(java.net.URI uri) {
                return real.getFileSystem(uri);
            }

            /** Delegates getPath. */
            @Override
            public Path getPath(java.net.URI uri) {
                return real.getPath(uri);
            }

            /** Delegates newByteChannel on unwrapped path. */
            @Override
            public SeekableByteChannel newByteChannel(
                    Path path,
                    Set<? extends java.nio.file.OpenOption> options,
                    java.nio.file.attribute.FileAttribute<?>... attrs) throws IOException {
                return real.newByteChannel(unwrap(path), options, attrs);
            }

            /** Returns a plain non-SecureDirectoryStream wrapping the real directory entries. */
            @Override
            public DirectoryStream<Path> newDirectoryStream(
                    Path dir,
                    DirectoryStream.Filter<? super Path> filter) throws IOException {
                DirectoryStream<Path> inner = real.newDirectoryStream(unwrap(dir), filter);
                FileSystem fs = dir.getFileSystem();
                return new DirectoryStream<>() {
                    /** Iterates wrapped child paths. */
                    @Override
                    public java.util.Iterator<Path> iterator() {
                        var it = inner.iterator();
                        return new java.util.Iterator<>() {
                            /** Delegates hasNext. */
                            @Override
                            public boolean hasNext() {
                                return it.hasNext();
                            }

                            /** Wraps each yielded entry in PlainDirPath. */
                            @Override
                            public Path next() {
                                return new PlainDirPath(it.next(), fs);
                            }
                        };
                    }

                    /** Delegates close. */
                    @Override
                    public void close() throws IOException {
                        inner.close();
                    }
                };
            }

            /** Delegates createDirectory. */
            @Override
            public void createDirectory(Path dir, java.nio.file.attribute.FileAttribute<?>... attrs) throws IOException {
                real.createDirectory(unwrap(dir), attrs);
            }

            /** Delegates delete. */
            @Override
            public void delete(Path path) throws IOException {
                real.delete(unwrap(path));
            }

            /** Delegates copy. */
            @Override
            public void copy(Path source, Path target, java.nio.file.CopyOption... options) throws IOException {
                real.copy(unwrap(source), unwrap(target), options);
            }

            /** Delegates move. */
            @Override
            public void move(Path source, Path target, java.nio.file.CopyOption... options) throws IOException {
                real.move(unwrap(source), unwrap(target), options);
            }

            /** Delegates isSameFile. */
            @Override
            public boolean isSameFile(Path path, Path path2) throws IOException {
                return real.isSameFile(unwrap(path), unwrap(path2));
            }

            /** Delegates isHidden. */
            @Override
            public boolean isHidden(Path path) throws IOException {
                return real.isHidden(unwrap(path));
            }

            /** Delegates getFileStore. */
            @Override
            public java.nio.file.FileStore getFileStore(Path path) throws IOException {
                return real.getFileStore(unwrap(path));
            }

            /** Delegates checkAccess. */
            @Override
            public void checkAccess(Path path, java.nio.file.AccessMode... modes) throws IOException {
                real.checkAccess(unwrap(path), modes);
            }

            /** Delegates getFileAttributeView. */
            @Override
            public <V extends java.nio.file.attribute.FileAttributeView> V getFileAttributeView(
                    Path path, Class<V> type, LinkOption... options) {
                return real.getFileAttributeView(unwrap(path), type, options);
            }

            /** Delegates readAttributes by class. */
            @Override
            public <A extends java.nio.file.attribute.BasicFileAttributes> A readAttributes(
                    Path path, Class<A> type, LinkOption... options) throws IOException {
                return real.readAttributes(unwrap(path), type, options);
            }

            /** Delegates readAttributes by string. */
            @Override
            public java.util.Map<String, Object> readAttributes(
                    Path path, String attributes, LinkOption... options) throws IOException {
                return real.readAttributes(unwrap(path), attributes, options);
            }

            /** Delegates setAttribute. */
            @Override
            public void setAttribute(Path path, String attribute, Object value, LinkOption... options) throws IOException {
                real.setAttribute(unwrap(path), attribute, value, options);
            }
        }

        /** Delegating FileSystem bound to {@link PlainDirProvider}. */
        private static final class PlainDirFileSystem extends FileSystem {
            private final FileSystem real;
            private final FileSystemProvider provider;

            /** Wraps {@code real} with {@code provider}. */
            private PlainDirFileSystem(FileSystem real, FileSystemProvider provider) {
                this.real = real;
                this.provider = provider;
            }

            /** Returns the plain provider. */
            @Override
            public FileSystemProvider provider() {
                return provider;
            }

            /** No-op close for wrapper. */
            @Override
            public void close() {}

            /** Delegates isOpen. */
            @Override
            public boolean isOpen() {
                return real.isOpen();
            }

            /** Delegates isReadOnly. */
            @Override
            public boolean isReadOnly() {
                return real.isReadOnly();
            }

            /** Delegates getSeparator. */
            @Override
            public String getSeparator() {
                return real.getSeparator();
            }

            /** Delegates getRootDirectories. */
            @Override
            public Iterable<Path> getRootDirectories() {
                return real.getRootDirectories();
            }

            /** Delegates getFileStores. */
            @Override
            public Iterable<java.nio.file.FileStore> getFileStores() {
                return real.getFileStores();
            }

            /** Delegates supportedFileAttributeViews. */
            @Override
            public Set<String> supportedFileAttributeViews() {
                return real.supportedFileAttributeViews();
            }

            /** Wraps resolved path. */
            @Override
            public Path getPath(String first, String... more) {
                return new PlainDirPath(real.getPath(first, more), this);
            }

            /** Delegates getPathMatcher. */
            @Override
            public java.nio.file.PathMatcher getPathMatcher(String syntaxAndPattern) {
                return real.getPathMatcher(syntaxAndPattern);
            }

            /** Delegates getUserPrincipalLookupService. */
            @Override
            public java.nio.file.attribute.UserPrincipalLookupService getUserPrincipalLookupService() {
                return real.getUserPrincipalLookupService();
            }

            /** Delegates newWatchService. */
            @Override
            public java.nio.file.WatchService newWatchService() throws IOException {
                return real.newWatchService();
            }
        }

        /** Delegating Path bound to {@link PlainDirFileSystem}. */
        private static final class PlainDirPath implements Path {
            private final Path delegate;
            private final FileSystem fs;

            /** Wraps {@code delegate} under {@code fs}. */
            private PlainDirPath(Path delegate, FileSystem fs) {
                this.delegate = delegate;
                this.fs = fs;
            }

            /** Wraps nullable Path result. */
            private Path wrap(Path p) {
                return p == null ? null : new PlainDirPath(p, fs);
            }

            /** Returns wrapper filesystem. */
            @Override
            public FileSystem getFileSystem() {
                return fs;
            }

            /** Delegates isAbsolute. */
            @Override
            public boolean isAbsolute() {
                return delegate.isAbsolute();
            }

            /** Delegates getRoot. */
            @Override
            public Path getRoot() {
                return wrap(delegate.getRoot());
            }

            /** Delegates getFileName. */
            @Override
            public Path getFileName() {
                return wrap(delegate.getFileName());
            }

            /** Delegates getParent. */
            @Override
            public Path getParent() {
                return wrap(delegate.getParent());
            }

            /** Delegates getNameCount. */
            @Override
            public int getNameCount() {
                return delegate.getNameCount();
            }

            /** Delegates getName. */
            @Override
            public Path getName(int index) {
                return wrap(delegate.getName(index));
            }

            /** Delegates subpath. */
            @Override
            public Path subpath(int beginIndex, int endIndex) {
                return wrap(delegate.subpath(beginIndex, endIndex));
            }

            /** Delegates startsWith. */
            @Override
            public boolean startsWith(Path other) {
                return delegate.startsWith(PlainDirProvider.unwrap(other));
            }

            /** Delegates endsWith. */
            @Override
            public boolean endsWith(Path other) {
                return delegate.endsWith(PlainDirProvider.unwrap(other));
            }

            /** Delegates normalize. */
            @Override
            public Path normalize() {
                return wrap(delegate.normalize());
            }

            /** Delegates resolve. */
            @Override
            public Path resolve(Path other) {
                return wrap(delegate.resolve(PlainDirProvider.unwrap(other)));
            }

            /** Delegates relativize. */
            @Override
            public Path relativize(Path other) {
                return wrap(delegate.relativize(PlainDirProvider.unwrap(other)));
            }

            /** Delegates toUri. */
            @Override
            public java.net.URI toUri() {
                return delegate.toUri();
            }

            /** Delegates toAbsolutePath. */
            @Override
            public Path toAbsolutePath() {
                return wrap(delegate.toAbsolutePath());
            }

            /** Delegates toRealPath. */
            @Override
            public Path toRealPath(LinkOption... options) throws IOException {
                return wrap(delegate.toRealPath(options));
            }

            /** Delegates register. */
            @Override
            public java.nio.file.WatchKey register(
                    java.nio.file.WatchService watcher,
                    java.nio.file.WatchEvent.Kind<?>[] events,
                    java.nio.file.WatchEvent.Modifier... modifiers) throws IOException {
                return delegate.register(watcher, events, modifiers);
            }

            /** Delegates compareTo. */
            @Override
            public int compareTo(Path other) {
                return delegate.compareTo(PlainDirProvider.unwrap(other));
            }

            /** Delegates toString. */
            @Override
            public String toString() {
                return delegate.toString();
            }

            /** Delegates equals. */
            @Override
            public boolean equals(Object other) {
                return other instanceof PlainDirPath p && delegate.equals(p.delegate);
            }

            /** Delegates hashCode. */
            @Override
            public int hashCode() {
                return delegate.hashCode();
            }
        }
    }
}
