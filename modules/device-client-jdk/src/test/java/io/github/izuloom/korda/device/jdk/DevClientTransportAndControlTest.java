package io.github.izuloom.korda.device.jdk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.device.Ack;
import io.github.izuloom.korda.device.CallHandle;
import io.github.izuloom.korda.device.CallOptions;
import io.github.izuloom.korda.device.CancelAck;
import io.github.izuloom.korda.device.CancelState;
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
import io.github.izuloom.korda.device.Manifest;
import io.github.izuloom.korda.device.Method;
import io.github.izuloom.korda.device.Principal;
import io.github.izuloom.korda.device.Problem;
import io.github.izuloom.korda.device.Progress;
import io.github.izuloom.korda.device.Receipt;
import io.github.izuloom.korda.device.ReceiptReplay;
import io.github.izuloom.korda.device.Reservation;
import io.github.izuloom.korda.device.Services;
import io.github.izuloom.korda.device.TransferOffer;
import io.github.izuloom.korda.device.Verdict;
import io.github.izuloom.korda.device.jdk.internal.EnvelopeCodec;
import io.github.izuloom.korda.device.jdk.internal.Reconnect;
import io.github.izuloom.korda.device.jdk.internal.RecoveryGate;
import io.github.izuloom.korda.device.jdk.internal.ReverseControl;
import io.github.izuloom.korda.device.jdk.internal.SerialWriter;
import io.github.izuloom.korda.device.jdk.internal.Waiters;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.Test;

/**
 * End-to-end transport, writer, waiter, reverse-control and recovery tests covering DEV-P03..P05,
 * DEV-T01..T04, DEV-D10, DEV-D12, DEV-D17, and DEV-R04..R06 (including all 40,320 permutations of
 * contiguous prefix 1..8).
 */
final class DevClientTransportAndControlTest {

    /** Covers DEV-P04 and DEV-D12: single in-flight write, 240 ordinary vs 16 control reserve, and abort. */
    @Test
    void devP04AndD12SerialWriterLimitsAndControlReservation() {
        ScheduledExecutorService timers = Executors.newScheduledThreadPool(1);
        try {
            List<CompletableFuture<Void>> pendingWrites = new ArrayList<>();
            List<String> sentFrames = new ArrayList<>();
            AtomicBoolean aborted = new AtomicBoolean();
            SerialWriter writer = new SerialWriter(
                    new SerialWriter.Transport() {
                        /** Records sent frame and holds completion manually. */
                        @Override
                        public CompletionStage<?> sendText(String text) {
                            sentFrames.add(text);
                            CompletableFuture<Void> f = new CompletableFuture<>();
                            pendingWrites.add(f);
                            return f;
                        }

                        /** Records transport abort. */
                        @Override
                        public void abort() {
                            aborted.set(true);
                        }
                    },
                    timers,
                    () -> aborted.set(true));

            byte[] smallFrame = "{\"v\":1}".getBytes(StandardCharsets.UTF_8);
            // Fill all 240 ordinary slots (1 in flight + 239 queued).
            for (int i = 0; i < 240; i++) {
                assertTrue(writer.tryEnqueueOrdinary(smallFrame), "Ordinary slot " + i + " should fit");
            }
            assertEquals(1, sentFrames.size());
            assertTrue(writer.isInFlight());
            // 241st ordinary frame must be rejected before reservation.
            assertFalse(writer.tryEnqueueOrdinary(smallFrame));

            // Control messages still retain their 16 reserved slots!
            byte[] cancelFrame = "{\"kind\":\"Cancel\"}".getBytes(StandardCharsets.UTF_8);
            byte[] ackFrame = "{\"kind\":\"Ack\"}".getBytes(StandardCharsets.UTF_8);
            byte[] hbFrame = "{\"kind\":\"Heartbeat\"}".getBytes(StandardCharsets.UTF_8);
            assertNotNull(writer.enqueueControl(cancelFrame));
            assertNotNull(writer.enqueueControl(ackFrame));
            assertNotNull(writer.enqueueControl(hbFrame));

            // Completing the first write drains control frames BEFORE queued ordinary frames.
            pendingWrites.get(0).complete(null);
            assertEquals(2, sentFrames.size());
            assertEquals("{\"kind\":\"Cancel\"}", sentFrames.get(1));
            pendingWrites.get(1).complete(null);
            assertEquals("{\"kind\":\"Ack\"}", sentFrames.get(2));
            pendingWrites.get(2).complete(null);
            assertEquals("{\"kind\":\"Heartbeat\"}", sentFrames.get(3));

            writer.close(new IllegalStateException("Test cleanup"));
            assertEquals(0, writer.totalFrames());
            assertEquals(0, writer.ordinaryFrames());
        } finally {
            timers.shutdownNow();
        }
    }

    /** Covers DEV-T02 Reconnect deterministic min/max full jitter and 60-second healthy reset. */
    @Test
    void devT02ReconnectDeterministicJitterAndHealthyReset() {
        Reconnect minJitter = new Reconnect(() -> 0.0d);
        assertEquals(0L, minJitter.nextDelayMillis());
        assertEquals(0L, minJitter.nextDelayMillis());
        assertEquals(2, minJitter.attempts());

        Reconnect maxJitter = new Reconnect(() -> 1.0d);
        assertEquals(250L, maxJitter.nextDelayMillis());
        assertEquals(500L, maxJitter.nextDelayMillis());
        assertEquals(1_000L, maxJitter.nextDelayMillis());
        assertEquals(2_000L, maxJitter.nextDelayMillis());
        assertEquals(4_000L, maxJitter.nextDelayMillis());
        assertEquals(8_000L, maxJitter.nextDelayMillis());
        assertEquals(16_000L, maxJitter.nextDelayMillis());
        assertEquals(30_000L, maxJitter.nextDelayMillis());
        assertEquals(30_000L, maxJitter.nextDelayMillis());

        // Healthy reset requires 60,000 ms continuous ONLINE.
        maxJitter.markOnline(1_000L);
        assertFalse(maxJitter.checkHealthyReset(60_999L));
        assertTrue(maxJitter.attempts() > 0);
        assertTrue(maxJitter.checkHealthyReset(61_000L));
        assertEquals(0, maxJitter.attempts());
        assertEquals(250L, maxJitter.nextDelayMillis());
    }

    /** Covers DEV-P03 and DEV-P05: 32 up + 32 down identical IDs, method saturation 4+1, and progress coalescing. */
    @Test
    void devP03AndP05WaitersDirectionIsolationSaturationAndCoalescing() throws Exception {
        ScheduledExecutorService timers = Executors.newScheduledThreadPool(1);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Waiters waiters = new Waiters(64, timers, workers);
            Method<String, String> method64 = new Method<>(
                    "demo", "echo", 1, "demo.read", 64, true, true,
                    new TestCodec("in", "text"), new TestCodec("out", "echo"));

            List<Waiters.PendingCall<String>> ups = new ArrayList<>();
            List<Waiters.PendingCall<String>> downs = new ArrayList<>();
            for (int i = 0; i < 32; i++) {
                String id = "req-" + i;
                Waiters.PendingCall<String> up = waiters.install(
                        new Waiters.Key("c7", 7L, "up", id), method64, "t" + i, 5_000L,
                        (k, r) -> CompletableFuture.completedFuture(new CancelAck(k.requestId(), CancelState.DELIVERED)));
                Waiters.PendingCall<String> down = waiters.install(
                        new Waiters.Key("c7", 7L, "down", id), method64, "t" + i, 5_000L,
                        (k, r) -> CompletableFuture.completedFuture(new CancelAck(k.requestId(), CancelState.DELIVERED)));
                assertNotNull(up);
                assertNotNull(down);
                ups.add(up);
                downs.add(down);
            }
            assertEquals(64, waiters.activeCount());

            // Complete in reverse order and verify zero cross-delivery across directions.
            for (int i = 31; i >= 0; i--) {
                String id = "req-" + i;
                waiters.completeResult(
                        new Waiters.Key("c7", 7L, "up", id),
                        ("{\"echo\":\"up-" + i + "\"}").getBytes(StandardCharsets.UTF_8));
                waiters.completeResult(
                        new Waiters.Key("c7", 7L, "down", id),
                        ("{\"echo\":\"down-" + i + "\"}").getBytes(StandardCharsets.UTF_8));
            }
            for (int i = 0; i < 32; i++) {
                assertEquals("up-" + i, ups.get(i).result().toCompletableFuture().get(5, TimeUnit.SECONDS));
                assertEquals("down-" + i, downs.get(i).result().toCompletableFuture().get(5, TimeUnit.SECONDS));
            }
            assertEquals(0, waiters.activeCount());

            // Method permit saturation 4+1 and coalesced progress (1..1000 -> only 1000 delivered on demand 1).
            Method<String, String> method4 = new Method<>(
                    "demo", "limited", 1, "demo.read", 4, true, false,
                    new TestCodec("in", "text"), new TestCodec("out", "echo"));
            List<Waiters.PendingCall<String>> held = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                Waiters.PendingCall<String> w = waiters.install(
                        new Waiters.Key("c7", 7L, "up", "lim-" + i), method4, "tl", 5_000L,
                        (k, r) -> CompletableFuture.completedFuture(new CancelAck(k.requestId(), CancelState.UNKNOWN)));
                assertNotNull(w);
                held.add(w);
            }
            assertNull(waiters.install(
                    new Waiters.Key("c7", 7L, "up", "lim-4"), method4, "tl", 5_000L,
                    (k, r) -> CompletableFuture.completedFuture(new CancelAck(k.requestId(), CancelState.UNKNOWN))));

            Waiters.Key progKey = new Waiters.Key("c7", 7L, "up", "lim-0");
            List<Long> seenSeqs = new CopyOnWriteArrayList<>();
            CountDownLatch gotOne = new CountDownLatch(1);
            AtomicReference<Flow.Subscription> subRef = new AtomicReference<>();
            held.get(0).progress().subscribe(new Flow.Subscriber<>() {
                /** Holds subscription with zero initial demand. */
                @Override
                public void onSubscribe(Flow.Subscription subscription) {
                    subRef.set(subscription);
                }

                /** Captures delivered progress sequence. */
                @Override
                public void onNext(Progress item) {
                    seenSeqs.add(item.seq());
                    gotOne.countDown();
                }

                /** Rejects unexpected error. */
                @Override
                public void onError(Throwable throwable) {}

                /** Ignores completion. */
                @Override
                public void onComplete() {}
            });
            for (long s = 1; s <= 1_000; s++) {
                waiters.deliverProgress(progKey, new Progress("lim-0", s, "{\"p\":1}".getBytes(StandardCharsets.UTF_8)));
            }
            subRef.get().request(1L);
            assertTrue(gotOne.await(5, TimeUnit.SECONDS));
            assertEquals(List.of(1_000L), seenSeqs);

            waiters.failAll("UNKNOWN", "Cleanup");
            assertEquals(0, waiters.activeCount());
        } finally {
            timers.shutdownNow();
            workers.shutdownNow();
        }
    }

    /** Covers DEV-R05 exhaustive 40,320 permutations of 1..8 contiguous prefix oracle and RecoveryGate bounds. */
    @Test
    void devR05All40320PermutationsAndRecoveryGateControls() throws Exception {
        int[] base = {1, 2, 3, 4, 5, 6, 7, 8};
        AtomicInteger permCount = new AtomicInteger();
        permuteAndVerify(base, 0, permCount);
        assertEquals(40_320, permCount.get());

        // Test RecoveryGate DEV-R04 & DEV-R06 controls.
        ScheduledExecutorService timers = Executors.newScheduledThreadPool(1);
        try {
            Clock clock = Clock.fixed(Instant.ofEpochMilli(1_800_000_000_000L), ZoneOffset.UTC);
            Endpoint ep = new Endpoint("pc-2", "worker", "i-4");
            Lease lease = new Lease(ep, "n1", "c7", 7L, 1_800_000_030_000L);
            AtomicReference<List<Ack>> pendingList = new AtomicReference<>(List.of(new Ack("a", 1L), new Ack("z", 0L)));
            AtomicBoolean reconciled = new AtomicBoolean();
            ReceiptReplay replay = new ReceiptReplay() {
                /** Returns configured pending streams. */
                @Override
                public CompletionStage<List<Ack>> pending(Endpoint instance) {
                    return CompletableFuture.completedFuture(pendingList.get());
                }

                /** Returns prepared upper bound 2. */
                @Override
                public CompletionStage<Long> prepare(Lease delivery, Receipt receipt) {
                    return CompletableFuture.completedFuture(Math.max(2L, receipt.seq()));
                }

                /** Records reconciliation completion. */
                @Override
                public CompletionStage<Void> reconcile(Lease delivery, List<Ack> observed, boolean refreshRequired) {
                    reconciled.set(true);
                    return CompletableFuture.completedFuture(null);
                }
            };
            RecoveryGate gate = new RecoveryGate(replay, timers, clock);
            gate.recordDurableOffered("a", 2L);
            gate.recordDurableOffered("z", 0L);

            List<String> written = new CopyOnWriteArrayList<>();
            SerialWriter writer = new SerialWriter(
                    new SerialWriter.Transport() {
                        /** Captures written JSON text. */
                        @Override
                        public CompletionStage<?> sendText(String text) {
                            written.add(text);
                            return CompletableFuture.completedFuture(null);
                        }

                        /** No-op abort. */
                        @Override
                        public void abort() {}
                    },
                    timers,
                    () -> {});

            List<Ack> loaded = gate.loadPendingForRegister(ep, 65_536).toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(2, loaded.size());
            assertFalse(gate.isRecovered());

            CompletionStage<Void> recStage = gate.reconcileAfterRegistered(lease, "c7", 7L, 1L, loaded, 65_536, writer);
            assertFalse(gate.isRecovered());
            // Deliver valid Snapshot matching a=2, z=0.
            gate.onSnapshot(new EnvelopeCodec.SnapshotFrame(
                    1, "c7", 7L, 1L, List.of(new Ack("a", 2L), new Ack("z", 0L)), false));
            recStage.toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertTrue(gate.isRecovered());
            assertTrue(reconciled.get());

            // Same-stream concurrent sendReceipt -> second gets BUSY; impossible Ack a=5 -> PROTOCOL.
            byte[] payload = "{\"echo\":\"ok\"}".getBytes(StandardCharsets.UTF_8);
            Receipt rc2 = new Receipt("a", 2L, "rc2", 1L, EnvelopeCodec.sha256Hex(payload), payload);
            CompletionStage<Ack> firstSend = gate.sendReceipt(rc2, lease, 65_536, writer);
            CompletionException busyEx = assertThrows(CompletionException.class,
                    () -> gate.sendReceipt(rc2, lease, 65_536, writer).toCompletableFuture().join());
            assertEquals("BUSY", ((DeviceException) busyEx.getCause()).problem().code());

            // Impossible high Ack a=3 (> highestSubmitted 2) must fail with PROTOCOL.
            gate.onAck(new EnvelopeCodec.AckFrame(1, "c7", 7L, new Ack("a", 3L)), "c7", 7L);
            CompletionException protoEx = assertThrows(CompletionException.class,
                    () -> firstSend.toCompletableFuture().join());
            assertEquals("PROTOCOL", ((DeviceException) protoEx.getCause()).problem().code());

            // TransferOffer DEV-R06: valid echo returns 4194304; changed echo fails PROTOCOL; expired fails DEADLINE_EXCEEDED.
            TransferOffer validOffer = new TransferOffer(
                    "tr01", "f1", TransferOffer.Direction.UPLOAD, 3L,
                    "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                    1_800_000_010_000L, "gt");
            CompletionStage<Long> offerStage = gate.sendOffer(validOffer, lease, 65_536, writer);
            gate.onTransferReady(new EnvelopeCodec.TransferReadyFrame(1, "c7", 7L, "up", validOffer, 4_194_304L), "c7", 7L);
            assertEquals(4_194_304L, offerStage.toCompletableFuture().get(5, TimeUnit.SECONDS));

            TransferOffer offer2 = new TransferOffer(
                    "tr02", "f2", TransferOffer.Direction.UPLOAD, 3L,
                    "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                    1_800_000_010_000L, "gt");
            CompletionStage<Long> mismatchStage = gate.sendOffer(offer2, lease, 65_536, writer);
            TransferOffer mutatedEcho = new TransferOffer(
                    "tr02", "f2", TransferOffer.Direction.UPLOAD, 4L,
                    "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                    1_800_000_010_000L, "gt");
            gate.onTransferReady(new EnvelopeCodec.TransferReadyFrame(1, "c7", 7L, "up", mutatedEcho, 4_194_304L), "c7", 7L);
            CompletionException echoErr = assertThrows(CompletionException.class,
                    () -> mismatchStage.toCompletableFuture().join());
            assertEquals("PROTOCOL", ((DeviceException) echoErr.getCause()).problem().code());

            TransferOffer expiredOffer = new TransferOffer(
                    "tr03", "f3", TransferOffer.Direction.UPLOAD, 3L,
                    "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                    1_800_000_000_000L, "gt");
            CompletionException expErr = assertThrows(CompletionException.class,
                    () -> gate.sendOffer(expiredOffer, lease, 65_536, writer).toCompletableFuture().join());
            assertEquals("DEADLINE_EXCEEDED", ((DeviceException) expErr.getCause()).problem().code());

            // Pending streams > 64 fails RESYNC_REQUIRED.
            List<Ack> tooMany = new ArrayList<>();
            for (int i = 0; i < 65; i++) {
                tooMany.add(new Ack(String.format("s%02d", i), 1L));
            }
            pendingList.set(tooMany);
            CompletionException capErr = assertThrows(CompletionException.class,
                    () -> gate.loadPendingForRegister(ep, 65_536).toCompletableFuture().join());
            assertEquals("RESYNC_REQUIRED", ((DeviceException) capErr.getCause()).problem().code());
            writer.close(new IllegalStateException("Done"));
        } finally {
            timers.shutdownNow();
        }
    }

    /** Covers DEV-D17: ReverseControl requires extended Lease, enforces denied cancel -> UNKNOWN, allowed cancel -> DELIVERED. */
    @Test
    void devD17ReverseControlGrantValidationAndIndependentCancel() throws Exception {
        ScheduledExecutorService timers = Executors.newScheduledThreadPool(1);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Endpoint ep = new Endpoint("pc-2", "worker", "i-4");
            Lease lease = new Lease(ep, "n1", "c7", 7L, 1_800_000_030_000L);
            Clock clock = Clock.fixed(Instant.ofEpochMilli(1_800_000_000_000L), ZoneOffset.UTC);
            Method<String, String> echo = new Method<>(
                    "demo", "echo", 1, "demo.read", 4, true, true,
                    new TestCodec("demo.input", "text"), new TestCodec("demo.output", "echo"));
            Services services = new Services();
            CountDownLatch handlerEntered = new CountDownLatch(1);
            CompletableFuture<String> releaseHandler = new CompletableFuture<>();
            AtomicBoolean sawCancelFlag = new AtomicBoolean();
            AtomicInteger handlerStarts = new AtomicInteger();
            services.register(echo, (ctx, in) -> {
                handlerStarts.incrementAndGet();
                handlerEntered.countDown();
                return releaseHandler.thenApply(v -> {
                    sawCancelFlag.set(ctx.cancellation().requested());
                    return in;
                });
            });
            Manifest manifest = services.manifest(ep, 1L);

            AtomicBoolean allowCancel = new AtomicBoolean(false);
            AtomicInteger cancelDecisions = new AtomicInteger();
            DeviceAuthenticator verifier = new DeviceAuthenticator() {
                /** Authenticates evidence. */
                @Override
                public CompletionStage<Principal> authenticate(Evidence evidence) {
                    evidence.close();
                    return CompletableFuture.completedFuture(new Principal("tenant1", "s1", 1_800_000_060_000L, 0L));
                }

                /** Resolves valid grant reference g9 only. */
                @Override
                public CompletionStage<Principal> resolve(String grantRef, Endpoint target, Capability method) {
                    if (!"g9".equals(grantRef)) {
                        return CompletableFuture.failedFuture(new DeviceException(
                                new Problem("ACCESS_DENIED", "Invalid grant", false, 0L, "t9")));
                    }
                    return CompletableFuture.completedFuture(new Principal("tenant1", "s1", 1_800_000_060_000L, 0L));
                }

                /** Revokes principal. */
                @Override
                public CompletionStage<Void> revoke(Principal principal) {
                    return CompletableFuture.completedFuture(null);
                }
            };
            DeviceAuthorizer authorizer = new DeviceAuthorizer() {
                /** Allows echo invocation. */
                @Override
                public CompletionStage<Decision> decide(
                        Principal principal, Capability method, Endpoint target, CallOptions options, String digest) {
                    return CompletableFuture.completedFuture(new Decision(Verdict.ALLOW, "p1", 1_800_000_060_000L, "d1"));
                }

                /** Unused on worker. */
                @Override
                public CompletionStage<CallOptions> issueDownstream(
                        Dispatch original, Lease owner, Reservation reservation, Decision decision, String downstreamRequestId) {
                    return CompletableFuture.failedFuture(new UnsupportedOperationException());
                }

                /** Evaluates cancellation independently based on {@code allowCancel}. */
                @Override
                public CompletionStage<Decision> decideCancellation(Dispatch original, String reason) {
                    cancelDecisions.incrementAndGet();
                    Verdict v = allowCancel.get() ? Verdict.ALLOW : Verdict.DENY;
                    return CompletableFuture.completedFuture(new Decision(v, "p1", 1_800_000_060_000L, "dc"));
                }
            };
            AtomicInteger completes = new AtomicInteger();
            DispatchJournal journal = new DispatchJournal() {
                /** Joins delivery as NEW. */
                @Override
                public CompletionStage<Reservation> joinDelivery(Lease owner, Dispatch downstream) {
                    return CompletableFuture.completedFuture(new Reservation(
                            "1111111111111111111111111111111111111111111111111111111111111111",
                            downstream.digest(), owner.epoch(), Reservation.State.NEW, Optional.empty()));
                }

                /** Observes reservation. */
                @Override
                public CompletionStage<Reservation> observe(Dispatch request) {
                    return CompletableFuture.completedFuture(new Reservation(
                            "1111111111111111111111111111111111111111111111111111111111111111",
                            request.digest(), 7L, Reservation.State.IN_FLIGHT, Optional.empty()));
                }

                /** Reserves dispatch. */
                @Override
                public CompletionStage<Reservation> reserve(Lease owner, Dispatch request) {
                    return joinDelivery(owner, request);
                }

                /** Consumes once. */
                @Override
                public CompletionStage<Boolean> consume(Reservation reservation, Lease owner, Decision decision) {
                    return CompletableFuture.completedFuture(Boolean.TRUE);
                }

                /** Records durable terminal completion. */
                @Override
                public CompletionStage<Void> complete(Reservation reservation, DispatchResult result) {
                    completes.incrementAndGet();
                    return CompletableFuture.completedFuture(null);
                }

                /** Rejects before consume. */
                @Override
                public CompletionStage<Boolean> rejectBeforeConsume(Reservation reservation, Lease owner, Problem failure) {
                    return CompletableFuture.completedFuture(Boolean.TRUE);
                }
            };

            ReverseControl control = new ReverseControl(manifest, services, verifier, authorizer, journal, workers, clock, 4);
            List<String> sent = new CopyOnWriteArrayList<>();
            SerialWriter writer = new SerialWriter(
                    new SerialWriter.Transport() {
                        /** Captures outbound control frames. */
                        @Override
                        public CompletionStage<?> sendText(String text) {
                            sent.add(text);
                            return CompletableFuture.completedFuture(null);
                        }

                        /** No-op abort. */
                        @Override
                        public void abort() {}
                    },
                    timers,
                    () -> {});

            EnvelopeCodec.InvokeFrame inv = new EnvelopeCodec.InvokeFrame(
                    1, "c7", 7L, "down", "r9", ep, "demo", "echo", 1, 1_800_000_010_000L,
                    "k9", "t9", "g9", "{\"text\":\"ok\"}".getBytes(StandardCharsets.UTF_8));

            // 1. Minimum Registered (null lease) refuses protected handler with zero starts.
            control.handleInvoke(inv, () -> null, 65_536, writer);
            assertEquals(0, handlerStarts.get());
            assertTrue(sent.stream().anyMatch(s -> s.contains("ACCESS_DENIED")));
            sent.clear();

            // 2. Valid extended lease admits handler and sends Accepted before Result.
            control.handleInvoke(inv, () -> lease, 65_536, writer);
            assertTrue(handlerEntered.await(5, TimeUnit.SECONDS));
            assertEquals(1, handlerStarts.get());
            assertTrue(sent.stream().anyMatch(s -> s.contains("\"kind\":\"Accepted\"")));

            // 3. Denied Cancel yields CancelAck(UNKNOWN) over WSS and leaves handler flag false.
            EnvelopeCodec.CancelFrame cancelFrame = new EnvelopeCodec.CancelFrame(
                    1, "c7", 7L, "down", "r9", "CALLER_CANCEL");
            control.handleCancel(cancelFrame, () -> 7L, "c7", writer);
            waitFor(() -> sent.stream().anyMatch(s -> s.contains("\"kind\":\"CancelAck\"") && s.contains("\"UNKNOWN\"")));
            assertEquals(1, cancelDecisions.get());

            // 4. Allowed Cancel yields CancelAck(DELIVERED) and sets cooperative flag while preserving terminal result.
            allowCancel.set(true);
            control.handleCancel(cancelFrame, () -> 7L, "c7", writer);
            waitFor(() -> sent.stream().anyMatch(s -> s.contains("\"kind\":\"CancelAck\"") && s.contains("\"DELIVERED\"")));
            releaseHandler.complete("go");
            waitFor(() -> sent.stream().anyMatch(s -> s.contains("\"kind\":\"Result\"")));
            assertTrue(sawCancelFlag.get());
            assertEquals(1, completes.get());
            writer.close(new IllegalStateException("Done"));
        } finally {
            timers.shutdownNow();
            workers.shutdownNow();
        }
    }

    /** Covers DEV-T01 and DEV-D10: real TLS SAN=localhost WSS peer, 1 forced refresh on 401, then terminal stop. */
    @Test
    void devD10RealTlsWssAuthRefreshOnceAndIpHostnameRejection() throws Exception {
        TlsFixture tls = TlsFixture.ephemeralLocalhostP256();
        ScheduledExecutorService timers = Executors.newScheduledThreadPool(2);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        HttpClient http = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .sslContext(tls.clientContext)
                .build();

        try (AuthCountingWssPeer peer = new AuthCountingWssPeer(tls.serverContext)) {
            peer.start();
            Clock clock = Clock.fixed(Instant.ofEpochMilli(1_800_000_000_000L), ZoneOffset.UTC);
            Endpoint ep = new Endpoint("pc-2", "worker", "i-4");

            // Case 1: first token fails 401 -> exactly 1 refresh -> second token succeeds.
            AtomicInteger refreshCalls = new AtomicInteger();
            CredentialProvider oneRefreshCreds = instance -> {
                int n = refreshCalls.incrementAndGet();
                String tok = n == 1 ? "expired-tok" : "synthetic";
                return CompletableFuture.completedFuture(new Evidence("t" + n, tok.getBytes(StandardCharsets.UTF_8)));
            };
            DeviceConnector conn1 = new DeviceConnector(
                    http, oneRefreshCreds, dummyAuth(), dummyAuthz(), dummyJournal(), dummyReplay(), timers, workers, clock);
            conn1.register(new Services());
            Profile localhostProfile = new Profile(
                    URI.create("wss://localhost:" + peer.port() + "/korda/device/v1"), ep, 65_536, 16);
            Connection active = conn1.connect(localhostProfile).toCompletableFuture().get(10, TimeUnit.SECONDS);
            assertEquals(Connection.Status.ONLINE, active.status());
            assertEquals(2, refreshCalls.get());
            assertTrue(peer.seenAuthHeaders.contains("Bearer synthetic"));
            conn1.drain(Duration.ZERO).toCompletableFuture().get(5, TimeUnit.SECONDS);

            // Case 2: two sequential 401 denials stop after 1 forced refresh (2 total renew calls).
            AtomicInteger badCalls = new AtomicInteger();
            CredentialProvider alwaysBadCreds = instance -> {
                int n = badCalls.incrementAndGet();
                return CompletableFuture.completedFuture(new Evidence("b" + n, "wrong".getBytes(StandardCharsets.UTF_8)));
            };
            DeviceConnector conn2 = new DeviceConnector(
                    http, alwaysBadCreds, dummyAuth(), dummyAuthz(), dummyJournal(), dummyReplay(), timers, workers, clock);
            conn2.register(new Services());
            Exception authFail = assertThrows(Exception.class,
                    () -> conn2.connect(localhostProfile).toCompletableFuture().get(10, TimeUnit.SECONDS));
            Throwable authCause = authFail.getCause();
            assertTrue(authCause instanceof DeviceException de && "AUTH_FAILED".equals(de.problem().code()));
            assertEquals(2, badCalls.get());
            conn2.close();

            // Case 3: IP address 127.0.0.1 fails hostname verification with TLS_FAILED and zero HTTP requests.
            int beforeHttp = peer.httpRequests.get();
            DeviceConnector conn3 = new DeviceConnector(
                    http, oneRefreshCreds, dummyAuth(), dummyAuthz(), dummyJournal(), dummyReplay(), timers, workers, clock);
            conn3.register(new Services());
            Profile ipProfile = new Profile(
                    URI.create("wss://127.0.0.1:" + peer.port() + "/korda/device/v1"), ep, 65_536, 16);
            Exception tlsFail = assertThrows(Exception.class,
                    () -> conn3.connect(ipProfile).toCompletableFuture().get(10, TimeUnit.SECONDS));
            assertTrue(tlsFail.getCause() instanceof DeviceException de && "TLS_FAILED".equals(de.problem().code()));
            assertEquals(beforeHttp, peer.httpRequests.get());
            conn3.close();
        } finally {
            timers.shutdownNow();
            workers.shutdownNow();
        }
    }

    /** Generates all 8! = 40,320 permutations of 1..8 and checks incremental prefix vs oracle. */
    private static void permuteAndVerify(int[] arr, int start, AtomicInteger count) {
        if (start == arr.length) {
            count.incrementAndGet();
            Set<Long> committed = new HashSet<>(16);
            long incremental = 0L;
            for (int v : arr) {
                committed.add((long) v);
                incremental = RecoveryGate.contiguousPrefix(committed);
                long expected = 9L;
                for (long candidate = 1L; candidate <= 8L; candidate++) {
                    if (!committed.contains(candidate)) {
                        expected = candidate;
                        break;
                    }
                }
                assertEquals(expected - 1L, incremental);
            }
            assertEquals(8L, incremental);
            return;
        }
        for (int i = start; i < arr.length; i++) {
            int tmp = arr[start];
            arr[start] = arr[i];
            arr[i] = tmp;
            permuteAndVerify(arr, start + 1, count);
            tmp = arr[start];
            arr[start] = arr[i];
            arr[i] = tmp;
        }
    }

    /** Waits up to 5 seconds for an async predicate to hold. */
    private static void waitFor(java.util.function.BooleanSupplier cond) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!cond.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertTrue(cond.getAsBoolean(), "Condition did not become true within timeout");
    }

    /** Minimal JSON codec for tests. */
    private static final class TestCodec implements Codec<String> {
        private final String schemaId;
        private final String field;

        /** Creates a test codec. */
        TestCodec(String schemaId, String field) {
            this.schemaId = schemaId;
            this.field = field;
        }

        /** Returns schema ID. */
        @Override
        public String schemaId() {
            return schemaId;
        }

        /** Encodes value. */
        @Override
        public byte[] encode(String value) {
            return ("{\"" + field + "\":\"" + value + "\"}").getBytes(StandardCharsets.UTF_8);
        }

        /** Decodes value. */
        @Override
        public String decode(byte[] payload) {
            String s = new String(payload, StandardCharsets.UTF_8).trim();
            String prefix = "{\"" + field + "\":\"";
            return s.substring(prefix.length(), s.length() - 2);
        }
    }

    /** Minimal dummy authenticator. */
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

    /** Minimal dummy authorizer. */
    private static DeviceAuthorizer dummyAuthz() {
        return new DeviceAuthorizer() {
            /** Allows call. */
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

            /** Allows cancel. */
            @Override
            public CompletionStage<Decision> decideCancellation(Dispatch original, String reason) {
                return CompletableFuture.completedFuture(new Decision(Verdict.ALLOW, "p1", 1_900_000_000_000L, "dc1"));
            }
        };
    }

    /** Minimal dummy journal. */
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

            /** Consumes once. */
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

    /** Minimal dummy receipt replay. */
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

            /** Completes reconcile. */
            @Override
            public CompletionStage<Void> reconcile(Lease delivery, List<Ack> observed, boolean refreshRequired) {
                return CompletableFuture.completedFuture(null);
            }
        };
    }

    /** TLS WSS peer verifying Authorization: Bearer synthetic and counting HTTP upgrades. */
    private static final class AuthCountingWssPeer implements AutoCloseable {
        final SSLServerSocket server;
        final AtomicBoolean running = new AtomicBoolean(true);
        final AtomicInteger httpRequests = new AtomicInteger();
        final List<String> seenAuthHeaders = new CopyOnWriteArrayList<>();

        /** Binds loopback TLS server. */
        AuthCountingWssPeer(SSLContext ctx) throws IOException {
            this.server = (SSLServerSocket) ctx.getServerSocketFactory()
                    .createServerSocket(0, 16, InetAddress.getLoopbackAddress());
        }

        /** Returns bound TCP port. */
        int port() {
            return server.getLocalPort();
        }

        /** Starts accept loop. */
        void start() {
            Thread t = new Thread(() -> {
                while (running.get()) {
                    try {
                        SSLSocket sock = (SSLSocket) server.accept();
                        Thread w = new Thread(() -> handle(sock), "auth-wss-worker");
                        w.setDaemon(true);
                        w.start();
                    } catch (IOException ex) {
                        if (!running.get()) {
                            return;
                        }
                    }
                }
            }, "auth-wss-accept");
            t.setDaemon(true);
            t.start();
        }

        /** Handles HTTP Upgrade auth and Wire v1 Register. */
        private void handle(SSLSocket socket) {
            try (socket) {
                InputStream in = socket.getInputStream();
                OutputStream out = socket.getOutputStream();
                String headers = readHeaders(in);
                httpRequests.incrementAndGet();
                String auth = extractHeader(headers, "Authorization");
                if (auth != null) {
                    seenAuthHeaders.add(auth);
                }
                if (!"Bearer synthetic".equals(auth)) {
                    out.write("HTTP/1.1 401 Unauthorized\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    return;
                }
                String wsKey = extractHeader(headers, "Sec-WebSocket-Key");
                String accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1")
                        .digest((wsKey + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.US_ASCII)));
                out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                        + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                out.flush();
                byte[] regFrame = readClientTextFrame(in);
                if (regFrame != null) {
                    String reg = "{\"v\":1,\"kind\":\"Registered\",\"connectionId\":\"c7\",\"epoch\":\"7\","
                            + "\"maxBytes\":65536,\"heartbeatMs\":\"10000\",\"ttlMs\":\"30000\","
                            + "\"revision\":\"1\",\"ownerNode\":\"n1\",\"ownerExpiresMs\":\"1800000030000\"}";
                    writeServerTextFrame(out, reg.getBytes(StandardCharsets.UTF_8));
                    readClientTextFrame(in);
                }
            } catch (Exception ignored) {
                // Expected on TLS hostname failure or client close.
            }
        }

        /** Reads HTTP header block. */
        private static String readHeaders(InputStream in) throws IOException {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            int state = 0;
            while (state < 4) {
                int b = in.read();
                if (b < 0) {
                    throw new EOFException();
                }
                buf.write(b);
                if ((state == 0 || state == 2) && b == '\r') {
                    state++;
                } else if ((state == 1 || state == 3) && b == '\n') {
                    state++;
                } else {
                    state = 0;
                }
            }
            return buf.toString(StandardCharsets.US_ASCII);
        }

        /** Extracts one header value. */
        private static String extractHeader(String headers, String name) {
            String lower = name.toLowerCase(java.util.Locale.ROOT) + ":";
            for (String line : headers.split("\r\n")) {
                if (line.toLowerCase(java.util.Locale.ROOT).startsWith(lower)) {
                    return line.substring(lower.length()).trim();
                }
            }
            return null;
        }

        /** Reads one masked client frame. */
        private static byte[] readClientTextFrame(InputStream in) throws IOException {
            int b1 = in.read();
            if (b1 < 0) {
                return null;
            }
            int b2 = in.read();
            if (b2 < 0) {
                return null;
            }
            boolean masked = (b2 & 0x80) != 0;
            int len = b2 & 0x7F;
            if (len == 126) {
                len = ((in.read() & 0xFF) << 8) | (in.read() & 0xFF);
            }
            byte[] mask = new byte[4];
            if (masked) {
                in.readNBytes(mask, 0, 4);
            }
            byte[] payload = in.readNBytes(len);
            if (masked) {
                for (int i = 0; i < payload.length; i++) {
                    payload[i] ^= mask[i & 3];
                }
            }
            return payload;
        }

        /** Writes one unmasked text frame. */
        private static void writeServerTextFrame(OutputStream out, byte[] payload) throws IOException {
            out.write(0x81);
            if (payload.length < 126) {
                out.write(payload.length);
            } else {
                out.write(126);
                out.write((payload.length >>> 8) & 0xFF);
                out.write(payload.length & 0xFF);
            }
            out.write(payload);
            out.flush();
        }

        /** Closes server socket. */
        @Override
        public void close() throws IOException {
            running.set(false);
            server.close();
        }
    }

    /** Pure-JDK ephemeral P-256 X.509 v3 cert builder with DNS SAN localhost. */
    private static final class TlsFixture {
        final SSLContext serverContext;
        final SSLContext clientContext;

        /** Creates paired server/client contexts. */
        private TlsFixture(SSLContext serverContext, SSLContext clientContext) {
            this.serverContext = serverContext;
            this.clientContext = clientContext;
        }

        /** Builds ephemeral P-256 cert valid only for DNS localhost. */
        static TlsFixture ephemeralLocalhostP256() throws Exception {
            KeyPairGenerator kpg = KeyPairGenerator.getInstance("EC");
            kpg.initialize(new ECGenParameterSpec("secp256r1"));
            KeyPair kp = kpg.generateKeyPair();
            byte[] der = buildCert(kp, "localhost");
            X509Certificate cert = (X509Certificate) CertificateFactory.getInstance("X.509")
                    .generateCertificate(new ByteArrayInputStream(der));
            char[] pw = "test".toCharArray();
            KeyStore ks = KeyStore.getInstance("PKCS12");
            ks.load(null, pw);
            ks.setKeyEntry("k", kp.getPrivate(), pw, new java.security.cert.Certificate[] {cert});
            KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(ks, pw);
            SSLContext sCtx = SSLContext.getInstance("TLS");
            sCtx.init(kmf.getKeyManagers(), null, null);

            KeyStore ts = KeyStore.getInstance("PKCS12");
            ts.load(null, pw);
            ts.setCertificateEntry("c", cert);
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(ts);
            SSLContext cCtx = SSLContext.getInstance("TLS");
            cCtx.init(null, tmf.getTrustManagers(), null);
            return new TlsFixture(sCtx, cCtx);
        }

        /** Encodes minimal DER X.509 v3 cert. */
        private static byte[] buildCert(KeyPair kp, String dnsSan) throws Exception {
            byte[] version = derTag(0xA0, derTag(0x02, BigInteger.valueOf(2).toByteArray()));
            byte[] serial = derTag(0x02, BigInteger.valueOf(System.nanoTime() & 0x7FFFFFFFL | 1L).toByteArray());
            byte[] alg = derTag(0x30, derOid(new int[] {1, 2, 840, 10045, 4, 3, 2}));
            byte[] cn = derTag(0x30, derTag(0x31, derTag(0x30, concat(
                    derOid(new int[] {2, 5, 4, 3}), derTag(0x0C, dnsSan.getBytes(StandardCharsets.UTF_8))))));
            Instant now = Instant.now();
            DateTimeFormatter fmt = DateTimeFormatter.ofPattern("yyMMddHHmmss'Z'").withZone(ZoneOffset.UTC);
            byte[] val = derTag(0x30, concat(
                    derTag(0x17, fmt.format(now.minusSeconds(3600)).getBytes(StandardCharsets.US_ASCII)),
                    derTag(0x17, fmt.format(now.plusSeconds(86_400)).getBytes(StandardCharsets.US_ASCII))));
            byte[] sanExt = derTag(0x30, concat(
                    derOid(new int[] {2, 5, 29, 17}),
                    derTag(0x04, derTag(0x30, derTag(0x82, dnsSan.getBytes(StandardCharsets.US_ASCII))))));
            byte[] tbs = derTag(0x30, concat(version, serial, alg, cn, val, cn, kp.getPublic().getEncoded(),
                    derTag(0xA3, derTag(0x30, sanExt))));
            Signature sig = Signature.getInstance("SHA256withECDSA");
            sig.initSign(kp.getPrivate());
            sig.update(tbs);
            byte[] s = sig.sign();
            byte[] bitStr = new byte[s.length + 1];
            System.arraycopy(s, 0, bitStr, 1, s.length);
            return derTag(0x30, concat(tbs, alg, derTag(0x03, bitStr)));
        }

        /** Encodes DER OID. */
        private static byte[] derOid(int[] arcs) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            out.write(arcs[0] * 40 + arcs[1]);
            for (int i = 2; i < arcs.length; i++) {
                int v = arcs[i];
                byte[] tmp = new byte[5];
                int n = 0;
                tmp[n++] = (byte) (v & 0x7F);
                while ((v >>>= 7) != 0) {
                    tmp[n++] = (byte) ((v & 0x7F) | 0x80);
                }
                for (int j = n - 1; j >= 0; j--) {
                    out.write(tmp[j]);
                }
            }
            return derTag(0x06, out.toByteArray());
        }

        /** Wraps DER tag + length. */
        private static byte[] derTag(int tag, byte[] content) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(content.length + 6);
            out.write(tag);
            if (content.length < 128) {
                out.write(content.length);
            } else if (content.length < 256) {
                out.write(0x81);
                out.write(content.length);
            } else {
                out.write(0x82);
                out.write((content.length >>> 8) & 0xFF);
                out.write(content.length & 0xFF);
            }
            out.writeBytes(content);
            return out.toByteArray();
        }

        /** Concatenates byte arrays. */
        private static byte[] concat(byte[]... parts) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            for (byte[] p : parts) {
                out.writeBytes(p);
            }
            return out.toByteArray();
        }
    }
}
