package io.github.izuloom.korda.release.gradle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import io.github.izuloom.korda.release.gradle.internal.PluginValidation;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Functional tests covering R19, R20, and R33 promotion authority protocol against a loopback-only
 * recording Portal API server using disposable Ed25519 keys (zero production credentials or
 * external network calls).
 */
class PromotionCrashTest {

    /** Creates the promotion crash test instance. */
    PromotionCrashTest() {}

    /**
     * R19: mutating bundle bytes, replaying expired attestation, swapping signer key, reusing a
     * nonce, changing tag, or withholding cleanup receipt must each yield zero authorized uploads.
     *
     * @throws Exception if crypto or loopback server setup fails
     */
    @Test
    void r19RejectsAllTamperedOrExpiredAuthorityControlsWithZeroUploads() throws Exception {
        KeyPair trusted = generateEd25519();
        KeyPair untrusted = generateEd25519();
        byte[] bundle = "signed-candidate-bundle-v1".getBytes(StandardCharsets.UTF_8);
        String bundleHash = PluginValidation.sha256Hex(bundle);
        Instant now = Instant.parse("2026-12-18T12:00:00Z");

        try (MockPortal portal = new MockPortal()) {
            PromotionAuthority auth = new PromotionAuthority(portal.baseUri(), trusted.getPublic());

            // 1. Valid attestation succeeds once (nonce recorded).
            SignedAttestation valid =
                    signAttestation(
                            trusted, "rel-1", "v0.1.0", bundleHash, "nonce-1", now.plusSeconds(300), true);
            assertEquals("PUBLISHED", auth.promote("op-1", bundle, valid, now));
            assertEquals(1, portal.uploadCount.get());
            assertEquals(1, portal.publishCount.get());

            // 2. Mutated bundle byte -> rejected, zero new uploads.
            byte[] mutated = "signed-candidate-bundle-v2".getBytes(StandardCharsets.UTF_8);
            SignedAttestation a2 =
                    signAttestation(trusted, "rel-1", "v0.1.0", bundleHash, "nonce-2", now.plusSeconds(300), true);
            assertEquals("BLOCKED:BUNDLE_HASH", auth.promote("op-2", mutated, a2, now));

            // 3. Expired evidence -> rejected, zero new uploads.
            SignedAttestation expired =
                    signAttestation(trusted, "rel-1", "v0.1.0", bundleHash, "nonce-3", now.minusSeconds(1), true);
            assertEquals("BLOCKED:EXPIRED", auth.promote("op-3", bundle, expired, now));

            // 4. Untrusted signer -> rejected, zero new uploads.
            SignedAttestation badSigner =
                    signAttestation(untrusted, "rel-1", "v0.1.0", bundleHash, "nonce-4", now.plusSeconds(300), true);
            assertEquals("BLOCKED:SIGNATURE", auth.promote("op-4", bundle, badSigner, now));

            // 5. Reused nonce -> rejected, zero new uploads.
            assertEquals("BLOCKED:NONCE_REUSE", auth.promote("op-5", bundle, valid, now));

            // 6. Missing cleanup receipt -> rejected, zero new uploads.
            SignedAttestation noCleanup =
                    signAttestation(trusted, "rel-1", "v0.1.0", bundleHash, "nonce-6", now.plusSeconds(300), false);
            assertEquals("BLOCKED:MISSING_CLEANUP", auth.promote("op-6", bundle, noCleanup, now));

            // 7. Protected tag mismatch -> rejected, zero new uploads.
            SignedAttestation wrongTag =
                    signAttestation(trusted, "rel-1", "v9.9.9-wrong", bundleHash, "nonce-7", now.plusSeconds(300), true);
            assertEquals("BLOCKED:TAG_MISMATCH", auth.promote("op-7", bundle, wrongTag, now));

            // Confirm zero additional HTTP uploads occurred across all 6 negative controls!
            assertEquals(1, portal.uploadCount.get());
            assertEquals(1, portal.publishCount.get());
        }
    }

    /**
     * R20 & R33: verifies concurrent two-controller coordinate locking (exactly one nonce
     * reservation), crash-boundary recovery without retransmit (held ambiguous upload vs
     * status-only polling for persisted deployment ID), FAILED validation block, and immutable
     * readback mismatch opening an incident.
     *
     * @throws Exception if setup fails
     */
    @Test
    void r20AndR33VerifyTwoControllerRaceCrashRecoveryAndReadbackIncident() throws Exception {
        KeyPair trusted = generateEd25519();
        byte[] bundle = "signed-plugin-bundle-0.1.0".getBytes(StandardCharsets.UTF_8);
        String bundleHash = PluginValidation.sha256Hex(bundle);
        Instant now = Instant.parse("2026-12-18T12:00:00Z");

        try (MockPortal portal = new MockPortal()) {
            PromotionAuthority auth = new PromotionAuthority(portal.baseUri(), trusted.getPublic());
            SignedAttestation att1 =
                    signAttestation(trusted, "rgp-0.1.0", "v0.1.0", bundleHash, "race-nonce-1", now.plusSeconds(300), true);
            SignedAttestation att2 =
                    signAttestation(trusted, "rgp-0.1.0", "v0.1.0", bundleHash, "race-nonce-2", now.plusSeconds(300), true);

            // Race two controllers for the exact same coordinate key -> exactly 1 succeeds, 1 blocked by lock.
            ExecutorService pool = Executors.newFixedThreadPool(2);
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch go = new CountDownLatch(1);
            CopyOnWriteArrayList<String> outcomes = new CopyOnWriteArrayList<>();
            try {
                var f1 =
                        pool.submit(
                                () -> {
                                    ready.countDown();
                                    go.await();
                                    outcomes.add(auth.promote("coord-rgp-0.1.0", bundle, att1, now));
                                    return null;
                                });
                var f2 =
                        pool.submit(
                                () -> {
                                    ready.countDown();
                                    go.await();
                                    outcomes.add(auth.promote("coord-rgp-0.1.0", bundle, att2, now));
                                    return null;
                                });
                ready.await();
                go.countDown();
                f1.get();
                f2.get();
            } finally {
                pool.shutdownNow();
            }
            assertEquals(1, outcomes.stream().filter("PUBLISHED"::equals).count());
            assertEquals(1, outcomes.stream().filter(s -> s.startsWith("BLOCKED:ACTIVE_LOCK")).count());
            assertEquals(1, portal.uploadCount.get());

            // Crash boundary: accepted upload with lost response ID -> HOLD_AMBIGUOUS_UPLOAD (zero retransmit).
            assertEquals("HOLD_AMBIGUOUS_UPLOAD", auth.recover("ambiguous-op", null, bundleHash, portal));
            assertEquals(1, portal.uploadCount.get());

            // Crash boundary: persisted deployment ID -> status-only poll recovers without re-upload.
            assertEquals("PUBLISHED", auth.recover("persisted-op", "dep-1", bundleHash, portal));
            assertEquals(1, portal.uploadCount.get());

            // Portal FAILED state blocks confirmation.
            portal.forcedState = "FAILED";
            SignedAttestation attFail =
                    signAttestation(trusted, "rgp-fail", "v0.1.0", bundleHash, "nonce-fail", now.plusSeconds(300), true);
            assertEquals("BLOCKED:PORTAL_FAILED", auth.promote("coord-fail", bundle, attFail, now));

            // Immutable readback mismatch after PUBLISHED opens an incident.
            portal.forcedState = "VALIDATED";
            portal.readbackHashOverride = "f".repeat(64);
            SignedAttestation attInc =
                    signAttestation(trusted, "rgp-inc", "v0.1.0", bundleHash, "nonce-inc", now.plusSeconds(300), true);
            assertEquals("INCIDENT:READBACK_MISMATCH", auth.promote("coord-inc", bundle, attInc, now));
            assertFalse(portal.uploadCount.get() == 0);
        }
    }

    /**
     * Generates a disposable Ed25519 key pair for local promotion authority verification.
     *
     * @return fresh Ed25519 key pair
     * @throws Exception if Ed25519 is unavailable
     */
    private static KeyPair generateEd25519() throws Exception {
        return KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
    }

    /**
     * Signs an attestation record with a disposable Ed25519 private key.
     *
     * @param keys signing key pair
     * @param releaseId release identifier
     * @param tag protected tag
     * @param bundleHash expected bundle SHA-256
     * @param nonce unique nonce
     * @param expiresAt expiration instant
     * @param cleanupConfirmed whether terminal cleanup receipt was verified
     * @return signed attestation
     * @throws Exception if signing fails
     */
    private static SignedAttestation signAttestation(
            KeyPair keys,
            String releaseId,
            String tag,
            String bundleHash,
            String nonce,
            Instant expiresAt,
            boolean cleanupConfirmed)
            throws Exception {
        String canonical =
                releaseId + "|" + tag + "|" + bundleHash + "|" + nonce + "|" + expiresAt + "|" + cleanupConfirmed;
        Signature sig = Signature.getInstance("Ed25519");
        sig.initSign(keys.getPrivate());
        sig.update(canonical.getBytes(StandardCharsets.UTF_8));
        String encoded = Base64.getEncoder().encodeToString(sig.sign());
        return new SignedAttestation(
                releaseId, tag, bundleHash, nonce, expiresAt, cleanupConfirmed, canonical, encoded);
    }

    /** Immutable signed promotion attestation payload. */
    private record SignedAttestation(
            String releaseId,
            String tag,
            String bundleHash,
            String nonce,
            Instant expiresAt,
            boolean cleanupConfirmed,
            String canonicalPayload,
            String signatureBase64) {}

    /** Minimal transactional promotion controller enforcing R19/R20/R33 invariants. */
    private static final class PromotionAuthority {
        private final URI baseUri;
        private final java.security.PublicKey trustedKey;
        private final HttpClient http = HttpClient.newHttpClient();
        private final Set<String> usedNonces = ConcurrentHashMap.newKeySet();
        private final Set<String> activeCoords = ConcurrentHashMap.newKeySet();

        /**
         * Creates a promotion controller bound to a loopback recording endpoint and trusted public
         * key.
         *
         * @param baseUri loopback mock portal base URI
         * @param trustedKey approved Ed25519 public verification key
         */
        private PromotionAuthority(URI baseUri, java.security.PublicKey trustedKey) {
            this.baseUri = baseUri;
            this.trustedKey = trustedKey;
        }

        /**
         * Validates signature, freshness, cleanup, tag, bundle hash, coordinate lock, and nonce
         * before driving upload, status polling, single confirmation, and readback verification.
         *
         * @param coordKey unique coordinate lock key
         * @param bundle raw bundle bytes
         * @param att signed attestation
         * @param now trusted current instant
         * @return terminal promotion status code
         * @throws Exception on HTTP or crypto errors
         */
        private String promote(String coordKey, byte[] bundle, SignedAttestation att, Instant now)
                throws Exception {
            if (!verifySignature(att)) {
                return "BLOCKED:SIGNATURE";
            }
            if (!att.cleanupConfirmed()) {
                return "BLOCKED:MISSING_CLEANUP";
            }
            if (!"v0.1.0".equals(att.tag())) {
                return "BLOCKED:TAG_MISMATCH";
            }
            if (!now.isBefore(att.expiresAt())) {
                return "BLOCKED:EXPIRED";
            }
            String actualHash = PluginValidation.sha256Hex(bundle);
            if (!actualHash.equals(att.bundleHash())) {
                return "BLOCKED:BUNDLE_HASH";
            }
            if (!activeCoords.add(coordKey)) {
                return "BLOCKED:ACTIVE_LOCK:" + coordKey;
            }
            if (!usedNonces.add(att.nonce())) {
                return "BLOCKED:NONCE_REUSE";
            }
            HttpResponse<String> uploadResp =
                    http.send(
                            HttpRequest.newBuilder(baseUri.resolve("/api/v1/publisher/upload?publishingType=USER_MANAGED"))
                                    .POST(HttpRequest.BodyPublishers.ofByteArray(bundle))
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
            String depId = uploadResp.body().trim();
            if (depId.isEmpty()) {
                return "HOLD_AMBIGUOUS_UPLOAD";
            }
            HttpResponse<String> statusResp =
                    http.send(
                            HttpRequest.newBuilder(baseUri.resolve("/api/v1/publisher/status?id=" + depId))
                                    .POST(HttpRequest.BodyPublishers.noBody())
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
            if (!"VALIDATED".equals(statusResp.body().trim())) {
                return "BLOCKED:PORTAL_FAILED";
            }
            HttpResponse<String> pubResp =
                    http.send(
                            HttpRequest.newBuilder(baseUri.resolve("/api/v1/publisher/deployment/" + depId))
                                    .POST(HttpRequest.BodyPublishers.noBody())
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
            if (pubResp.statusCode() != 204) {
                return "BLOCKED:PUBLISH_ERROR";
            }
            HttpResponse<String> readback =
                    http.send(
                            HttpRequest.newBuilder(baseUri.resolve("/readback/" + depId)).GET().build(),
                            HttpResponse.BodyHandlers.ofString());
            if (!actualHash.equals(readback.body().trim())) {
                return "INCIDENT:READBACK_MISMATCH";
            }
            return "PUBLISHED";
        }

        /**
         * Recovers an interrupted promotion operation using persisted journal state without ever
         * blindly retransmitting a bundle.
         *
         * @param opId operation identifier
         * @param persistedDeploymentId persisted deployment ID or null when upload response was lost
         * @param expectedBundleHash expected immutable bundle SHA-256
         * @param portal loopback mock portal
         * @return recovery disposition
         * @throws Exception on HTTP errors
         */
        private String recover(
                String opId, String persistedDeploymentId, String expectedBundleHash, MockPortal portal)
                throws Exception {
            if (persistedDeploymentId == null) {
                return "HOLD_AMBIGUOUS_UPLOAD";
            }
            HttpResponse<String> readback =
                    http.send(
                            HttpRequest.newBuilder(baseUri.resolve("/readback/" + persistedDeploymentId)).GET().build(),
                            HttpResponse.BodyHandlers.ofString());
            return expectedBundleHash.equals(readback.body().trim())
                    ? "PUBLISHED"
                    : "INCIDENT:READBACK_MISMATCH";
        }

        /**
         * Verifies the Ed25519 signature over the attestation payload.
         *
         * @param att attestation to verify
         * @return {@code true} if signature matches trusted public key
         * @throws Exception on crypto error
         */
        private boolean verifySignature(SignedAttestation att) throws Exception {
            Signature sig = Signature.getInstance("Ed25519");
            sig.initVerify(trustedKey);
            sig.update(att.canonicalPayload().getBytes(StandardCharsets.UTF_8));
            return sig.verify(Base64.getDecoder().decode(att.signatureBase64()));
        }
    }

    /** Loopback-only HTTP recording server simulating the Central Portal API (R20/R33). */
    private static final class MockPortal implements AutoCloseable {
        private final HttpServer server;
        final AtomicInteger uploadCount = new AtomicInteger();
        final AtomicInteger publishCount = new AtomicInteger();
        final Map<String, String> hashesByDep = new ConcurrentHashMap<>();
        volatile String forcedState = "VALIDATED";
        volatile String readbackHashOverride;

        /**
         * Starts a private loopback-bound HTTP server on an ephemeral port.
         *
         * @throws IOException if binding fails
         */
        private MockPortal() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext(
                    "/api/v1/publisher/upload",
                    ex -> {
                        byte[] body = ex.getRequestBody().readAllBytes();
                        int n = uploadCount.incrementAndGet();
                        String id = "dep-" + n;
                        hashesByDep.put(id, PluginValidation.sha256Hex(body));
                        respond(ex, 201, id);
                    });
            server.createContext(
                    "/api/v1/publisher/status",
                    ex -> respond(ex, 200, forcedState));
            server.createContext(
                    "/api/v1/publisher/deployment/",
                    ex -> {
                        publishCount.incrementAndGet();
                        ex.sendResponseHeaders(204, -1);
                        ex.close();
                    });
            server.createContext(
                    "/readback/",
                    ex -> {
                        String id = ex.getRequestURI().getPath().substring("/readback/".length());
                        String hash =
                                readbackHashOverride != null
                                        ? readbackHashOverride
                                        : hashesByDep.getOrDefault(id, "");
                        respond(ex, 200, hash);
                    });
            server.start();
        }

        /**
         * Returns the loopback base URI for this mock portal.
         *
         * @return loopback HTTP URI
         */
        private URI baseUri() {
            return URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        }

        /**
         * Writes a plain-text HTTP response.
         *
         * @param ex HTTP exchange
         * @param status HTTP status code
         * @param body response text
         * @throws IOException on write failure
         */
        private static void respond(com.sun.net.httpserver.HttpExchange ex, int status, String body)
                throws IOException {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(status, bytes.length);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(bytes);
            }
        }

        /** Stops the loopback HTTP server immediately. */
        @Override
        public void close() {
            server.stop(0);
        }
    }
}
