package io.github.izuloom.korda.device.spring;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Package-private externalized configuration properties for the DEV-C01 Spring Boot gateway
 * starter bound strictly under {@code korda.device.gateway} with unknown fields rejected.
 *
 * @param enabled opt-in switch activating the servlet gateway auto-configuration (default false)
 * @param path single absolute literal WebSocket route path (default {@code /korda/device/v1})
 * @param allowedOrigins exact HTTPS browser origin allowlist (default empty; wildcards forbidden)
 * @param allowNative whether absent-Origin authenticated native WSS clients are permitted
 * @param multiNode whether cross-node relay mode is enabled (requires unique {@code GatewayRelay})
 * @param drainTimeout graceful shutdown drain ceiling in {@code 0..60000} whole ms (default 10s)
 * @param nodeId mandatory unique DEV-C01 node identifier matching {@code [A-Za-z0-9_-]{1,128}}
 */
@ConfigurationProperties(prefix = "korda.device.gateway", ignoreUnknownFields = false)
record GatewayProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("/korda/device/v1") String path,
        @DefaultValue List<String> allowedOrigins,
        @DefaultValue("false") boolean allowNative,
        @DefaultValue("false") boolean multiNode,
        @DefaultValue("10s") Duration drainTimeout,
        String nodeId) {

    /** Default literal WebSocket endpoint path. */
    static final String DEFAULT_PATH = "/korda/device/v1";

    /** Default graceful drain timeout (10 seconds). */
    static final Duration DEFAULT_DRAIN_TIMEOUT = Duration.ofSeconds(10);

    /** Maximum permitted graceful drain timeout in milliseconds. */
    private static final long MAX_DRAIN_MS = 60_000L;

    /**
     * Normalizes defaulted optional components and strictly validates every DEV-C01 gateway
     * property before bean wiring or route publication.
     *
     * @throws IllegalArgumentException if any configured value violates DEV-C01 gateway constraints
     */
    GatewayProperties {
        path = (path == null) ? DEFAULT_PATH : path;
        drainTimeout = (drainTimeout == null) ? DEFAULT_DRAIN_TIMEOUT : drainTimeout;
        if (allowedOrigins == null) {
            allowedOrigins = List.of();
        } else {
            List<String> copy = new ArrayList<>(allowedOrigins.size());
            for (String origin : allowedOrigins) {
                if (origin == null) {
                    throw new IllegalArgumentException("allowed-origins must not contain null entries");
                }
                validateHttpsOrigin(origin);
                copy.add(origin);
            }
            allowedOrigins = List.copyOf(copy);
        }
        validateLiteralPath(path);
        validateDrainTimeout(drainTimeout);
        if (enabled) {
            validateNodeId(nodeId);
            if (!allowNative && allowedOrigins.isEmpty()) {
                throw new IllegalArgumentException(
                        "Enabled gateway requires either allow-native=true or at least one HTTPS allowed-origin");
            }
        } else if (nodeId != null) {
            validateNodeId(nodeId);
        }
    }

    /**
     * Returns only the simple type name so deployment host details stay redacted in logs.
     *
     * @return the constant string {@code "GatewayProperties"}
     */
    @Override
    public final String toString() {
        return "GatewayProperties";
    }

    /** Validates a single literal absolute WebSocket path with no wildcards, escapes or dot segments. */
    private static void validateLiteralPath(String candidate) {
        if (candidate.isEmpty() || !candidate.startsWith("/")) {
            throw new IllegalArgumentException("Gateway path must be a non-empty absolute path");
        }
        if (candidate.indexOf('?') >= 0
                || candidate.indexOf('#') >= 0
                || candidate.indexOf('%') >= 0
                || candidate.indexOf('*') >= 0
                || candidate.indexOf('\\') >= 0) {
            throw new IllegalArgumentException("Gateway path must be literal without query, fragment, escapes or wildcards");
        }
        if (candidate.length() > 1 && candidate.endsWith("/")) {
            throw new IllegalArgumentException("Gateway path must not have a trailing slash");
        }
        if (candidate.length() > 1) {
            String[] segments = candidate.substring(1).split("/", -1);
            for (String segment : segments) {
                if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment)) {
                    throw new IllegalArgumentException("Gateway path must not contain empty or dot segments");
                }
                for (int i = 0; i < segment.length(); i++) {
                    char c = segment.charAt(i);
                    if (c <= 0x20 || c >= 0x7F) {
                        throw new IllegalArgumentException("Gateway path contains non-printable or whitespace characters");
                    }
                }
            }
        }
    }

    /** Validates an exact HTTPS origin without wildcards, user info, paths, queries or fragments. */
    private static void validateHttpsOrigin(String origin) {
        if (origin.isEmpty() || origin.indexOf('*') >= 0) {
            throw new IllegalArgumentException("Origin allowlist forbids empty or wildcard origins");
        }
        URI uri;
        try {
            uri = URI.create(origin);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Malformed HTTPS origin", ex);
        }
        if (!"https".equals(uri.getScheme())) {
            throw new IllegalArgumentException("Allowed origins must use exact https scheme");
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new IllegalArgumentException("Allowed origin must declare an explicit host");
        }
        if (uri.getRawUserInfo() != null
                || uri.getRawQuery() != null
                || uri.getRawFragment() != null) {
            throw new IllegalArgumentException("Allowed origin must not include userInfo, query or fragment");
        }
        String rawPath = uri.getRawPath();
        if (rawPath != null && !rawPath.isEmpty()) {
            throw new IllegalArgumentException("Allowed origin must not include a path");
        }
        int port = uri.getPort();
        if (port != -1 && (port < 1 || port > 65_535)) {
            throw new IllegalArgumentException("Allowed origin port out of range");
        }
    }

    /** Validates drain timeout in 0..60000 whole milliseconds. */
    private static void validateDrainTimeout(Duration timeout) {
        Objects.requireNonNull(timeout, "drainTimeout");
        if (timeout.isNegative()
                || timeout.toMillis() > MAX_DRAIN_MS
                || (timeout.toNanosPart() % 1_000_000) != 0) {
            throw new IllegalArgumentException("drain-timeout must be 0..60000 whole milliseconds");
        }
    }

    /** Validates mandatory DEV-C01 plain node identifier {@code [A-Za-z0-9_-]{1,128}}. */
    private static void validateNodeId(String id) {
        if (id == null || id.isEmpty() || id.length() > 128) {
            throw new IllegalArgumentException("node-id is mandatory and must be 1..128 characters");
        }
        for (int i = 0; i < id.length(); i++) {
            char c = id.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z')
                    || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9')
                    || c == '_'
                    || c == '-';
            if (!ok) {
                throw new IllegalArgumentException("node-id contains invalid characters");
            }
        }
    }
}
