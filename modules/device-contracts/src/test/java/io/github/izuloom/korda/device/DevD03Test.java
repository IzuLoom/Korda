package io.github.izuloom.korda.device;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.device.fixture.EchoCodecs;
import io.github.izuloom.korda.device.fixture.InMemoryAuthority;
import io.github.izuloom.korda.device.fixture.TestClock;
import io.github.izuloom.korda.device.internal.GrantRules;
import io.github.izuloom.korda.device.internal.IntentDigest;
import io.github.izuloom.korda.device.internal.ProofGuard;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

/**
 * Contract tests for {@code DEV-D03}: expiry, scope/target mismatch, missing principal, revocation
 * after reserve, policy change before consume, ALLOW/DENY/APPROVAL_REQUIRED verdicts, and 1000-run
 * concurrent {@link Evidence#credential()} vs {@link Evidence#close()} barrier race.
 */
final class DevD03Test {
    /**
     * Activates each of the five DEV-D03 denial conditions independently and verifies zero consumed
     * effects and denial on replay, plus separate {@link Verdict#ALLOW} and
     * {@link Verdict#APPROVAL_REQUIRED} verdicts.
     */
    @Test
    void deniesUnsafeExpiredRevokedOrPolicyChangedAuthority() {
        Endpoint ep = new Endpoint("pc-2", "worker", "i-4");
        Capability cap = EchoCodecs.echoMethod(false, false).capability();
        byte[] input = "{\"text\":\"ok\"}".getBytes(StandardCharsets.UTF_8);
        String digest = IntentDigest.dispatchDigest("s1", ep, cap, input);

        // 1. Advancing wall time to expiry denies admission
        {
            TestClock clock = new TestClock();
            InMemoryAuthority auth = new InMemoryAuthority(clock);
            Principal p = new Principal("tenant1", "s1", clock.wallMs() + 5_000L, 0L);
            CallOptions opts = new CallOptions("r1", "k1", clock.wallMs() + 10_000L, "t1", "g1");
            auth.registerGrant("g1", p, ep, cap);
            Lease lease = auth.claim("tenant1", ep, "n1", "c1", 30_000L).toCompletableFuture().join();
            Decision allow = auth.decide(p, cap, ep, opts, digest).toCompletableFuture().join();
            assertEquals(Verdict.ALLOW, allow.verdict());
            clock.advanceMs(5_000L);
            assertThrows(DeviceException.class,
                    () -> GrantRules.requireAdmissible(p, 0L, "pol-1", lease, allow, opts, clock.wallMs()));
            assertEquals(Verdict.DENY, auth.decide(p, cap, ep, opts, digest).toCompletableFuture().join().verdict());
            assertEquals(0, auth.totalConsumeWinners());
        }

        // 2. Changing scope or target denies resolve and decide
        {
            TestClock clock = new TestClock();
            InMemoryAuthority auth = new InMemoryAuthority(clock);
            Principal p = new Principal("tenant1", "s1", clock.wallMs() + 60_000L, 0L);
            CallOptions opts = new CallOptions("r2", "k2", clock.wallMs() + 10_000L, "t2", "g2");
            auth.registerGrant("g2", p, ep, cap);
            Capability wrongScope = new Capability(
                    "demo", "echo", 1, "demo.admin", 4, false, false, "demo.input", "demo.output");
            Endpoint wrongTarget = new Endpoint("pc-9", "worker", "i-4");
            assertEquals(Verdict.DENY, auth.decide(p, wrongScope, ep, opts, digest).toCompletableFuture().join().verdict());
            assertEquals(Verdict.DENY, auth.decide(p, cap, wrongTarget, opts, digest).toCompletableFuture().join().verdict());
            CompletionException ce = assertThrows(CompletionException.class,
                    () -> auth.resolve("g2", wrongTarget, cap).toCompletableFuture().join());
            assertEquals("ACCESS_DENIED", ((DeviceException) ce.getCause()).problem().code());
        }

        // 3. Withholding principal (unknown grant / credential) denies
        {
            TestClock clock = new TestClock();
            InMemoryAuthority auth = new InMemoryAuthority(clock);
            try (Evidence unknown = new Evidence("conn-x", "synthetic-secret".getBytes(StandardCharsets.UTF_8))) {
                CompletionException ce = assertThrows(CompletionException.class,
                        () -> auth.authenticate(unknown).toCompletableFuture().join());
                assertEquals("ACCESS_DENIED", ((DeviceException) ce.getCause()).problem().code());
            }
        }

        // 4. Revoking after reserve vetoes consume and replay
        {
            TestClock clock = new TestClock();
            InMemoryAuthority auth = new InMemoryAuthority(clock);
            Principal p = new Principal("tenant1", "s1", clock.wallMs() + 60_000L, 0L);
            CallOptions opts = new CallOptions("r4", "k4", clock.wallMs() + 10_000L, "t4", "g4");
            auth.registerGrant("g4", p, ep, cap);
            Lease lease = auth.claim("tenant1", ep, "n1", "c4", 30_000L).toCompletableFuture().join();
            Decision decision = auth.decide(p, cap, ep, opts, digest).toCompletableFuture().join();
            assertEquals(Verdict.ALLOW, decision.verdict());
            Dispatch dispatch = new Dispatch(p, ep, cap, opts, digest, input, 0);
            Reservation res = auth.reserve(lease, dispatch).toCompletableFuture().join();
            auth.revoke(p).toCompletableFuture().join();
            // Repeated revoke of same revision has single effect
            auth.revoke(p).toCompletableFuture().join();
            assertFalse(auth.consume(res, lease, decision).toCompletableFuture().join());
            assertEquals(0, auth.totalConsumeWinners());
            CompletionException replayErr = assertThrows(CompletionException.class,
                    () -> auth.observe(dispatch).toCompletableFuture().join());
            assertEquals("ACCESS_DENIED", ((DeviceException) replayErr.getCause()).problem().code());
        }

        // 5. Policy change before consume vetoes cached decision
        {
            TestClock clock = new TestClock();
            InMemoryAuthority auth = new InMemoryAuthority(clock);
            Principal p = new Principal("tenant1", "s1", clock.wallMs() + 60_000L, 0L);
            CallOptions opts = new CallOptions("r5", "k5", clock.wallMs() + 10_000L, "t5", "g5");
            auth.registerGrant("g5", p, ep, cap);
            Lease lease = auth.claim("tenant1", ep, "n1", "c5", 30_000L).toCompletableFuture().join();
            Decision cached = auth.decide(p, cap, ep, opts, digest).toCompletableFuture().join();
            Dispatch dispatch = new Dispatch(p, ep, cap, opts, digest, input, 0);
            Reservation res = auth.reserve(lease, dispatch).toCompletableFuture().join();
            auth.setPolicyVersion("pol-2");
            assertFalse(auth.consume(res, lease, cached).toCompletableFuture().join());
            assertEquals(0, auth.totalConsumeWinners());
        }

        // 6. APPROVAL_REQUIRED pauses before any effect
        {
            TestClock clock = new TestClock();
            InMemoryAuthority auth = new InMemoryAuthority(clock);
            auth.setInvokeVerdict(Verdict.APPROVAL_REQUIRED);
            Principal p = new Principal("tenant1", "s1", clock.wallMs() + 60_000L, 0L);
            CallOptions opts = new CallOptions("r6", "k6", clock.wallMs() + 10_000L, "t6", "g6");
            auth.registerGrant("g6", p, ep, cap);
            Lease lease = auth.claim("tenant1", ep, "n1", "c6", 30_000L).toCompletableFuture().join();
            Decision approval = auth.decide(p, cap, ep, opts, digest).toCompletableFuture().join();
            assertEquals(Verdict.APPROVAL_REQUIRED, approval.verdict());
            DeviceException ex = assertThrows(DeviceException.class,
                    () -> GrantRules.requireAdmissible(p, 0L, "pol-1", lease, approval, opts, clock.wallMs()));
            assertEquals("APPROVAL_REQUIRED", ex.problem().code());
        }
    }

    /**
     * Races {@link Evidence#credential()} against {@link Evidence#close()} behind a barrier 1000
     * times, asserting every read returns either an intact pre-close copy or throws
     * {@link IllegalStateException}, never a partial buffer, and that {@link Evidence#transportId()}
     * remains available after close while {@code toString()} omits both fields.
     *
     * @throws Exception if executor tasks fail unexpectedly
     */
    @Test
    void racesEvidenceCredentialReadAgainstClose1000Times() throws Exception {
        byte[] secret = new byte[256];
        for (int i = 0; i < secret.length; i++) {
            secret[i] = (byte) ((i % 251) + 1);
        }
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int trial = 0; trial < 1_000; trial++) {
                byte[] inputCopy = secret.clone();
                Evidence evidence = new Evidence("conn-proof", inputCopy);
                ProofGuard.erase(inputCopy);
                assertEquals("Evidence", evidence.toString());

                CyclicBarrier barrier = new CyclicBarrier(2);
                Future<byte[]> reader = pool.submit(() -> {
                    barrier.await();
                    try {
                        return evidence.credential();
                    } catch (IllegalStateException closed) {
                        return null;
                    }
                });
                Future<Void> closer = pool.submit(() -> {
                    barrier.await();
                    evidence.close();
                    evidence.close(); // idempotent
                    return null;
                });
                closer.get();
                byte[] observed = reader.get();
                if (observed != null) {
                    try {
                        assertArrayEquals(secret, observed);
                    } finally {
                        ProofGuard.erase(observed);
                    }
                }
                assertEquals("conn-proof", evidence.transportId());
                assertThrows(IllegalStateException.class, evidence::credential);
            }
        } finally {
            pool.shutdownNow();
            ProofGuard.erase(secret);
        }
    }
}
