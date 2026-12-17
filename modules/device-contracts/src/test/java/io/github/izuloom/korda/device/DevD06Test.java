package io.github.izuloom.korda.device;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.device.fixture.EchoCodecs;
import io.github.izuloom.korda.device.fixture.InMemoryAuthority;
import io.github.izuloom.korda.device.fixture.TestClock;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Contract tests for {@code DEV-D06}: 101 eligible instances + 1 forbidden instance pagination
 * (100 then 1), exact lexical ordering, zero hidden entry/count leakage, cursor invalidation on
 * policy change, subject mismatch and 60s expiry ({@code RESYNC_REQUIRED}), limit 0/101 rejection,
 * empty catalog and withdrawal idempotency.
 */
final class DevD06Test {
    /**
     * Publishes 101 visible endpoints and 1 hidden endpoint, paginates with limits 100 then 1,
     * verifies exact lexical ordering and invalidates cursors on policy change, subject change and
     * 60-second expiry.
     */
    @Test
    void paginates101VisibleInstancesHidesForbiddenAndInvalidatesStaleCursors() {
        TestClock clock = new TestClock();
        InMemoryAuthority auth = new InMemoryAuthority(clock);
        Principal caller = new Principal("tenant1", "s1", clock.wallMs() + 120_000L, 0L);
        Principal otherCaller = new Principal("tenant1", "s2", clock.wallMs() + 120_000L, 0L);
        Capability cap = EchoCodecs.echoMethod(false, false).capability();

        // Limit bounds 0 and 101 fail synchronously
        assertThrows(IllegalArgumentException.class,
                () -> auth.discover(caller, "demo", Optional.empty(), 0));
        assertThrows(IllegalArgumentException.class,
                () -> auth.discover(caller, "demo", Optional.empty(), 101));

        // Empty visible catalog still produces watchCursor on terminal page
        CatalogPage empty = auth.discover(caller, "demo", Optional.empty(), 10).toCompletableFuture().join();
        assertTrue(empty.entries().isEmpty());
        assertTrue(empty.next().isEmpty());
        assertTrue(empty.watchCursor().isPresent());

        // Publish 101 visible endpoints + 1 hidden endpoint
        Endpoint hidden = new Endpoint("dev-000-hidden", "worker", "i-1");
        auth.hideEndpoint(hidden);
        Lease hiddenLease = auth.claim("tenant1", hidden, "n1", "c-hid", 30_000L).toCompletableFuture().join();
        auth.publish(caller, hiddenLease, new Manifest(hidden, List.of(cap), 1L)).toCompletableFuture().join();

        Lease firstLease = null;
        for (int i = 1; i <= 101; i++) {
            String devId = String.format("dev-%03d", i);
            Endpoint ep = new Endpoint(devId, "worker", "i-1");
            Lease lease = auth.claim("tenant1", ep, "n1", "c-" + i, 30_000L).toCompletableFuture().join();
            if (i == 1) {
                firstLease = lease;
            }
            auth.publish(caller, lease, new Manifest(ep, List.of(cap), 1L)).toCompletableFuture().join();
            // Duplicate exact publication is suppressed idempotently
            auth.publish(caller, lease, new Manifest(ep, List.of(cap), 1L)).toCompletableFuture().join();
        }

        CatalogPage p1 = auth.discover(caller, "demo", Optional.empty(), 100).toCompletableFuture().join();
        assertEquals(100, p1.entries().size());
        assertTrue(p1.next().isPresent());
        assertTrue(p1.watchCursor().isEmpty());

        CatalogPage p2 = auth.discover(caller, "demo", p1.next(), 100).toCompletableFuture().join();
        assertEquals(1, p2.entries().size());
        assertTrue(p2.next().isEmpty());
        assertTrue(p2.watchCursor().isPresent());

        List<String> allIds = new ArrayList<>();
        Set<Endpoint> unique = new HashSet<>();
        for (Manifest m : p1.entries()) {
            allIds.add(m.instance().deviceId());
            assertTrue(unique.add(m.instance()));
        }
        for (Manifest m : p2.entries()) {
            allIds.add(m.instance().deviceId());
            assertTrue(unique.add(m.instance()));
        }
        assertEquals(101, allIds.size());
        assertFalse(allIds.contains("dev-000-hidden"));
        for (int i = 1; i < allIds.size(); i++) {
            assertTrue(allIds.get(i - 1).compareTo(allIds.get(i)) < 0);
        }

        // Altering subject on watch replay fails with RESYNC_REQUIRED
        assertEquals("RESYNC_REQUIRED", watchTerminalCode(auth, otherCaller, p2.watchCursor().orElseThrow()));

        // Advancing 60000 ms expires cursor -> RESYNC_REQUIRED
        clock.advanceMs(60_000L);
        CompletionException expiredPage = assertThrows(CompletionException.class,
                () -> auth.discover(caller, "demo", p1.next(), 100).toCompletableFuture().join());
        assertEquals("RESYNC_REQUIRED", ((DeviceException) expiredPage.getCause()).problem().code());
        assertEquals("RESYNC_REQUIRED", watchTerminalCode(auth, caller, p2.watchCursor().orElseThrow()));

        // Policy version change invalidates fresh page cursor
        TestClock clock2 = new TestClock();
        InMemoryAuthority auth2 = new InMemoryAuthority(clock2);
        Principal c2 = new Principal("tenant1", "s1", clock2.wallMs() + 120_000L, 0L);
        for (int i = 1; i <= 2; i++) {
            Endpoint ep = new Endpoint("dev-" + i, "worker", "i-1");
            Lease l = auth2.claim("tenant1", ep, "n1", "c-" + i, 30_000L).toCompletableFuture().join();
            auth2.publish(c2, l, new Manifest(ep, List.of(cap), 1L)).toCompletableFuture().join();
        }
        CatalogPage first = auth2.discover(c2, "demo", Optional.empty(), 1).toCompletableFuture().join();
        auth2.setPolicyVersion("pol-2");
        CompletionException policyChanged = assertThrows(CompletionException.class,
                () -> auth2.discover(c2, "demo", first.next(), 1).toCompletableFuture().join());
        assertEquals("RESYNC_REQUIRED", ((DeviceException) policyChanged.getCause()).problem().code());

        // Withdrawal idempotency: first withdraw true, second false
        assertTrue(auth.withdraw("tenant1", firstLease).toCompletableFuture().join());
        assertFalse(auth.withdraw("tenant1", firstLease).toCompletableFuture().join());
    }

    /**
     * Subscribes to {@link ServiceCatalog#watch} with one demand and returns the error code of the
     * expected {@link DeviceException}.
     *
     * @param catalog catalog under test
     * @param caller watching principal
     * @param cursor cursor token to test
     * @return sanitized {@link Problem#code()}
     */
    private static String watchTerminalCode(ServiceCatalog catalog, Principal caller, String cursor) {
        AtomicReference<Throwable> err = new AtomicReference<>();
        catalog.watch(caller, cursor).subscribe(new Flow.Subscriber<>() {
            /** Requests one element. */
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(1L);
            }

            /** Rejects unexpected change delivery. */
            @Override
            public void onNext(CatalogChange item) {
                throw new AssertionError("Expected RESYNC_REQUIRED, saw change");
            }

            /** Captures terminal failure. */
            @Override
            public void onError(Throwable throwable) {
                err.set(throwable);
            }

            /** Rejects unexpected normal completion. */
            @Override
            public void onComplete() {
                throw new AssertionError("Expected error, not completion");
            }
        });
        assertTrue(err.get() instanceof DeviceException, "Expected DeviceException, saw " + err.get());
        return ((DeviceException) err.get()).problem().code();
    }
}
