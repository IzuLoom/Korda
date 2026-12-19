package io.github.izuloom.korda.signalr.internal.transport;

import io.github.izuloom.korda.signalr.HubIdentity;
import io.github.izuloom.korda.signalr.spi.TransportRequest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.OptionalInt;

/**
 * Parses negotiation query parameters and encodes compact UTF-8 JSON payloads for {@code POST P/negotiate} and
 * {@code POST P/refresh} matching ASP.NET Core SignalR and SR-HTTP exactly.
 */
final class NegotiationCodec {

    private static final int MAX_SUPPORTED_VERSION = 1;
    private static final int MIN_SUPPORTED_VERSION = 0;

    private static final byte[] NON_INTEGER_VERSION_ERROR = TransportConstants.utf8(
            "{\"error\":\"The client requested a non-integer protocol version.\"}");

    private static final byte[] EMPTY_JSON_OBJECT = TransportConstants.utf8("{}");

    /** Prevents instantiation of this static codec utility. */
    private NegotiationCodec() {}

    /**
     * Parsed outcome of the {@code negotiateVersion} query parameter.
     *
     * @param version negotiated protocol version (0 or 1) when valid
     * @param errorJson pre-encoded error JSON payload when invalid or unsupported, or {@code null} when valid
     */
    record VersionParseResult(int version, byte[] errorJson) {

        /**
         * Returns whether parsing produced a supported negotiation protocol version.
         *
         * @return {@code true} when valid
         */
        boolean isValid() {
            return errorJson == null;
        }
    }

    /**
     * Parses the optional {@code negotiateversion} query parameter as a signed decimal 32-bit integer allowing
     * surrounding whitespace, clamping versions above 1 to 1 and rejecting malformed or negative inputs without
     * allocating a connection slot.
     *
     * @param request immutable transport request
     * @return parsed version or exact SR-HTTP error JSON
     */
    static VersionParseResult parseNegotiateVersion(TransportRequest request) {
        List<String> values = request.query().get("negotiateversion");
        if (values == null || values.isEmpty()) {
            return new VersionParseResult(0, null);
        }
        String raw = values.getFirst();
        Integer parsed = parseSignedDecimalInt32(raw);
        if (parsed == null) {
            return new VersionParseResult(0, NON_INTEGER_VERSION_ERROR);
        }
        int v = parsed;
        if (v < MIN_SUPPORTED_VERSION) {
            String json = "{\"error\":\"The client requested version '"
                    + v
                    + "', but the server does not support this version.\"}";
            return new VersionParseResult(0, json.getBytes(StandardCharsets.UTF_8));
        }
        return new VersionParseResult(Math.min(v, MAX_SUPPORTED_VERSION), null);
    }

    /**
     * Parses the optional {@code usestatefulreconnect} query parameter using trimmed ASCII case-insensitive matching
     * against {@code "true"}.
     *
     * @param request immutable transport request
     * @return {@code true} only when explicitly {@code true}
     */
    static boolean parseUseStatefulReconnect(TransportRequest request) {
        List<String> values = request.query().get("usestatefulreconnect");
        if (values == null || values.isEmpty()) {
            return false;
        }
        return "true".equalsIgnoreCase(values.getFirst().trim());
    }

    /**
     * Computes the optional {@code tokenLifetimeSeconds} hint from a verified identity's UTC expiration against
     * {@code now}, truncating positive remaining lifetimes to whole seconds and clamping at {@link Integer#MAX_VALUE}.
     *
     * @param identity verified caller identity
     * @param now current UTC instant
     * @return optional non-negative lifetime hint in whole seconds
     */
    static OptionalInt computeTokenLifetimeSeconds(HubIdentity identity, Instant now) {
        if (identity.expiresAt().isEmpty()) {
            return OptionalInt.empty();
        }
        Duration remaining = Duration.between(now, identity.expiresAt().get());
        if (remaining.isNegative() || remaining.isZero()) {
            return OptionalInt.empty();
        }
        long wholeSeconds = remaining.getSeconds();
        int clamped = wholeSeconds >= Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) wholeSeconds;
        return OptionalInt.of(clamped);
    }

    /**
     * Encodes a successful compact UTF-8 negotiation JSON response without a record separator.
     *
     * @param negotiateVersion negotiated protocol version (0 or 1)
     * @param connectionId public 22-character base64url connection identifier
     * @param connectionToken private 22-character base64url connection token for v1, or {@code null} for v0
     * @param useStatefulReconnect {@code true} to include {@code "useStatefulReconnect":true}
     * @param webSocketAvailable {@code true} to advertise WebSockets ahead of SSE and LongPolling
     * @param tokenLifetimeSeconds optional lifetime hint included only when authentication refresh is enabled
     * @return compact UTF-8 JSON bytes
     */
    static byte[] encodeNegotiateSuccess(
            int negotiateVersion,
            String connectionId,
            String connectionToken,
            boolean useStatefulReconnect,
            boolean webSocketAvailable,
            OptionalInt tokenLifetimeSeconds) {
        StringBuilder sb = new StringBuilder(320);
        sb.append('{');
        if (useStatefulReconnect) {
            sb.append("\"useStatefulReconnect\":true,");
        }
        sb.append("\"negotiateVersion\":").append(negotiateVersion);
        sb.append(",\"connectionId\":\"").append(connectionId).append('"');
        if (negotiateVersion > 0 && connectionToken != null) {
            sb.append(",\"connectionToken\":\"").append(connectionToken).append('"');
        }
        if (tokenLifetimeSeconds.isPresent()) {
            sb.append(",\"tokenLifetimeSeconds\":").append(tokenLifetimeSeconds.getAsInt());
        }
        sb.append(",\"availableTransports\":[");
        boolean first = true;
        if (webSocketAvailable) {
            sb.append("{\"transport\":\"WebSockets\",\"transferFormats\":[\"Text\",\"Binary\"]}");
            first = false;
        }
        if (!first) {
            sb.append(',');
        }
        sb.append("{\"transport\":\"ServerSentEvents\",\"transferFormats\":[\"Text\"]}");
        sb.append(",{\"transport\":\"LongPolling\",\"transferFormats\":[\"Text\",\"Binary\"]}");
        sb.append("]}");
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Encodes a successful refresh JSON response ({@code {}} or {@code {"tokenLifetimeSeconds":N}}).
     *
     * @param tokenLifetimeSeconds optional whole-second lifetime hint
     * @return compact UTF-8 JSON bytes
     */
    static byte[] encodeRefreshSuccess(OptionalInt tokenLifetimeSeconds) {
        if (tokenLifetimeSeconds.isEmpty()) {
            return EMPTY_JSON_OBJECT;
        }
        return ("{\"tokenLifetimeSeconds\":" + tokenLifetimeSeconds.getAsInt() + "}")
                .getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Encodes a literal refresh error JSON object {@code {"error":"<code>"}}.
     *
     * @param code exact SR-HTTP literal error code
     * @return compact UTF-8 JSON bytes
     */
    static byte[] encodeRefreshError(String code) {
        return ("{\"error\":\"" + code + "\"}").getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Parses a signed decimal 32-bit integer allowing leading and trailing whitespace and an optional ASCII sign.
     *
     * @param raw query parameter text
     * @return parsed integer, or {@code null} if blank, non-decimal, or overflowing 32-bit signed range
     */
    private static Integer parseSignedDecimalInt32(String raw) {
        int start = 0;
        int end = raw.length();
        while (start < end && Character.isWhitespace(raw.charAt(start))) {
            start++;
        }
        while (end > start && Character.isWhitespace(raw.charAt(end - 1))) {
            end--;
        }
        if (start == end) {
            return null;
        }
        int idx = start;
        char first = raw.charAt(idx);
        if (first == '+' || first == '-') {
            idx++;
            if (idx == end) {
                return null;
            }
        }
        for (int i = idx; i < end; i++) {
            char c = raw.charAt(i);
            if (c < '0' || c > '9') {
                return null;
            }
        }
        try {
            return Integer.parseInt(raw, start, end, 10);
        } catch (NumberFormatException ex) {
            return null;
        }
    }
}
