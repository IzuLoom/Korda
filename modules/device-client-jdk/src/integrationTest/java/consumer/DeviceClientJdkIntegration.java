package consumer;

import io.github.izuloom.korda.device.Ack;
import io.github.izuloom.korda.device.CallHandle;
import io.github.izuloom.korda.device.CallOptions;
import io.github.izuloom.korda.device.Capability;
import io.github.izuloom.korda.device.Codec;
import io.github.izuloom.korda.device.Decision;
import io.github.izuloom.korda.device.DeviceAuthenticator;
import io.github.izuloom.korda.device.DeviceAuthorizer;
import io.github.izuloom.korda.device.DeviceException;
import io.github.izuloom.korda.device.Dispatch;
import io.github.izuloom.korda.device.DispatchJournal;
import io.github.izuloom.korda.device.DispatchResult;
import io.github.izuloom.korda.device.Endpoint;
import io.github.izuloom.korda.device.Evidence;
import io.github.izuloom.korda.device.Lease;
import io.github.izuloom.korda.device.Method;
import io.github.izuloom.korda.device.Principal;
import io.github.izuloom.korda.device.Problem;
import io.github.izuloom.korda.device.Receipt;
import io.github.izuloom.korda.device.ReceiptReplay;
import io.github.izuloom.korda.device.Reservation;
import io.github.izuloom.korda.device.Services;
import io.github.izuloom.korda.device.TransferOffer;
import io.github.izuloom.korda.device.Verdict;
import io.github.izuloom.korda.device.jdk.Connection;
import io.github.izuloom.korda.device.jdk.ConnectionEvent;
import io.github.izuloom.korda.device.jdk.CredentialProvider;
import io.github.izuloom.korda.device.jdk.DeviceConnector;
import io.github.izuloom.korda.device.jdk.Profile;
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

/**
 * External integration probe exercising {@code io.github.izuloom.korda:device-client-jdk} public
 * contract validation, event demand enforcement, and closed-lifecycle isolation.
 */
public final class DeviceClientJdkIntegration {

    /** Prevents instantiation of this integration probe. */
    private DeviceClientJdkIntegration() {}

    /**
     * Runs external integration checks verifying public types, profile constraints, redirect
     * rejection, event publisher single-subscriber semantics, and clean drain without I/O.
     *
     * @param args unused CLI arguments
     * @throws Exception if any assertion fails
     */
    public static void main(String[] args) throws Exception {
        Endpoint ep = new Endpoint("pc-2", "worker", "i-4");
        Profile profile = new Profile(URI.create("wss://localhost:8443/korda/device/v1"), ep, 65_536, 64);
        if (!"Profile".equals(profile.toString())) {
            throw new AssertionError("Profile toString must be sanitized");
        }
        ConnectionEvent ev = new ConnectionEvent(Connection.Status.OFFLINE, 0L, "OK");
        if (!"ConnectionEvent".equals(ev.toString())) {
            throw new AssertionError("ConnectionEvent toString must be sanitized");
        }

        // Redirect-enabled HttpClient must be rejected before I/O.
        HttpClient badHttp = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.ALWAYS).build();
        ScheduledExecutorService timers = Executors.newScheduledThreadPool(1);
        try {
            try {
                new DeviceConnector(badHttp, stubCreds(), stubAuth(), stubAuthz(), stubJournal(), stubReplay(),
                        timers, timers, Clock.fixed(Instant.ofEpochMilli(1_800_000_000_000L), ZoneOffset.UTC));
                throw new AssertionError("Redirect-enabled HttpClient must be rejected");
            } catch (IllegalArgumentException expected) {
                // Expected.
            }

            HttpClient okHttp = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
            DeviceConnector connector = new DeviceConnector(
                    okHttp, stubCreds(), stubAuth(), stubAuthz(), stubJournal(), stubReplay(),
                    timers, timers, Clock.fixed(Instant.ofEpochMilli(1_800_000_000_000L), ZoneOffset.UTC));

            // Single-subscriber events publisher must reject a second subscriber.
            Flow.Publisher<ConnectionEvent> pub = connector.events();
            AtomicReference<Throwable> secondError = new AtomicReference<>();
            pub.subscribe(new NoopSubscriber());
            pub.subscribe(new ErrorCapturingSubscriber(secondError));
            if (!(secondError.get() instanceof IllegalStateException)) {
                throw new AssertionError("Second subscriber must receive IllegalStateException");
            }

            Services services = new Services();
            Method<String, String> echo = new Method<>(
                    "demo", "echo", 1, "demo.read", 4, false, false,
                    new DummyCodec("demo.input"), new DummyCodec("demo.output"));
            services.register(echo, (ctx, in) -> CompletableFuture.completedFuture(in));
            connector.register(services);
            connector.drain(Duration.ZERO).toCompletableFuture().get(5, TimeUnit.SECONDS);
            System.out.println("DEVICE_CLIENT_JDK_INTEGRATION_OK");
        } finally {
            timers.shutdownNow();
        }
    }

    /** Creates a minimal credential provider stub. */
    private static CredentialProvider stubCreds() {
        return ep -> CompletableFuture.completedFuture(new Evidence("t1", "tok".getBytes(StandardCharsets.UTF_8)));
    }

    /** Creates a minimal authenticator stub. */
    private static DeviceAuthenticator stubAuth() {
        return new DeviceAuthenticator() {
            /** Authenticates handshake proof. */
            @Override
            public CompletionStage<Principal> authenticate(Evidence evidence) {
                evidence.close();
                return CompletableFuture.completedFuture(new Principal("t", "s", 1_900_000_000_000L, 0L));
            }

            /** Resolves grant reference. */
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

    /** Creates a minimal authorizer stub. */
    private static DeviceAuthorizer stubAuthz() {
        return new DeviceAuthorizer() {
            /** Decides invocation authorization. */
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

            /** Decides cancellation authorization. */
            @Override
            public CompletionStage<Decision> decideCancellation(Dispatch original, String reason) {
                return CompletableFuture.completedFuture(new Decision(Verdict.ALLOW, "p1", 1_900_000_000_000L, "dc1"));
            }
        };
    }

    /** Creates a minimal dispatch journal stub. */
    private static DispatchJournal stubJournal() {
        return new DispatchJournal() {
            /** Joins delivery. */
            @Override
            public CompletionStage<Reservation> joinDelivery(Lease owner, Dispatch downstream) {
                return CompletableFuture.completedFuture(
                        new Reservation("1111111111111111111111111111111111111111111111111111111111111111", downstream.digest(), owner.epoch(), Reservation.State.NEW, Optional.empty()));
            }

            /** Observes reservation. */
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

            /** Rejects reservation before consume. */
            @Override
            public CompletionStage<Boolean> rejectBeforeConsume(Reservation reservation, Lease owner, Problem failure) {
                return CompletableFuture.completedFuture(Boolean.TRUE);
            }
        };
    }

    /** Creates a minimal receipt replay stub. */
    private static ReceiptReplay stubReplay() {
        return new ReceiptReplay() {
            /** Returns empty pending list. */
            @Override
            public CompletionStage<List<Ack>> pending(Endpoint instance) {
                return CompletableFuture.completedFuture(List.of());
            }

            /** Prepares receipt upper bound. */
            @Override
            public CompletionStage<Long> prepare(Lease delivery, Receipt receipt) {
                return CompletableFuture.completedFuture(receipt.seq());
            }

            /** Reconciles snapshot. */
            @Override
            public CompletionStage<Void> reconcile(Lease delivery, List<Ack> observed, boolean refreshRequired) {
                return CompletableFuture.completedFuture(null);
            }
        };
    }

    /** Minimal test codec. */
    private static final class DummyCodec implements Codec<String> {
        private final String schemaId;

        /** Creates a dummy codec with the given schema ID. */
        DummyCodec(String schemaId) {
            this.schemaId = schemaId;
        }

        /** Returns schema ID. */
        @Override
        public String schemaId() {
            return schemaId;
        }

        /** Encodes string. */
        @Override
        public byte[] encode(String value) {
            return "{\"v\":\"ok\"}".getBytes(StandardCharsets.UTF_8);
        }

        /** Decodes string. */
        @Override
        public String decode(byte[] payload) {
            return "ok";
        }
    }

    /** No-op subscriber requesting one event. */
    private static final class NoopSubscriber implements Flow.Subscriber<ConnectionEvent> {
        /** Requests one event on subscribe. */
        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            subscription.request(1L);
        }

        /** Ignores delivered events. */
        @Override
        public void onNext(ConnectionEvent item) {}

        /** Ignores errors. */
        @Override
        public void onError(Throwable throwable) {}

        /** Ignores completion. */
        @Override
        public void onComplete() {}
    }

    /** Subscriber capturing onError for single-subscriber contract assertions. */
    private static final class ErrorCapturingSubscriber implements Flow.Subscriber<ConnectionEvent> {
        private final AtomicReference<Throwable> sink;

        /** Creates an error-capturing subscriber. */
        ErrorCapturingSubscriber(AtomicReference<Throwable> sink) {
            this.sink = sink;
        }

        /** Accepts subscription. */
        @Override
        public void onSubscribe(Flow.Subscription subscription) {}

        /** Rejects unexpected items. */
        @Override
        public void onNext(ConnectionEvent item) {}

        /** Stores delivered error. */
        @Override
        public void onError(Throwable throwable) {
            sink.set(throwable);
        }

        /** Ignores completion. */
        @Override
        public void onComplete() {}
    }
}
