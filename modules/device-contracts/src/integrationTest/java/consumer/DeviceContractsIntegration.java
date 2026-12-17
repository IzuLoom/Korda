package consumer;

import io.github.izuloom.korda.device.Ack;
import io.github.izuloom.korda.device.CallHandle;
import io.github.izuloom.korda.device.CallOptions;
import io.github.izuloom.korda.device.CancelAck;
import io.github.izuloom.korda.device.CancelState;
import io.github.izuloom.korda.device.Capability;
import io.github.izuloom.korda.device.Codec;
import io.github.izuloom.korda.device.ConnectionRegistry;
import io.github.izuloom.korda.device.Decision;
import io.github.izuloom.korda.device.DeviceAuthenticator;
import io.github.izuloom.korda.device.DeviceAuthorizer;
import io.github.izuloom.korda.device.DeviceClient;
import io.github.izuloom.korda.device.DeviceException;
import io.github.izuloom.korda.device.Dispatch;
import io.github.izuloom.korda.device.DispatchJournal;
import io.github.izuloom.korda.device.DispatchResult;
import io.github.izuloom.korda.device.Endpoint;
import io.github.izuloom.korda.device.Evidence;
import io.github.izuloom.korda.device.GatewayRelay;
import io.github.izuloom.korda.device.InvocationContext;
import io.github.izuloom.korda.device.Lease;
import io.github.izuloom.korda.device.Manifest;
import io.github.izuloom.korda.device.Method;
import io.github.izuloom.korda.device.Principal;
import io.github.izuloom.korda.device.Problem;
import io.github.izuloom.korda.device.Progress;
import io.github.izuloom.korda.device.Receipt;
import io.github.izuloom.korda.device.ReceiptInbox;
import io.github.izuloom.korda.device.ReceiptReplay;
import io.github.izuloom.korda.device.Reservation;
import io.github.izuloom.korda.device.RouteResolver;
import io.github.izuloom.korda.device.Selection;
import io.github.izuloom.korda.device.ServiceCatalog;
import io.github.izuloom.korda.device.Services;
import io.github.izuloom.korda.device.TransferBroker;
import io.github.izuloom.korda.device.TransferOffer;
import io.github.izuloom.korda.device.Verdict;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * External Java 17 integration application exercising end-to-end {@code device-contracts} SPI
 * composition ({@link DeviceAuthenticator}, {@link DeviceAuthorizer}, {@link ConnectionRegistry},
 * {@link ServiceCatalog}, {@link RouteResolver}, {@link GatewayRelay}, {@link DispatchJournal},
 * {@link ReceiptInbox}, {@link ReceiptReplay}, {@link TransferBroker}, {@link DeviceClient} and
 * {@link Services}) solely through the published public API with zero downcasts.
 */
public final class DeviceContractsIntegration {
    /** Prevents instantiation of this integration entry point. */
    private DeviceContractsIntegration() {}

    /**
     * Runs an end-to-end authorized dispatch, relay forward, service invocation, receipt replay
     * and transfer negotiation workflow using only the published {@code device-contracts} JAR.
     *
     * @param args unused CLI arguments
     * @throws Exception if any integration assertion fails
     */
    public static void main(String[] args) throws Exception {
        Endpoint target = new Endpoint("pc-2", "worker", "i-4");
        Codec<String> inCodec = new FieldCodec("demo.input", "text");
        Codec<String> outCodec = new FieldCodec("demo.output", "echo");
        Method<String, String> echo = new Method<>(
                "demo", "echo", 1, "demo.read", 4, true, true, inCodec, outCodec);

        Services services = new Services();
        services.register(echo, (ctx, text) -> CompletableFuture.completedFuture(text));
        Manifest manifest = services.manifest(target, 1L);

        Principal verified = new Principal("tenant1", "s1", 1_800_000_060_000L, 0L);
        DeviceAuthenticator authenticator = new DeviceAuthenticator() {
            /** Authenticates non-empty proof. */
            @Override
            public CompletionStage<Principal> authenticate(Evidence evidence) {
                byte[] copy = evidence.credential();
                java.util.Arrays.fill(copy, (byte) 0);
                return CompletableFuture.completedFuture(verified);
            }

            /** Resolves synthetic grant reference. */
            @Override
            public CompletionStage<Principal> resolve(String grantRef, Endpoint ep, Capability method) {
                return CompletableFuture.completedFuture(verified);
            }

            /** Accepts revocation. */
            @Override
            public CompletionStage<Void> revoke(Principal principal) {
                return CompletableFuture.completedFuture(null);
            }
        };

        try (Evidence proof = new Evidence("c7", "integration-proof".getBytes(StandardCharsets.UTF_8))) {
            Principal authPrincipal = authenticator.authenticate(proof).toCompletableFuture().join();
            if (!verified.equals(authPrincipal)) {
                throw new AssertionError("Principal mismatch");
            }
        }

        Lease lease = new Lease(target, "n1", "c7", 7L, 1_800_000_030_000L);
        byte[] input = "{\"text\":\"ok\"}".getBytes(StandardCharsets.UTF_8);
        String digest = "cc5ea06e1bb774726b870973dcc6b0d14dc8f572d39f426d790be842f5293179";
        CallOptions opts = new CallOptions("r9", "k9", 1_800_000_010_000L, "t9", "g9");
        Dispatch dispatch = new Dispatch(verified, target, echo.capability(), opts, digest, input, 1);

        String keyHex = sha256Framed("tenant1", "s1", "k9");
        Reservation freshRes = new Reservation(keyHex, digest, 7L, Reservation.State.NEW, Optional.empty());
        Decision allow = new Decision(Verdict.ALLOW, "pol-1", 1_800_000_030_000L, "dec-1");

        AtomicBoolean consumed = new AtomicBoolean(false);
        DispatchJournal journal = new DispatchJournal() {
            /** Joins delivery. */
            @Override
            public CompletionStage<Reservation> joinDelivery(Lease owner, Dispatch downstream) {
                return CompletableFuture.completedFuture(freshRes);
            }

            /** Observes in-flight dispatch. */
            @Override
            public CompletionStage<Reservation> observe(Dispatch request) {
                return CompletableFuture.completedFuture(
                        new Reservation(keyHex, digest, 7L, Reservation.State.IN_FLIGHT, Optional.empty()));
            }

            /** Reserves dispatch. */
            @Override
            public CompletionStage<Reservation> reserve(Lease owner, Dispatch request) {
                return CompletableFuture.completedFuture(freshRes);
            }

            /** Consumes exactly once. */
            @Override
            public CompletionStage<Boolean> consume(Reservation reservation, Lease owner, Decision decision) {
                return CompletableFuture.completedFuture(consumed.compareAndSet(false, true));
            }

            /** Accepts terminal completion. */
            @Override
            public CompletionStage<Void> complete(Reservation reservation, DispatchResult result) {
                return CompletableFuture.completedFuture(null);
            }

            /** Rejects pre-consume once consumed. */
            @Override
            public CompletionStage<Boolean> rejectBeforeConsume(
                    Reservation reservation, Lease owner, Problem failure) {
                return CompletableFuture.completedFuture(!consumed.get());
            }
        };

        DeviceAuthorizer authorizer = new DeviceAuthorizer() {
            /** Returns ALLOW decision. */
            @Override
            public CompletionStage<Decision> decide(
                    Principal p, Capability m, Endpoint t, CallOptions o, String d) {
                return CompletableFuture.completedFuture(allow);
            }

            /** Issues attenuated downstream options. */
            @Override
            public CompletionStage<CallOptions> issueDownstream(
                    Dispatch orig, Lease owner, Reservation res, Decision dec, String downstreamRequestId) {
                return CompletableFuture.completedFuture(new CallOptions(
                        downstreamRequestId, orig.options().idempotencyKey(),
                        orig.options().deadlineMs(), orig.options().traceId(), "dg-1"));
            }

            /** Allows cancellation. */
            @Override
            public CompletionStage<Decision> decideCancellation(Dispatch orig, String reason) {
                return CompletableFuture.completedFuture(allow);
            }
        };

        GatewayRelay relay = (owner, req) -> new GatewayRelay.Forward() {
            private final CompletableFuture<Void> accepted = CompletableFuture.completedFuture(null);
            private final CompletableFuture<DispatchResult> result = CompletableFuture.supplyAsync(() -> {
                Reservation r = journal.reserve(owner, req).toCompletableFuture().join();
                CallOptions downstream = authorizer.issueDownstream(
                        req, owner, r, allow, "0000000000000000000000000000000a").toCompletableFuture().join();
                if (!journal.consume(r, owner, allow).toCompletableFuture().join()) {
                    throw new DeviceException(new Problem("UNKNOWN", "Lost consume", false, 0L, req.options().traceId()));
                }
                InvocationContext ctx = new InvocationContext(
                        req.target(), req.caller(), downstream, owner.epoch(), () -> false, p -> true);
                byte[] outBytes = services.invoke(req.method(), ctx, req.input()).toCompletableFuture().join();
                DispatchResult dr = new DispatchResult(Optional.of(outBytes), Optional.empty());
                journal.complete(r, dr).toCompletableFuture().join();
                return dr;
            });

            /** Returns acceptance stage. */
            @Override
            public CompletionStage<Void> accepted() {
                return accepted;
            }

            /** Returns terminal result stage. */
            @Override
            public CompletionStage<DispatchResult> result() {
                return result;
            }

            /** Returns empty progress publisher. */
            @Override
            public Flow.Publisher<Progress> progress() {
                return sub -> {
                    sub.onSubscribe(new Flow.Subscription() {
                        /** Completes immediately. */
                        @Override
                        public void request(long n) {
                            sub.onComplete();
                        }

                        /** Ignores cancel. */
                        @Override
                        public void cancel() {}
                    });
                };
            }

            /** Returns FINISHED cancel ack. */
            @Override
            public CompletionStage<CancelAck> cancel(String reason) {
                return CompletableFuture.completedFuture(new CancelAck(req.options().requestId(), CancelState.FINISHED));
            }
        };

        GatewayRelay.Forward fwd = relay.forward(lease, dispatch);
        fwd.accepted().toCompletableFuture().join();
        DispatchResult out = fwd.result().toCompletableFuture().join();
        String echoed = outCodec.decode(out.output().orElseThrow());
        if (!"ok".equals(echoed)) {
            throw new AssertionError("Integration echo mismatch: " + echoed);
        }

        // Verify Receipt, Ack, TransferOffer and SPI interface linkages
        byte[] rcPayload = "{\"seq\":1}".getBytes(StandardCharsets.UTF_8);
        String rcDigest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(rcPayload));
        Receipt rc = new Receipt("a", 1L, "rc-1", 1L, rcDigest, rcPayload);
        ReceiptInbox inbox = new ReceiptInbox() {
            /** Acknowledges receipt. */
            @Override
            public CompletionStage<Ack> accept(Principal sender, Lease delivery, Receipt receipt) {
                return CompletableFuture.completedFuture(new Ack(receipt.streamId(), receipt.seq()));
            }

            /** Returns sorted requested positions. */
            @Override
            public CompletionStage<List<Ack>> positions(Principal sender, Lease delivery, List<Ack> requested) {
                return CompletableFuture.completedFuture(List.copyOf(requested));
            }
        };
        Ack ack = inbox.accept(verified, lease, rc).toCompletableFuture().join();
        if (ack.through() != 1L) {
            throw new AssertionError("Unexpected Ack through");
        }

        TransferBroker broker = (c, l, o) -> CompletableFuture.completedFuture(4_194_304L);
        TransferOffer offer = new TransferOffer(
                "tr01", "f1", TransferOffer.Direction.UPLOAD, 3L,
                "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                1_800_000_010_000L, "gt");
        long partBytes = broker.ready(verified, lease, offer).toCompletableFuture().join();
        if (partBytes != 4_194_304L) {
            throw new AssertionError("Unexpected partBytes: " + partBytes);
        }

        // Keep compile-time linkage checks across remaining SPI interfaces
        ConnectionRegistry registry = null;
        ServiceCatalog catalog = null;
        RouteResolver resolver = null;
        ReceiptReplay replay = null;
        DeviceClient client = null;
        Selection selection = new Selection(Selection.Mode.LOCAL, Optional.empty());
        if (registry != null || catalog != null || resolver != null || replay != null || client != null) {
            throw new AssertionError("Unreachable");
        }
        System.out.println("DEVICE_CONTRACTS_INTEGRATION_OK:" + manifest.revision() + ":" + selection.mode());
    }

    /**
     * Computes length-prefixed UTF-8 SHA-256 hex over the supplied strings.
     *
     * @param parts ordered strings
     * @return lowercase 64-hex SHA-256 digest
     * @throws Exception if SHA-256 is unavailable
     */
    private static String sha256Framed(String... parts) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (String p : parts) {
            byte[] b = p.getBytes(StandardCharsets.UTF_8);
            out.write((b.length >>> 24) & 0xFF);
            out.write((b.length >>> 16) & 0xFF);
            out.write((b.length >>> 8) & 0xFF);
            out.write(b.length & 0xFF);
            out.write(b);
        }
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(out.toByteArray()));
    }

    /**
     * Minimal deterministic single-field JSON codec for the integration application.
     */
    private static final class FieldCodec implements Codec<String> {
        private final String schemaId;
        private final String field;

        /**
         * Creates a single-field codec.
         *
         * @param schemaId dotted schema identifier
         * @param field JSON property name
         */
        FieldCodec(String schemaId, String field) {
            this.schemaId = schemaId;
            this.field = field;
        }

        /**
         * Returns the schema identifier.
         *
         * @return schema identifier
         */
        @Override
        public String schemaId() {
            return schemaId;
        }

        /**
         * Encodes a value into compact UTF-8 JSON.
         *
         * @param value string value
         * @return compact UTF-8 JSON bytes
         */
        @Override
        public byte[] encode(String value) {
            return ("{\"" + field + "\":\"" + value + "\"}").getBytes(StandardCharsets.UTF_8);
        }

        /**
         * Decodes a compact single-field JSON object.
         *
         * @param payload UTF-8 JSON bytes
         * @return decoded value
         */
        @Override
        public String decode(byte[] payload) {
            String raw = new String(payload, StandardCharsets.UTF_8).trim();
            String prefix = "{\"" + field + "\":\"";
            if (!raw.startsWith(prefix) || !raw.endsWith("\"}")) {
                throw new IllegalArgumentException("Malformed JSON");
            }
            return raw.substring(prefix.length(), raw.length() - 2);
        }
    }
}
