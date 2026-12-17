package io.github.izuloom.korda.device;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.izuloom.korda.device.fixture.EchoCodecs;
import io.github.izuloom.korda.device.fixture.InMemoryAuthority;
import io.github.izuloom.korda.device.fixture.TestClock;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletionException;
import org.junit.jupiter.api.Test;

/**
 * Contract tests for {@code DEV-R02}: {@link Selection.Mode#LOCAL} authenticated incarnation
 * selection, {@link Selection.Mode#AUTO} ASCII lexical selection ({@code pc-10} before
 * {@code pc-2}), {@link Selection.Mode#FIXED}, shape validation of origin presence, foreign/expired
 * lease rejection and no fallback after approval.
 */
final class OriginLeaseTest {
    /**
     * Exercises all DEV-R02 route resolution positive and negative cases.
     */
    @Test
    void enforcesOriginLeaseBindingForLocalAutoAndFixedModes() {
        TestClock clock = new TestClock();
        InMemoryAuthority auth = new InMemoryAuthority(clock);
        Principal caller = new Principal("tenant1", "s1", clock.wallMs() + 120_000L, 0L);
        Principal foreign = new Principal("tenant1", "s2", clock.wallMs() + 120_000L, 0L);
        Capability cap = EchoCodecs.echoMethod(false, false).capability();
        Endpoint pc2 = new Endpoint("pc-2", "worker", "i-4");
        Endpoint pc10 = new Endpoint("pc-10", "worker", "i-4");

        auth.setEpochCounter("tenant1", pc2, 6L);
        Lease pc2Lease = auth.claim("tenant1", pc2, "n1", "c7", 30_000L).toCompletableFuture().join();
        assertEquals(7L, pc2Lease.epoch());
        Lease pc10Lease = auth.claim("tenant1", pc10, "n1", "c10", 30_000L).toCompletableFuture().join();
        auth.publish(caller, pc2Lease, new Manifest(pc2, List.of(cap), 1L)).toCompletableFuture().join();
        auth.publish(caller, pc10Lease, new Manifest(pc10, List.of(cap), 1L)).toCompletableFuture().join();

        // LOCAL -> pc-2; AUTO -> pc-10 (ASCII order); FIXED pc-2 -> pc-2
        assertEquals(pc2, auth.resolve(caller, Optional.of(pc2Lease),
                new Selection(Selection.Mode.LOCAL, Optional.empty()), cap).toCompletableFuture().join());
        assertEquals(pc10, auth.resolve(caller, Optional.empty(),
                new Selection(Selection.Mode.AUTO, Optional.empty()), cap).toCompletableFuture().join());
        assertEquals(pc2, auth.resolve(caller, Optional.empty(),
                new Selection(Selection.Mode.FIXED, Optional.of(pc2)), cap).toCompletableFuture().join());

        // Missing LOCAL origin or unexpected origin on AUTO/FIXED fails synchronous shape validation
        assertThrows(IllegalArgumentException.class, () -> auth.resolve(
                caller, Optional.empty(), new Selection(Selection.Mode.LOCAL, Optional.empty()), cap));
        assertThrows(IllegalArgumentException.class, () -> auth.resolve(
                caller, Optional.of(pc2Lease), new Selection(Selection.Mode.AUTO, Optional.empty()), cap));
        assertThrows(IllegalArgumentException.class, () -> auth.resolve(
                caller, Optional.of(pc2Lease), new Selection(Selection.Mode.FIXED, Optional.of(pc2)), cap));

        // Foreign caller presenting pc-2 lease -> ACCESS_DENIED
        CompletionException foreignErr = assertThrows(CompletionException.class, () -> auth.resolve(
                foreign, Optional.of(pc2Lease), new Selection(Selection.Mode.LOCAL, Optional.empty()), cap)
                .toCompletableFuture().join());
        assertEquals("ACCESS_DENIED", ((DeviceException) foreignErr.getCause()).problem().code());

        // Stale epoch on origin lease -> ACCESS_DENIED
        Lease staleEpoch = new Lease(pc2, "n1", "c7", 6L, pc2Lease.expiresMs());
        CompletionException staleErr = assertThrows(CompletionException.class, () -> auth.resolve(
                caller, Optional.of(staleEpoch), new Selection(Selection.Mode.LOCAL, Optional.empty()), cap)
                .toCompletableFuture().join());
        assertEquals("ACCESS_DENIED", ((DeviceException) staleErr.getCause()).problem().code());

        // Replace pc-10 after approval (new claim clears prior publication) -> fixed pc-10 fails OFFLINE, never falls back to pc-2
        auth.claim("tenant1", pc10, "n2", "c11", 30_000L).toCompletableFuture().join();
        CompletionException replacedErr = assertThrows(CompletionException.class, () -> auth.resolve(
                caller, Optional.empty(), new Selection(Selection.Mode.FIXED, Optional.of(pc10)), cap)
                .toCompletableFuture().join());
        assertEquals("OFFLINE", ((DeviceException) replacedErr.getCause()).problem().code());
    }
}
