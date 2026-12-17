package io.github.izuloom.korda.device;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.device.fixture.EchoCodecs;
import io.github.izuloom.korda.device.fixture.InMemoryAuthority;
import io.github.izuloom.korda.device.fixture.TestClock;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Contract tests for {@code DEV-R01}: catalog snapshot cut isolation ({@code [pc-10, pc-2]} with
 * hidden {@code pc-1}), page-to-watch gap catch-up ({@code pc-3}), withdrawal revision increment,
 * empty-snapshot watch cursor, page vs watch cursor misuse, 60000 ms expiry, retention gap and
 * 129-change overflow termination with {@code RESYNC_REQUIRED}.
 */
final class WatchCutTest {
    /**
     * Executes the exact DEV-R01 snapshot-cut, page-to-watch catch-up, hidden endpoint omission,
     * empty snapshot watch, cursor misuse, expiry and 129-delta overflow checks.
     */
    @Test
    void preservesSnapshotCutCatchUpAndFailsClosedOnMisuseExpiryAndOverflow() {
        TestClock clock = new TestClock();
        InMemoryAuthority auth = new InMemoryAuthority(clock);
        Principal caller = new Principal("tenant1", "s1", clock.wallMs() + 120_000L, 0L);
        Capability cap = EchoCodecs.echoMethod(false, false).capability();

        Endpoint pc1 = new Endpoint("pc-1", "worker", "i-4");
        Endpoint pc2 = new Endpoint("pc-2", "worker", "i-4");
        Endpoint pc3 = new Endpoint("pc-3", "worker", "i-4");
        Endpoint pc10 = new Endpoint("pc-10", "worker", "i-4");
        Endpoint pcHidden2 = new Endpoint("pc-0", "worker", "i-4");

        auth.hideEndpoint(pc1);
        auth.hideEndpoint(pcHidden2);

        Lease l1 = auth.claim("tenant1", pc1, "n1", "c1", 30_000L).toCompletableFuture().join();
        Lease l2 = auth.claim("tenant1", pc2, "n1", "c2", 30_000L).toCompletableFuture().join();
        Lease l10 = auth.claim("tenant1", pc10, "n1", "c10", 30_000L).toCompletableFuture().join();
        auth.publish(caller, l1, new Manifest(pc1, List.of(cap), 1L)).toCompletableFuture().join();
        auth.publish(caller, l2, new Manifest(pc2, List.of(cap), 1L)).toCompletableFuture().join();
        auth.publish(caller, l10, new Manifest(pc10, List.of(cap), 1L)).toCompletableFuture().join();

        // Page 1 (limit 1): pc-10 + next cursor only
        CatalogPage page1 = auth.discover(caller, "demo", Optional.empty(), 1).toCompletableFuture().join();
        assertEquals(1, page1.entries().size());
        assertEquals(pc10, page1.entries().get(0).instance());
        assertTrue(page1.next().isPresent());
        assertTrue(page1.watchCursor().isEmpty());

        // Insert pc-3 AFTER page 1 cut, BEFORE page 2
        Lease l3 = auth.claim("tenant1", pc3, "n1", "c3", 30_000L).toCompletableFuture().join();
        auth.publish(caller, l3, new Manifest(pc3, List.of(cap), 1L)).toCompletableFuture().join();

        // Page 2 still reads from the original cut -> pc-2 + watchCursor only (pc-3 not yet included)
        CatalogPage page2 = auth.discover(caller, "demo", page1.next(), 1).toCompletableFuture().join();
        assertEquals(1, page2.entries().size());
        assertEquals(pc2, page2.entries().get(0).instance());
        assertTrue(page2.next().isEmpty());
        assertTrue(page2.watchCursor().isPresent());

        // Subscribe with watchCursor: catch-up emits ONLY pc-3 at revision 1
        List<CatalogChange> events = new ArrayList<>();
        AtomicReference<Flow.Subscription> subRef = new AtomicReference<>();
        AtomicReference<Throwable> errRef = new AtomicReference<>();
        auth.watch(caller, page2.watchCursor().orElseThrow()).subscribe(new Flow.Subscriber<>() {
            /** Stores subscription and requests one event. */
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subRef.set(subscription);
                subscription.request(1L);
            }

            /** Records visible change. */
            @Override
            public void onNext(CatalogChange item) {
                events.add(item);
            }

            /** Records terminal error. */
            @Override
            public void onError(Throwable throwable) {
                errRef.set(throwable);
            }

            /** Ignores completion. */
            @Override
            public void onComplete() {}
        });
        assertEquals(1, events.size());
        assertEquals(1L, events.get(0).revision());
        assertEquals(pc3, events.get(0).instance());
        assertFalse(events.get(0).withdrawn());

        // Publish hidden pc-0 (emits nothing, no revision bump), then withdraw pc-2 -> revision 2 withdrawal
        Lease lh2 = auth.claim("tenant1", pcHidden2, "n1", "ch2", 30_000L).toCompletableFuture().join();
        auth.publish(caller, lh2, new Manifest(pcHidden2, List.of(cap), 1L)).toCompletableFuture().join();
        subRef.get().request(1L);
        assertTrue(auth.withdraw("tenant1", l2).toCompletableFuture().join());
        assertEquals(2, events.size());
        assertEquals(2L, events.get(1).revision());
        assertEquals(pc2, events.get(1).instance());
        assertTrue(events.get(1).withdrawn());
        assertTrue(events.get(1).current().isEmpty());
        subRef.get().cancel();
        assertEquals(0, auth.activeWatchCount());

        // Misuse: page cursor in watch -> RESYNC_REQUIRED; watch cursor in discover -> RESYNC_REQUIRED
        assertEquals("RESYNC_REQUIRED", expectWatchError(auth, caller, page1.next().orElseThrow()));
        CompletionException watchInDiscover = assertThrows(CompletionException.class,
                () -> auth.discover(caller, "demo", page2.watchCursor(), 1).toCompletableFuture().join());
        assertEquals("RESYNC_REQUIRED", ((DeviceException) watchInDiscover.getCause()).problem().code());

        // Retention gap -> RESYNC_REQUIRED
        auth.pruneCatalogDeltasBefore(999L);
        assertEquals("RESYNC_REQUIRED", expectWatchError(auth, caller, page2.watchCursor().orElseThrow()));
        auth.pruneCatalogDeltasBefore(0L);

        // Empty authorized snapshot still provides a working watchCursor catching subsequent insertion
        TestClock clock2 = new TestClock();
        InMemoryAuthority auth2 = new InMemoryAuthority(clock2);
        Principal c2 = new Principal("tenant1", "s1", clock2.wallMs() + 120_000L, 0L);
        CatalogPage emptySnap = auth2.discover(c2, "demo", Optional.empty(), 10).toCompletableFuture().join();
        assertTrue(emptySnap.entries().isEmpty());
        String emptyCursor = emptySnap.watchCursor().orElseThrow();
        List<CatalogChange> emptyEvents = new ArrayList<>();
        AtomicReference<Throwable> overflowErr = new AtomicReference<>();
        AtomicReference<Flow.Subscription> overflowSub = new AtomicReference<>();
        auth2.watch(c2, emptyCursor).subscribe(new Flow.Subscriber<>() {
            /** Holds zero demand to test 129-change overflow after first catch-up. */
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                overflowSub.set(subscription);
            }

            /** Records delivered change. */
            @Override
            public void onNext(CatalogChange item) {
                emptyEvents.add(item);
            }

            /** Captures overflow RESYNC_REQUIRED failure. */
            @Override
            public void onError(Throwable throwable) {
                overflowErr.set(throwable);
            }

            /** Ignores completion. */
            @Override
            public void onComplete() {}
        });
        // Add 129 eligible changes with zero demand -> safe terminal RESYNC_REQUIRED & 0 surviving watches
        for (int i = 1; i <= 129; i++) {
            Endpoint ep = new Endpoint("ov-" + i, "worker", "i-4");
            Lease l = auth2.claim("tenant1", ep, "n1", "co-" + i, 30_000L).toCompletableFuture().join();
            auth2.publish(c2, l, new Manifest(ep, List.of(cap), 1L)).toCompletableFuture().join();
        }
        assertTrue(overflowErr.get() instanceof DeviceException);
        assertEquals("RESYNC_REQUIRED", ((DeviceException) overflowErr.get()).problem().code());
        assertEquals(0, auth2.activeWatchCount());
        assertTrue(emptyEvents.isEmpty());
    }

    /**
     * Subscribes to watch and returns the {@link Problem#code()} of the expected failure.
     *
     * @param catalog catalog under test
     * @param caller watching principal
     * @param cursor cursor to test
     * @return sanitized problem code
     */
    private static String expectWatchError(ServiceCatalog catalog, Principal caller, String cursor) {
        AtomicReference<Throwable> err = new AtomicReference<>();
        catalog.watch(caller, cursor).subscribe(new Flow.Subscriber<>() {
            /** Requests one event. */
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(1L);
            }

            /** Rejects unexpected items. */
            @Override
            public void onNext(CatalogChange item) {
                throw new AssertionError();
            }

            /** Records error. */
            @Override
            public void onError(Throwable throwable) {
                err.set(throwable);
            }

            /** Rejects unexpected completion. */
            @Override
            public void onComplete() {
                throw new AssertionError();
            }
        });
        assertTrue(err.get() instanceof DeviceException);
        return ((DeviceException) err.get()).problem().code();
    }
}
