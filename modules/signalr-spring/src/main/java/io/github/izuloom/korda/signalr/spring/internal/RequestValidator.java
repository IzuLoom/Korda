package io.github.izuloom.korda.signalr.spring.internal;

import jakarta.servlet.http.HttpServletRequest;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Deque;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Stateless HTTP request validation, raw path/hostile-path matching, strict UTF-8 query parsing, CORS preflight
 * checking, WebSocket handshake prerequisite checking, and query {@code access_token} policy enforcement.
 */
public final class RequestValidator {

    /** Strict allowlist of case-insensitive CORS preflight request headers permitted by SR-SPRING. */
    private static final Set<String> ALLOWED_PREFLIGHT_HEADERS = Set.of(
            "authorization",
            "content-type",
            "x-requested-with",
            "x-signalr-user-agent",
            "x-csrf-token",
            "x-xsrf-token");

    /** Reserved SignalR query parameter names checked for case-insensitive duplicates. */
    private static final Set<String> RESERVED_QUERY_KEYS = Set.of(
            "id",
            "negotiateversion",
            "usestatefulreconnect",
            "access_token");

    private static final AmbientSecurityProbe AMBIENT_SECURITY = AmbientSecurityProbe.create();

    /** Route kind matched by {@link SignalRHandlerMapping}. */
    public enum RouteKind {
        /** Exact registered hub path {@code P}. */
        HUB,
        /** Negotiation subroute {@code P/negotiate}. */
        NEGOTIATE,
        /** Enabled authentication refresh subroute {@code P/refresh}. */
        REFRESH
    }

    /**
     * Parsed reserved query parameters extracted in a single pass over {@link HttpServletRequest#getQueryString()}.
     *
     * @param id optional raw decoded {@code id} parameter (may be empty if {@code ?id=} was sent)
     * @param negotiateVersion optional raw decoded {@code negotiateVersion} parameter
     * @param useStatefulReconnect optional raw decoded {@code useStatefulReconnect} parameter
     * @param accessToken optional raw decoded {@code access_token} parameter (present even when empty)
     */
    public record ParsedQuery(
            Optional<String> id,
            Optional<String> negotiateVersion,
            Optional<String> useStatefulReconnect,
            Optional<String> accessToken) {
    }

    /**
     * Outcome of validating a CORS preflight request.
     *
     * @param valid {@code true} if the preflight request is permitted
     * @param allowedMethod validated uppercase HTTP method for the target route
     * @param allowedHeaders validated comma-joined lowercase requested headers (may be empty)
     */
    public record PreflightDecision(boolean valid, String allowedMethod, String allowedHeaders) {
    }

    /**
     * Outcome of inspecting WebSocket upgrade headers on an incoming request.
     *
     * @param isWebSocketAttempt {@code true} if any WebSocket upgrade marker or {@code Sec-WebSocket-*} header was seen
     * @param valid {@code true} if all HTTP/1.1 WebSocket upgrade prerequisites passed
     */
    public record WebSocketCheck(boolean isWebSocketAttempt, boolean valid) {
    }

    /** Prevents instantiation of this static validation helper. */
    private RequestValidator() {
    }

    /**
     * Extracts the raw application-relative path after removing the exact Servlet context path from
     * {@link HttpServletRequest#getRequestURI()}, returning {@code null} if the URI does not match the context.
     *
     * @param request incoming Servlet request
     * @return raw application-relative path, or {@code null} if outside the exact context path
     */
    public static String extractRawAppPath(HttpServletRequest request) {
        String rawUri = request.getRequestURI();
        if (rawUri == null) {
            return null;
        }
        String contextPath = request.getContextPath();
        if (contextPath == null || contextPath.isEmpty()) {
            return rawUri;
        }
        if (!rawUri.startsWith(contextPath)) {
            return null;
        }
        if (rawUri.length() == contextPath.length()) {
            return "";
        }
        char next = rawUri.charAt(contextPath.length());
        if (next != '/' && next != ';') {
            return null;
        }
        return rawUri.substring(contextPath.length());
    }

    /**
     * Determines whether a non-exact raw application path carries hostile syntax ({@code %2f}, {@code %5c},
     * backslash, traversal segments, empty segments {@code //}, matrix parameters {@code ;}, malformed escapes,
     * invalid UTF-8, control bytes, or percent-encoded aliases) targeting any registered hub endpoint prefix.
     *
     * @param rawAppPath raw application-relative path after exact context path stripping
     * @param endpointPaths registered canonical hub endpoint paths
     * @return {@code true} if the path must be rejected at order {@code -1} with HTTP 400
     */
    public static boolean isHostilePathTargetingEndpoints(String rawAppPath, Set<String> endpointPaths) {
        if (rawAppPath == null || rawAppPath.isEmpty()) {
            return false;
        }

        boolean hasHostileMarker = containsHostileMarker(rawAppPath);
        boolean targetsRawPrefix = matchesEndpointRawPrefix(rawAppPath, endpointPaths);
        if (hasHostileMarker && targetsRawPrefix) {
            return true;
        }

        String normalized = normalizePathForTargetingCheck(rawAppPath);
        if (normalized == null) {
            return false;
        }
        boolean targetsNormalized = matchesEndpointOrSubroute(normalized, endpointPaths);
        if (!targetsNormalized) {
            return false;
        }
        // Only paths containing hostile syntax markers or percent-encoded aliases onto a registered route are
        // rejected with 400; clean trailing-slash paths like /chat/ remain unmapped (404).
        return hasHostileMarker || rawAppPath.indexOf('%') >= 0;
    }

    /**
     * Checks whether {@code rawPath} contains any hostile path syntax marker: encoded slash/backslash, raw
     * backslash, double slash, matrix semicolon, dot-traversal segment, malformed percent escape, invalid UTF-8,
     * or ASCII control character.
     *
     * @param rawPath raw application-relative URI path
     * @return {@code true} if any hostile marker is present
     */
    private static boolean containsHostileMarker(String rawPath) {
        int len = rawPath.length();
        for (int i = 0; i < len; i++) {
            char c = rawPath.charAt(i);
            if (c == '\\' || c == ';' || c <= 0x1F || c == 0x7F) {
                return true;
            }
            if (c == '/' && i + 1 < len && rawPath.charAt(i + 1) == '/') {
                return true;
            }
            if (c == '%') {
                if (i + 2 >= len) {
                    return true;
                }
                int hi = hexDigit(rawPath.charAt(i + 1));
                int lo = hexDigit(rawPath.charAt(i + 2));
                if (hi < 0 || lo < 0) {
                    return true;
                }
                int b = (hi << 4) | lo;
                if (b == '/' || b == '\\' || b <= 0x1F || b == 0x7F) {
                    return true;
                }
            }
        }
        // Check strict UTF-8 validity of percent-encoded sequences and dot segments
        String decoded = tryDecodeUtf8Percent(rawPath);
        if (decoded == null) {
            return true;
        }
        return hasDotSegment(rawPath) || hasDotSegment(decoded);
    }

    /**
     * Checks whether any slash-delimited segment of {@code path} is {@code "."} or {@code ".."}.
     *
     * @param path path string to scan
     * @return {@code true} if a dot traversal segment is present
     */
    private static boolean hasDotSegment(String path) {
        int start = 0;
        int len = path.length();
        while (start <= len) {
            int slash = path.indexOf('/', start);
            int end = slash < 0 ? len : slash;
            int segLen = end - start;
            if (segLen == 1 && path.charAt(start) == '.') {
                return true;
            }
            if (segLen == 2 && path.charAt(start) == '.' && path.charAt(start + 1) == '.') {
                return true;
            }
            if (slash < 0) {
                break;
            }
            start = slash + 1;
        }
        return false;
    }

    /**
     * Checks whether {@code rawPath} starts with a registered endpoint path {@code P} followed by end-of-string
     * or a path/hostile delimiter ({@code /}, {@code ;}, {@code %}, or {@code \}).
     *
     * @param rawPath raw application-relative path
     * @param endpointPaths registered endpoint paths
     * @return {@code true} if {@code rawPath} targets a registered endpoint prefix
     */
    private static boolean matchesEndpointRawPrefix(String rawPath, Set<String> endpointPaths) {
        for (String endpoint : endpointPaths) {
            if (rawPath.startsWith(endpoint)) {
                if (rawPath.length() == endpoint.length()) {
                    return true;
                }
                char next = rawPath.charAt(endpoint.length());
                if (next == '/' || next == ';' || next == '%' || next == '\\') {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Normalizes a potentially hostile path by replacing backslashes, decoding valid percent escapes leniently,
     * stripping matrix parameters, collapsing duplicate slashes, and resolving {@code .} and {@code ..} segments
     * purely to detect whether the hostile path targets a registered SignalR route.
     *
     * @param rawPath raw application-relative path
     * @return normalized path for targeting detection
     */
    private static String normalizePathForTargetingCheck(String rawPath) {
        StringBuilder decoded = new StringBuilder(rawPath.length());
        int len = rawPath.length();
        int i = 0;
        while (i < len) {
            char c = rawPath.charAt(i);
            if (c == '\\') {
                decoded.append('/');
                i++;
            } else if (c == '%' && i + 2 < len) {
                int hi = hexDigit(rawPath.charAt(i + 1));
                int lo = hexDigit(rawPath.charAt(i + 2));
                if (hi >= 0 && lo >= 0) {
                    int b = (hi << 4) | lo;
                    if (b == '\\' || b == '/') {
                        decoded.append('/');
                    } else if (b >= 0x20 && b < 0x7F) {
                        decoded.append((char) b);
                    } else {
                        decoded.append('%').append(rawPath.charAt(i + 1)).append(rawPath.charAt(i + 2));
                    }
                    i += 3;
                } else {
                    decoded.append(c);
                    i++;
                }
            } else {
                decoded.append(c);
                i++;
            }
        }

        Deque<String> stack = new ArrayDeque<>();
        String text = decoded.toString();
        int start = 0;
        while (start <= text.length()) {
            int slash = text.indexOf('/', start);
            int end = slash < 0 ? text.length() : slash;
            String seg = text.substring(start, end);
            int semi = seg.indexOf(';');
            if (semi >= 0) {
                seg = seg.substring(0, semi);
            }
            if ("..".equals(seg)) {
                if (!stack.isEmpty()) {
                    stack.removeLast();
                }
            } else if (!seg.isEmpty() && !".".equals(seg)) {
                stack.addLast(seg);
            }
            if (slash < 0) {
                break;
            }
            start = slash + 1;
        }
        if (stack.isEmpty()) {
            return "/";
        }
        StringBuilder out = new StringBuilder(text.length());
        for (String seg : stack) {
            out.append('/').append(seg);
        }
        return out.toString();
    }

    /**
     * Checks whether a normalized path equals any registered endpoint path {@code P}, {@code P/negotiate},
     * {@code P/refresh}, or lies beneath {@code P/}.
     *
     * @param normalized normalized path
     * @param endpointPaths registered endpoint paths
     * @return {@code true} if the normalized path targets a registered endpoint
     */
    private static boolean matchesEndpointOrSubroute(String normalized, Set<String> endpointPaths) {
        for (String endpoint : endpointPaths) {
            if (normalized.equals(endpoint)
                    || normalized.equals(endpoint + "/negotiate")
                    || normalized.equals(endpoint + "/refresh")
                    || normalized.startsWith(endpoint + "/")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Parses {@link HttpServletRequest#getQueryString()} once without invoking Servlet form-body parameter parsing,
     * rejecting malformed percent escapes, invalid UTF-8, NUL characters, or duplicate reserved keys.
     *
     * @param rawQuery raw query string from {@link HttpServletRequest#getQueryString()} (may be {@code null})
     * @return parsed reserved query parameters, or {@code null} if malformed or containing duplicate reserved keys
     */
    public static ParsedQuery parseRawQuery(String rawQuery) {
        if (rawQuery == null || rawQuery.isEmpty()) {
            return new ParsedQuery(Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty());
        }
        Map<String, String> reserved = new LinkedHashMap<>(4);
        int start = 0;
        int len = rawQuery.length();
        while (start <= len) {
            int amp = rawQuery.indexOf('&', start);
            int end = amp < 0 ? len : amp;
            if (end > start) {
                String pair = rawQuery.substring(start, end);
                int eq = pair.indexOf('=');
                String rawKey = eq < 0 ? pair : pair.substring(0, eq);
                String rawVal = eq < 0 ? "" : pair.substring(eq + 1);
                String key = tryDecodeUtf8Percent(rawKey);
                String val = tryDecodeUtf8Percent(rawVal);
                if (key == null || val == null || containsNulOrControlLineBreak(key) || containsNulOrControlLineBreak(val)) {
                    return null;
                }
                String folded = OriginValidator.asciiLower(key);
                if (RESERVED_QUERY_KEYS.contains(folded)) {
                    if (reserved.containsKey(folded)) {
                        return null;
                    }
                    reserved.put(folded, val);
                }
            }
            if (amp < 0) {
                break;
            }
            start = amp + 1;
        }
        return new ParsedQuery(
                Optional.ofNullable(reserved.get("id")),
                Optional.ofNullable(reserved.get("negotiateversion")),
                Optional.ofNullable(reserved.get("usestatefulreconnect")),
                Optional.ofNullable(reserved.get("access_token")));
    }

    /**
     * Validates a CORS preflight request for an already-approved browser origin against the route's permitted
     * HTTP methods and strict SR-SPRING allowed header set.
     *
     * @param request incoming {@code OPTIONS} request
     * @param routeKind matched route kind
     * @return preflight validation decision
     */
    public static PreflightDecision validatePreflight(HttpServletRequest request, RouteKind routeKind) {
        List<String> methodHeaders = headerValues(request, "Access-Control-Request-Method");
        if (methodHeaders.size() != 1) {
            return new PreflightDecision(false, "", "");
        }
        String requestedMethod = methodHeaders.getFirst().trim();
        if (!isRouteMethodAllowedForPreflight(routeKind, requestedMethod)) {
            return new PreflightDecision(false, "", "");
        }

        List<String> reqHeaderLines = headerValues(request, "Access-Control-Request-Headers");
        LinkedHashSet<String> validatedHeaders = new LinkedHashSet<>();
        for (String line : reqHeaderLines) {
            if (line == null) {
                return new PreflightDecision(false, "", "");
            }
            String trimmedLine = line.trim();
            if (trimmedLine.isEmpty()) {
                return new PreflightDecision(false, "", "");
            }
            int start = 0;
            int len = line.length();
            while (start <= len) {
                int comma = line.indexOf(',', start);
                int end = comma < 0 ? len : comma;
                String token = line.substring(start, end).trim();
                if (token.isEmpty()) {
                    return new PreflightDecision(false, "", "");
                }
                String lower = OriginValidator.asciiLower(token);
                if (!ALLOWED_PREFLIGHT_HEADERS.contains(lower)) {
                    return new PreflightDecision(false, "", "");
                }
                validatedHeaders.add(lower);
                if (comma < 0) {
                    break;
                }
                start = comma + 1;
            }
        }
        return new PreflightDecision(true, requestedMethod, String.join(", ", validatedHeaders));
    }

    /**
     * Returns whether {@code method} is an exact uppercase route-valid HTTP method for CORS preflight.
     *
     * @param routeKind matched route kind
     * @param method requested HTTP method
     * @return {@code true} if allowed on the route
     */
    private static boolean isRouteMethodAllowedForPreflight(RouteKind routeKind, String method) {
        return switch (routeKind) {
            case HUB -> "GET".equals(method) || "POST".equals(method) || "DELETE".equals(method);
            case NEGOTIATE, REFRESH -> "POST".equals(method);
        };
    }

    /**
     * Inspects {@code Upgrade}, {@code Connection}, {@code Sec-WebSocket-*}, framing, and {@code Accept} headers
     * to classify ordinary HTTP (including standalone {@code Upgrade: h2c}) versus valid or malformed WebSocket
     * upgrade attempts.
     *
     * @param request incoming Servlet request
     * @param routeKind matched route kind
     * @param acceptsSse whether the request explicitly accepts {@code text/event-stream}
     * @return WebSocket classification and validation outcome
     */
    public static WebSocketCheck inspectWebSocketUpgrade(
            HttpServletRequest request, RouteKind routeKind, boolean acceptsSse) {
        boolean hasWebsocketUpgradeToken = false;
        for (String upgradeLine : headerValues(request, "Upgrade")) {
            if (containsCommaToken(upgradeLine, "websocket")) {
                hasWebsocketUpgradeToken = true;
                break;
            }
        }

        boolean hasAnySecWebSocketHeader = false;
        Enumeration<String> names = request.getHeaderNames();
        if (names != null) {
            while (names.hasMoreElements()) {
                String name = names.nextElement();
                if (name != null && OriginValidator.asciiLower(name).startsWith("sec-websocket-")) {
                    hasAnySecWebSocketHeader = true;
                    break;
                }
            }
        }

        if (!hasWebsocketUpgradeToken && !hasAnySecWebSocketHeader) {
            return new WebSocketCheck(false, false);
        }

        if (routeKind != RouteKind.HUB) {
            return new WebSocketCheck(true, false);
        }
        if (!"GET".equals(request.getMethod()) || !"HTTP/1.1".equals(request.getProtocol())) {
            return new WebSocketCheck(true, false);
        }
        if (!hasWebsocketUpgradeToken || acceptsSse) {
            return new WebSocketCheck(true, false);
        }

        boolean hasConnectionUpgrade = false;
        for (String connLine : headerValues(request, "Connection")) {
            if (containsCommaToken(connLine, "upgrade")) {
                hasConnectionUpgrade = true;
                break;
            }
        }
        if (!hasConnectionUpgrade) {
            return new WebSocketCheck(true, false);
        }

        List<String> versions = headerValues(request, "Sec-WebSocket-Version");
        if (versions.size() != 1 || !"13".equals(versions.getFirst().trim())) {
            return new WebSocketCheck(true, false);
        }

        List<String> keys = headerValues(request, "Sec-WebSocket-Key");
        if (keys.size() != 1 || !isValidWebSocketKey(keys.getFirst().trim())) {
            return new WebSocketCheck(true, false);
        }

        if (!hasEmptyEntityFraming(request)) {
            return new WebSocketCheck(true, false);
        }

        return new WebSocketCheck(true, true);
    }

    /**
     * Checks that a WebSocket upgrade request carries no request body framing (no {@code Transfer-Encoding} and
     * either no {@code Content-Length} or a single {@code Content-Length: 0}).
     *
     * @param request incoming Servlet request
     * @return {@code true} if the request framing guarantees an empty body
     */
    private static boolean hasEmptyEntityFraming(HttpServletRequest request) {
        if (!headerValues(request, "Transfer-Encoding").isEmpty()) {
            return false;
        }
        List<String> contentLengths = headerValues(request, "Content-Length");
        if (contentLengths.size() > 1) {
            return false;
        }
        if (contentLengths.size() == 1 && !"0".equals(contentLengths.getFirst().trim())) {
            return false;
        }
        return request.getContentLengthLong() <= 0L;
    }

    /**
     * Validates that {@code key} is a canonical standard-Base64 encoding of exactly 16 random bytes (RFC 6455).
     *
     * @param key trimmed {@code Sec-WebSocket-Key} header value
     * @return {@code true} if canonical 16-byte Base64
     */
    private static boolean isValidWebSocketKey(String key) {
        if (key.length() != 24 || !key.endsWith("==")) {
            return false;
        }
        for (int i = 0; i < 22; i++) {
            char c = key.charAt(i);
            boolean valid = (c >= 'A' && c <= 'Z')
                    || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9')
                    || c == '+'
                    || c == '/';
            if (!valid) {
                return false;
            }
        }
        try {
            byte[] decoded = Base64.getDecoder().decode(key);
            if (decoded.length != 16) {
                return false;
            }
            return key.equals(Base64.getEncoder().encodeToString(decoded));
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    /**
     * Checks whether the request explicitly accepts {@code text/event-stream} with a non-zero quality value,
     * excluding wildcard entries such as {@code *&#47;*} or {@code text&#47;*}.
     *
     * @param acceptValues ordered {@code Accept} header values
     * @return {@code true} if explicit SSE is requested
     */
    public static boolean acceptsEventStream(List<String> acceptValues) {
        for (String header : acceptValues) {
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
     * Checks whether a single comma-delimited media range selects {@code text/event-stream} without {@code q=0}.
     *
     * @param header full {@code Accept} header value
     * @param start inclusive entry start index
     * @param end exclusive entry end index
     * @return {@code true} if explicit {@code text/event-stream} with non-zero quality
     */
    private static boolean isExplicitEventStreamEntry(String header, int start, int end) {
        int semi = header.indexOf(';', start);
        int typeEnd = (semi >= 0 && semi < end) ? semi : end;
        String mediaType = header.substring(start, typeEnd).trim();
        if (!mediaType.equalsIgnoreCase("text/event-stream")) {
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
                    if (isZeroQuality(param.substring(eq + 1).trim())) {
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
     * Checks whether a quality parameter value represents zero.
     *
     * @param qVal trimmed quality parameter value
     * @return {@code true} if numerically zero
     */
    private static boolean isZeroQuality(String qVal) {
        if (qVal.isEmpty()) {
            return false;
        }
        boolean hasZero = false;
        for (int i = 0; i < qVal.length(); i++) {
            char c = qVal.charAt(i);
            if (c == '0') {
                hasZero = true;
            } else if (c != '.') {
                return false;
            }
        }
        return hasZero;
    }

    /**
     * Checks whether a query {@code access_token} parameter is strictly permitted on this request under SR-SPRING
     * rules (enabled in policy, {@code GET} on hub route {@code P}, validated WS or explicit SSE,
     * {@link HttpServletRequest#isSecure()}, non-empty value without control characters, and zero competing
     * {@code Authorization}, {@code Cookie}, {@code UserPrincipal}, or ambient authenticated SecurityContext).
     *
     * @param request incoming Servlet request
     * @param allowQueryAccessToken policy flag from {@code SignalRSecurity}
     * @param routeKind matched route kind
     * @param webSocketUpgrade whether this is a validated WS upgrade
     * @param acceptsSse whether this is an explicit SSE GET
     * @param tokenValue decoded query {@code access_token} value
     * @return {@code true} if the query token is permitted, {@code false} to reject with HTTP 400
     */
    public static boolean isQueryAccessTokenPermitted(
            HttpServletRequest request,
            boolean allowQueryAccessToken,
            RouteKind routeKind,
            boolean webSocketUpgrade,
            boolean acceptsSse,
            String tokenValue) {
        if (!allowQueryAccessToken) {
            return false;
        }
        if (routeKind != RouteKind.HUB || !"GET".equals(request.getMethod())) {
            return false;
        }
        if (!webSocketUpgrade && !acceptsSse) {
            return false;
        }
        if (!request.isSecure()) {
            return false;
        }
        if (tokenValue == null || tokenValue.isEmpty() || containsIsoControl(tokenValue)) {
            return false;
        }
        if (!headerValues(request, "Authorization").isEmpty()) {
            return false;
        }
        if (!headerValues(request, "Cookie").isEmpty()) {
            return false;
        }
        if (request.getUserPrincipal() != null) {
            return false;
        }
        return !AMBIENT_SECURITY.hasAuthenticatedPrincipal();
    }

    /**
     * Collects all values for a named HTTP request header in arrival order.
     *
     * @param request incoming Servlet request
     * @param name case-insensitive header name
     * @return immutable list of header values
     */
    public static List<String> headerValues(HttpServletRequest request, String name) {
        Enumeration<String> values = request.getHeaders(name);
        if (values == null || !values.hasMoreElements()) {
            return List.of();
        }
        List<String> list = new ArrayList<>(2);
        while (values.hasMoreElements()) {
            String value = values.nextElement();
            if (value != null) {
                list.add(value);
            }
        }
        return Collections.unmodifiableList(list);
    }

    /**
     * Validates that every string in {@code values} contains only valid Unicode scalar values and no CR, LF, or NUL.
     *
     * @param values header values to inspect
     * @return {@code true} if all values are safe for {@code TransportRequest}
     */
    public static boolean areSafeHeaderValues(List<String> values) {
        for (String value : values) {
            if (!isSafeHeaderValue(value)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Validates a single header value for valid Unicode scalar values and absence of CR, LF, or NUL.
     *
     * @param value header value string
     * @return {@code true} if safe
     */
    public static boolean isSafeHeaderValue(String value) {
        if (value == null) {
            return false;
        }
        int len = value.length();
        for (int i = 0; i < len; i++) {
            char c = value.charAt(i);
            if (c == '\r' || c == '\n' || c == '\0') {
                return false;
            }
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= len || !Character.isLowSurrogate(value.charAt(i + 1))) {
                    return false;
                }
                i++;
            } else if (Character.isLowSurrogate(c)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Checks whether a comma-separated HTTP token list header contains {@code expectedLower} case-insensitively.
     *
     * @param headerLine raw header line
     * @param expectedLower lowercase target token
     * @return {@code true} if the token is present
     */
    private static boolean containsCommaToken(String headerLine, String expectedLower) {
        if (headerLine == null || headerLine.isEmpty()) {
            return false;
        }
        int start = 0;
        int len = headerLine.length();
        while (start <= len) {
            int comma = headerLine.indexOf(',', start);
            int end = comma < 0 ? len : comma;
            String token = headerLine.substring(start, end).trim();
            if (OriginValidator.asciiLower(token).equals(expectedLower)) {
                return true;
            }
            if (comma < 0) {
                break;
            }
            start = comma + 1;
        }
        return false;
    }

    /**
     * Strictly percent-decodes an ASCII string as UTF-8, returning {@code null} on malformed percent escapes,
     * non-ASCII raw bytes, or invalid UTF-8 sequences.
     *
     * @param input raw percent-encoded text
     * @return decoded UTF-8 string, or {@code null} if invalid
     */
    private static String tryDecodeUtf8Percent(String input) {
        int len = input.length();
        boolean hasPercent = false;
        for (int i = 0; i < len; i++) {
            char c = input.charAt(i);
            if (c == '%') {
                hasPercent = true;
            } else if (Character.isSurrogate(c)) {
                return null;
            }
        }
        if (!hasPercent) {
            return input;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(len);
        for (int i = 0; i < len; i++) {
            char c = input.charAt(i);
            if (c == '%') {
                if (i + 2 >= len) {
                    return null;
                }
                int hi = hexDigit(input.charAt(i + 1));
                int lo = hexDigit(input.charAt(i + 2));
                if (hi < 0 || lo < 0) {
                    return null;
                }
                out.write((hi << 4) | lo);
                i += 2;
            } else if (c < 0x80) {
                out.write(c);
            } else {
                byte[] utf8 = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
                out.write(utf8, 0, utf8.length);
            }
        }
        try {
            return StandardCharsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(out.toByteArray()))
                    .toString();
        } catch (CharacterCodingException ignored) {
            return null;
        }
    }

    /**
     * Converts one ASCII hexadecimal character to {@code 0..15}, or {@code -1} if invalid.
     *
     * @param c character to inspect
     * @return hex value or {@code -1}
     */
    private static int hexDigit(char c) {
        if (c >= '0' && c <= '9') {
            return c - '0';
        }
        if (c >= 'a' && c <= 'f') {
            return 10 + (c - 'a');
        }
        if (c >= 'A' && c <= 'F') {
            return 10 + (c - 'A');
        }
        return -1;
    }

    /**
     * Checks whether {@code value} contains NUL, CR, or LF characters.
     *
     * @param value decoded string
     * @return {@code true} if NUL, CR, or LF is present
     */
    private static boolean containsNulOrControlLineBreak(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\0' || c == '\r' || c == '\n') {
                return true;
            }
        }
        return false;
    }

    /**
     * Checks whether {@code value} contains any ISO control character.
     *
     * @param value string to scan
     * @return {@code true} if an ISO control character is present
     */
    private static boolean containsIsoControl(String value) {
        for (int i = 0; i < value.length(); i++) {
            if (Character.isISOControl(value.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Optional reflective bridge to Spring Security's {@code SecurityContextHolder} so plain MVC deployments without
     * Spring Security link cleanly while secured deployments detect ambient authenticated principals and clear
     * thread-local contexts on worker threads.
     */
    public static final class AmbientSecurityProbe {

        private final Method getContext;
        private final Method clearContext;
        private final Method getAuthentication;
        private final Method isAuthenticated;
        private final Class<?> anonymousAuthClass;

        /**
         * Initializes resolved reflective handles, or all-null handles when Spring Security is absent.
         *
         * @param getContext {@code SecurityContextHolder.getContext()} method
         * @param clearContext {@code SecurityContextHolder.clearContext()} method
         * @param getAuthentication {@code SecurityContext.getAuthentication()} method
         * @param isAuthenticated {@code Authentication.isAuthenticated()} method
         * @param anonymousAuthClass {@code AnonymousAuthenticationToken} class if present
         */
        private AmbientSecurityProbe(
                Method getContext,
                Method clearContext,
                Method getAuthentication,
                Method isAuthenticated,
                Class<?> anonymousAuthClass) {
            this.getContext = getContext;
            this.clearContext = clearContext;
            this.getAuthentication = getAuthentication;
            this.isAuthenticated = isAuthenticated;
            this.anonymousAuthClass = anonymousAuthClass;
        }

        /**
         * Probes the current classloader once for optional Spring Security context classes.
         *
         * @return initialized probe instance
         */
        public static AmbientSecurityProbe create() {
            try {
                ClassLoader cl = RequestValidator.class.getClassLoader();
                Class<?> holder = Class.forName("org.springframework.security.core.context.SecurityContextHolder", false, cl);
                Class<?> context = Class.forName("org.springframework.security.core.context.SecurityContext", false, cl);
                Class<?> auth = Class.forName("org.springframework.security.core.Authentication", false, cl);
                Class<?> anon = null;
                try {
                    anon = Class.forName("org.springframework.security.authentication.AnonymousAuthenticationToken", false, cl);
                } catch (ClassNotFoundException ignored) {
                    // Optional subtype
                }
                return new AmbientSecurityProbe(
                        holder.getMethod("getContext"),
                        holder.getMethod("clearContext"),
                        context.getMethod("getAuthentication"),
                        auth.getMethod("isAuthenticated"),
                        anon);
            } catch (Throwable ignored) {
                return new AmbientSecurityProbe(null, null, null, null, null);
            }
        }

        /**
         * Returns whether an authenticated, non-anonymous Spring Security principal is present on the current thread.
         *
         * @return {@code true} if an ambient authenticated principal exists
         */
        public boolean hasAuthenticatedPrincipal() {
            if (getContext == null) {
                return false;
            }
            try {
                Object ctx = getContext.invoke(null);
                if (ctx == null) {
                    return false;
                }
                Object auth = getAuthentication.invoke(ctx);
                if (auth == null) {
                    return false;
                }
                if (anonymousAuthClass != null && anonymousAuthClass.isInstance(auth)) {
                    return false;
                }
                Object result = isAuthenticated.invoke(auth);
                return Boolean.TRUE.equals(result);
            } catch (Throwable ignored) {
                return false;
            }
        }

        /**
         * Clears the thread-local Spring Security context on the current worker thread if Spring Security is present.
         */
        public void clearCurrentThreadContext() {
            if (clearContext == null) {
                return;
            }
            try {
                clearContext.invoke(null);
            } catch (Throwable ignored) {
                // Ignore cleanup failure on optional dependency
            }
        }
    }

    /**
     * Clears any optional Spring Security thread-local context on the current thread.
     */
    public static void clearAmbientSecurityContext() {
        AMBIENT_SECURITY.clearCurrentThreadContext();
    }
}
