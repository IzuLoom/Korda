package io.github.izuloom.korda.signalr.internal.transport;

import io.github.izuloom.korda.signalr.HubIdentity;
import io.github.izuloom.korda.signalr.spi.Exchange;
import io.github.izuloom.korda.signalr.spi.TransportRequest;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Shared protocol constants, timing bounds, header builders, identity checks, and plain HTTP response writers for
 * {@link TransportEngine}.
 */
final class TransportConstants {

    /** Process-wide ceiling across reservations, attached/between-polls connections, detached connections, and LP drains. */
    static final int MAX_CAPACITY = 4_096;

    /** Inactivity deadline for reservations, between-poll LP, detached WS, and unread LP drains (15 seconds). */
    static final long INACTIVE_TIMEOUT_NANOS = 15_000_000_000L;

    /** Maximum wait duration for an empty Long Polling GET before returning empty 200 text/plain (90 seconds). */
    static final long POLL_WAIT_TIMEOUT_NANOS = 90_000_000_000L;

    /** Physical outbound write completion deadline across all transports (10 seconds). */
    static final long SEND_TIMEOUT_NANOS = 10_000_000_000L;

    /** Maximum WebSocket closing handshake wait before aborting the socket (5 seconds). */
    static final long WS_CLOSE_TIMEOUT_NANOS = 5_000_000_000L;

    /** Maximum active HTTP POST body read duration before cancelRead and 408 (10 seconds). */
    static final long UPLOAD_READ_TIMEOUT_NANOS = 10_000_000_000L;

    /** Maximum single HTTP POST upload body length in octets (64 KiB). */
    static final int MAX_UPLOAD_BODY_BYTES = 65_536;

    /** Maximum queued unread HTTP POST upload requests behind one active reader per connection. */
    static final int MAX_QUEUED_UPLOADS = 16;

    /** High watermark in bytes for pausing outbound or inbound transport flow control. */
    static final int PAUSE_WATERMARK_BYTES = 65_536;

    /** Low watermark in bytes for resuming outbound or inbound transport flow control. */
    static final int RESUME_WATERMARK_BYTES = 32_768;

    /** Random byte length for generated connection identifiers and private tokens (128 bits -> 22 base64url chars). */
    static final int TOKEN_RANDOM_BYTES = 16;

    /** Maximum token generation collision retry attempts before failing closed. */
    static final int MAX_TOKEN_RETRIES = 64;

    static final String HEADER_CONTENT_TYPE = "Content-Type";
    static final String HEADER_CONTENT_LENGTH = "Content-Length";
    static final String HEADER_CACHE_CONTROL = "Cache-Control";
    static final String HEADER_PRAGMA = "Pragma";
    static final String HEADER_EXPIRES = "Expires";
    static final String HEADER_CONTENT_ENCODING = "Content-Encoding";

    static final String MEDIA_TEXT_PLAIN = "text/plain";
    static final String MEDIA_APPLICATION_JSON = "application/json";
    static final String MEDIA_OCTET_STREAM = "application/octet-stream";
    static final String MEDIA_EVENT_STREAM = "text/event-stream";

    static final String CACHE_NO_STORE = "no-store";
    static final String CACHE_SSE = "no-cache,no-store";
    static final String CACHE_LP = "no-cache, no-store";
    static final String PRAGMA_NO_CACHE = "no-cache";
    static final String EXPIRES_EPOCH = "Thu, 01 Jan 1970 00:00:00 GMT";
    static final String ENCODING_IDENTITY = "identity";

    static final byte[] EMPTY_BYTES = new byte[0];
    static final ByteBuffer EMPTY_READ_ONLY_BUFFER = ByteBuffer.allocate(0).asReadOnlyBuffer();

    static final byte[] BODY_CONNECTION_ID_REQUIRED =
            utf8("Connection ID required");
    static final byte[] BODY_NO_CONNECTION =
            utf8("No Connection with that ID");
    static final byte[] BODY_USER_CHANGED =
            utf8("The user associated with this connection changed.");
    static final byte[] BODY_CANNOT_CHANGE_TRANSPORTS =
            utf8("Cannot change transports mid-connection");
    static final byte[] BODY_POST_NOT_ALLOWED_WS =
            utf8("POST requests are not allowed for WebSocket connections.");
    static final byte[] BODY_CANNOT_DELETE_NON_LP =
            utf8("Cannot terminate this connection using the DELETE endpoint.");

    static final Map<String, String> SSE_HEADERS = immutableMap(
            HEADER_CONTENT_TYPE, MEDIA_EVENT_STREAM,
            HEADER_CACHE_CONTROL, CACHE_SSE,
            HEADER_PRAGMA, PRAGMA_NO_CACHE,
            HEADER_CONTENT_ENCODING, ENCODING_IDENTITY);

    static final Map<String, String> LP_204_HEADERS = immutableMap(
            HEADER_CONTENT_TYPE, MEDIA_TEXT_PLAIN,
            HEADER_CACHE_CONTROL, CACHE_LP,
            HEADER_PRAGMA, PRAGMA_NO_CACHE,
            HEADER_EXPIRES, EXPIRES_EPOCH);

    static final Map<String, String> LP_EMPTY_OCTET_HEADERS = immutableMap(
            HEADER_CONTENT_TYPE, MEDIA_OCTET_STREAM,
            HEADER_CONTENT_LENGTH, "0",
            HEADER_CACHE_CONTROL, CACHE_LP,
            HEADER_PRAGMA, PRAGMA_NO_CACHE,
            HEADER_EXPIRES, EXPIRES_EPOCH);

    static final Map<String, String> LP_TIMEOUT_200_HEADERS = immutableMap(
            HEADER_CONTENT_TYPE, MEDIA_TEXT_PLAIN,
            HEADER_CONTENT_LENGTH, "0",
            HEADER_CACHE_CONTROL, CACHE_LP,
            HEADER_PRAGMA, PRAGMA_NO_CACHE,
            HEADER_EXPIRES, EXPIRES_EPOCH);

    /** Prevents instantiation of this static constants and utility class. */
    private TransportConstants() {}

    /**
     * Encodes an ASCII/UTF-8 constant string into UTF-8 bytes.
     *
     * @param text string literal to encode
     * @return UTF-8 byte array
     */
    static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Returns the exact SR-HTTP error body for an unavailable transport name.
     *
     * @param transport transport kind unavailable on this endpoint/host
     * @return UTF-8 error body bytes
     */
    static byte[] transportUnavailableBody(TransportKind transport) {
        return utf8(transport.wireName() + " transport not supported by this end point type");
    }

    /**
     * Checks whether two host identities share the exact stable owner tuple required across the lifetime of a logical
     * connection (authentication bit, issuer, tenant, subject, and routed user identifier).
     *
     * @param owner established connection owner identity
     * @param candidate incoming request identity
     * @return {@code true} if the stable owner tuple matches identically
     */
    static boolean sameStableOwner(HubIdentity owner, HubIdentity candidate) {
        return owner.authenticated() == candidate.authenticated()
                && owner.issuer().equals(candidate.issuer())
                && owner.tenant().equals(candidate.tenant())
                && owner.subject().equals(candidate.subject())
                && owner.userId().equals(candidate.userId());
    }

    /**
     * Parses the allowlisted {@code accept} request headers to determine whether the client explicitly requested
     * {@code text/event-stream}. Wildcards such as {@code *&#47;*} or {@code text&#47;*} do not match.
     *
     * @param request immutable transport request snapshot
     * @return {@code true} if an explicit {@code text/event-stream} entry is present with non-zero quality
     */
    static boolean acceptsEventStream(TransportRequest request) {
        List<String> values = request.headers().get("accept");
        if (values == null || values.isEmpty()) {
            return false;
        }
        for (String header : values) {
            int start = 0;
            int len = header.length();
            while (start <= len) {
                int comma = header.indexOf(',', start);
                int end = comma < 0 ? len : comma;
                if (isExplicitEventStreamEntry(header, start, end)) {
                    return true;
                }
                if (comma < 0) {
                    break;
                }
                start = comma + 1;
            }
        }
        return false;
    }

    /**
     * Checks whether one comma-delimited {@code Accept} media range slice explicitly selects {@code text/event-stream}
     * without a {@code q=0} rejection parameter.
     *
     * @param header full header line
     * @param start inclusive start index
     * @param end exclusive end index
     * @return {@code true} if the entry explicitly selects {@code text/event-stream}
     */
    private static boolean isExplicitEventStreamEntry(String header, int start, int end) {
        int semi = header.indexOf(';', start);
        int typeEnd = (semi >= 0 && semi < end) ? semi : end;
        String mediaType = header.substring(start, typeEnd).trim();
        if (!mediaType.equalsIgnoreCase(MEDIA_EVENT_STREAM)) {
            return false;
        }
        if (semi >= 0 && semi < end) {
            String params = header.substring(semi + 1, end);
            int pStart = 0;
            while (pStart <= params.length()) {
                int nextSemi = params.indexOf(';', pStart);
                int pEnd = nextSemi < 0 ? params.length() : nextSemi;
                String param = params.substring(pStart, pEnd).trim();
                int eq = param.indexOf('=');
                if (eq > 0 && param.substring(0, eq).trim().equalsIgnoreCase("q")) {
                    String qVal = param.substring(eq + 1).trim();
                    if (isZeroQuality(qVal)) {
                        return false;
                    }
                }
                if (nextSemi < 0) {
                    break;
                }
                pStart = nextSemi + 1;
            }
        }
        return true;
    }

    /**
     * Checks whether a quality value parameter represents zero ({@code 0}, {@code 0.0}, {@code 0.00}, {@code 0.000}).
     *
     * @param qVal trimmed quality parameter value
     * @return {@code true} if the quality value is numerically zero
     */
    private static boolean isZeroQuality(String qVal) {
        if (qVal.isEmpty()) {
            return false;
        }
        boolean hasDigit = false;
        for (int i = 0; i < qVal.length(); i++) {
            char c = qVal.charAt(i);
            if (c == '0') {
                hasDigit = true;
            } else if (c != '.') {
                return false;
            }
        }
        return hasDigit;
    }

    /**
     * Builds headers for a plain-text HTTP response, optionally including Long Polling no-cache headers.
     *
     * @param contentLength exact UTF-8 byte length
     * @param includeLpNoCache {@code true} to include LP cache-control, pragma, and expires headers
     * @return immutable header map
     */
    static Map<String, String> plainTextHeaders(int contentLength, boolean includeLpNoCache) {
        LinkedHashMap<String, String> headers = new LinkedHashMap<>(includeLpNoCache ? 5 : 2);
        headers.put(HEADER_CONTENT_TYPE, MEDIA_TEXT_PLAIN);
        headers.put(HEADER_CONTENT_LENGTH, Integer.toString(contentLength));
        if (includeLpNoCache) {
            headers.put(HEADER_CACHE_CONTROL, CACHE_LP);
            headers.put(HEADER_PRAGMA, PRAGMA_NO_CACHE);
            headers.put(HEADER_EXPIRES, EXPIRES_EPOCH);
        }
        return Collections.unmodifiableMap(headers);
    }

    /**
     * Builds headers for a JSON HTTP response with {@code Cache-Control: no-store} (or LP no-cache headers including
     * {@code no-store} when responding to an LP GET).
     *
     * @param contentLength exact UTF-8 byte length
     * @param includeLpNoCache {@code true} when responding to a Long Polling GET request
     * @return immutable header map
     */
    static Map<String, String> jsonHeaders(int contentLength, boolean includeLpNoCache) {
        LinkedHashMap<String, String> headers = new LinkedHashMap<>(includeLpNoCache ? 5 : 3);
        headers.put(HEADER_CONTENT_TYPE, MEDIA_APPLICATION_JSON);
        headers.put(HEADER_CONTENT_LENGTH, Integer.toString(contentLength));
        if (includeLpNoCache) {
            headers.put(HEADER_CACHE_CONTROL, CACHE_LP);
            headers.put(HEADER_PRAGMA, PRAGMA_NO_CACHE);
            headers.put(HEADER_EXPIRES, EXPIRES_EPOCH);
        } else {
            headers.put(HEADER_CACHE_CONTROL, CACHE_NO_STORE);
        }
        return Collections.unmodifiableMap(headers);
    }

    /**
     * Builds headers for a Long Polling binary data response carrying exact {@code Content-Length} and LP no-cache
     * headers.
     *
     * @param contentLength exact payload length in bytes
     * @return immutable header map
     */
    static Map<String, String> lpDataHeaders(int contentLength) {
        LinkedHashMap<String, String> headers = new LinkedHashMap<>(5);
        headers.put(HEADER_CONTENT_TYPE, MEDIA_OCTET_STREAM);
        headers.put(HEADER_CONTENT_LENGTH, Integer.toString(contentLength));
        headers.put(HEADER_CACHE_CONTROL, CACHE_LP);
        headers.put(HEADER_PRAGMA, PRAGMA_NO_CACHE);
        headers.put(HEADER_EXPIRES, EXPIRES_EPOCH);
        return Collections.unmodifiableMap(headers);
    }

    /**
     * Sends a plain-text HTTP response synchronously invoking {@link Exchange#start(int, Map)} on the calling thread.
     *
     * @param exchange target exchange
     * @param status HTTP status code
     * @param body UTF-8 response body bytes (possibly empty)
     * @param includeLpNoCache {@code true} to include LP no-cache headers
     * @return observation-only completion stage settling when response delivery finishes
     */
    static CompletionStage<Void> writePlainResponse(
            Exchange exchange, int status, byte[] body, boolean includeLpNoCache) {
        return writeFixedResponse(exchange, status, plainTextHeaders(body.length, includeLpNoCache), body);
    }

    /**
     * Sends a JSON HTTP response synchronously invoking {@link Exchange#start(int, Map)} on the calling thread.
     *
     * @param exchange target exchange
     * @param status HTTP status code
     * @param body compact UTF-8 JSON bytes
     * @param includeLpNoCache {@code true} to include LP no-cache headers
     * @return observation-only completion stage settling when response delivery finishes
     */
    static CompletionStage<Void> writeJsonResponse(
            Exchange exchange, int status, byte[] body, boolean includeLpNoCache) {
        return writeFixedResponse(exchange, status, jsonHeaders(body.length, includeLpNoCache), body);
    }

    /**
     * Starts an HTTP response synchronously and writes {@code body} if non-empty, returning an observation-only stage
     * that absorbs write failures after aborting the exchange so callers observe clean exchange settlement.
     *
     * @param exchange target exchange
     * @param status HTTP status code
     * @param headers immutable response headers
     * @param body exact entity bytes (may be empty)
     * @return observation-only completion stage
     */
    static CompletionStage<Void> writeFixedResponse(
            Exchange exchange, int status, Map<String, String> headers, byte[] body) {
        CompletableFuture<Void> done = new CompletableFuture<>();
        CompletionStage<Void> startStage;
        try {
            startStage = exchange.start(status, headers);
        } catch (Throwable t) {
            rethrowIfFatal(t);
            safeAbort(exchange);
            done.complete(null);
            return done.minimalCompletionStage();
        }
        startStage.whenComplete((ignored, startErr) -> {
            if (startErr != null) {
                safeAbort(exchange);
                done.complete(null);
                return;
            }
            if (body.length == 0) {
                done.complete(null);
                return;
            }
            CompletionStage<Void> writeStage;
            try {
                writeStage = exchange.write(ByteBuffer.wrap(body).asReadOnlyBuffer(), true);
            } catch (Throwable t) {
                rethrowIfFatal(t);
                safeAbort(exchange);
                done.complete(null);
                return;
            }
            writeStage.whenComplete((wIgnored, writeErr) -> {
                if (writeErr != null) {
                    safeAbort(exchange);
                }
                done.complete(null);
            });
        });
        return done.minimalCompletionStage();
    }

    /**
     * Invokes {@link Exchange#abort()} while isolating non-fatal adapter exceptions.
     *
     * @param exchange target exchange
     */
    static void safeAbort(Exchange exchange) {
        try {
            exchange.abort();
        } catch (Throwable t) {
            rethrowIfFatal(t);
        }
    }

    /**
     * Rethrows {@link VirtualMachineError} instances while allowing normal error handling for non-VM throwables.
     *
     * @param failure caught throwable
     */
    static void rethrowIfFatal(Throwable failure) {
        if (failure instanceof VirtualMachineError vmError) {
            throw vmError;
        }
    }

    /**
     * Constructs an insertion-ordered immutable map from alternating key-value string pairs.
     *
     * @param entries alternating keys and values
     * @return unmodifiable map preserving insertion order
     */
    private static Map<String, String> immutableMap(String... entries) {
        LinkedHashMap<String, String> map = new LinkedHashMap<>(entries.length / 2);
        for (int i = 0; i < entries.length; i += 2) {
            map.put(entries[i], entries[i + 1]);
        }
        return Collections.unmodifiableMap(map);
    }
}
