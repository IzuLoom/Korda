package io.github.izuloom.korda.harness.adk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import org.junit.jupiter.api.Test;

/**
 * Verifies seed prefix digest, independent chain hash vector, idempotent replay, changed-content
 * conflict, and bounded {@code readAfter} paging (AD-J03).
 */
class SeedAndChainTest {

    /**
     * AD-J03: Verifies seed prefix {@code e3b0c442...}, independent chain vector
     * {@code 4605edb9429656df58ce6e753b5226712919527f1b5b0e36d60c1e4c84eced33}, identical replay
     * returning {@code (rev=1, seq=1, duplicate=true)}, changed payload failing
     * {@code JOURNAL_CONFLICT}, and pages {@code [e1]} then empty.
     */
    @Test
    void seedPrefixChainVectorDuplicateReplayAndConflict() throws Exception {
        assertEquals(
                "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
                AdkChecks.EMPTY_SHA256);
        String emptyObjHash = AdkChecks.sha256Utf8("{}");
        assertEquals(
                "4605edb9429656df58ce6e753b5226712919527f1b5b0e36d60c1e4c84eced33",
                ProtectedCodec.advancePrefixDigest(AdkChecks.EMPTY_SHA256, 1L, emptyObjHash));

        Instant base = Instant.ofEpochMilli(1_800_000_000_000L);
        EphemeralSessionJournal journal = new EphemeralSessionJournal(Clock.fixed(base, ZoneOffset.UTC));
        JournalKey key = new JournalKey("n", "worker", "u1", "s1", new SessionId("sess1"), new BranchId("b1"));
        String pHex = ProtectedCodec.partitionHex("n", "u1", "worker");
        RunId r1 = new RunId("r1");
        Lease lease = new Lease(r1, "w1", 7L, base.plusMillis(30_000L));

        ProtectedValue seedPv = stage(journal, new JournalSlot(key, ValueRole.STATE, 0L, "seed"), "{}");
        SessionImage created = journal.create(
                new SessionImage(key, 1, "2.0.0", 0L, 0L, AdkChecks.EMPTY_SHA256, seedPv, false))
                .toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(AdkChecks.EMPTY_SHA256, created.prefixDigest());

        ProtectedValue ev1 = stage(journal, new JournalSlot(key, ValueRole.EVENT, 1L, "e1"), "{\"msg\":\"hi\"}");
        ProtectedValue st1 = stage(journal, new JournalSlot(key, ValueRole.STATE, 1L, "e1"), "{\"a\":1}");
        String d1 = ProtectedCodec.eventDigest(pHex, key, 1L, "e1", r1, "i1", "worker", "", base, List.of(), ev1, Optional.empty(), st1);
        JournalEvent je1 = new JournalEvent("e1", 1L, r1, "i1", "worker", "", d1, ev1, Optional.empty(), st1, List.of(), base);
        String outbox1 = ProtectedCodec.outboxId(pHex, "s1", "e1");

        JournalCommit first = journal.append(new JournalAppend(key, 0L, lease, je1, outbox1))
                .toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(1L, first.revision());
        assertEquals(1L, first.seq());
        assertFalse(first.duplicate());

        // Repeat same source with freshly encrypted identical bytes -> duplicate=true (rev=1, seq=1).
        ProtectedValue ev1Dup = stage(journal, new JournalSlot(key, ValueRole.EVENT, 1L, "e1"), "{\"msg\":\"hi\"}");
        ProtectedValue st1Dup = stage(journal, new JournalSlot(key, ValueRole.STATE, 1L, "e1"), "{\"a\":1}");
        String d1Dup = ProtectedCodec.eventDigest(pHex, key, 1L, "e1", r1, "i1", "worker", "", base, List.of(), ev1Dup, Optional.empty(), st1Dup);
        assertEquals(d1, d1Dup);
        JournalEvent je1Dup = new JournalEvent("e1", 1L, r1, "i1", "worker", "", d1Dup, ev1Dup, Optional.empty(), st1Dup, List.of(), base);
        JournalCommit replay = journal.append(new JournalAppend(key, 0L, lease, je1Dup, outbox1))
                .toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertTrue(replay.duplicate());
        assertEquals(1L, replay.revision());
        assertEquals(1L, replay.seq());

        // Changed payload under same eventId e1 -> JOURNAL_CONFLICT.
        ProtectedValue evChanged = stage(journal, new JournalSlot(key, ValueRole.EVENT, 1L, "e1"), "{\"msg\":\"changed\"}");
        ProtectedValue stChanged = stage(journal, new JournalSlot(key, ValueRole.STATE, 1L, "e1"), "{\"a\":2}");
        String dChanged = ProtectedCodec.eventDigest(pHex, key, 1L, "e1", r1, "i1", "worker", "", base, List.of(), evChanged, Optional.empty(), stChanged);
        JournalEvent jeChanged = new JournalEvent("e1", 1L, r1, "i1", "worker", "", dChanged, evChanged, Optional.empty(), stChanged, List.of(), base);
        CompletionException conflict = assertThrows(CompletionException.class,
                () -> journal.append(new JournalAppend(key, 1L, lease, jeChanged, outbox1)).toCompletableFuture().join());
        assertEquals("JOURNAL_CONFLICT", ((HarnessException) conflict.getCause()).problem().code());

        // Read after 0 through 1 -> [e1], read after 1 through 1 -> [].
        List<JournalEvent> page1 = journal.readAfter(key, 0L, 1L, 10).toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(1, page1.size());
        assertEquals("e1", page1.getFirst().eventId());
        List<JournalEvent> page2 = journal.readAfter(key, 1L, 1L, 10).toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertTrue(page2.isEmpty());
    }

    /** Helper staging a UTF-8 string and immediately closing the caller's {@link JournalBytes}. */
    private static ProtectedValue stage(SessionJournal j, JournalSlot slot, String text) throws Exception {
        try (JournalBytes jb = new JournalBytes(text.getBytes(StandardCharsets.UTF_8))) {
            return j.stage(slot, jb).toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }
}
