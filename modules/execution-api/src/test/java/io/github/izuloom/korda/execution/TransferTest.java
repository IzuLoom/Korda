package io.github.izuloom.korda.execution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.execution.internal.Errors;
import io.github.izuloom.korda.execution.internal.ExecutionCodec;
import io.github.izuloom.korda.execution.internal.Validation;
import io.github.izuloom.korda.execution.journal.TestClock;
import io.github.izuloom.korda.execution.journal.TestFixtures;
import io.github.izuloom.korda.workspace.Area;
import io.github.izuloom.korda.workspace.BlobRef;
import io.github.izuloom.korda.workspace.FileRef;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Multipart transfer tests verifying exact 4,194,307-byte and empty SHA-256 vectors, out-of-order
 * parts (1 then 0), restart persistence, idempotency, altered-digest rejection, commit/abort races,
 * 3-CAS-conflict BUSY, and 4 MiB / 1 TiB boundary math (XA-J, XA-O).
 */
class TransferTest {
    private static final Instant T0 = Instant.ofEpochMilli(1_700_000_000_000L);
    private static final String PART0_SHA =
            "bb9f8df61474d25e71fa00722318cd387396ca1736605e1248821cc0de3d3af8";
    private static final String PART1_SHA =
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";
    private static final String COMPLETE_SHA =
            "1024449d6498fd36bbdc0f93689f0d684c1ed8136d12f228072f4f19cf3fb3c3";
    private static final String EMPTY_SHA =
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";

    /** Verifies XA-J & XA-O 4,194,307-byte multipart transfer, restart, resend, altered digest, double commit, and abort-after-commit. */
    @Test
    void multipart4MPlus3RestartIdempotencyAndAbortAfterCommitMatchXaJ(@TempDir Path dir) throws Exception {
        TestClock clock = new TestClock(T0);
        ExecutorService io = Executors.newCachedThreadPool();
        try {
            FileTransferStore store = new FileTransferStore(dir);
            TransferService svc = TransferService.open(store, clock, io);
            CallContext ctx = TestFixtures.fullContext("alice", T0, "k-tx-1");
            FileRef dest = new FileRef(TestFixtures.WORKSPACE, Area.WORKSPACE, List.of("upload.bin"));
            BlobRef expected = new BlobRef("sha256", COMPLETE_SHA, 4_194_307L);
            TransferSpec spec = new TransferSpec(TestFixtures.WORKSPACE, Direction.UPLOAD, dest, expected, T0.plusSeconds(600));

            TransferState s0 = svc.begin(spec, ctx).toCompletableFuture().join();
            assertEquals(Validation.TRANSFER_PART_SIZE, s0.partSize());
            assertTrue(s0.present().isEmpty());

            // Stage part 1 ("abc", 3 bytes) FIRST, then resend identical part 1, reject altered digest!
            byte[] part1 = "abc".getBytes(StandardCharsets.US_ASCII);
            TransferState s1 = svc.putPart(s0.id(), 1, part1, PART1_SHA, ctx).toCompletableFuture().join();
            assertEquals(Set.of(1), s1.present());

            // Simulate restart: new TransferService over same durable FileTransferStore.
            TransferService restarted = TransferService.open(store, clock, io);
            TransferState queried = restarted.status(s0.id(), ctx).toCompletableFuture().join();
            assertEquals(Set.of(1), queried.present());

            // Resend identical part 1 -> idempotent!
            assertEquals(Set.of(1), restarted.putPart(s0.id(), 1, part1, PART1_SHA, ctx).toCompletableFuture().join().present());
            // Altered digest -> INTEGRITY_FAILURE!
            assertExecCode(() -> restarted.putPart(s0.id(), 1, part1, PART0_SHA, ctx).toCompletableFuture().join(), "INTEGRITY_FAILURE");
            // Altered bytes with matching digest for already-staged index -> IDEMPOTENCY_CONFLICT!
            byte[] diffPart1 = "abd".getBytes(StandardCharsets.US_ASCII);
            String diffSha = ExecutionCodec.sha256Hex(diffPart1);
            assertExecCode(() -> restarted.putPart(s0.id(), 1, diffPart1, diffSha, ctx).toCompletableFuture().join(), "IDEMPOTENCY_CONFLICT");

            // Short non-final part 0 rejected!
            byte[] shortPart0 = new byte[100];
            String shortSha = ExecutionCodec.sha256Hex(shortPart0);
            assertExecCode(() -> restarted.putPart(s0.id(), 0, shortPart0, shortSha, ctx).toCompletableFuture().join(), "INTEGRITY_FAILURE");

            // Stage valid 4 MiB part 0, then commit TWICE -> one object and byte equality!
            byte[] part0 = new byte[4_194_304];
            restarted.putPart(s0.id(), 0, part0, PART0_SHA, ctx).toCompletableFuture().join();
            BlobRef c1 = restarted.commit(s0.id(), ctx).toCompletableFuture().join();
            BlobRef c2 = restarted.commit(s0.id(), ctx).toCompletableFuture().join();
            assertEquals(expected, c1);
            assertEquals(expected, c2);
            assertEquals(1, store.publishCount.get());

            // Abort after commit preserves the committed object!
            restarted.abort(s0.id(), ctx).toCompletableFuture().join();
            assertTrue(restarted.status(s0.id(), ctx).toCompletableFuture().join().committed());

            // Empty blob needs zero parts and matches exact EMPTY_SHA!
            CallContext ctxEmpty = TestFixtures.fullContext("alice", T0, "k-tx-empty");
            BlobRef emptyRef = new BlobRef("sha256", EMPTY_SHA, 0L);
            TransferSpec emptySpec = new TransferSpec(TestFixtures.WORKSPACE, Direction.UPLOAD, dest, emptyRef, T0.plusSeconds(600));
            TransferState se = restarted.begin(emptySpec, ctxEmpty).toCompletableFuture().join();
            assertTrue(se.present().isEmpty());
            assertEquals(emptyRef, restarted.commit(se.id(), ctxEmpty).toCompletableFuture().join());
        } finally {
            io.shutdownNow();
        }
    }

    /** Verifies XA-O wrong total digest, expiry, authority revocation before publish, 3 CAS conflicts -> BUSY, and 1 TiB boundaries. */
    @Test
    void negativeIntegrityExpiryRevocationCasBusyAndBoundariesMatchXaO(@TempDir Path dir) throws Exception {
        // Boundary math: 4 MiB, 4 MiB+1, 1 TiB, 1 TiB+1.
        assertEquals(0, Validation.transferPartCount(0L));
        assertEquals(1, Validation.transferPartCount(4_194_304L));
        assertEquals(4_194_304, Validation.expectedTransferPartLength(4_194_304L, 0));
        assertEquals(2, Validation.transferPartCount(4_194_305L));
        assertEquals(1, Validation.expectedTransferPartLength(4_194_305L, 1));
        assertEquals(262_144, Validation.transferPartCount(1_099_511_627_776L));
        assertEquals(4_194_304, Validation.expectedTransferPartLength(1_099_511_627_776L, 262_143));
        assertThrows(IllegalArgumentException.class, () -> Validation.transferPartCount(1_099_511_627_777L));

        TestClock clock = new TestClock(T0);
        ExecutorService io = Executors.newCachedThreadPool();
        try {
            FileTransferStore store = new FileTransferStore(dir);
            TransferService svc = TransferService.open(store, clock, io);
            CallContext ctx = TestFixtures.fullContext("alice", T0, "k-neg-1");
            FileRef dest = new FileRef(TestFixtures.WORKSPACE, Area.WORKSPACE, List.of("neg.bin"));

            // 1. Wrong total digest leaves no visible object!
            BlobRef wrongTotal = new BlobRef("sha256", "0".repeat(64), 3L);
            TransferState sWrong = svc.begin(new TransferSpec(TestFixtures.WORKSPACE, Direction.UPLOAD, dest, wrongTotal, T0.plusSeconds(60)), ctx)
                    .toCompletableFuture().join();
            svc.putPart(sWrong.id(), 0, "abc".getBytes(StandardCharsets.US_ASCII), PART1_SHA, ctx).toCompletableFuture().join();
            assertExecCode(() -> svc.commit(sWrong.id(), ctx).toCompletableFuture().join(), "INTEGRITY_FAILURE");
            assertFalse(svc.status(sWrong.id(), ctx).toCompletableFuture().join().committed());

            // 2. Authority change before publish -> ACCESS_DENIED and no visibility!
            CallContext ctxRev = TestFixtures.fullContext("alice", T0, "k-neg-2");
            TransferState sRev = svc.begin(new TransferSpec(TestFixtures.WORKSPACE, Direction.UPLOAD, dest, new BlobRef("sha256", PART1_SHA, 3L), T0.plusSeconds(60)), ctxRev)
                    .toCompletableFuture().join();
            svc.putPart(sRev.id(), 0, "abc".getBytes(StandardCharsets.US_ASCII), PART1_SHA, ctxRev).toCompletableFuture().join();
            store.denyPublish = true;
            assertExecCode(() -> svc.commit(sRev.id(), ctxRev).toCompletableFuture().join(), "ACCESS_DENIED");
            assertFalse(svc.status(sRev.id(), ctxRev).toCompletableFuture().join().committed());
            store.denyPublish = false;

            // 3. Force 3 CAS conflicts -> BUSY!
            store.failCasRemaining.set(3);
            assertExecCode(() -> svc.commit(sRev.id(), ctxRev).toCompletableFuture().join(), "BUSY");

            // 4. Race abort with two commits at one revision -> either committed once OR aborted with zero visible bytes!
            CallContext ctxRace = TestFixtures.fullContext("alice", T0, "k-race");
            TransferState sRace = svc.begin(new TransferSpec(TestFixtures.WORKSPACE, Direction.UPLOAD, dest, new BlobRef("sha256", PART1_SHA, 3L), T0.plusSeconds(60)), ctxRace)
                    .toCompletableFuture().join();
            svc.putPart(sRace.id(), 0, "abc".getBytes(StandardCharsets.US_ASCII), PART1_SHA, ctxRace).toCompletableFuture().join();
            CompletableFuture<BlobRef> fC1 = svc.commit(sRace.id(), ctxRace).toCompletableFuture();
            CompletableFuture<BlobRef> fC2 = svc.commit(sRace.id(), ctxRace).toCompletableFuture();
            CompletableFuture<Void> fAb = svc.abort(sRace.id(), ctxRace).toCompletableFuture();
            CompletableFuture.allOf(fC1.handle((v, e) -> null), fC2.handle((v, e) -> null), fAb.handle((v, e) -> null)).join();
            TransferRow finalRow = store.load(sRace.id(), ctxRace);
            assertTrue(finalRow.state().committed() ^ finalRow.aborted(),
                    "Race must settle strictly as committed OR aborted, never both");

            // 5. Expiry rejects commit with TRANSFER_EXPIRED and sweep removes staging.
            clock.advance(Duration.ofSeconds(120));
            assertExecCode(() -> svc.commit(sWrong.id(), TestFixtures.fullContext("alice", clock.instant(), "k-exp")).toCompletableFuture().join(),
                    "TRANSFER_EXPIRED");
            assertTrue(store.sweep(clock.instant(), 256) >= 1);
        } finally {
            io.shutdownNow();
        }
    }

    /** Asserts that {@code call} throws {@link ExecutionException} with {@code code}. */
    private static void assertExecCode(Runnable call, String code) {
        Throwable ex = assertThrows(Throwable.class, call::run);
        Throwable root = ex instanceof CompletionException && ex.getCause() != null ? ex.getCause() : ex;
        assertTrue(root instanceof ExecutionException, "Expected ExecutionException, got " + root);
        assertEquals(code, ((ExecutionException) root).problem().code());
    }

    /** File-backed test {@link TransferStore} supporting CAS conflict injection and restart persistence. */
    private static final class FileTransferStore implements TransferStore {
        private final Path root;
        private final Map<String, TransferRow> rows = new ConcurrentHashMap<>();
        private final AtomicInteger seq = new AtomicInteger();
        final AtomicInteger publishCount = new AtomicInteger();
        final AtomicInteger failCasRemaining = new AtomicInteger();
        volatile boolean denyPublish;

        /** Creates a file-backed transfer store under {@code root}. */
        private FileTransferStore(Path root) {
            this.root = root;
        }

        /** Reserves a fresh transfer row at revision 1. */
        @Override
        public synchronized TransferRow reserve(TransferSpec spec, CallContext ctx) {
            String id = "tx-" + seq.incrementAndGet();
            TransferRow row = new TransferRow(
                    spec, new TransferState(id, Validation.TRANSFER_PART_SIZE, Set.of(), false, spec.expiresAt()), 1L, false);
            rows.put(id, row);
            return row;
        }

        /** Loads the current transfer row for {@code id}. */
        @Override
        public synchronized TransferRow load(String id, CallContext ctx) {
            return rows.get(id);
        }

        /** Stages one part to a private file under revision CAS. */
        @Override
        public synchronized boolean stage(
                String id, long revision, int index, byte[] bytes, String digest, CallContext ctx) {
            TransferRow cur = rows.get(id);
            if (cur == null || cur.revision() != revision || cur.state().committed() || cur.aborted()) {
                return false;
            }
            try {
                Path partFile = root.resolve(id + ".part." + index);
                Files.write(partFile, bytes);
            } catch (IOException ex) {
                throw new IllegalStateException(ex);
            }
            Set<Integer> next = new LinkedHashSet<>(cur.state().present());
            next.add(index);
            rows.put(id, new TransferRow(
                    cur.spec(),
                    new TransferState(id, Validation.TRANSFER_PART_SIZE, next, false, cur.state().expiresAt()),
                    revision + 1L,
                    false));
            return true;
        }

        /** Opens an immutable stream to the staged part file. */
        @Override
        public synchronized InputStream openPart(String id, long revision, int index, CallContext ctx) {
            Path partFile = root.resolve(id + ".part." + index);
            try {
                return Files.exists(partFile) ? Files.newInputStream(partFile) : new ByteArrayInputStream(new byte[0]);
            } catch (IOException ex) {
                throw new IllegalStateException(ex);
            }
        }

        /** Atomically publishes the transfer at {@code revision}. */
        @Override
        public synchronized boolean publish(String id, long revision, BlobRef blob, CallContext ctx) {
            if (denyPublish) {
                throw Errors.of("ACCESS_DENIED", ctx.traceId());
            }
            if (failCasRemaining.getAndUpdate(v -> Math.max(0, v - 1)) > 0) {
                return false;
            }
            TransferRow cur = rows.get(id);
            if (cur == null || cur.revision() != revision || cur.aborted() || cur.state().committed()) {
                return false;
            }
            publishCount.incrementAndGet();
            rows.put(id, new TransferRow(
                    cur.spec(),
                    new TransferState(id, Validation.TRANSFER_PART_SIZE, cur.state().present(), true, cur.state().expiresAt()),
                    revision + 1L,
                    false));
            return true;
        }

        /** Conditionally marks an uncommitted row aborted and removes staged files. */
        @Override
        public synchronized boolean discard(String id, long revision, CallContext ctx) {
            TransferRow cur = rows.get(id);
            if (cur == null || cur.revision() != revision || cur.state().committed()) {
                return false;
            }
            for (int idx : cur.state().present()) {
                try {
                    Files.deleteIfExists(root.resolve(id + ".part." + idx));
                } catch (IOException ignored) {
                    // Best-effort staging removal
                }
            }
            rows.put(id, new TransferRow(
                    cur.spec(),
                    new TransferState(id, Validation.TRANSFER_PART_SIZE, Set.of(), false, cur.state().expiresAt()),
                    revision + 1L,
                    true));
            return true;
        }

        /** Sweeps up to {@code limit} expired uncommitted rows. */
        @Override
        public synchronized int sweep(Instant now, int limit) {
            Validation.requirePageLimit(limit, "limit");
            int removed = 0;
            for (TransferRow r : List.copyOf(rows.values())) {
                if (removed >= limit) {
                    break;
                }
                if (!r.state().committed() && !r.aborted() && !r.spec().expiresAt().isAfter(now)) {
                    rows.remove(r.state().id());
                    removed++;
                }
            }
            return removed;
        }
    }
}
