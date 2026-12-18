package io.github.izuloom.korda.harness.adk.usage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.genai.errors.GenAiIOException;
import com.google.genai.types.GenerateContentResponseUsageMetadata;
import io.github.izuloom.korda.harness.AttemptId;
import io.github.izuloom.korda.harness.HarnessException;
import io.github.izuloom.korda.harness.ModelCallId;
import io.github.izuloom.korda.harness.RunId;
import io.github.izuloom.korda.harness.SessionId;
import io.github.izuloom.korda.harness.adk.internal.AdkChecks;
import io.github.izuloom.korda.harness.adk.internal.usage.CoverageAudit;
import io.github.izuloom.korda.harness.adk.internal.usage.EphemeralUsageStore;
import io.github.izuloom.korda.harness.adk.internal.usage.GoogleCounter;
import io.github.izuloom.korda.harness.adk.internal.usage.GoogleUsageMapper;
import io.github.izuloom.korda.harness.adk.internal.usage.RawUsageWriter;
import io.github.izuloom.korda.harness.adk.internal.usage.StrictUsageDecoder;
import io.github.izuloom.korda.harness.adk.internal.usage.UsageProjection;
import io.github.izuloom.korda.harness.usage.CountState;
import io.github.izuloom.korda.harness.usage.Coverage;
import io.github.izuloom.korda.harness.usage.Operation;
import io.github.izuloom.korda.harness.usage.Purpose;
import io.github.izuloom.korda.harness.usage.StoreEntry;
import io.github.izuloom.korda.harness.usage.StoreHead;
import io.github.izuloom.korda.harness.usage.StreamMode;
import io.github.izuloom.korda.harness.usage.TokenVector;
import io.github.izuloom.korda.harness.usage.UsageEvent;
import io.github.izuloom.korda.harness.usage.UsageFactId;
import io.github.izuloom.korda.harness.usage.UsageKind;
import io.github.izuloom.korda.harness.usage.UsageObservation;
import io.github.izuloom.korda.harness.usage.UsageScope;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/**
 * Verifies real Gen AI usage parser matrix (UA-D01), bounded strict raw decoder (UA-D02),
 * normalization/coverage/counting invariants (UA-T01..UA-T05), and observer-independent durable
 * ACK projection (UA-R03).
 */
class GoogleUsageTests {

    /**
     * UA-D01: Executes all seven real pinned {@code GenerateContentResponseUsageMetadata.fromJson}
     * matrix cases and verifies {@link GoogleUsageMapper} normalization preserves absence, explicit
     * zero, {@code firstHopPromptTokenCount} vs {@code initialPromptTokenCount}, and discrepancy
     * quarantine.
     */
    @Test
    void realSdkParserMatrixAndNormalization() {
        Instant now = Instant.ofEpochMilli(1_800_000_000_000L);

        // 1. {} -> both total and toolPrompt absent -> UNKNOWN.
        GenerateContentResponseUsageMetadata m1 = GenerateContentResponseUsageMetadata.fromJson("{}");
        assertTrue(m1.totalTokenCount().isEmpty());
        assertTrue(m1.toolUsePromptTokenCount().isEmpty());
        TokenVector v1 = GoogleUsageMapper.fromSdkMetadata(m1, now, true);
        assertEquals(CountState.UNKNOWN, v1.providerTotal().state());

        // 2. Fixture A: total=1300, toolPrompt=0, firstHop absent while initialPrompt returns 1200.
        GenerateContentResponseUsageMetadata m2 = GenerateContentResponseUsageMetadata.fromJson(
                "{\"promptTokenCount\":1200,\"cachedContentTokenCount\":300,\"candidatesTokenCount\":80,"
                        + "\"thoughtsTokenCount\":20,\"toolUsePromptTokenCount\":0,\"totalTokenCount\":1300}");
        assertEquals(Optional.of(1300), m2.totalTokenCount());
        assertEquals(Optional.of(0), m2.toolUsePromptTokenCount());
        assertTrue(m2.firstHopPromptTokenCount().isEmpty());
        assertEquals(Optional.of(1200), m2.initialPromptTokenCount());
        TokenVector v2 = GoogleUsageMapper.fromSdkMetadata(m2, now, true);
        assertEquals(OptionalLong.of(1300L), v2.providerTotal().value());
        assertEquals(OptionalLong.of(900L), v2.uncachedInput().value());
        assertEquals(OptionalLong.of(0L), v2.providerToolPrompt().value());
        assertTrue(v2.firstHopPromptTokenCount().isEmpty()); // Never manufactures from initialPromptTokenCount!
        assertTrue(v2.discrepancies().isEmpty());

        // 3. Explicit zero + unknown futureKind dropped by SDK snapshot.
        GenerateContentResponseUsageMetadata m3 = GenerateContentResponseUsageMetadata.fromJson(
                "{\"totalTokenCount\":0,\"futureKind\":77}");
        assertEquals(Optional.of(0), m3.totalTokenCount());
        assertFalse(m3.toJson().contains("futureKind"));
        TokenVector v3 = GoogleUsageMapper.fromSdkMetadata(m3, now, true);
        assertEquals(OptionalLong.of(0L), v3.providerTotal().value());

        // 4. Duplicate keys: SDK keeps 99, strict wire reader rejects duplicates!
        GenerateContentResponseUsageMetadata m4 = GenerateContentResponseUsageMetadata.fromJson(
                "{\"totalTokenCount\":55,\"totalTokenCount\":99}");
        assertEquals(Optional.of(99), m4.totalTokenCount());

        // 5. Negative -1: SDK returns -1, mapper quarantines with discrepancy.
        GenerateContentResponseUsageMetadata m5 = GenerateContentResponseUsageMetadata.fromJson(
                "{\"totalTokenCount\":-1}");
        assertEquals(Optional.of(-1), m5.totalTokenCount());
        TokenVector v5 = GoogleUsageMapper.fromSdkMetadata(m5, now, true);
        assertEquals(CountState.UNKNOWN, v5.providerTotal().state());
        assertTrue(v5.discrepancies().contains("NEGATIVE_COUNT:totalTokenCount"));

        // 6. Float 1.5: SDK truncates to 1 (strict wire reader rejects!).
        GenerateContentResponseUsageMetadata m6 = GenerateContentResponseUsageMetadata.fromJson(
                "{\"totalTokenCount\":1.5}");
        assertEquals(Optional.of(1), m6.totalTokenCount());

        // 7. 2147483648 overflows 32-bit int -> GenAiIOException.
        assertThrows(GenAiIOException.class, () -> GenerateContentResponseUsageMetadata.fromJson(
                "{\"totalTokenCount\":2147483648}"));
    }

    /**
     * UA-D02: Verifies {@link StrictUsageDecoder} rejects duplicates, negatives, floats, overflow,
     * malformed JSON, 64 KiB + 1, and depth 33, while retaining unknown supplemental fields safely.
     */
    @Test
    void strictRawUsageDecoderEnforcesAllBoundsAndSanitizesErrors() {
        Instant now = Instant.ofEpochMilli(1_800_000_000_000L);
        var ok = StrictUsageDecoder.decode(
                "{\"totalTokenCount\":0,\"futureKind\":77}".getBytes(StandardCharsets.UTF_8), "t-ok");
        assertEquals(OptionalLong.of(0L), ok.totalTokenCount());
        assertTrue(ok.supplemental().containsKey("futureKind"));
        TokenVector vec = GoogleUsageMapper.fromDecodedWire(ok, now, true);
        assertEquals(OptionalLong.of(0L), vec.providerTotal().value());

        String[] badInputs = {
                "{\"totalTokenCount\":55,\"totalTokenCount\":99}",
                "{\"totalTokenCount\":-1}",
                "{\"totalTokenCount\":1.5}",
                "{\"totalTokenCount\":2147483648}",
                "{\"totalTokenCount\":1} trailing",
                "{\"secret_canary\":\"DO_NOT_LEAK\",\"totalTokenCount\":-5}"
        };
        for (String bad : badInputs) {
            HarnessException ex = assertThrows(HarnessException.class,
                    () -> StrictUsageDecoder.decode(bad.getBytes(StandardCharsets.UTF_8), "t-bad"));
            assertEquals("USAGE_INVALID", ex.problem().code());
            assertFalse(ex.getMessage().contains("DO_NOT_LEAK"));
        }

        // 64 KiB + 1 fails closed.
        byte[] over64k = ("{\"pad\":\"" + "a".repeat(65_530) + "\"}").getBytes(StandardCharsets.UTF_8);
        assertTrue(over64k.length > 65_536);
        assertThrows(HarnessException.class, () -> StrictUsageDecoder.decode(over64k, "t-size"));

        // Nesting depth 33 fails closed.
        String depth33 = "{\"a\":".repeat(33) + "1" + "}".repeat(33);
        assertThrows(HarnessException.class,
                () -> StrictUsageDecoder.decode(depth33.getBytes(StandardCharsets.UTF_8), "t-depth"));
    }

    /**
     * UA-T02 / UA-T04 / UA-T05: Verifies {@link CoverageAudit} hidden-retry detection,
     * {@link GoogleCounter} equivalence refusal on cache substitution/ADK-only tools/remote media,
     * and {@link RawUsageWriter} expiry semantics.
     */
    @Test
    void coverageAuditCounterEquivalenceAndRawUsageExpiry() {
        CoverageAudit audit = new CoverageAudit();
        AttemptId a1 = new AttemptId("a1");
        AttemptId a2 = new AttemptId("a2");
        audit.noteTransportSend(a1);
        audit.noteObservedAttempt(a1);
        audit.noteConfirmedAttempt(a1);
        assertEquals(Coverage.COMPLETE, audit.effectiveCoverage());
        // Hidden SDK retry on transport without adapter observation downgrades coverage to PARTIAL.
        audit.noteTransportSend(a2);
        assertEquals(Coverage.PARTIAL, audit.effectiveCoverage());
        assertTrue(audit.unresolvedAttempts().contains(a2));

        assertEquals("COUNT_INCOMPLETE", assertThrows(HarnessException.class,
                () -> GoogleCounter.requireCountEquivalence(true, false, false, "t1")).problem().code());
        assertEquals("COUNT_INCOMPLETE", assertThrows(HarnessException.class,
                () -> GoogleCounter.requireCountEquivalence(false, true, false, "t2")).problem().code());
        assertEquals("COUNT_INCOMPLETE", assertThrows(HarnessException.class,
                () -> GoogleCounter.requireCountEquivalence(false, false, true, "t3")).problem().code());

        Instant t0 = Instant.ofEpochMilli(1_800_000_000_000L);
        RawUsageWriter writer = new RawUsageWriter("v1", Clock.fixed(t0, ZoneOffset.UTC), Duration.ofSeconds(10));
        var ref = writer.writeWireUsage("{\"totalTokenCount\":5}".getBytes(StandardCharsets.UTF_8), "audit:n", "wire");
        assertTrue(writer.readIfLive(ref.objectId()).isPresent());
        assertFalse(writer.isExpired(ref.objectId()));
    }

    /**
     * UA-R03: Commits provisional seq 1, confirmation seq 2, eventless corroboration seq 3, and
     * coverage warning seq 4; simulates crash after projecting 2 before ACK leaving head (4,1),
     * restarts to converge at (4,4) with zero duplicate projections or projection on seq 3, and
     * verifies authority revocation at ordinal 2 keeps ACK at 1 while later captures still commit.
     */
    @Test
    void usageProjectionAckIndependentOfObserversAndRevocationSafe() throws Exception {
        Instant now = Instant.ofEpochMilli(1_800_000_000_000L);
        EphemeralUsageStore store = new EphemeralUsageStore();
        String part = "part-ua-r03";
        UsageFactId factId = new UsageFactId(AdkChecks.sha256Utf8("[\"unit\",\"cloud\",\"a\",\"GENERATE\"]"));
        UsageScope scope = new UsageScope(new SessionId("s1"), Optional.of(new RunId("r1")), Optional.of(new ModelCallId("mc1")), "n");
        UsageObservation dummyObs = new UsageObservation(
                "obs1", scope, List.of(), "ps1", new ModelCallId("mc1"), "worker",
                Operation.GENERATE, Purpose.ANSWER, Optional.empty(), "src", 1L,
                StreamMode.UNKNOWN, now, false, false, Optional.of("gap"), Optional.empty());

        io.github.izuloom.korda.harness.Cursor emptyCursor = new io.github.izuloom.korda.harness.Cursor("");
        UsageEvent ev1 = new UsageEvent(UsageKind.ESTIMATED, "ue1", scope, 1L, emptyCursor, factId, 0L, Map.of(), Coverage.PARTIAL, now);
        UsageEvent ev2 = new UsageEvent(UsageKind.CONFIRMED, "ue2", scope, 2L, emptyCursor, factId, 1L, Map.of(), Coverage.COMPLETE, now);
        UsageEvent ev4 = new UsageEvent(UsageKind.COVERAGE_CHANGED, "ue4", scope, 4L, emptyCursor, factId, 0L, Map.of(), Coverage.PARTIAL, now);

        store.append(part, 0L, new StoreEntry(1L, "o/1", AdkChecks.sha256Utf8("1"), factId, 0L, Optional.of(dummyObs), Optional.empty(), Optional.of(ev1))).toCompletableFuture().get(5, TimeUnit.SECONDS);
        store.append(part, 1L, new StoreEntry(2L, "o/2", AdkChecks.sha256Utf8("2"), factId, 1L, Optional.of(dummyObs), Optional.empty(), Optional.of(ev2))).toCompletableFuture().get(5, TimeUnit.SECONDS);
        store.append(part, 2L, new StoreEntry(3L, "o/3", AdkChecks.sha256Utf8("3"), factId, 1L, Optional.of(dummyObs), Optional.empty(), Optional.empty())).toCompletableFuture().get(5, TimeUnit.SECONDS);
        store.append(part, 3L, new StoreEntry(4L, "o/4", AdkChecks.sha256Utf8("4"), factId, 0L, Optional.of(dummyObs), Optional.empty(), Optional.of(ev4))).toCompletableFuture().get(5, TimeUnit.SECONDS);

        // Simulate crash on seq 2 before ACK (after seq 1 ACKed): head remains (4, 1).
        List<String> projectedKeys = new ArrayList<>();
        AtomicBoolean failOnSeq2 = new AtomicBoolean(true);
        UsageProjection projection = new UsageProjection(part, store, rec -> {
            if (rec.entry().seq() == 2L && failOnSeq2.compareAndSet(true, false)) {
                return CompletableFuture.failedFuture(new RuntimeException("simulated crash before ACK"));
            }
            projectedKeys.add(rec.receiptKey());
            return CompletableFuture.completedFuture(null);
        });
        assertThrows(Exception.class, () -> projection.drainContiguous().toCompletableFuture().get(5, TimeUnit.SECONDS));
        StoreHead midHead = store.head(part).toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(4L, midHead.committed());
        assertEquals(1L, midHead.acknowledged());

        // Restart from 2: projects seq 2 ("usage/<fact>/1"), skips eventless seq 3, projects seq 4 ("usage/<fact>/seq/4"), final head (4, 4).
        long finalAck = projection.drainContiguous().toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(4L, finalAck);
        StoreHead endHead = store.head(part).toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(4L, endHead.committed());
        assertEquals(4L, endHead.acknowledged());
        assertEquals(List.of(
                "usage/" + factId.value() + "/seq/1",
                "usage/" + factId.value() + "/1",
                "usage/" + factId.value() + "/seq/4"),
                projectedKeys);

        // Authority revocation at ordinal 2 on a fresh partition leaves ACK at 1 while seq 3 still commits.
        String p2 = "part-ua-r03-revoked";
        store.append(p2, 0L, new StoreEntry(1L, "o/1", AdkChecks.sha256Utf8("1"), factId, 0L, Optional.of(dummyObs), Optional.empty(), Optional.of(ev1))).toCompletableFuture().get(5, TimeUnit.SECONDS);
        store.append(p2, 1L, new StoreEntry(2L, "o/2", AdkChecks.sha256Utf8("2"), factId, 1L, Optional.of(dummyObs), Optional.empty(), Optional.of(ev2))).toCompletableFuture().get(5, TimeUnit.SECONDS);
        UsageProjection revokedProj = new UsageProjection(p2, store, rec -> {
            if (rec.entry().seq() == 2L) {
                return CompletableFuture.failedFuture(AdkChecks.failure("DENIED", "Authority revoked", false, "t-rev"));
            }
            return CompletableFuture.completedFuture(null);
        });
        assertThrows(Exception.class, () -> revokedProj.drainContiguous().toCompletableFuture().get(5, TimeUnit.SECONDS));
        assertEquals(1L, store.head(p2).toCompletableFuture().get(5, TimeUnit.SECONDS).acknowledged());
        // Later provider observations may still commit.
        store.append(p2, 2L, new StoreEntry(3L, "o/3", AdkChecks.sha256Utf8("3"), factId, 1L, Optional.of(dummyObs), Optional.empty(), Optional.empty())).toCompletableFuture().get(5, TimeUnit.SECONDS);
        StoreHead revHead = store.head(p2).toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(3L, revHead.committed());
        assertEquals(1L, revHead.acknowledged());
    }
}
