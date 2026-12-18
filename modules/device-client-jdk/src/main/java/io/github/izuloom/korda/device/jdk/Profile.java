package io.github.izuloom.korda.device.jdk;

import io.github.izuloom.korda.device.Endpoint;
import java.net.URI;
import java.util.Locale;
import java.util.Objects;

/**
 * Immutable connection profile selecting an absolute WSS authority, authenticated device
 * {@link Endpoint} incarnation, negotiated UTF-8 envelope ceiling and concurrent logical call cap.
 *
 * <p>Requires an explicit hostname, scheme {@code wss}, no user information, no query, no
 * fragment, no path traversal or credential-bearing path markers, {@code maxBytes} in
 * {@code 8192..65536}, and {@code maxCalls} in {@code 1..64}. {@link #toString()} returns only
 * {@code "Profile"} so connection targets and host configuration never leak into diagnostics.
 *
 * @param uri absolute host-configured WSS URI with an explicit hostname and literal path
 * @param instance authenticated endpoint incarnation advertised during registration
 * @param maxBytes maximum assembled UTF-8 envelope size in bytes, {@code 8192..65536}
 * @param maxCalls maximum active logical calls admitted on this connection, {@code 1..64}
 */
public record Profile(URI uri, Endpoint instance, int maxBytes, int maxCalls) {

    /** Minimum permitted negotiated envelope size in UTF-8 bytes. */
    private static final int MIN_MAX_BYTES = 8_192;

    /** Maximum permitted negotiated envelope size in UTF-8 bytes. */
    private static final int MAX_MAX_BYTES = 65_536;

    /** Minimum permitted concurrent logical calls. */
    private static final int MIN_MAX_CALLS = 1;

    /** Maximum permitted concurrent logical calls. */
    private static final int MAX_MAX_CALLS = 64;

    /**
     * Validates all DEV-C01 profile URI, endpoint and capacity bounds synchronously before I/O.
     *
     * @throws NullPointerException if {@code uri} or {@code instance} is null
     * @throws IllegalArgumentException if {@code uri} is not a safe absolute WSS URI or if
     *     {@code maxBytes} or {@code maxCalls} is out of range
     */
    public Profile {
        Objects.requireNonNull(uri, "uri");
        Objects.requireNonNull(instance, "instance");
        validateUri(uri);
        if (maxBytes < MIN_MAX_BYTES || maxBytes > MAX_MAX_BYTES) {
            throw new IllegalArgumentException("maxBytes must be in 8192..65536");
        }
        if (maxCalls < MIN_MAX_CALLS || maxCalls > MAX_MAX_CALLS) {
            throw new IllegalArgumentException("maxCalls must be in 1..64");
        }
    }

    /**
     * Returns only the simple type name so host endpoints and URIs never appear in diagnostics.
     *
     * @return the constant string {@code "Profile"}
     */
    @Override
    public final String toString() {
        return "Profile";
    }

    /**
     * Enforces strict DEV-C01 WSS URI syntax without credentials, queries, fragments or traversal.
     *
     * @param candidate URI to validate
     * @throws IllegalArgumentException if the URI violates WSS profile rules
     */
    private static void validateUri(URI candidate) {
        if (!candidate.isAbsolute() || !"wss".equals(candidate.getScheme())) {
            throw new IllegalArgumentException("Profile URI must use absolute wss scheme");
        }
        String host = candidate.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("Profile URI must declare an explicit hostname");
        }
        int port = candidate.getPort();
        if (port != -1 && (port < 1 || port > 65_535)) {
            throw new IllegalArgumentException("Profile URI port out of range");
        }
        if (candidate.getRawUserInfo() != null) {
            throw new IllegalArgumentException("Profile URI must not contain user info");
        }
        if (candidate.getRawQuery() != null) {
            throw new IllegalArgumentException("Profile URI must not contain a query string");
        }
        if (candidate.getRawFragment() != null) {
            throw new IllegalArgumentException("Profile URI must not contain a fragment");
        }
        String rawPath = candidate.getRawPath();
        if (rawPath == null || rawPath.isEmpty() || !rawPath.startsWith("/")) {
            throw new IllegalArgumentException("Profile URI must specify an absolute path");
        }
        if (rawPath.indexOf('%') >= 0 || rawPath.indexOf('*') >= 0) {
            throw new IllegalArgumentException("Profile URI path must be literal without escapes or wildcards");
        }
        String[] segments = rawPath.substring(1).split("/", -1);
        for (String segment : segments) {
            if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment)) {
                throw new IllegalArgumentException("Profile URI path must not contain empty or dot segments");
            }
            String lower = segment.toLowerCase(Locale.ROOT);
            if (lower.contains("token=")
                    || lower.contains("bearer")
                    || lower.contains("secret=")
                    || lower.contains("password=")
                    || lower.contains("apikey=")) {
                throw new IllegalArgumentException("Profile URI path must not carry credentials");
            }
        }
    }
}
