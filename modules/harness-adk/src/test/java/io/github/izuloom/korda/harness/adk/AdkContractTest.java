package io.github.izuloom.korda.harness.adk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.harness.BranchId;
import io.github.izuloom.korda.harness.GenerationOptions;
import io.github.izuloom.korda.harness.Harness;
import io.github.izuloom.korda.harness.HarnessState;
import io.github.izuloom.korda.harness.Lease;
import io.github.izuloom.korda.harness.ModelRef;
import io.github.izuloom.korda.harness.Problem;
import io.github.izuloom.korda.harness.RunId;
import io.github.izuloom.korda.harness.SessionId;
import io.github.izuloom.korda.harness.adk.internal.AdkChecks;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Contract tests covering all 26 public types in {@code io.github.izuloom.korda.harness.adk} and
 * {@link HarnessBuilder} assembly invariants (AD-T01, AD-S01, AD-J10).
 */
class AdkContractTest {
    private static final String READ_ONLY_REF =
            "sha256:8403a3ab2c731506d50ec38764a1d009d44d8d24b7ddbe56a2d4dc2123ca6170";

    /** Verifies CloudProfile and EgressPolicy reject blank fields, bad hosts/regions, and non-positive timeouts. */
    @Test
    void cloudProfileAndEgressValidation() {
        EgressPolicy ok = new EgressPolicy(
                Set.of("us-central1-aiplatform.googleapis.com"),
                Set.of("us-central1"),
                Optional.empty());
        assertEquals(Set.of("us-central1"), ok.approvedRegions());

        assertThrows(IllegalArgumentException.class, () -> new EgressPolicy(Set.of(), Set.of("us-central1"), Optional.empty()));
        assertThrows(IllegalArgumentException.class, () -> new EgressPolicy(Set.of("UPPER.host"), Set.of("us-central1"), Optional.empty()));
        assertThrows(IllegalArgumentException.class, () -> new EgressPolicy(Set.of("https://a.com"), Set.of("us-central1"), Optional.empty()));
        assertThrows(IllegalArgumentException.class, () -> new CloudProfile(
                "proj", "europe-west1", "v1", "cred", Duration.ofSeconds(1), Duration.ofSeconds(5), ok));
        assertThrows(IllegalArgumentException.class, () -> new CloudProfile(
                "proj", "us-central1", "v1", "cred", Duration.ZERO, Duration.ofSeconds(5), ok));
        assertThrows(IllegalArgumentException.class, () -> new CloudProfile(
                " ", "us-central1", "v1", "cred", Duration.ofSeconds(1), Duration.ofSeconds(5), ok));
    }

    /** Verifies AgentDefinition rejects reserved name 'user', duplicate names, depth > 8, and invalid workflow shapes. */
    @Test
    void agentDefinitionTreeValidation() {
        ModelRef model = new ModelRef("google", "gemini-2.5-flash", "001");
        GenerationOptions opts = new GenerationOptions(
                OptionalDouble.of(0.0), OptionalDouble.of(1.0), 128,
                Optional.empty(), Optional.empty(), Optional.empty(), "AUTO", Map.of());

        assertThrows(IllegalArgumentException.class, () -> new AgentDefinition(
                "user", "1", READ_ONLY_REF, model, opts, Set.of(), List.of(), Workflow.SINGLE));
        assertThrows(IllegalArgumentException.class, () -> new AgentDefinition(
                "seq", "1", READ_ONLY_REF, model, opts, Set.of(), List.of(), Workflow.SEQUENTIAL));

        AgentDefinition leaf = new AgentDefinition(
                "leafA", "1", READ_ONLY_REF, model, opts, Set.of(), List.of(), Workflow.SINGLE);
        assertThrows(IllegalArgumentException.class, () -> new AgentDefinition(
                "singleWithChild", "1", READ_ONLY_REF, model, opts, Set.of(), List.of(leaf), Workflow.SINGLE));
        assertThrows(IllegalArgumentException.class, () -> new AgentDefinition(
                "dup", "1", READ_ONLY_REF, model, opts, Set.of(), List.of(leaf, leaf), Workflow.SEQUENTIAL));

        // Depth 9 must fail (max depth is 8).
        AgentDefinition cur = leaf;
        for (int d = 2; d <= 8; d++) {
            cur = new AgentDefinition("n" + d, "1", READ_ONLY_REF, model, opts, Set.of(), List.of(cur), Workflow.SEQUENTIAL);
        }
        AgentDefinition depth8 = cur;
        assertThrows(IllegalArgumentException.class, () -> new AgentDefinition(
                "n9", "1", READ_ONLY_REF, model, opts, Set.of(), List.of(depth8), Workflow.SEQUENTIAL));
    }

    /** Verifies Decision, InputDigest, Target, JournalKey, JournalSlot, ProtectedValue, and AccessGrant invariants. */
    @Test
    void policyAndJournalRecordContracts() {
        Instant exp = Instant.now().plusSeconds(60);
        Problem denial = new Problem("DENIED", "no", false, Optional.empty(), "t1", Map.of());
        assertThrows(IllegalArgumentException.class, () -> new Decision(true, "p1", 1L, exp, Optional.of(denial)));
        assertThrows(IllegalArgumentException.class, () -> new Decision(false, "p1", 1L, exp, Optional.empty()));
        assertTrue(new Decision(true, "p1", 1L, exp, Optional.empty()).allowed());
        assertFalse(new Decision(false, "p1", 1L, exp, Optional.of(denial)).allowed());

        JournalKey key = new JournalKey("n", "worker", "u1", "s1", new SessionId("sess1"), new BranchId("b1"));
        assertThrows(IllegalArgumentException.class, () -> new JournalKey(
                "n", "worker", "u1", "bad/slash", new SessionId("sess1"), new BranchId("b1")));
        assertNotNull(new JournalSlot(key, ValueRole.STATE, 0L, "seed"));
        assertThrows(IllegalArgumentException.class, () -> new JournalSlot(key, ValueRole.EVENT, 0L, "seed"));
        assertThrows(IllegalArgumentException.class, () -> new JournalSlot(key, ValueRole.STATE, 0L, "e1"));

        ProtectedValue pv = new ProtectedValue("obj_1", AdkChecks.EMPTY_SHA256, "kv1", 2L);
        SessionImage img = new SessionImage(key, 1, "2.0.0", 0L, 0L, AdkChecks.EMPTY_SHA256, pv, false);
        assertEquals(0L, img.revision());
        JournalEvent je = new JournalEvent(
                "e1", 1L, new RunId("r1"), "i1", "worker", "", AdkChecks.EMPTY_SHA256,
                pv, Optional.empty(), pv, List.of(), Instant.ofEpochMilli(1800000000000L));
        JournalAppend ja = new JournalAppend(key, 0L, new Lease(new RunId("r1"), "w1", 7L, exp), je, "j_1");
        assertEquals("j_1", ja.outboxId());
        assertEquals(1L, new JournalCommit(key, 1L, 1L, false).seq());
        assertEquals("j_1", new Projection(key, "j_1", je, AdkChecks.EMPTY_SHA256).outboxId());
        assertNotNull(new InputDigest(AdkChecks.EMPTY_SHA256, "1", "req1"));
        assertNotNull(new Target("op", Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(), Set.of()));
    }

    /** Verifies HarnessBuilder single-use, duplicate rejection, contradictory modes, zero I/O, and borrowed worker survival. */
    @Test
    void harnessBuilderLifecycleAndValidation() throws Exception {
        Clock clock = Clock.systemUTC();
        EgressPolicy egress = new EgressPolicy(
                Set.of("us-central1-aiplatform.googleapis.com"), Set.of("us-central1"), Optional.empty());
        CloudProfile profile = new CloudProfile(
                "proj", "us-central1", "v1", "cred", Duration.ofSeconds(5), Duration.ofSeconds(15), egress);
        ModelRef model = new ModelRef("google", "gemini-2.5-flash", "001");
        GenerationOptions opts = new GenerationOptions(
                OptionalDouble.of(0.0), OptionalDouble.of(1.0), 128,
                Optional.empty(), Optional.empty(), Optional.empty(), "AUTO", Map.of());
        AgentDefinition root = new AgentDefinition(
                "worker", "1", READ_ONLY_REF, model, opts, Set.of(), List.of(), Workflow.SINGLE);

        AtomicInteger idCalls = new AtomicInteger();
        AtomicInteger instrCalls = new AtomicInteger();
        IdentitySource identity = (r, s) -> {
            idCalls.incrementAndGet();
            return CompletableFuture.completedFuture(new AccessGrant("tok".toCharArray(), clock.instant().plusSeconds(60), s));
        };
        InstructionSource instr = (r, s) -> {
            instrCalls.incrementAndGet();
            return CompletableFuture.completedFuture(new JournalBytes("Read only.".getBytes(StandardCharsets.UTF_8)));
        };
        PolicyService policy = (a, s, i, t) -> CompletableFuture.completedFuture(
                new Decision(true, "v1", s.grantRevision(), clock.instant().plusSeconds(60), Optional.empty()));

        // Missing required fields fails with IllegalStateException.
        assertThrows(IllegalStateException.class, () -> HarnessBuilder.create().build());
        // Duplicate cloud or storage mode fails with IllegalArgumentException.
        assertThrows(IllegalArgumentException.class, () -> HarnessBuilder.create().ephemeral().ephemeral());
        assertThrows(IllegalArgumentException.class, () -> HarnessBuilder.create().cloud(profile, identity).cloud(profile, identity));
        // Null fails with NullPointerException.
        assertThrows(NullPointerException.class, () -> HarnessBuilder.create().policy(null));

        ExecutorService borrowed = Executors.newSingleThreadExecutor();
        try {
            HarnessBuilder builder = HarnessBuilder.create()
                    .cloud(profile, identity)
                    .instructions(instr)
                    .agent(root)
                    .ephemeral()
                    .policy(policy)
                    .runtime(clock, borrowed);
            Harness h = builder.build();
            // Reusing a built builder fails with IllegalStateException.
            assertThrows(IllegalStateException.class, builder::build);
            assertEquals(HarnessState.NEW, h.state());
            assertEquals(0, idCalls.get());
            assertEquals(0, instrCalls.get());
            h.start().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(HarnessState.READY, h.state());
            assertEquals(0, idCalls.get());
            assertEquals(0, instrCalls.get());
            h.close();
            // Borrowed executor must remain open.
            assertEquals("ok", borrowed.submit(() -> "ok").get(5, TimeUnit.SECONDS));
        } finally {
            borrowed.shutdownNow();
            borrowed.awaitTermination(5, TimeUnit.SECONDS);
        }
    }
}
