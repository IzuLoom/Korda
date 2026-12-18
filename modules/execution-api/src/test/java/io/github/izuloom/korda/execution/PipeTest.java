package io.github.izuloom.korda.execution;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.execution.internal.ExecutionCodec;
import io.github.izuloom.korda.execution.internal.InputWriter;
import io.github.izuloom.korda.execution.internal.PipePumps;
import io.github.izuloom.korda.execution.journal.DurableFileJournal;
import io.github.izuloom.korda.execution.journal.TestClock;
import io.github.izuloom.korda.execution.journal.TestFixtures;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Output pipe pump, stdin streaming writer, spool failure, post-exit drain deadline, and
 * epoch-fenced evidence publication tests (XA-G, XA-H, XA-N, XA-T).
 */
class PipeTest {
    private static final Instant T0 = Instant.ofEpochMilli(1_700_000_000_000L);
    private static final String SHA_0123 =
            "1be2e452b46d7a0d9656bbb1f768e8248eba1b75baed65f5d99eafa948899a6a";
    private static final String SHA_0123456789 =
            "84d89877f0d4041efb6bf91a16f0248f2fd573e6af05c19f96bedb9f882f7882";

    /** Verifies exact XA-G 10-byte cap-4 GAP digests, OutputGap [4,10), and TERMINATE -> OUTPUT_LIMIT. */
    @Test
    void tenByteCap4VectorsAndTerminateOverflowMatchXaG(@TempDir Path dir) throws Exception {
        TestClock clock = new TestClock(T0);
        DurableFileJournal journal = new DurableFileJournal(
                dir, TestFixtures.TARGET, clock, 8, TestFixtures.POLICY_DIGEST, TestFixtures.EVIDENCE_DIGEST);
        ExecutorService io = Executors.newCachedThreadPool();
        ScheduledExecutorService timers = Executors.newScheduledThreadPool(2);
        try {
            // 1. GAP mode: 10 bytes "0123456789" with cap 4.
            ExecutionSpec gapSpec = TestFixtures.simpleSpec(
                    TestFixtures.EXEC_E9, TestFixtures.WORKSPACE, ExecutionMode.SANDBOX_REQUIRED,
                    InputMode.CLOSED, new OutputPolicy(4L, Overflow.GAP), Duration.ofSeconds(30), Duration.ofMinutes(5));
            CallContext ctx = TestFixtures.fullContext("alice", T0, "k-gap");
            journal.reserve(gapSpec, journal.approve(journal.evaluate(gapSpec, ctx).planId(), ctx).toCompletableFuture().join(), ctx);

            List<OutputGap> gaps = new CopyOnWriteArrayList<>();
            List<String> stopCauses = new CopyOnWriteArrayList<>();
            PipePumps pumps = new PipePumps(
                    TestFixtures.EXEC_E9, 1L, gapSpec.output(), journal, io, timers, clock,
                    avail -> {}, gaps::add, stopCauses::add);
            pumps.start(
                    new ByteArrayInputStream("0123456789".getBytes(StandardCharsets.US_ASCII)),
                    InputStream.nullInputStream());
            PipePumps.DrainSummary sum = pumps.awaitAll().get(5, TimeUnit.SECONDS);

            ChannelEnd out = sum.channels().get(Channel.STDOUT);
            assertEquals(10L, out.observed());
            assertEquals(4L, out.retained());
            assertTrue(out.truncated());
            assertTrue(out.eof());
            assertEquals(SHA_0123, out.retainedDigest());
            assertEquals(SHA_0123456789, out.observedDigest());
            assertEquals(List.of(new OutputGap(Channel.STDOUT, 4L, 10L)), gaps);
            assertTrue(stopCauses.isEmpty());

            OutputChunk read0 = journal.read(TestFixtures.EXEC_E9, Channel.STDOUT, 0L, 16, ctx);
            assertEquals("0123", new String(read0.bytes(), StandardCharsets.US_ASCII));
            assertTrue(read0.truncated());
            // Reading at truncated boundary 4 returns OUTPUT_GAP!
            ExecutionException gapEx = assertThrows(
                    ExecutionException.class, () -> journal.read(TestFixtures.EXEC_E9, Channel.STDOUT, 4L, 16, ctx));
            assertEquals("OUTPUT_GAP", gapEx.problem().code());

            // 2. TERMINATE mode -> OUTPUT_LIMIT stop cause!
            ExecutionId termId = new ExecutionId("e-term");
            ExecutionSpec termSpec = TestFixtures.simpleSpec(
                    termId, TestFixtures.WORKSPACE, ExecutionMode.SANDBOX_REQUIRED,
                    InputMode.CLOSED, new OutputPolicy(4L, Overflow.TERMINATE), Duration.ofSeconds(30), Duration.ofMinutes(5));
            CallContext ctx2 = TestFixtures.fullContext("alice", T0, "k-term");
            journal.reserve(termSpec, journal.approve(journal.evaluate(termSpec, ctx2).planId(), ctx2).toCompletableFuture().join(), ctx2);
            List<String> termCauses = new CopyOnWriteArrayList<>();
            PipePumps termPumps = new PipePumps(
                    termId, 1L, termSpec.output(), journal, io, timers, clock,
                    avail -> {}, g -> {}, termCauses::add);
            termPumps.start(
                    new ByteArrayInputStream("0123456789".getBytes(StandardCharsets.US_ASCII)),
                    InputStream.nullInputStream());
            PipePumps.DrainSummary termSum = termPumps.awaitAll().get(5, TimeUnit.SECONDS);
            assertTrue(termSum.outputLimit());
            assertTrue(termCauses.contains("OUTPUT_LIMIT"));
        } finally {
            timers.shutdownNow();
            io.shutdownNow();
        }
    }

    /** Verifies concurrent 8 MiB distinct binary stdout/stderr channels, split multibyte UTF-8, spool fault, and missing EOF (XA-G). */
    @Test
    void concurrentEightMibChannelsSpoolFailureAndMissingEofMatchXaG(@TempDir Path dir) throws Exception {
        TestClock clock = new TestClock(T0);
        DurableFileJournal journal = new DurableFileJournal(
                dir, TestFixtures.TARGET, clock, 8, TestFixtures.POLICY_DIGEST, TestFixtures.EVIDENCE_DIGEST);
        ExecutorService io = Executors.newCachedThreadPool();
        ScheduledExecutorService timers = Executors.newScheduledThreadPool(2);
        try {
            int size = 8 * 1024 * 1024;
            byte[] stdoutBytes = new byte[size];
            byte[] stderrBytes = new byte[size];
            for (int i = 0; i < size; i++) {
                stdoutBytes[i] = (byte) ((i * 31) & 0xFF);
                stderrBytes[i] = (byte) ((i * 17 + 5) & 0xFF);
            }
            // Place a 3-byte UTF-8 character across the 32 KiB boundary without trailing newline.
            byte[] kanji = "\u4e8c".getBytes(StandardCharsets.UTF_8);
            System.arraycopy(kanji, 0, stdoutBytes, 32_767, 3);

            ExecutionId id8 = new ExecutionId("e-8m");
            ExecutionSpec spec8 = TestFixtures.simpleSpec(
                    id8, TestFixtures.WORKSPACE, ExecutionMode.SANDBOX_REQUIRED,
                    InputMode.CLOSED, new OutputPolicy(size, Overflow.GAP), Duration.ofSeconds(30), Duration.ofMinutes(5));
            CallContext ctx = TestFixtures.fullContext("alice", T0, "k-8m");
            journal.reserve(spec8, journal.approve(journal.evaluate(spec8, ctx).planId(), ctx).toCompletableFuture().join(), ctx);

            PipePumps pumps8 = new PipePumps(
                    id8, 1L, spec8.output(), journal, io, timers, clock, a -> {}, g -> {}, c -> {});
            pumps8.start(new ByteArrayInputStream(stdoutBytes), new ByteArrayInputStream(stderrBytes));
            PipePumps.DrainSummary sum8 = pumps8.awaitAll().get(15, TimeUnit.SECONDS);

            assertEquals(size, sum8.channels().get(Channel.STDOUT).observed());
            assertEquals(size, sum8.channels().get(Channel.STDERR).observed());
            assertEquals(ExecutionCodec.sha256Hex(stdoutBytes), sum8.channels().get(Channel.STDOUT).observedDigest());
            assertEquals(ExecutionCodec.sha256Hex(stderrBytes), sum8.channels().get(Channel.STDERR).observedDigest());
            assertFalse(sum8.incomplete());

            // Spool failure triggers OUTPUT_INCOMPLETE and incomplete flag.
            ExecutionId idSpool = new ExecutionId("e-spool");
            ExecutionSpec specSpool = TestFixtures.simpleSpec(
                    idSpool, TestFixtures.WORKSPACE, ExecutionMode.SANDBOX_REQUIRED,
                    InputMode.CLOSED, new OutputPolicy(1024L, Overflow.GAP), Duration.ofSeconds(30), Duration.ofMinutes(5));
            CallContext ctxSpool = TestFixtures.fullContext("alice", T0, "k-spool");
            journal.reserve(specSpool, journal.approve(journal.evaluate(specSpool, ctxSpool).planId(), ctxSpool).toCompletableFuture().join(), ctxSpool);
            journal.setSpoolFailure(true);
            List<String> spoolCauses = new CopyOnWriteArrayList<>();
            PipePumps spoolPumps = new PipePumps(
                    idSpool, 1L, specSpool.output(), journal, io, timers, clock, a -> {}, g -> {}, spoolCauses::add);
            spoolPumps.start(new ByteArrayInputStream("abc".getBytes(StandardCharsets.US_ASCII)), InputStream.nullInputStream());
            PipePumps.DrainSummary spoolSum = spoolPumps.awaitAll().get(5, TimeUnit.SECONDS);
            assertTrue(spoolSum.incomplete());
            assertTrue(spoolCauses.contains("OUTPUT_INCOMPLETE"));
            journal.setSpoolFailure(false);

            // Post-exit missing EOF -> shortened post-exit drain deadline freezes with eof=false, truncated=true!
            ExecutionId idHang = new ExecutionId("e-hang");
            ExecutionSpec specHang = TestFixtures.simpleSpec(
                    idHang, TestFixtures.WORKSPACE, ExecutionMode.SANDBOX_REQUIRED,
                    InputMode.CLOSED, new OutputPolicy(1024L, Overflow.GAP), Duration.ofSeconds(30), Duration.ofMinutes(5));
            CallContext ctxHang = TestFixtures.fullContext("alice", T0, "k-hang");
            journal.reserve(specHang, journal.approve(journal.evaluate(specHang, ctxHang).planId(), ctxHang).toCompletableFuture().join(), ctxHang);
            PipedOutputStream hungWriter = new PipedOutputStream();
            PipedInputStream hungReader = new PipedInputStream(hungWriter);
            hungWriter.write("hi".getBytes(StandardCharsets.US_ASCII));
            hungWriter.flush();
            PipePumps hangPumps = new PipePumps(
                    idHang, 1L, specHang.output(), journal, io, timers, clock, a -> {}, g -> {}, c -> {});
            hangPumps.start(hungReader, InputStream.nullInputStream());
            hangPumps.armPostExitDeadline(150L);
            PipePumps.DrainSummary hangSum = hangPumps.awaitAll().get(5, TimeUnit.SECONDS);
            assertTrue(hangSum.incomplete());
            assertFalse(hangSum.channels().get(Channel.STDOUT).eof());
            assertTrue(hangSum.channels().get(Channel.STDOUT).truncated());
            hungWriter.close();
        } finally {
            timers.shutdownNow();
            io.shutdownNow();
        }
    }

    /** Verifies XA-H & XA-N STREAM writer idempotency, conflict, gap, flush interruption -> INPUT_UNKNOWN, 65536/65537, single EOF. */
    @Test
    void streamInputWriterEnforcesIdempotencyGapUnknownAndSingleEofMatchXaH() throws Exception {
        ExecutorService io = Executors.newCachedThreadPool();
        try {
            ByteArrayOutputStream captured = new ByteArrayOutputStream();
            AtomicInteger closeCount = new AtomicInteger();
            OutputStream tracked = new OutputStream() {
                /** Appends one byte. */
                @Override public void write(int b) { captured.write(b); }
                /** Appends byte slice. */
                @Override public void write(byte[] b, int off, int len) { captured.write(b, off, len); }
                /** Counts single EOF close. */
                @Override public void close() { closeCount.incrementAndGet(); }
            };

            InputWriter writer = new InputWriter(InputMode.STREAM, io, "tr-in");
            writer.bind(tracked);

            byte[] three = "abc".getBytes(StandardCharsets.US_ASCII);
            WriteAck a1 = writer.write(new InputChunk(1L, three)).toCompletableFuture().join();
            WriteAck a1Dup = writer.write(new InputChunk(1L, three)).toCompletableFuture().join();
            assertEquals(new WriteAck(1L, 3L), a1);
            assertEquals(new WriteAck(1L, 3L), a1Dup);
            assertArrayEquals(three, captured.toByteArray());

            // Different bytes at seq 1 => IDEMPOTENCY_CONFLICT.
            assertExecCode(() -> writer.write(new InputChunk(1L, "xyz".getBytes(StandardCharsets.US_ASCII))).toCompletableFuture().join(),
                    "IDEMPOTENCY_CONFLICT");
            // Seq 3 skipping seq 2 => INPUT_GAP.
            assertExecCode(() -> writer.write(new InputChunk(3L, three)).toCompletableFuture().join(), "INPUT_GAP");
            // 65536 bytes accepted; 65537 rejected at InputChunk construction.
            WriteAck a2 = writer.write(new InputChunk(2L, new byte[65_536])).toCompletableFuture().join();
            assertEquals(65_539L, a2.acceptedThrough());
            assertThrows(IllegalArgumentException.class, () -> new InputChunk(3L, new byte[65_537]));

            // Close twice => single EOF!
            writer.closeInput().toCompletableFuture().join();
            writer.closeInput().toCompletableFuture().join();
            assertEquals(1, closeCount.get());

            // Interrupt flush on seq 2 => INPUT_UNKNOWN with zero retry!
            AtomicInteger flushCalls = new AtomicInteger();
            OutputStream failingFlush = new OutputStream() {
                /** Accepts written bytes. */
                @Override public void write(int b) {}
                /** Fails flush on second write to simulate ambiguous disconnect. */
                @Override public void flush() throws IOException {
                    if (flushCalls.incrementAndGet() == 2) {
                        throw new IOException("pipe broken mid-flush");
                    }
                }
            };
            InputWriter w2 = new InputWriter(InputMode.STREAM, io, "tr-unk");
            w2.bind(failingFlush);
            assertEquals(3L, w2.write(new InputChunk(1L, three)).toCompletableFuture().join().acceptedThrough());
            assertExecCode(() -> w2.write(new InputChunk(2L, three)).toCompletableFuture().join(), "INPUT_UNKNOWN");
            // Retry after INPUT_UNKNOWN stays permanently sealed without calling pipe again!
            assertExecCode(() -> w2.write(new InputChunk(2L, three)).toCompletableFuture().join(), "INPUT_UNKNOWN");
            assertEquals(2, flushCalls.get());
        } finally {
            io.shutdownNow();
        }
    }

    /** Verifies XA-T epoch 7 vs epoch 8 publication counts (1,0,0,1,0), no EOF upgrade, offset 3 reject, and cap-2 positive control. */
    @Test
    void fencedEvidenceStoreMatchesXaTPublicationCountsAndPositiveControl(@TempDir Path dir) throws Exception {
        TestClock clock = new TestClock(T0);
        DurableFileJournal journal = new DurableFileJournal(
                dir, TestFixtures.TARGET, clock, 8, TestFixtures.POLICY_DIGEST, TestFixtures.EVIDENCE_DIGEST);

        ExecutionSpec spec = TestFixtures.simpleSpec(
                TestFixtures.EXEC_E9, TestFixtures.WORKSPACE, ExecutionMode.SANDBOX_REQUIRED,
                InputMode.CLOSED, new OutputPolicy(32L, Overflow.GAP), Duration.ofSeconds(30), Duration.ofMinutes(5));
        CallContext ctx = TestFixtures.fullContext("alice", T0, "k-xat");
        journal.reserve(spec, journal.approve(journal.evaluate(spec, ctx).planId(), ctx).toCompletableFuture().join(), ctx);

        // Advance owner epoch to 7.
        RuntimeRow row = journal.row(TestFixtures.EXEC_E9);
        for (int e = 2; e <= 7; e++) {
            row = journal.claim(TestFixtures.EXEC_E9, row.snapshot().revision(), "owner-" + e, T0.plusSeconds(30)).orElseThrow();
            clock.advance(Duration.ofSeconds(31));
        }
        assertEquals(7L, row.epoch());

        List<Integer> counts = new ArrayList<>();
        // 1. Epoch 7 append "0123" at offset 0 -> succeeds (1)
        journal.append(TestFixtures.EXEC_E9, 7L, Channel.STDOUT, 0L, "0123".getBytes(StandardCharsets.US_ASCII));
        counts.add(1);

        // Reject current-owner append at bad offset 3 even before freeze!
        assertThrows(ExecutionException.class,
                () -> journal.append(TestFixtures.EXEC_E9, 7L, Channel.STDOUT, 3L, "x".getBytes(StandardCharsets.US_ASCII)));

        // Advance owner to epoch 8!
        row = journal.claim(TestFixtures.EXEC_E9, row.snapshot().revision(), "owner-8", clock.instant().plusSeconds(30)).orElseThrow();
        assertEquals(8L, row.epoch());

        // 2. Epoch 7 append "456789" at offset 4 -> rejected (0)
        counts.add(tryOp(() -> journal.append(TestFixtures.EXEC_E9, 7L, Channel.STDOUT, 4L, "456789".getBytes(StandardCharsets.US_ASCII))));
        // 3. Epoch 7 EOF freeze -> rejected (0)
        counts.add(tryOp(() -> journal.freeze(TestFixtures.EXEC_E9, 7L, Channel.STDOUT, true)));
        // 4. Epoch 8 freeze without EOF -> succeeds (1)
        ChannelEnd frozen = journal.freeze(TestFixtures.EXEC_E9, 8L, Channel.STDOUT, false);
        counts.add(1);
        // 5. Epoch 8 append "x" at offset 4 after freeze -> rejected (0)
        counts.add(tryOp(() -> journal.append(TestFixtures.EXEC_E9, 8L, Channel.STDOUT, 4L, "x".getBytes(StandardCharsets.US_ASCII))));

        assertEquals(List.of(1, 0, 0, 1, 0), counts);
        assertEquals(4L, frozen.observed());
        assertEquals(4L, frozen.retained());
        assertEquals(SHA_0123, frozen.observedDigest());
        assertEquals(SHA_0123, frozen.retainedDigest());
        assertTrue(frozen.truncated());
        assertFalse(frozen.eof());

        // Duplicate freeze with eof=true cannot upgrade!
        ChannelEnd dupFreeze = journal.freeze(TestFixtures.EXEC_E9, 8L, Channel.STDOUT, true);
        assertEquals(frozen, dupFreeze);
        assertFalse(dupFreeze.eof());

        // Positive control: retain 2 bytes, observe 4 ("0123") with genuine EOF.
        ExecutionId posId = new ExecutionId("e-pos");
        ExecutionSpec posSpec = TestFixtures.simpleSpec(
                posId, TestFixtures.WORKSPACE, ExecutionMode.SANDBOX_REQUIRED,
                InputMode.CLOSED, new OutputPolicy(2L, Overflow.GAP), Duration.ofSeconds(30), Duration.ofMinutes(5));
        CallContext posCtx = TestFixtures.fullContext("alice", clock.instant(), "k-pos");
        journal.reserve(posSpec, journal.approve(journal.evaluate(posSpec, posCtx).planId(), posCtx).toCompletableFuture().join(), posCtx);
        journal.append(posId, 1L, Channel.STDOUT, 0L, "0123".getBytes(StandardCharsets.US_ASCII));
        ChannelEnd posEnd = journal.freeze(posId, 1L, Channel.STDOUT, true);
        assertEquals(4L, posEnd.observed());
        assertEquals(2L, posEnd.retained());
        assertTrue(posEnd.eof());
        assertTrue(posEnd.truncated());
        assertEquals(SHA_0123, posEnd.observedDigest());
        assertEquals(ExecutionCodec.sha256Hex("01".getBytes(StandardCharsets.US_ASCII)), posEnd.retainedDigest());
        OutputChunk posRead = journal.read(posId, Channel.STDOUT, 0L, 16, posCtx);
        assertEquals("01", new String(posRead.bytes(), StandardCharsets.US_ASCII));
    }

    /** Returns 1 if {@code op} succeeds, 0 if rejected with {@link ExecutionException}. */
    private static int tryOp(Runnable op) {
        try {
            op.run();
            return 1;
        } catch (ExecutionException expected) {
            return 0;
        }
    }

    /** Asserts that {@code call} throws an {@link ExecutionException} carrying {@code code}. */
    private static void assertExecCode(Runnable call, String code) {
        Throwable ex = assertThrows(Throwable.class, call::run);
        Throwable root = ex instanceof CompletionException && ex.getCause() != null ? ex.getCause() : ex;
        assertTrue(root instanceof ExecutionException, "Expected ExecutionException, got " + root);
        assertEquals(code, ((ExecutionException) root).problem().code());
    }
}
