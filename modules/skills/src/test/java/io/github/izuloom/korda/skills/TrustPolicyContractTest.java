package io.github.izuloom.korda.skills;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.EnumSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;

/**
 * Contract tests covering {@link TrustPolicy#permits(Manifest, Scope, SkillOperation)} evaluation
 * on every operation, fail-closed exception handling, and mid-operation revocation.
 */
final class TrustPolicyContractTest {
    /** Creates the {@link TrustPolicy} contract test suite. */
    TrustPolicyContractTest() {}

    /**
     * Verifies every {@link SkillOperation} invokes {@link TrustPolicy#permits}, a thrown runtime
     * exception denies the operation without leaking exception details, and missing required
     * permissions fail with {@link SkillError#DENIED}.
     */
    @Test
    void enforcesTrustPolicyOnEveryOperationAndFailsClosedOnException() {
        byte[] skillMd = SkillFixtures.skD01SkillMdBytes(false);
        Manifest manifest = SkillFixtures.buildManifest(
                SkillFixtures.MATH_A_ID,
                Map.of("SKILL.md", skillMd),
                Set.of("skill:math"),
                Optional.empty(),
                "sig-tp");
        SkillFixtures.MemorySkillSource source = new SkillFixtures.MemorySkillSource(manifest, Map.of("SKILL.md", skillMd));

        Set<SkillOperation> observedOps = EnumSet.noneOf(SkillOperation.class);
        TrustPolicy recordingPolicy = (m, s, op) -> {
            observedOps.add(op);
            return true;
        };

        Scope grantedScope = new Scope("alice", "ns", Set.of("skill:math"), 1L);
        Scope ungrantedScope = new Scope("alice", "ns", Set.of(), 1L);
        ExecutorService io = Executors.newFixedThreadPool(2);
        try {
            try (SkillCatalog catalog = SkillCatalogs.open(source, recordingPolicy, io)) {
                assertEquals(1, SkillFixtures.await(catalog.discover(grantedScope)).size());
                SkillFixtures.await(catalog.inspect(SkillFixtures.MATH_A_ID, grantedScope));
                SkillFixtures.await(catalog.verify(SkillFixtures.MATH_A_ID, grantedScope));
                ResolvedSkill resolved = SkillFixtures.await(catalog.resolve(
                        SkillFixtures.MATH_A_ID, manifest.digest(), grantedScope));

                // Lacking requiredPermissions fails with DENIED even when TrustPolicy returns true.
                SkillFixtures.expectSkillError(catalog.activate(resolved, 0L, ungrantedScope), SkillError.DENIED);

                Activation act = SkillFixtures.await(catalog.activate(resolved, 0L, grantedScope));
                SkillFixtures.await(catalog.read(act, "SKILL.md", grantedScope));
                SkillFixtures.await(catalog.disable(SkillFixtures.MATH_A_ID, 1L, grantedScope));
                assertEquals(EnumSet.allOf(SkillOperation.class), observedOps);
            }

            // Throwing TrustPolicy must fail closed as UNTRUSTED without leaking secret message.
            TrustPolicy throwingPolicy = (m, s, op) -> {
                throw new IllegalStateException("secret-bearer-token-xyz");
            };
            try (SkillCatalog catalog = SkillCatalogs.open(source, throwingPolicy, io)) {
                assertTrue(SkillFixtures.await(catalog.discover(grantedScope)).isEmpty());
                SkillException ex = SkillFixtures.expectSkillError(
                        catalog.verify(SkillFixtures.MATH_A_ID, grantedScope), SkillError.UNTRUSTED);
                assertFalse(ex.getMessage().contains("secret-bearer-token-xyz"));
            }
            source.assertEveryStreamClosedOnce();
        } finally {
            io.shutdownNow();
        }
    }
}
