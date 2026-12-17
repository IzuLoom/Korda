package io.github.izuloom.korda.workspace;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.workspace.host.LinuxHostGuard;
import io.github.izuloom.korda.workspace.internal.MappingCodec;
import io.github.izuloom.korda.workspace.internal.RecoveredState;
import io.github.izuloom.korda.workspace.internal.SlotLog;
import io.github.izuloom.korda.workspace.internal.SlotRegistry;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Journal framing, corruption, truncation, watermark reconciliation, and lock exclusivity tests
 * covering WS-D, WS-H, and WS-L deterministic binary oracles.
 */
final class SlotLogTest {
    private static final TargetRef TARGET = new TargetRef("pc-2", "worker", "i-4");
    private static final WorkspaceRef REF_12 = new WorkspaceRef(TARGET, "w-8", 12L);
    private static final String POLICY_ONES = "1".repeat(64);
    private static final String ZEROS_64 = "0".repeat(64);

    /** Verifies WS-H registry registration frame bytes, trailer digest, full-frame digest, and corruption rejection. */
    @Test
    void wsHRegistryFrameOracleAndByteCorruption(@TempDir Path tmp) throws IOException {
        byte[] slotDigest = MappingCodec.slotDigest(TARGET, "w-8");
        byte[] regFrame = MappingCodec.encodeFrame(
                1L, MappingCodec.ZERO_HASH, MappingCodec.TAG_REGISTER, MappingCodec.encodeRegistryRegisterPayload(slotDigest));

        // 73 bytes before trailer excluding length -> u32(4) + 73 + trailer(32) = 109 bytes total
        assertEquals(109, regFrame.length);
        int bodyAndTrailerLen = ByteBuffer.wrap(regFrame, 0, 4).getInt();
        assertEquals(105, bodyAndTrailerLen);
        assertEquals(73, bodyAndTrailerLen - 32);

        byte[] trailer = Arrays.copyOfRange(regFrame, regFrame.length - 32, regFrame.length);
        assertEquals("4e710a973463671b61fffb03cc08f6d44631a8004233c1aadd30c0a4218d2a58", MappingCodec.toHex(trailer));
        assertEquals("9a86d27471170ab764375e7aed80f7a2f0e0abfd3c6fa20773ab9f1ea98d0527", MappingCodec.toHex(MappingCodec.sha256(regFrame)));

        // Truncate at every byte after the first and before the last -> must reject
        for (int len = 1; len < regFrame.length; len++) {
            byte[] truncated = Arrays.copyOf(regFrame, len);
            assertThrows(IllegalArgumentException.class, () -> MappingCodec.readFrames(truncated, 0));
        }

        // Mutate length to 0 and 1048577
        byte[] lenZero = regFrame.clone();
        ByteBuffer.wrap(lenZero, 0, 4).putInt(0);
        assertThrows(IllegalArgumentException.class, () -> MappingCodec.readFrames(lenZero, 0));

        byte[] lenTooLarge = regFrame.clone();
        ByteBuffer.wrap(lenTooLarge, 0, 4).putInt(1_048_577);
        assertThrows(IllegalArgumentException.class, () -> MappingCodec.readFrames(lenTooLarge, 0));

        // Mutate tag, prior hash, sequence, and final byte separately
        byte[] badTag = regFrame.clone();
        badTag[4 + 8 + 32] = 99;
        assertThrows(IllegalArgumentException.class, () -> MappingCodec.readFrames(badTag, 0));

        byte[] badPrior = regFrame.clone();
        badPrior[4 + 8] ^= 0x01;
        assertThrows(IllegalArgumentException.class, () -> MappingCodec.readFrames(badPrior, 0));

        byte[] badSeq = regFrame.clone();
        badSeq[4 + 7] = 2;
        assertThrows(IllegalArgumentException.class, () -> MappingCodec.readFrames(badSeq, 0));

        byte[] badFinal = regFrame.clone();
        badFinal[badFinal.length - 1] ^= 0x01;
        assertThrows(IllegalArgumentException.class, () -> MappingCodec.readFrames(badFinal, 0));

        // Corrupt registry file on disk prevents operational session and is preserved byte-for-byte
        Path base = createPrivateDir(tmp.resolve("corrupt-base"));
        LinuxHostGuard guard = new LinuxHostGuard();
        ExecutorService io = Executors.newFixedThreadPool(2);
        try {
            try (WorkspaceHost host = LocalWorkspaces.open(base, TARGET, guard, fixedClock(1_800_000_000_000L), new AtomicLong()::get, io)) {
                host.recover().toCompletableFuture().join();
            }
            Path regFile = base.resolve("control/registry.log");
            byte[] original = Files.readAllBytes(regFile);
            byte[] damaged = new byte[original.length + 10];
            System.arraycopy(original, 0, damaged, 0, original.length);
            System.arraycopy(badFinal, 0, damaged, original.length, 10);
            Files.write(regFile, damaged);
            byte[] damagedCopy = Files.readAllBytes(regFile);

            try (WorkspaceHost reopened = LocalWorkspaces.open(base, TARGET, guard, fixedClock(1_800_000_000_000L), new AtomicLong()::get, io)) {
                CompletionException ce = assertThrows(CompletionException.class, () -> reopened.recover().toCompletableFuture().join());
                WorkspaceException we = assertInstanceOfWorkspace(ce.getCause());
                assertEquals("STORE_UNAVAILABLE", we.code());
                // Damaged file is preserved byte-for-byte (no automatic truncation).
                assertArrayEquals(damagedCopy, Files.readAllBytes(regFile));
            }
        } finally {
            io.shutdownNow();
        }
    }

    /**
     * Verifies WS-L exact replay key, ADVANCE, and PREPARING frame oracles, crash recovery after
     * PREPARING before ADVANCE, and detection of header-only slot replacement after ADVANCE.
     */
    @Test
    void wsLOraclesAndCrashReconciliation(@TempDir Path tmp) throws IOException {
        byte[] slotDigest = MappingCodec.slotDigest(TARGET, "w-8");
        String slotHex = MappingCodec.toHex(slotDigest);
        WorkspaceRequest req12 = wsARequest(1_048_576L);
        byte[] reqBytes = MappingCodec.encodeRequest(req12);
        byte[] reqDigest = MappingCodec.sha256(reqBytes);

        // 1. Key preimage oracle
        byte[] keyPreimage = MappingCodec.encodeReplayKeyPreimage("u1", TARGET, "op1", "acquire");
        assertEquals(68, keyPreimage.length);
        byte[] keyDigest = MappingCodec.sha256(keyPreimage);
        assertEquals("7bf0724c93b332a62155a4ddd681de26fa7e5480fae24625b541165cfa483dd0", MappingCodec.toHex(keyDigest));

        // 2. ADVANCE frame oracle
        byte[] regFrame = MappingCodec.encodeFrame(
                1L, MappingCodec.ZERO_HASH, MappingCodec.TAG_REGISTER, MappingCodec.encodeRegistryRegisterPayload(slotDigest));
        byte[] regHash = MappingCodec.sha256(regFrame);
        byte[] advFrame = MappingCodec.encodeFrame(
                2L, regHash, MappingCodec.TAG_ADVANCE, MappingCodec.encodeRegistryAdvancePayload(slotDigest, 12L, reqDigest));
        assertEquals(149, advFrame.length);
        assertEquals("4e19cd971a2a754952e819a4b3c37075b81c59fe5eb37659486afe0afe2688ad", MappingCodec.toHex(MappingCodec.sha256(advFrame)));

        // 3. PREPARING frame oracle
        long now = 1_800_000_000_000L;
        long expiry = 1_800_000_600_000L;
        long retainedUntil = 1_800_086_400_000L;
        RecoveredState.ReplayEntry acquireEntry = new RecoveredState.ReplayEntry(
                keyDigest, reqDigest, retainedUntil, ZEROS_64, expiry);
        RecoveredState.SlotSnapshot prepSnap = new RecoveredState.SlotSnapshot(
                reqDigest, 12L, ZEROS_64, "u1", expiry, false, List.of(), null, 0L, List.of(acquireEntry), List.of());
        byte[] prepFrame = MappingCodec.encodeFrame(
                1L, MappingCodec.ZERO_HASH, MappingCodec.TAG_PREPARING, MappingCodec.encodeSlotSnapshot(prepSnap));
        assertEquals(369, prepFrame.length);
        assertEquals("245542bf31a0140628ee2660f021ed755cd8d4f68f554f6c2fb1d483312a55aa", MappingCodec.toHex(MappingCodec.sha256(prepFrame)));

        // 4. Stop after PREPARING before ADVANCE, reopen twice, verify exact reconciliation!
        Path base = createPrivateDir(tmp.resolve("ws-l-base"));
        LinuxHostGuard guard = new LinuxHostGuard();
        ExecutorService io = Executors.newFixedThreadPool(2);
        try {
            try (WorkspaceHost init = LocalWorkspaces.open(base, TARGET, guard, fixedClock(now), new AtomicLong()::get, io)) {
                init.recover().toCompletableFuture().join();
            }
            // Synthesize crash state: request persisted, slot registered, PREPARING forced, ADVANCE missing!
            String baseId = guard.identity(base);
            SlotRegistry registry = new SlotRegistry(base.resolve("control"), baseId, TARGET, guard);
            registry.loadAndVerify("setup");
            registry.persistRequest(reqBytes, "setup");
            SlotLog slotLog = new SlotLog(base.resolve("control/slots"), baseId, TARGET, slotDigest, guard);
            slotLog.createEmpty("setup");
            registry.appendRegister(slotDigest, "setup");
            slotLog.append(MappingCodec.TAG_PREPARING, prepSnap, "setup");

            // First reopen reconciles missing ADVANCE and compensates without creating jobs/<slot>/12
            try (WorkspaceHost h1 = LocalWorkspaces.open(base, TARGET, guard, fixedClock(now), new AtomicLong()::get, io)) {
                h1.recover().toCompletableFuture().join();
                // Repeated recover is a no-op
                h1.recover().toCompletableFuture().join();
                assertTrue(!Files.exists(base.resolve("jobs").resolve(slotHex).resolve("12")));
            }
            // Verify exactly one ADVANCE in registry.log
            SlotRegistry checkReg = new SlotRegistry(base.resolve("control"), baseId, TARGET, guard);
            var map = checkReg.loadAndVerify("verify");
            assertEquals(2L, checkReg.sequence());
            assertEquals(12L, map.get(slotHex).generation());

            // Second reopen: identical retry -> STALE_WORKSPACE, changed quota -> IDEMPOTENCY_CONFLICT!
            try (WorkspaceHost h2 = LocalWorkspaces.open(base, TARGET, guard, fixedClock(now), new AtomicLong()::get, io)) {
                h2.recover().toCompletableFuture().join();
                CallContext auth = new CallContext("u1", Set.of("ws"), "t1", "r1", Instant.ofEpochMilli(expiry), "op1");
                Workspaces sessions = h2.sessions(auth);

                CompletionException staleEx = assertThrows(CompletionException.class,
                        () -> sessions.acquire(req12, auth).toCompletableFuture().join());
                assertEquals("STALE_WORKSPACE", assertInstanceOfWorkspace(staleEx.getCause()).code());

                WorkspaceRequest changedQuota = wsARequest(2_097_152L);
                CompletionException conflictEx = assertThrows(CompletionException.class,
                        () -> sessions.acquire(changedQuota, auth).toCompletableFuture().join());
                assertEquals("IDEMPOTENCY_CONFLICT", assertInstanceOfWorkspace(conflictEx.getCause()).code());
            }

            // 5. Restore ONLY the slot header after ADVANCE -> startup MUST fail STORE_UNAVAILABLE!
            Path slotFile = base.resolve("control/slots").resolve(slotHex + ".log");
            Files.write(slotFile, MappingCodec.encodeSlotHeader(baseId, TARGET, slotDigest));
            try (WorkspaceHost h3 = LocalWorkspaces.open(base, TARGET, guard, fixedClock(now), new AtomicLong()::get, io)) {
                CompletionException ce = assertThrows(CompletionException.class,
                        () -> h3.recover().toCompletableFuture().join());
                assertEquals("STORE_UNAVAILABLE", assertInstanceOfWorkspace(ce.getCause()).code());
            }
        } finally {
            io.shutdownNow();
        }
    }

    /** Verifies WS-H pre-recovery guards, exclusive file locking, and unsupported format rejection. */
    @Test
    void wsHPreRecoveryLockExclusivityAndHeaderVersion(@TempDir Path tmp) throws IOException {
        Path base = createPrivateDir(tmp.resolve("lock-base"));
        LinuxHostGuard guard = new LinuxHostGuard();
        ExecutorService io = Executors.newFixedThreadPool(2);
        long now = 1_800_000_000_000L;
        CallContext auth = new CallContext("u1", Set.of("ws"), "t1", "r1", Instant.ofEpochMilli(now + 60_000L), "k1");

        try {
            WorkspaceHost host = LocalWorkspaces.open(base, TARGET, guard, fixedClock(now), new AtomicLong()::get, io);
            // Before recover(), sessions() and resolver() reject with IllegalStateException!
            assertThrows(IllegalStateException.class, () -> host.sessions(auth));
            assertThrows(IllegalStateException.class, host::resolver);

            // Second concurrent owner on same base fails with BUSY!
            WorkspaceException busy = assertThrows(WorkspaceException.class,
                    () -> LocalWorkspaces.open(base, TARGET, guard, fixedClock(now), new AtomicLong()::get, io));
            assertEquals("BUSY", busy.code());

            host.recover().toCompletableFuture().join();
            host.close();
            host.close(); // idempotent

            // After close, sessions/resolver reject with CLOSED and a fresh owner acquires the lock
            assertEquals("CLOSED", assertThrows(WorkspaceException.class, () -> host.sessions(auth)).code());
            assertEquals("CLOSED", assertThrows(WorkspaceException.class, host::resolver).code());

            try (WorkspaceHost reopened = LocalWorkspaces.open(base, TARGET, guard, fixedClock(now), new AtomicLong()::get, io)) {
                reopened.recover().toCompletableFuture().join();
            }

            // Unsupported newer header (KWR2) fails open with STORE_UNAVAILABLE without mutating file
            Path regFile = base.resolve("control/registry.log");
            byte[] v2Bytes = Files.readAllBytes(regFile);
            v2Bytes[3] = '2';
            Files.write(regFile, v2Bytes);
            WorkspaceException v2Err = assertThrows(WorkspaceException.class,
                    () -> LocalWorkspaces.open(base, TARGET, guard, fixedClock(now), new AtomicLong()::get, io));
            assertEquals("STORE_UNAVAILABLE", v2Err.code());
            assertArrayEquals(v2Bytes, Files.readAllBytes(regFile));
        } finally {
            io.shutdownNow();
        }
    }

    /** Creates the WS-A WorkspaceRequest with a configurable quota. */
    private static WorkspaceRequest wsARequest(long quotaBytes) {
        Grant art = new Grant(new FileRef(REF_12, Area.ARTIFACTS, List.of()), Set.of(Access.EXPORT, Access.READ, Access.WRITE));
        Grant work = new Grant(new FileRef(REF_12, Area.WORKSPACE, List.of()), Set.of(Access.EXECUTE, Access.READ));
        return new WorkspaceRequest(REF_12, List.of(art, work), Duration.ofMillis(600_000L), quotaBytes, POLICY_ONES);
    }

    /** Creates a private 0700 directory for one test case. */
    private static Path createPrivateDir(Path dir) throws IOException {
        return Files.createDirectory(dir, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    }

    /** Builds a fixed UTC clock at the given epoch milliseconds. */
    private static Clock fixedClock(long epochMillis) {
        return Clock.fixed(Instant.ofEpochMilli(epochMillis), ZoneOffset.UTC);
    }

    /** Unwraps and asserts a {@link WorkspaceException}. */
    private static WorkspaceException assertInstanceOfWorkspace(Throwable t) {
        assertTrue(t instanceof WorkspaceException, "Expected WorkspaceException but saw: " + t);
        return (WorkspaceException) t;
    }
}
