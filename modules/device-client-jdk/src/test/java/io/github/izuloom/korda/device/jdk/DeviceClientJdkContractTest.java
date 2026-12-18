package io.github.izuloom.korda.device.jdk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.device.Ack;
import io.github.izuloom.korda.device.CallOptions;
import io.github.izuloom.korda.device.Capability;
import io.github.izuloom.korda.device.Decision;
import io.github.izuloom.korda.device.DeviceAuthenticator;
import io.github.izuloom.korda.device.DeviceAuthorizer;
import io.github.izuloom.korda.device.Dispatch;
import io.github.izuloom.korda.device.DispatchJournal;
import io.github.izuloom.korda.device.DispatchResult;
import io.github.izuloom.korda.device.Endpoint;
import io.github.izuloom.korda.device.Evidence;
import io.github.izuloom.korda.device.Lease;
import io.github.izuloom.korda.device.Principal;
import io.github.izuloom.korda.device.Problem;
import io.github.izuloom.korda.device.Receipt;
import io.github.izuloom.korda.device.ReceiptReplay;
import io.github.izuloom.korda.device.Reservation;
import io.github.izuloom.korda.device.Services;
import io.github.izuloom.korda.device.Verdict;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Contract tests covering every public declaration of {@code io.github.izuloom.korda.device.jdk}
 * ({@link Profile}, {@link CredentialProvider}, {@link Connection}, {@link Connection.Status},
 * {@link ConnectionEvent}, and {@link DeviceConnector}).
 */
final class DeviceClientJdkContractTest {

    /** Verifies Profile URI, range, equality, and sanitized toString invariants. */
    @Test
    void profileValidationAndSanitization() {
        Endpoint ep = new Endpoint("pc-2", "worker", "i-4");
        URI valid = URI.create("wss://localhost:8443/korda/device/v1");
        Profile p1 = new Profile(valid, ep, 65_536, 64);
        Profile p2 = new Profile(valid, ep, 65_536, 64);
        assertEquals(p1, p2);
        assertEquals(p1.hashCode(), p2.hashCode());
        assertEquals("Profile", p1.toString());
        assertNotEquals(p1, new Profile(valid, ep, 8_192, 64));
        assertNotEquals(p1, new Profile(valid, ep, 65_536, 1));

        assertThrows(NullPointerException.class, () -> new Profile(null, ep, 8_192, 1));
        assertThrows(NullPointerException.class, () -> new Profile(valid, null, 8_192, 1));
        assertThrows(IllegalArgumentException.class, () -> new Profile(URI.create("ws://localhost:8443/v1"), ep, 8_192, 1));
        assertThrows(IllegalArgumentException.class, () -> new Profile(URI.create("https://localhost:8443/v1"), ep, 8_192, 1));
        assertThrows(IllegalArgumentException.class, () -> new Profile(URI.create("wss://user:pass@localhost/v1"), ep, 8_192, 1));
        assertThrows(IllegalArgumentException.class, () -> new Profile(URI.create("wss://localhost/v1?token=abc"), ep, 8_192, 1));
        assertThrows(IllegalArgumentException.class, () -> new Profile(URI.create("wss://localhost/v1#frag"), ep, 8_192, 1));
        assertThrows(IllegalArgumentException.class, () -> new Profile(URI.create("wss://localhost/v1/../v2"), ep, 8_192, 1));
        assertThrows(IllegalArgumentException.class, () -> new Profile(URI.create("wss://localhost/v1/token=abc"), ep, 8_192, 1));
        assertThrows(IllegalArgumentException.class, () -> new Profile(valid, ep, 8_191, 1));
        assertThrows(IllegalArgumentException.class, () -> new Profile(valid, ep, 65_537, 1));
        assertThrows(IllegalArgumentException.class, () -> new Profile(valid, ep, 8_192, 0));
        assertThrows(IllegalArgumentException.class, () -> new Profile(valid, ep, 8_192, 65));
    }

    /** Verifies ConnectionEvent validation, Connection.Status values, and sanitized toString. */
    @Test
    void connectionEventAndStatusContracts() {
        assertEquals(8, Connection.Status.values().length);
        assertEquals(Connection.Status.ONLINE, Connection.Status.valueOf("ONLINE"));
        ConnectionEvent e1 = new ConnectionEvent(Connection.Status.OFFLINE, 0L, "OK");
        ConnectionEvent e2 = new ConnectionEvent(Connection.Status.OFFLINE, 0L, "OK");
        assertEquals(e1, e2);
        assertEquals(e1.hashCode(), e2.hashCode());
        assertEquals("ConnectionEvent", e1.toString());
        assertThrows(NullPointerException.class, () -> new ConnectionEvent(null, 0L, "OK"));
        assertThrows(NullPointerException.class, () -> new ConnectionEvent(Connection.Status.OFFLINE, 0L, null));
        assertThrows(IllegalArgumentException.class, () -> new ConnectionEvent(Connection.Status.OFFLINE, -1L, "OK"));
        assertThrows(IllegalArgumentException.class, () -> new ConnectionEvent(Connection.Status.OFFLINE, 0L, ""));
        assertThrows(IllegalArgumentException.class, () -> new ConnectionEvent(Connection.Status.OFFLINE, 0L, "bad/code"));
    }

    /** Verifies DeviceConnector constructor null/redirect checks, register/connect ordering, and drain validation. */
    @Test
    void connectorLifecycleAndDrainValidation() throws Exception {
        ScheduledExecutorService timers = Executors.newScheduledThreadPool(1);
        HttpClient noRedir = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        HttpClient withRedir = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build();
        Clock clock = Clock.fixed(Instant.ofEpochMilli(1_800_000_000_000L), ZoneOffset.UTC);
        CredentialProvider creds = ep -> CompletableFuture.completedFuture(
                new Evidence("t1", "tok".getBytes(StandardCharsets.UTF_8)));

        try {
            assertThrows(IllegalArgumentException.class, () -> new DeviceConnector(
                    withRedir, creds, dummyAuth(), dummyAuthz(), dummyJournal(), dummyReplay(), timers, timers, clock));
            assertThrows(NullPointerException.class, () -> new DeviceConnector(
                    null, creds, dummyAuth(), dummyAuthz(), dummyJournal(), dummyReplay(), timers, timers, clock));

            DeviceConnector connector = new DeviceConnector(
                    noRedir, creds, dummyAuth(), dummyAuthz(), dummyJournal(), dummyReplay(), timers, timers, clock);

            Profile profile = new Profile(URI.create("wss://localhost:8443/v1"), new Endpoint("d", "a", "i"), 8_192, 4);
            assertThrows(IllegalStateException.class, () -> connector.connect(profile));

            connector.register(new Services());
            assertThrows(IllegalStateException.class, () -> connector.register(new Services()));
            assertThrows(NullPointerException.class, () -> connector.drain(null));
            assertThrows(IllegalArgumentException.class, () -> connector.drain(Duration.ofMillis(-1)));
            assertThrows(IllegalArgumentException.class, () -> connector.drain(Duration.ofMillis(60_001)));
            assertThrows(IllegalArgumentException.class, () -> connector.drain(Duration.ofNanos(1_500_000)));

            // Verify events() demand checks: nonpositive demand emits IllegalArgumentException.
            AtomicReference<Throwable> demandErr = new AtomicReference<>();
            connector.events().subscribe(new Flow.Subscriber<>() {
                /** Sends invalid zero demand. */
                @Override
                public void onSubscribe(Flow.Subscription subscription) {
                    subscription.request(0L);
                }

                /** Rejects unexpected items. */
                @Override
                public void onNext(ConnectionEvent item) {}

                /** Captures demand error. */
                @Override
                public void onError(Throwable throwable) {
                    demandErr.set(throwable);
                }

                /** Ignores completion. */
                @Override
                public void onComplete() {}
            });
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (demandErr.get() == null && System.nanoTime() < deadline) {
                Thread.sleep(5);
            }
            assertTrue(demandErr.get() instanceof IllegalArgumentException);

            // Repeated drain and close share one terminal stage.
            CompletionStage<Void> d1 = connector.drain(Duration.ZERO);
            CompletionStage<Void> d2 = connector.drain(Duration.ofSeconds(1));
            connector.close();
            d1.toCompletableFuture().get(5, TimeUnit.SECONDS);
            d2.toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertThrows(IllegalStateException.class, () -> connector.connect(profile));
        } finally {
            timers.shutdownNow();
        }
    }

    /** Creates a dummy authenticator for constructor checks. */
    private static DeviceAuthenticator dummyAuth() {
        return new DeviceAuthenticator() {
            /** Authenticates proof. */
            @Override
            public CompletionStage<Principal> authenticate(Evidence evidence) {
                evidence.close();
                return CompletableFuture.completedFuture(new Principal("t", "s", 1_900_000_000_000L, 0L));
            }

            /** Resolves grant. */
            @Override
            public CompletionStage<Principal> resolve(String grantRef, Endpoint target, Capability method) {
                return CompletableFuture.completedFuture(new Principal("t", "s", 1_900_000_000_000L, 0L));
            }

            /** Revokes principal. */
            @Override
            public CompletionStage<Void> revoke(Principal principal) {
                return CompletableFuture.completedFuture(null);
            }
        };
    }

    /** Creates a dummy authorizer for constructor checks. */
    private static DeviceAuthorizer dummyAuthz() {
        return new DeviceAuthorizer() {
            /** Decides invocation. */
            @Override
            public CompletionStage<Decision> decide(
                    Principal principal, Capability method, Endpoint target, CallOptions options, String digest) {
                return CompletableFuture.completedFuture(new Decision(Verdict.ALLOW, "p1", 1_900_000_000_000L, "d1"));
            }

            /** Issues downstream options. */
            @Override
            public CompletionStage<CallOptions> issueDownstream(
                    Dispatch original, Lease owner, Reservation reservation, Decision decision, String downstreamRequestId) {
                return CompletableFuture.completedFuture(original.options());
            }

            /** Decides cancellation. */
            @Override
            public CompletionStage<Decision> decideCancellation(Dispatch original, String reason) {
                return CompletableFuture.completedFuture(new Decision(Verdict.ALLOW, "p1", 1_900_000_000_000L, "dc1"));
            }
        };
    }

    /** Creates a dummy dispatch journal for constructor checks. */
    private static DispatchJournal dummyJournal() {
        return new DispatchJournal() {
            /** Joins delivery. */
            @Override
            public CompletionStage<Reservation> joinDelivery(Lease owner, Dispatch downstream) {
                return CompletableFuture.completedFuture(
                        new Reservation("1111111111111111111111111111111111111111111111111111111111111111", downstream.digest(), owner.epoch(), Reservation.State.NEW, Optional.empty()));
            }

            /** Observes dispatch. */
            @Override
            public CompletionStage<Reservation> observe(Dispatch request) {
                return CompletableFuture.completedFuture(
                        new Reservation("1111111111111111111111111111111111111111111111111111111111111111", request.digest(), 1L, Reservation.State.IN_FLIGHT, Optional.empty()));
            }

            /** Reserves dispatch. */
            @Override
            public CompletionStage<Reservation> reserve(Lease owner, Dispatch request) {
                return joinDelivery(owner, request);
            }

            /** Consumes reservation. */
            @Override
            public CompletionStage<Boolean> consume(Reservation reservation, Lease owner, Decision decision) {
                return CompletableFuture.completedFuture(Boolean.TRUE);
            }

            /** Completes reservation. */
            @Override
            public CompletionStage<Void> complete(Reservation reservation, DispatchResult result) {
                return CompletableFuture.completedFuture(null);
            }

            /** Rejects reservation. */
            @Override
            public CompletionStage<Boolean> rejectBeforeConsume(Reservation reservation, Lease owner, Problem failure) {
                return CompletableFuture.completedFuture(Boolean.TRUE);
            }
        };
    }

    /** Creates a dummy receipt replay for constructor checks. */
    private static ReceiptReplay dummyReplay() {
        return new ReceiptReplay() {
            /** Returns empty pending list. */
            @Override
            public CompletionStage<List<Ack>> pending(Endpoint instance) {
                return CompletableFuture.completedFuture(List.of());
            }

            /** Returns receipt sequence. */
            @Override
            public CompletionStage<Long> prepare(Lease delivery, Receipt receipt) {
                return CompletableFuture.completedFuture(receipt.seq());
            }

            /** Completes reconciliation. */
            @Override
            public CompletionStage<Void> reconcile(Lease delivery, List<Ack> observed, boolean refreshRequired) {
                return CompletableFuture.completedFuture(null);
            }
        };
    }
}
