package io.github.izuloom.korda.device.jdk.internal;

import io.github.izuloom.korda.device.DeviceException;
import io.github.izuloom.korda.device.Evidence;
import io.github.izuloom.korda.device.Problem;
import io.github.izuloom.korda.device.jdk.CredentialProvider;
import io.github.izuloom.korda.device.jdk.Profile;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.net.ssl.SSLException;

/**
 * Authenticated WSS upgrade orchestrator implementing DEV-C01 TLS, header and credential-refresh
 * rules for {@code device-client-jdk}.
 *
 * <p>Enforces {@link HttpClient.Redirect#NEVER}, attaches the short-lived credential proof once
 * via the {@code Authorization} Upgrade header, erases and closes {@link Evidence} immediately
 * after building the Upgrade request, performs at most one controlled credential refresh after an
 * HTTP 401 authentication failure, and classifies TLS trust/hostname errors, redirects, forbidden
 * endpoints and repeated authentication failures as terminal without automatic reconnect.
 */
public final class Handshake {

    /** Anonymous handshake timeout in milliseconds per DEV-C01 Wire v1. */
    public static final long HANDSHAKE_TIMEOUT_MS = 5_000L;

    /**
     * Outcome classification for a WSS handshake attempt.
     */
    public enum FailureKind {
        /** Temporary network or gateway availability failure eligible for backoff retry. */
        TRANSIENT,
        /** Terminal TLS trust or hostname mismatch failure requiring host intervention. */
        TRUST_FAILURE,
        /** Terminal authentication failure after controlled credential refresh. */
        AUTH_PERMANENT,
        /** Terminal policy, redirect, or forbidden endpoint failure. */
        FORBIDDEN
    }

    /**
     * Structured handshake failure carrying its sanitized {@link DeviceException} and retry class.
     *
     * @param kind failure classification governing retry eligibility
     * @param exception sanitized device exception with safe problem code
     */
    public record HandshakeFailure(FailureKind kind, DeviceException exception) {}

    /** Prevents instantiation of this static handshake helper. */
    private Handshake() {}

    /**
     * Verifies that the host-supplied {@link HttpClient} disables redirects before any I/O.
     *
     * @param http host HTTP client
     * @throws NullPointerException if {@code http} is null
     * @throws IllegalArgumentException if {@code http.followRedirects()} is not {@code NEVER}
     */
    public static void requireNoRedirects(HttpClient http) {
        Objects.requireNonNull(http, "http");
        if (http.followRedirects() != HttpClient.Redirect.NEVER) {
            throw new IllegalArgumentException("HttpClient must configure Redirect.NEVER");
        }
    }

    /**
     * Opens one authenticated WSS connection for {@code profile}, performing at most one forced
     * credential refresh when the gateway rejects the initial Upgrade with HTTP 401.
     *
     * @param http no-redirect host HTTP client configured with host trust parameters
     * @param credentials host credential provider issuing short-lived {@link Evidence}
     * @param profile validated WSS profile
     * @param listener WebSocket listener bound to the new transport
     * @param onAuthenticating callback invoked before requesting credentials
     * @return stage resolving to the upgraded {@link WebSocket} or failing with
     *     {@link HandshakeException}
     */
    public static CompletionStage<WebSocket> open(
            HttpClient http,
            CredentialProvider credentials,
            Profile profile,
            WebSocket.Listener listener,
            Runnable onAuthenticating) {
        requireNoRedirects(http);
        Objects.requireNonNull(credentials, "credentials");
        Objects.requireNonNull(profile, "profile");
        Objects.requireNonNull(listener, "listener");
        Objects.requireNonNull(onAuthenticating, "onAuthenticating");
        return attemptUpgrade(http, credentials, profile, listener, onAuthenticating, false);
    }

    /**
     * Executes a single credential acquisition and WSS Upgrade attempt, optionally allowing one
     * refresh on HTTP 401.
     *
     * @param http host HTTP client
     * @param credentials host credential provider
     * @param profile connection profile
     * @param listener WebSocket listener
     * @param onAuthenticating status hook
     * @param refreshed whether a forced credential refresh has already been consumed
     * @return stage resolving to the upgraded {@link WebSocket}
     */
    private static CompletionStage<WebSocket> attemptUpgrade(
            HttpClient http,
            CredentialProvider credentials,
            Profile profile,
            WebSocket.Listener listener,
            Runnable onAuthenticating,
            boolean refreshed) {
        onAuthenticating.run();
        CompletionStage<Evidence> proofStage;
        try {
            proofStage = credentials.renew(profile.instance());
        } catch (Throwable ex) {
            return CompletableFuture.failedFuture(new HandshakeException(
                    FailureKind.AUTH_PERMANENT,
                    new DeviceException(new Problem("AUTH_FAILED", "Credential provider failed", false, 0L, "local")),
                    ex));
        }
        if (proofStage == null) {
            return CompletableFuture.failedFuture(new HandshakeException(
                    FailureKind.AUTH_PERMANENT,
                    new DeviceException(new Problem("AUTH_FAILED", "Credential provider returned null", false, 0L, "local")),
                    null));
        }
        return proofStage.handle((evidence, err) -> {
            if (err != null || evidence == null) {
                throw new HandshakeException(
                        FailureKind.AUTH_PERMANENT,
                        new DeviceException(new Problem("AUTH_FAILED", "Credential acquisition failed", false, 0L, "local")),
                        unwrap(err));
            }
            return evidence;
        }).thenCompose(evidence -> performWebSocketBuild(http, profile, listener, evidence))
                .handle((ws, err) -> new UpgradeOutcome(ws, err))
                .thenCompose(outcome -> {
                    if (outcome.error == null) {
                        return CompletableFuture.completedFuture(outcome.webSocket);
                    }
                    Throwable cause = unwrap(outcome.error);
                    if (cause instanceof HandshakeException he) {
                        return CompletableFuture.failedFuture(he);
                    }
                    HandshakeException classified = classifyUpgradeError(cause, refreshed);
                    if (!refreshed && isHttp401(cause)) {
                        return attemptUpgrade(http, credentials, profile, listener, onAuthenticating, true);
                    }
                    return CompletableFuture.failedFuture(classified);
                });
    }

    /**
     * Copies the credential header value out of {@code evidence}, erases temporary copies, closes
     * {@code evidence}, and initiates the JDK WebSocket Upgrade.
     *
     * @param http host HTTP client
     * @param profile connection profile
     * @param listener WebSocket listener
     * @param evidence open handshake proof to consume and close
     * @return stage resolving to the upgraded {@link WebSocket}
     */
    private static CompletionStage<WebSocket> performWebSocketBuild(
            HttpClient http, Profile profile, WebSocket.Listener listener, Evidence evidence) {
        byte[] raw = null;
        AtomicBoolean closed = new AtomicBoolean();
        try {
            raw = evidence.credential();
            String headerValue = formatAuthorizationHeader(raw);
            Arrays.fill(raw, (byte) 0);
            raw = null;
            evidence.close();
            closed.set(true);
            WebSocket.Builder builder = http.newWebSocketBuilder()
                    .connectTimeout(Duration.ofMillis(HANDSHAKE_TIMEOUT_MS))
                    .header("Authorization", headerValue);
            return builder.buildAsync(profile.uri(), listener);
        } catch (Throwable ex) {
            if (raw != null) {
                Arrays.fill(raw, (byte) 0);
            }
            if (closed.compareAndSet(false, true)) {
                try {
                    evidence.close();
                } catch (Throwable ignored) {
                    // Best-effort credential zeroization on failure.
                }
            }
            return CompletableFuture.failedFuture(new HandshakeException(
                    FailureKind.AUTH_PERMANENT,
                    new DeviceException(new Problem("AUTH_FAILED", "Invalid handshake proof", false, 0L, "local")),
                    ex));
        }
    }

    /**
     * Formats the {@code Authorization} header from validated UTF-8 credential bytes without
     * permitting CR/LF header injection.
     *
     * @param raw credential bytes from {@link Evidence}
     * @return formatted header value
     * @throws IllegalArgumentException if credential bytes contain control characters or are empty
     */
    static String formatAuthorizationHeader(byte[] raw) {
        if (raw == null || raw.length == 0) {
            throw new IllegalArgumentException("Empty credential proof");
        }
        String text = new String(raw, StandardCharsets.UTF_8);
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                throw new IllegalArgumentException("Credential proof contains control characters");
            }
        }
        if (text.startsWith("Bearer ")) {
            if (text.length() <= "Bearer ".length()) {
                throw new IllegalArgumentException("Empty bearer token");
            }
            return text;
        }
        return "Bearer " + text;
    }

    /**
     * Checks whether {@code cause} represents an HTTP 401 Unauthorized WebSocket handshake denial.
     *
     * @param cause unwrapped failure cause
     * @return {@code true} if status code is 401
     */
    private static boolean isHttp401(Throwable cause) {
        WebSocketHandshakeException whe = findCause(cause, WebSocketHandshakeException.class);
        return whe != null && whe.getResponse() != null && whe.getResponse().statusCode() == 401;
    }

    /**
     * Classifies a raw JDK WebSocket handshake exception into a sanitized {@link HandshakeException}.
     *
     * @param cause raw failure cause
     * @param refreshed whether a forced credential refresh already ran
     * @return sanitized handshake exception with accurate retry classification
     */
    static HandshakeException classifyUpgradeError(Throwable cause, boolean refreshed) {
        SSLException ssl = findCause(cause, SSLException.class);
        if (ssl != null) {
            return new HandshakeException(
                    FailureKind.TRUST_FAILURE,
                    new DeviceException(new Problem("TLS_FAILED", "TLS verification failed", false, 0L, "local")),
                    ssl);
        }
        WebSocketHandshakeException whe = findCause(cause, WebSocketHandshakeException.class);
        if (whe != null && whe.getResponse() != null) {
            int status = whe.getResponse().statusCode();
            if (status == 401) {
                return new HandshakeException(
                        FailureKind.AUTH_PERMANENT,
                        new DeviceException(new Problem(
                                "AUTH_FAILED",
                                refreshed ? "Authentication denied after refresh" : "Authentication denied",
                                false,
                                0L,
                                "local")),
                        whe);
            }
            if (status == 403 || (status >= 300 && status < 400) || status == 400 || status == 404) {
                return new HandshakeException(
                        FailureKind.FORBIDDEN,
                        new DeviceException(new Problem("ACCESS_DENIED", "Upgrade rejected by gateway", false, 0L, "local")),
                        whe);
            }
            if (status == 503 || status == 429 || status >= 500) {
                return new HandshakeException(
                        FailureKind.TRANSIENT,
                        new DeviceException(new Problem("OFFLINE", "Gateway temporarily unavailable", true, 1_000L, "local")),
                        whe);
            }
            return new HandshakeException(
                    FailureKind.FORBIDDEN,
                    new DeviceException(new Problem("PROTOCOL", "Unexpected handshake response", false, 0L, "local")),
                    whe);
        }
        return new HandshakeException(
                FailureKind.TRANSIENT,
                new DeviceException(new Problem("OFFLINE", "Transport connection failed", true, 1_000L, "local")),
                cause);
    }

    /**
     * Unwraps nested {@link CompletionException} wrappers.
     *
     * @param throwable candidate throwable
     * @return unwrapped cause
     */
    private static Throwable unwrap(Throwable throwable) {
        Throwable cur = throwable;
        while (cur instanceof CompletionException && cur.getCause() != null) {
            cur = cur.getCause();
        }
        return cur;
    }

    /**
     * Walks the causal chain looking for an instance of {@code type}.
     *
     * @param <T> target throwable type
     * @param root starting throwable
     * @param type expected throwable class
     * @return matching throwable or {@code null}
     */
    private static <T extends Throwable> T findCause(Throwable root, Class<T> type) {
        Throwable cur = root;
        while (cur != null) {
            if (type.isInstance(cur)) {
                return type.cast(cur);
            }
            cur = cur.getCause();
        }
        return null;
    }

    /**
     * Internal carrier pairing an async Upgrade result with its error for stage composition.
     */
    private record UpgradeOutcome(WebSocket webSocket, Throwable error) {}

    /**
     * Internal exception wrapping a classified handshake failure without leaking sensitive details.
     */
    public static final class HandshakeException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final FailureKind kind;
        private final DeviceException deviceException;
        private final Throwable transportCause;

        /**
         * Creates a classified handshake exception.
         *
         * @param kind failure class governing retry behavior
         * @param deviceException sanitized public device exception
         * @param transportCause underlying transport error kept internal for SSL diagnostics
         */
        public HandshakeException(FailureKind kind, DeviceException deviceException, Throwable transportCause) {
            super(deviceException.problem().code());
            this.kind = Objects.requireNonNull(kind, "kind");
            this.deviceException = Objects.requireNonNull(deviceException, "deviceException");
            this.transportCause = transportCause;
        }

        /**
         * Returns the handshake failure classification.
         *
         * @return failure kind
         */
        public FailureKind kind() {
            return kind;
        }

        /**
         * Returns the sanitized public {@link DeviceException}.
         *
         * @return sanitized device exception
         */
        public DeviceException deviceException() {
            return deviceException;
        }

        /**
         * Returns the underlying transport cause (for example {@link javax.net.ssl.SSLHandshakeException})
         * when available for host diagnostics.
         *
         * @return underlying transport throwable or {@code null}
         */
        public Throwable transportCause() {
            return transportCause;
        }
    }
}
