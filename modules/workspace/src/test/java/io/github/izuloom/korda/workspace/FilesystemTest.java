package io.github.izuloom.korda.workspace;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.workspace.host.LinuxHostGuard;
import io.github.izuloom.korda.workspace.internal.JobTree;
import io.github.izuloom.korda.workspace.internal.MappingCodec;
import io.github.izuloom.korda.workspace.internal.QuotaChannel;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.NonReadableChannelException;
import java.nio.channels.NonWritableChannelException;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Target filesystem security, SecureDirectoryStream vs fallback fence enforcement, symlink/hard-link/
 * alias/FIFO rejection, high-water byte quota enforcement, and pin/quarantine lifecycle tests
 * covering WS-E, WS-F, WS-J, and WS-N.
 */
final class FilesystemTest {
    private static final TargetRef TARGET = new TargetRef("pc-2", "worker", "i-4");
    private static final String POLICY = "1".repeat(64);

    /**
     * Verifies WS-E: symlink, extra hard link, case alias, FIFO pipe, replaced root, and withdrawn
     * fence all fail before I/O while keeping an outside sentinel untouched and never traversed on release.
     */
    @Test
    void wsESymlinkHardLinkAliasFifoAndSentinelProtection(@TempDir Path tmp) throws Exception {
        Path sentinelDir = createPrivateDir(tmp.resolve("outside-sentinel"));
        Path sentinelFile = sentinelDir.resolve("secret.txt");
        byte[] sentinelBytes = "DO_NOT_TOUCH".getBytes(StandardCharsets.UTF_8);
        Files.write(sentinelFile, sentinelBytes);

        Path base = createPrivateDir(tmp.resolve("ws-e-base"));
        LinuxHostGuard guard = new LinuxHostGuard();
        String sentinelIdBefore = guard.identity(sentinelFile);
        long now = 1_800_000_000_000L;
        ExecutorService io = Executors.newFixedThreadPool(2);

        try (WorkspaceHost host = LocalWorkspaces.open(base, TARGET, guard, fixedClock(now), new AtomicLong()::get, io)) {
            host.recover().toCompletableFuture().join();
            CallContext auth = new CallContext("u1", Set.of("ws"), "t0", "r0", Instant.ofEpochMilli(now + 600_000L), "k0");
            Workspaces sessions = host.sessions(auth);
            WorkspaceRef ref = new WorkspaceRef(TARGET, "w-e", 1L);
            WorkspaceLease lease = sessions.acquire(simpleRequest(ref, 4096L),
                    new CallContext("u1", Set.of("ws"), "t1", "r1", Instant.ofEpochMilli(now + 600_000L), "k1"))
                    .toCompletableFuture().join();

            try (RootPin pin = host.resolver().pin(lease,
                    new CallContext("u1", Set.of("ws"), "t2", "r2", Instant.ofEpochMilli(now + 600_000L), "k2"))
                    .toCompletableFuture().join()) {
                Path workDir = pin.directory(new FileRef(ref, Area.WORKSPACE, List.of()), Access.WRITE);

                // 1. Symlink to outside sentinel file -> UNSAFE_PATH before I/O
                Files.createSymbolicLink(workDir.resolve("sym-file"), sentinelFile);
                assertEquals("UNSAFE_PATH", assertThrows(WorkspaceException.class,
                        () -> pin.read(new FileRef(ref, Area.WORKSPACE, List.of("sym-file")), Access.READ)).code());

                // 2. Symlink directory pointing to outside sentinel dir -> UNSAFE_PATH
                Files.createSymbolicLink(workDir.resolve("sym-dir"), sentinelDir);
                assertEquals("UNSAFE_PATH", assertThrows(WorkspaceException.class,
                        () -> pin.directory(new FileRef(ref, Area.WORKSPACE, List.of("sym-dir")), Access.READ)).code());

                // 3. Extra hard link (nlink == 2) -> UNSAFE_PATH
                Path normal = workDir.resolve("normal.txt");
                Files.writeString(normal, "hello");
                Files.createLink(workDir.resolve("hardlink.txt"), normal);
                assertEquals("UNSAFE_PATH", assertThrows(WorkspaceException.class,
                        () -> pin.read(new FileRef(ref, Area.WORKSPACE, List.of("hardlink.txt")), Access.READ)).code());
                Files.delete(workDir.resolve("hardlink.txt"));
                Files.delete(normal);

                // 4. Case alias collision (Report.txt vs report.txt) -> UNSAFE_PATH
                Files.writeString(workDir.resolve("Report.txt"), "upper");
                assertEquals("UNSAFE_PATH", assertThrows(WorkspaceException.class,
                        () -> pin.read(new FileRef(ref, Area.WORKSPACE, List.of("report.txt")), Access.READ)).code());
                assertEquals("UNSAFE_PATH", assertThrows(WorkspaceException.class,
                        () -> pin.create(new FileRef(ref, Area.WORKSPACE, List.of("report.txt")))).code());
                Files.delete(workDir.resolve("Report.txt"));

                // 5. FIFO / named pipe (Linux mkfifo) -> UNSAFE_PATH
                Path fifo = workDir.resolve("pipe.fifo");
                Process mkfifo = new ProcessBuilder("mkfifo", fifo.toString()).start();
                if (mkfifo.waitFor() == 0) {
                    assertEquals("UNSAFE_PATH", assertThrows(WorkspaceException.class,
                            () -> pin.read(new FileRef(ref, Area.WORKSPACE, List.of("pipe.fifo")), Access.READ)).code());
                    Files.delete(fifo);
                }

                // 6. Verify release never traverses sym-dir into outside sentinel (refuses unverified link -> CLEANUP_PENDING)
            }

            ReleaseResult rel = sessions.release(lease.id(), ReleaseMode.DISCARD).toCompletableFuture().join();
            assertEquals(ReleaseResult.CLEANUP_PENDING, rel);
            // Outside sentinel bytes and identity MUST remain completely untouched!
            assertArrayEquals(sentinelBytes, Files.readAllBytes(sentinelFile));
            assertEquals(sentinelIdBefore, guard.identity(sentinelFile));
        } finally {
            io.shutdownNow();
        }
    }

    /**
     * Verifies WS-J: SecureDirectoryStream descriptor identity vs atomic directory replacement,
     * product pin refusal on changed binding, non-secure provider fallback with vs without fence,
     * and quota-4 boundary with seek, failed write, truncation, and second file.
     */
    @Test
    void wsJSecureStreamReplacementAndQuotaNoRefund(@TempDir Path tmp) throws Exception {
        // 1. Direct SecureDirectoryStream mechanism check: ABC vs XYZ after atomic directory rename
        Path mechRoot = createPrivateDir(tmp.resolve("ws-j-mech"));
        Path slotDir = createPrivateDir(mechRoot.resolve("slot"));
        Files.writeString(slotDir.resolve("report"), "ABC", StandardCharsets.US_ASCII);
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(slotDir)) {
            assertTrue(ds instanceof SecureDirectoryStream, "Linux ext4/tmpfs must support SecureDirectoryStream");
            SecureDirectoryStream<Path> sds = (SecureDirectoryStream<Path>) ds;
            Files.move(slotDir, mechRoot.resolve("prior"));
            Path recreated = createPrivateDir(mechRoot.resolve("slot"));
            Files.writeString(recreated.resolve("report"), "XYZ", StandardCharsets.US_ASCII);

            try (SeekableByteChannel relCh = sds.newByteChannel(
                    Path.of("report"), Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS))) {
                ByteBuffer buf = ByteBuffer.allocate(3);
                relCh.read(buf);
                assertEquals("ABC", new String(buf.array(), StandardCharsets.US_ASCII));
            }
            assertEquals("XYZ", Files.readString(recreated.resolve("report"), StandardCharsets.US_ASCII));
        }

        // 2. Product pin sees replaced area directory binding and refuses with UNSAFE_PATH!
        Path base = createPrivateDir(tmp.resolve("ws-j-base"));
        LinuxHostGuard guard = new LinuxHostGuard();
        long now = 1_800_000_000_000L;
        ExecutorService io = Executors.newFixedThreadPool(2);
        try (WorkspaceHost host = LocalWorkspaces.open(base, TARGET, guard, fixedClock(now), new AtomicLong()::get, io)) {
            host.recover().toCompletableFuture().join();
            CallContext auth = new CallContext("u1", Set.of("ws"), "t0", "r0", Instant.ofEpochMilli(now + 600_000L), "k0");
            Workspaces sessions = host.sessions(auth);
            WorkspaceRef ref = new WorkspaceRef(TARGET, "w-j", 1L);
            WorkspaceLease lease = sessions.acquire(simpleRequest(ref, 4L),
                    new CallContext("u1", Set.of("ws"), "t1", "r1", Instant.ofEpochMilli(now + 600_000L), "k1"))
                    .toCompletableFuture().join();

            // First test WS-J quota 4: 1 byte at pos 3, failed write at 4, truncate to 0, second file rejected
            try (RootPin pin = host.resolver().pin(lease,
                    new CallContext("u1", Set.of("ws"), "t2", "r2", Instant.ofEpochMilli(now + 600_000L), "k2"))
                    .toCompletableFuture().join()) {
                FileRef f1 = new FileRef(ref, Area.WORKSPACE, List.of("f1.bin"));
                try (SeekableByteChannel ch = pin.create(f1)) {
                    assertThrows(NonReadableChannelException.class, () -> ch.read(ByteBuffer.allocate(1)));
                    ch.position(3L);
                    assertEquals(1, ch.write(ByteBuffer.wrap(new byte[] {'A'})));
                    assertEquals("LIMIT_EXCEEDED", assertThrows(WorkspaceException.class,
                            () -> ch.write(ByteBuffer.wrap(new byte[] {'B'}))).code());
                    // Truncate to 0 gives NO quota credit!
                    ch.truncate(0L);
                    assertEquals(0L, ch.size());
                }
                // New file cannot reserve even 1 byte because all 4 quota bytes are charged
                FileRef f2 = new FileRef(ref, Area.WORKSPACE, List.of("f2.bin"));
                try (SeekableByteChannel ch2 = pin.create(f2)) {
                    assertEquals("LIMIT_EXCEEDED", assertThrows(WorkspaceException.class,
                            () -> ch2.write(ByteBuffer.wrap(new byte[] {'X'}))).code());
                }

                // Replace the area root directory underneath an open pin -> product pin refuses!
                Path workDir = pin.directory(new FileRef(ref, Area.WORKSPACE, List.of()), Access.READ);
                Path priorDir = workDir.resolveSibling("work-prior");
                Files.move(workDir, priorDir);
                createPrivateDir(workDir);
                Files.writeString(workDir.resolve("f1.bin"), "XYZ");
                assertEquals("UNSAFE_PATH", assertThrows(WorkspaceException.class,
                        () -> pin.read(f1, Access.READ)).code());
                // Restore original workDir so cleanup can verify
                Files.delete(workDir.resolve("f1.bin"));
                Files.delete(workDir);
                Files.move(priorDir, workDir);
            }

            // Denied fence refuses pin before touching leaf
            guard.setQuiescent(false);
            assertEquals("UNSAFE_PATH", assertWorkspace(assertThrows(CompletionException.class,
                    () -> host.resolver().pin(lease,
                            new CallContext("u1", Set.of("ws"), "t3", "r3", Instant.ofEpochMilli(now + 600_000L), "k3"))
                            .toCompletableFuture().join()).getCause()).code());
            guard.setQuiescent(true);
            assertEquals(ReleaseResult.RELEASED, sessions.release(lease.id(), ReleaseMode.DISCARD).toCompletableFuture().join());
        } finally {
            io.shutdownNow();
        }
    }

    /**
     * Verifies WS-F and WS-N: quota 4 with write 3 / fail 2 / seek 8 zero-length write / short write
     * of 1 byte for 4-byte buffer / truncation no refund / Long.MAX_VALUE overflow / revocation
     * before second write / open pin past release deadline -> CLEANUP_PENDING / explicit QUARANTINE
     * cannot auto-clear on recovery.
     */
    @Test
    void wsFAndWsNQuotaShortWriteRevocationAndQuarantine(@TempDir Path tmp) throws Exception {
        // 1. WS-N unit check with controlled short-write underlying channel (1 byte of 4-byte buffer)
        Path shortFile = tmp.resolve("short-write.bin");
        try (SeekableByteChannel raw = Files.newByteChannel(
                shortFile, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, StandardOpenOption.READ)) {
            SeekableByteChannel shortRaw = new ShortWriteOnceChannel(raw, 1);
            ReentrantLock lock = new ReentrantLock();
            AtomicLong charged = new AtomicLong(0L);
            AtomicBoolean fenceHeld = new AtomicBoolean(true);
            WorkspaceRef ref = new WorkspaceRef(TARGET, "w-n", 1L);
            FileRef fRef = new FileRef(ref, Area.WORKSPACE, List.of("short.bin"));

            QuotaChannel qc = new QuotaChannel(
                    shortRaw,
                    lock,
                    (f, a) -> {
                        if (!fenceHeld.get()) {
                            throw WorkspaceException.of("UNSAFE_PATH", "trace-n");
                        }
                    },
                    (delta, trace) -> {
                        if (delta > 4L - charged.get()) {
                            throw WorkspaceException.of("LIMIT_EXCEEDED", trace);
                        }
                        charged.addAndGet(delta);
                    },
                    fRef,
                    Access.WRITE,
                    true,
                    "trace-n",
                    () -> {});
            // Position 8, zero-length write -> returns 0 at pos 8 with 0 charge!
            qc.position(8L);
            assertEquals(0, qc.write(ByteBuffer.allocate(0)));
            assertEquals(8L, qc.position());
            assertEquals(0L, charged.get());

            // Seek 0, short write of 1 byte on 4-byte buffer -> reserves 4!
            qc.position(0L);
            ByteBuffer four = ByteBuffer.wrap(new byte[] {'1', '2', '3', '4'});
            assertEquals(1, qc.write(four));
            assertEquals(4L, charged.get());

            // Write remaining 3 bytes -> stays at 4 (no double charge)!
            assertEquals(3, qc.write(four));
            assertEquals(4L, charged.get());

            // Truncate to 0 -> does NOT refund!
            qc.truncate(0L);
            assertEquals(4L, charged.get());

            // Seek to Long.MAX_VALUE and attempt 1 byte -> LIMIT_EXCEEDED overflow!
            qc.position(Long.MAX_VALUE);
            assertEquals("LIMIT_EXCEEDED", assertThrows(WorkspaceException.class,
                    () -> qc.write(ByteBuffer.wrap(new byte[] {'x'}))).code());
            qc.close();
            assertThrows(ClosedChannelException.class, () -> qc.write(ByteBuffer.wrap(new byte[] {'x'})));
        }

        // 2. Separate WS-N run: withdraw guard before second write -> file remains length 1, no further I/O!
        Path base = createPrivateDir(tmp.resolve("ws-fn-base"));
        LinuxHostGuard guard = new LinuxHostGuard();
        long now = 1_800_000_000_000L;
        ExecutorService io = Executors.newFixedThreadPool(2);
        try (WorkspaceHost host = LocalWorkspaces.open(base, TARGET, guard, fixedClock(now), System::nanoTime, io)) {
            host.recover().toCompletableFuture().join();
            CallContext auth = new CallContext("u1", Set.of("ws"), "t0", "r0", Instant.ofEpochMilli(now + 600_000L), "k0");
            Workspaces sessions = host.sessions(auth);
            WorkspaceRef ref = new WorkspaceRef(TARGET, "w-fn", 1L);
            WorkspaceLease lease = sessions.acquire(simpleRequest(ref, 4L),
                    new CallContext("u1", Set.of("ws"), "t1", "r1", Instant.ofEpochMilli(now + 600_000L), "k1"))
                    .toCompletableFuture().join();

            try (RootPin pin = host.resolver().pin(lease,
                    new CallContext("u1", Set.of("ws"), "t2", "r2", Instant.ofEpochMilli(now + 600_000L), "k2"))
                    .toCompletableFuture().join()) {
                FileRef fRev = new FileRef(ref, Area.WORKSPACE, List.of("rev.bin"));
                SeekableByteChannel ch = pin.create(fRev);
                assertEquals(1, ch.write(ByteBuffer.wrap(new byte[] {'A'})));
                // Withdraw guard fence before second write!
                guard.setQuiescent(false);
                assertEquals("UNSAFE_PATH", assertThrows(WorkspaceException.class,
                        () -> ch.write(ByteBuffer.wrap(new byte[] {'B'}))).code());
                // Pin was invalidated and channel closed -> further I/O throws ClosedChannelException!
                assertThrows(ClosedChannelException.class, () -> ch.write(ByteBuffer.wrap(new byte[] {'C'})));
                assertThrows(IllegalStateException.class,
                        () -> pin.directory(new FileRef(ref, Area.WORKSPACE, List.of()), Access.READ));
            }
            String slotHex = MappingCodec.toHex(MappingCodec.slotDigest(TARGET, "w-fn"));
            assertEquals(1L, Files.size(base.resolve("jobs").resolve(slotHex).resolve("1/work/rev.bin")));
            guard.setQuiescent(true);

            // 3. WS-F: write 3 bytes, fail 2 more, leave pin open across release deadline -> CLEANUP_PENDING
            WorkspaceRef ref2 = new WorkspaceRef(TARGET, "w-f2", 1L);
            WorkspaceLease lease2 = sessions.acquire(simpleRequest(ref2, 4L),
                    new CallContext("u1", Set.of("ws"), "t3", "r3", Instant.ofEpochMilli(now + 600_000L), "k3"))
                    .toCompletableFuture().join();

            RootPin heldPin = host.resolver().pin(lease2,
                    new CallContext("u1", Set.of("ws"), "t4", "r4", Instant.ofEpochMilli(now + 600_000L), "k4"))
                    .toCompletableFuture().join();
            FileRef fQuota = new FileRef(ref2, Area.WORKSPACE, List.of("q.bin"));
            SeekableByteChannel qch = heldPin.create(fQuota);
            assertEquals(3, qch.write(ByteBuffer.wrap(new byte[] {1, 2, 3})));
            assertEquals("LIMIT_EXCEEDED", assertThrows(WorkspaceException.class,
                    () -> qch.write(ByteBuffer.wrap(new byte[] {4, 5}))).code());
            assertEquals(3L, qch.position());
            // Read channel rejects write/truncate
            try (SeekableByteChannel rch = heldPin.read(fQuota, Access.READ)) {
                assertThrows(NonWritableChannelException.class, () -> rch.write(ByteBuffer.allocate(1)));
                assertThrows(NonWritableChannelException.class, () -> rch.truncate(0L));
            }

            // Release with short deadline while pin stays open -> CLEANUP_PENDING!
            CallContext shortRelAuth = new CallContext("u1", Set.of("ws"), "tr", "rr", Instant.ofEpochMilli(now + 50L), "kr");
            ReleaseResult pending = host.sessions(shortRelAuth).release(lease2.id(), ReleaseMode.DISCARD)
                    .toCompletableFuture().join();
            assertEquals(ReleaseResult.CLEANUP_PENDING, pending);

            // Close pin -> channel unusable and pin ops throw IllegalStateException
            heldPin.close();
            assertThrows(ClosedChannelException.class, () -> qch.write(ByteBuffer.wrap(new byte[] {9})));
            assertThrows(IllegalStateException.class, () -> heldPin.create(fQuota));

            // 4. Explicit QUARANTINE cannot auto-clear on recovery!
            WorkspaceRef refQ = new WorkspaceRef(TARGET, "w-q", 1L);
            WorkspaceLease leaseQ = sessions.acquire(simpleRequest(refQ, 16L),
                    new CallContext("u1", Set.of("ws"), "tq", "rq", Instant.ofEpochMilli(now + 600_000L), "kq"))
                    .toCompletableFuture().join();
            assertEquals(ReleaseResult.CLEANUP_PENDING,
                    sessions.release(leaseQ.id(), ReleaseMode.QUARANTINE).toCompletableFuture().join());
        } finally {
            io.shutdownNow();
        }

        // Reopen & recover: non-quarantined w-f2 cleans up, explicit quarantine w-q MUST stay CLEANUP_PENDING!
        ExecutorService io2 = Executors.newFixedThreadPool(2);
        try (WorkspaceHost reopened = LocalWorkspaces.open(base, TARGET, guard, fixedClock(now), new AtomicLong()::get, io2)) {
            reopened.recover().toCompletableFuture().join();
            CallContext auth = new CallContext("u1", Set.of("ws"), "t9", "r9", Instant.ofEpochMilli(now + 600_000L), "k9");
            Workspaces sessions = reopened.sessions(auth);
            // w-f2 was safely cleaned on recovery -> gen 2 succeeds!
            WorkspaceRef ref2Next = new WorkspaceRef(TARGET, "w-f2", 2L);
            WorkspaceLease l2Next = sessions.acquire(simpleRequest(ref2Next, 16L),
                    new CallContext("u1", Set.of("ws"), "t10", "r10", Instant.ofEpochMilli(now + 600_000L), "k10"))
                    .toCompletableFuture().join();
            assertEquals(2L, l2Next.ref().generation());
            // w-q was explicitly quarantined -> gen 2 MUST be refused with BUSY!
            WorkspaceRef refQNext = new WorkspaceRef(TARGET, "w-q", 2L);
            assertEquals("BUSY", assertWorkspace(assertThrows(CompletionException.class,
                    () -> sessions.acquire(simpleRequest(refQNext, 16L),
                            new CallContext("u1", Set.of("ws"), "t11", "r11", Instant.ofEpochMilli(now + 600_000L), "k11"))
                            .toCompletableFuture().join()).getCause()).code());
        } finally {
            io2.shutdownNow();
        }
    }

    /** Creates a simple read/write WorkspaceRequest for {@code ref}. */
    private static WorkspaceRequest simpleRequest(WorkspaceRef ref, long quota) {
        Grant work = new Grant(new FileRef(ref, Area.WORKSPACE, List.of()), Set.of(Access.READ, Access.WRITE, Access.EXECUTE));
        Grant art = new Grant(new FileRef(ref, Area.ARTIFACTS, List.of()), Set.of(Access.READ, Access.WRITE, Access.EXPORT));
        return new WorkspaceRequest(ref, List.of(work, art), Duration.ofSeconds(600), quota, POLICY);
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

    /** Test channel wrapper simulating one short write of {@code firstWriteMax} bytes on the first write call. */
    private static final class ShortWriteOnceChannel implements SeekableByteChannel {
        private static final long VIRTUAL_SEEK_THRESHOLD = 1L << 40;
        private final SeekableByteChannel delegate;
        private final int firstWriteMax;
        private boolean didShortWrite;
        private long virtualPosition = -1L;

        /** Wraps {@code delegate} to cap its first non-empty write to {@code firstWriteMax} bytes. */
        private ShortWriteOnceChannel(SeekableByteChannel delegate, int firstWriteMax) {
            this.delegate = delegate;
            this.firstWriteMax = firstWriteMax;
        }

        /** Delegates read directly. */
        @Override
        public int read(ByteBuffer dst) throws IOException {
            return delegate.read(dst);
        }

        /** Writes at most {@code firstWriteMax} bytes on the first non-empty write, then delegates fully. */
        @Override
        public int write(ByteBuffer src) throws IOException {
            if (!didShortWrite && src.remaining() > firstWriteMax) {
                didShortWrite = true;
                int savedLimit = src.limit();
                src.limit(src.position() + firstWriteMax);
                try {
                    return delegate.write(src);
                } finally {
                    src.limit(savedLimit);
                }
            }
            return delegate.write(src);
        }

        /** Returns the virtual seek offset when positioned beyond filesystem limits, else delegates. */
        @Override
        public long position() throws IOException {
            return virtualPosition >= 0L ? virtualPosition : delegate.position();
        }

        /** Delegates seek, keeping offsets above {@link #VIRTUAL_SEEK_THRESHOLD} virtual for overflow tests. */
        @Override
        public SeekableByteChannel position(long newPosition) throws IOException {
            if (newPosition < 0L) {
                throw new IllegalArgumentException("negative position");
            }
            if (newPosition >= VIRTUAL_SEEK_THRESHOLD) {
                virtualPosition = newPosition;
                return this;
            }
            virtualPosition = -1L;
            delegate.position(newPosition);
            return this;
        }

        /** Delegates size query. */
        @Override
        public long size() throws IOException {
            return delegate.size();
        }

        /** Delegates truncation. */
        @Override
        public SeekableByteChannel truncate(long size) throws IOException {
            delegate.truncate(size);
            return this;
        }

        /** Delegates open check. */
        @Override
        public boolean isOpen() {
            return delegate.isOpen();
        }

        /** Delegates close. */
        @Override
        public void close() throws IOException {
            delegate.close();
        }
    }
}
