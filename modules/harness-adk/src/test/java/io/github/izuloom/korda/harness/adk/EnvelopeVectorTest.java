package io.github.izuloom.korda.harness.adk;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.izuloom.korda.harness.BranchId;
import io.github.izuloom.korda.harness.HarnessException;
import io.github.izuloom.korda.harness.Lease;
import io.github.izuloom.korda.harness.RunId;
import io.github.izuloom.korda.harness.SessionId;
import io.github.izuloom.korda.harness.adk.internal.AdkChecks;
import io.github.izuloom.korda.harness.adk.internal.session.EphemeralSessionJournal;
import io.github.izuloom.korda.harness.adk.internal.session.ProtectedCodec;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import javax.crypto.AEADBadTagException;
import org.junit.jupiter.api.Test;

/**
 * Verifies the exact JCA AES/GCM/NoPadding primitive vector and protected-object AAD tamper
 * resistance (AD-J02).
 */
class EnvelopeVectorTest {

    /**
     * AD-J02: Reproduces exact JCA primitive hex {@code b5dab46e693baeb2d654b81e821ee0e32fb8} and
     * verifies tamper rejection across P, s, role, seq, eventId, version, length, hash, IV, tag,
     * and ciphertext.
     */
    @Test
    void jcaPrimitiveVectorAndTamperMatrix() throws Exception {
        byte[] zeroKey = new byte[32];
        byte[] zeroIv = new byte[12];
        byte[] aad = "v1|P|s1|state|0".getBytes(StandardCharsets.UTF_8);
        byte[] pt = "{}".getBytes(StandardCharsets.UTF_8);

        byte[] sealed = ProtectedCodec.seal(zeroKey, zeroIv, aad, pt);
        assertEquals("b5dab46e693baeb2d654b81e821ee0e32fb8", AdkChecks.toHex(sealed));
        assertArrayEquals(pt, ProtectedCodec.unseal(zeroKey, zeroIv, aad, sealed));

        // Tamper AAD (s1 -> s2) yields AEADBadTagException.
        assertThrows(AEADBadTagException.class, () -> ProtectedCodec.unseal(
                zeroKey, zeroIv, "v1|P|s2|state|0".getBytes(StandardCharsets.UTF_8), sealed));
        // Flip bit 0 in ciphertext byte 1 yields AEADBadTagException.
        byte[] flipped = sealed.clone();
        flipped[1] ^= 0x01;
        assertThrows(AEADBadTagException.class, () -> ProtectedCodec.unseal(zeroKey, zeroIv, aad, flipped));
        // Tamper IV yields AEADBadTagException.
        byte[] badIv = zeroIv.clone();
        badIv[0] = 1;
        assertThrows(AEADBadTagException.class, () -> ProtectedCodec.unseal(zeroKey, badIv, aad, sealed));
        // Tamper tag byte yields AEADBadTagException.
        byte[] badTag = sealed.clone();
        badTag[badTag.length - 1] ^= 0x01;
        assertThrows(AEADBadTagException.class, () -> ProtectedCodec.unseal(zeroKey, zeroIv, aad, badTag));

        // Live journal e1 open & tamper matrix.
        Instant base = Instant.ofEpochMilli(1_800_000_000_000L);
        Clock clock = Clock.fixed(base, ZoneOffset.UTC);
        EphemeralSessionJournal journal = new EphemeralSessionJournal(clock);
        JournalKey key = new JournalKey("n", "worker", "u1", "s1", new SessionId("sess1"), new BranchId("b1"));
        ProtectedValue seedPv = stage(journal, new JournalSlot(key, ValueRole.STATE, 0L, "seed"), "{}");
        journal.create(new SessionImage(key, 1, "2.0.0", 0L, 0L, AdkChecks.EMPTY_SHA256, seedPv, false))
                .toCompletableFuture().get(5, TimeUnit.SECONDS);

        JournalSlot evSlot = new JournalSlot(key, ValueRole.EVENT, 1L, "e1");
        JournalSlot stSlot = new JournalSlot(key, ValueRole.STATE, 1L, "e1");
        ProtectedValue evPv = stage(journal, evSlot, "{\"event\":\"ok\"}");
        ProtectedValue stPv = stage(journal, stSlot, "{\"k\":1}");
        String pHex = ProtectedCodec.partitionHex("n", "u1", "worker");
        RunId r1 = new RunId("r1");
        String digest = ProtectedCodec.eventDigest(
                pHex, key, 1L, "e1", r1, "i1", "worker", "", base, List.of(), evPv, Optional.empty(), stPv);
        JournalEvent je = new JournalEvent("e1", 1L, r1, "i1", "worker", "", digest, evPv, Optional.empty(), stPv, List.of(), base);
        Lease lease = new Lease(r1, "w1", 7L, base.plusMillis(30_000L));
        journal.append(new JournalAppend(key, 0L, lease, je, ProtectedCodec.outboxId(pHex, "s1", "e1")))
                .toCompletableFuture().get(5, TimeUnit.SECONDS);

        try (JournalBytes opened = journal.open(evSlot, evPv).toCompletableFuture().get(5, TimeUnit.SECONDS)) {
            assertEquals("{\"event\":\"ok\"}", new String(opened.copy(), StandardCharsets.UTF_8));
        }

        // Foreign authority / different P / different s -> DENIED.
        JournalKey foreignKey = new JournalKey("other", "worker", "u1", "s1", new SessionId("sess1"), new BranchId("b1"));
        assertCode("DENIED", () -> journal.open(new JournalSlot(foreignKey, ValueRole.EVENT, 1L, "e1"), evPv).toCompletableFuture().join());
        JournalKey diffSession = new JournalKey("n", "worker", "u1", "s2", new SessionId("sess1"), new BranchId("b1"));
        assertCode("DENIED", () -> journal.open(new JournalSlot(diffSession, ValueRole.EVENT, 1L, "e1"), evPv).toCompletableFuture().join());

        // Tampered role, seq, eventId, keyVersion, length, hash under valid authority -> JOURNAL_CORRUPT.
        assertCode("JOURNAL_CORRUPT", () -> journal.open(new JournalSlot(key, ValueRole.STATE, 1L, "e1"), evPv).toCompletableFuture().join());
        assertCode("JOURNAL_CORRUPT", () -> journal.open(new JournalSlot(key, ValueRole.EVENT, 2L, "e1"), evPv).toCompletableFuture().join());
        assertCode("JOURNAL_CORRUPT", () -> journal.open(new JournalSlot(key, ValueRole.EVENT, 1L, "e2"), evPv).toCompletableFuture().join());
        assertCode("JOURNAL_CORRUPT", () -> journal.open(evSlot, new ProtectedValue(evPv.objectRef(), evPv.digest(), "wrong-kv", evPv.length())).toCompletableFuture().join());
        assertCode("JOURNAL_CORRUPT", () -> journal.open(evSlot, new ProtectedValue(evPv.objectRef(), evPv.digest(), evPv.keyVersion(), evPv.length() + 1)).toCompletableFuture().join());
        assertCode("JOURNAL_CORRUPT", () -> journal.open(evSlot, new ProtectedValue(evPv.objectRef(), AdkChecks.EMPTY_SHA256, evPv.keyVersion(), evPv.length())).toCompletableFuture().join());
    }

    /** Helper staging a UTF-8 string and immediately closing the caller's {@link JournalBytes}. */
    private static ProtectedValue stage(SessionJournal j, JournalSlot slot, String text) throws Exception {
        try (JournalBytes jb = new JournalBytes(text.getBytes(StandardCharsets.UTF_8))) {
            return j.stage(slot, jb).toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    /** Asserts that {@code runnable} fails with {@link HarnessException} carrying {@code expectedCode}. */
    private static void assertCode(String expectedCode, Runnable runnable) {
        CompletionException ex = assertThrows(CompletionException.class, runnable::run);
        HarnessException he = (HarnessException) ex.getCause();
        assertEquals(expectedCode, he.problem().code());
    }
}
