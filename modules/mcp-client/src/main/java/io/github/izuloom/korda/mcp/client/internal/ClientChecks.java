package io.github.izuloom.korda.mcp.client.internal;

import io.github.izuloom.korda.mcp.Block;
import io.github.izuloom.korda.mcp.McpFailure;
import io.github.izuloom.korda.mcp.ToolKey;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;

/**
 * Shared validation, token generation, hashing, JSON escaping, and error classification utilities
 * for {@code mcp-client}.
 */
public final class ClientChecks {
    /** Maximum length in ASCII characters for identifiers and names. */
    public static final int MAX_IDENTIFIER_LENGTH = 128;

    /** Maximum overall operation timeout ceiling allowed by {@code ServerSpec}. */
    public static final Duration MAX_TIMEOUT = Duration.ofSeconds(120);

    /** Maximum protocol frame or HTTP response body size in bytes (1 MiB). */
    public static final int MAX_FRAME_BYTES = 1_048_576;

    /** Maximum retained sanitized stderr bytes for a supervised child process. */
    public static final int MAX_STDERR_RETAINED_BYTES = 8_192;

    /** Maximum UTF-8 bytes allowed for a prompt argument value. */
    public static final int MAX_PROMPT_ARG_BYTES = 1_024;

    /** Maximum number of prompt arguments allowed in one prompt invocation. */
    public static final int MAX_PROMPT_ARGS = 16;

    /** Maximum UTF-8 bytes allowed for a progress message. */
    public static final int MAX_PROGRESS_MESSAGE_BYTES = 256;

    /** Maximum combined result size in bytes (256 KiB). */
    public static final int MAX_RESULT_BYTES = 262_144;

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder BASE64URL = Base64.getUrlEncoder().withoutPadding();
    private static final HexFormat HEX = HexFormat.of();

    private static final Set<String> FORBIDDEN_CREDENTIAL_QUERY_KEYS = Set.of(
            "token",
            "access_token",
            "id_token",
            "refresh_token",
            "api_key",
            "apikey",
            "key",
            "secret",
            "password",
            "passwd",
            "auth",
            "authorization",
            "bearer",
            "credential",
            "credentials",
            "jwt",
            "sig",
            "signature");

    /** Prevents instantiation of this static utility class. */
    private ClientChecks() {
        throw new UnsupportedOperationException("ClientChecks cannot be instantiated");
    }

    /**
     * Validates an opaque ASCII identifier matching {@code [A-Za-z0-9_-]{1,128}}.
     *
     * @param value candidate identifier
     * @param field field name for sanitized diagnostics
     * @return validated identifier
     */
    public static String requireOpaqueId(String value, String field) {
        Objects.requireNonNull(value, field);
        int len = value.length();
        if (len == 0 || len > MAX_IDENTIFIER_LENGTH) {
            throw new IllegalArgumentException(field + " length must be between 1 and 128");
        }
        for (int i = 0; i < len; i++) {
            if (!isOpaqueIdChar(value.charAt(i))) {
                throw new IllegalArgumentException(field + " contains an invalid identifier character");
            }
        }
        return value;
    }

    /**
     * Validates a case-sensitive MCP name matching {@code [A-Za-z0-9_.-]{1,128}}.
     *
     * @param value candidate name
     * @param field field name for sanitized diagnostics
     * @return validated name
     */
    public static String requireMcpName(String value, String field) {
        Objects.requireNonNull(value, field);
        int len = value.length();
        if (len == 0 || len > MAX_IDENTIFIER_LENGTH) {
            throw new IllegalArgumentException(field + " length must be between 1 and 128");
        }
        for (int i = 0; i < len; i++) {
            char c = value.charAt(i);
            if (!isOpaqueIdChar(c) && c != '.') {
                throw new IllegalArgumentException(field + " contains an invalid name character");
            }
        }
        return value;
    }

    /**
     * Validates a wire method name such as {@code tools/list} or {@code prompts/get}.
     *
     * @param method candidate wire method name
     * @return validated wire method name
     */
    public static String requireWireMethodName(String method) {
        Objects.requireNonNull(method, "method");
        int len = method.length();
        if (len == 0 || len > MAX_IDENTIFIER_LENGTH) {
            throw new IllegalArgumentException("method length must be between 1 and 128");
        }
        for (int i = 0; i < len; i++) {
            char c = method.charAt(i);
            if (!isOpaqueIdChar(c) && c != '.' && c != '/') {
                throw new IllegalArgumentException("method contains an invalid wire method character");
            }
        }
        return method;
    }

    /**
     * Validates an approved absolute HTTPS endpoint URI without userinfo, fragment, or credential
     * query parameters.
     *
     * @param endpoint candidate HTTPS URI
     * @return validated URI
     */
    public static URI requireHttpsEndpoint(URI endpoint) {
        Objects.requireNonNull(endpoint, "endpoint");
        if (!endpoint.isAbsolute() || endpoint.isOpaque()) {
            throw new IllegalArgumentException("endpoint must be a hierarchical absolute HTTPS URI");
        }
        if (!"https".equalsIgnoreCase(endpoint.getScheme())) {
            throw new IllegalArgumentException("endpoint scheme must be https");
        }
        String host = endpoint.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("endpoint must include a non-empty host");
        }
        if (endpoint.getRawUserInfo() != null) {
            throw new IllegalArgumentException("endpoint must not contain userinfo");
        }
        if (endpoint.getRawFragment() != null) {
            throw new IllegalArgumentException("endpoint must not contain a fragment");
        }
        String rawPath = endpoint.getRawPath();
        if (rawPath == null || rawPath.isEmpty()) {
            throw new IllegalArgumentException("endpoint must include a path");
        }
        String rawQuery = endpoint.getRawQuery();
        if (rawQuery != null && !rawQuery.isEmpty()) {
            for (String pair : rawQuery.split("&")) {
                int eq = pair.indexOf('=');
                String key = (eq >= 0 ? pair.substring(0, eq) : pair).toLowerCase(Locale.ROOT);
                if (FORBIDDEN_CREDENTIAL_QUERY_KEYS.contains(key)) {
                    throw new IllegalArgumentException("endpoint must not carry credentials in query");
                }
            }
        }
        return endpoint;
    }

    /**
     * Validates that a resource URI is an explicit absolute URI without fragment or userinfo.
     *
     * @param uri candidate resource URI
     * @return validated URI
     */
    public static URI requireSafeResourceUri(URI uri) {
        Objects.requireNonNull(uri, "uri");
        if (!uri.isAbsolute()) {
            throw new IllegalArgumentException("resource uri must be absolute");
        }
        if (uri.getRawUserInfo() != null || uri.getRawFragment() != null) {
            throw new IllegalArgumentException("resource uri must not contain userinfo or fragment");
        }
        String text = uri.toString();
        if (text.isEmpty() || utf8ByteLength(text) > 2048 || hasUnpairedSurrogate(text)) {
            throw new IllegalArgumentException("resource uri exceeds bounds or is malformed");
        }
        return uri;
    }

    /**
     * Validates that {@code timeout} is strictly positive and at most 120 seconds.
     *
     * @param timeout candidate timeout duration
     * @return validated duration
     */
    public static Duration requireBoundedTimeout(Duration timeout) {
        Objects.requireNonNull(timeout, "timeout");
        if (timeout.isZero() || timeout.isNegative() || timeout.compareTo(MAX_TIMEOUT) > 0) {
            throw new IllegalArgumentException("timeout must be positive and at most 120 seconds");
        }
        return timeout;
    }

    /**
     * Validates a raw short-lived bearer token value without a {@code Bearer } prefix or control
     * characters.
     *
     * @param token candidate raw token
     * @param traceId trace identifier for failure reporting
     * @return validated token
     */
    public static String requireBearerToken(String token, String traceId) {
        if (token == null || token.isEmpty() || token.length() > 8192) {
            throw new McpFailure("AUTH", traceId);
        }
        if (token.regionMatches(true, 0, "Bearer ", 0, 7)) {
            throw new McpFailure("AUTH", traceId);
        }
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            if (c <= 0x20 || c >= 0x7F) {
                throw new McpFailure("AUTH", traceId);
            }
        }
        return token;
    }

    /**
     * Generates a fresh 192-bit random unpadded base64url token suitable for directory revisions
     * and opaque local cursors.
     *
     * @return 32-character base64url token
     */
    public static String randomToken192() {
        byte[] bytes = new byte[24];
        RANDOM.nextBytes(bytes);
        return BASE64URL.encodeToString(bytes);
    }

    /**
     * Generates a fresh 128-bit random lowercase hexadecimal identifier (32 characters).
     *
     * @return 32-character lowercase hex identifier
     */
    public static String randomHex128() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        return HEX.formatHex(bytes);
    }

    /**
     * Computes the framed SHA-256 schema version digest over exact UTF-8 input and optional output
     * schema spans with unsigned 32-bit big-endian length prefixes.
     *
     * @param inputSchemaJson exact input schema UTF-8 JSON
     * @param outputSchemaJson optional exact output schema UTF-8 JSON
     * @return lowercase 64-character SHA-256 hex digest
     */
    public static String schemaVersionDigest(String inputSchemaJson, Optional<String> outputSchemaJson) {
        byte[] inBytes = inputSchemaJson.getBytes(StandardCharsets.UTF_8);
        byte[] outBytes = outputSchemaJson.map(s -> s.getBytes(StandardCharsets.UTF_8)).orElse(new byte[0]);
        MessageDigest digest = sha256();
        ByteBuffer lenBuf = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN);
        lenBuf.putInt(inBytes.length);
        digest.update(lenBuf.array());
        digest.update(inBytes);
        lenBuf.clear();
        lenBuf.putInt(outBytes.length);
        digest.update(lenBuf.array());
        if (outBytes.length > 0) {
            digest.update(outBytes);
        }
        return HEX.formatHex(digest.digest());
    }

    /**
     * Computes the synthetic policy key for a resource read or prompt get operation:
     * {@code SHA-256("v1\0" + UTF8(target))}.
     *
     * @param origin local configured origin
     * @param syntheticName synthetic operation name ({@code resource_read} or {@code prompt_get})
     * @param target exact URI or prompt name
     * @return synthetic {@link ToolKey}
     */
    public static ToolKey syntheticKey(String origin, String syntheticName, String target) {
        MessageDigest digest = sha256();
        digest.update((byte) 'v');
        digest.update((byte) '1');
        digest.update((byte) 0);
        digest.update(target.getBytes(StandardCharsets.UTF_8));
        return new ToolKey(origin, syntheticName, HEX.formatHex(digest.digest()));
    }

    /**
     * Builds a validated text {@link Block} containing escaped plain text.
     *
     * @param text well-formed UTF-8 text payload
     * @return text block with compact JSON wire representation
     */
    public static Block textBlock(String text) {
        Objects.requireNonNull(text, "text");
        if (hasUnpairedSurrogate(text)) {
            throw new McpFailure("PROTOCOL", "local");
        }
        StringBuilder sb = new StringBuilder(text.length() + 32);
        sb.append("{\"type\":\"text\",\"text\":");
        appendJsonString(sb, text);
        sb.append('}');
        return new Block("text", sb.toString());
    }

    /**
     * Builds a synthetic prompt message {@link Block} wrapping compact
     * {@code {"role":"<role>","text":"<text>"}} inside a {@code text} block.
     *
     * @param role lowercase role ({@code user} or {@code assistant})
     * @param text message plain text
     * @return text block containing the compact JSON prompt message
     */
    public static Block promptMessageBlock(String role, String text) {
        if (!"user".equals(role) && !"assistant".equals(role)) {
            throw new McpFailure("PROTOCOL", "local");
        }
        if (text == null || hasUnpairedSurrogate(text)) {
            throw new McpFailure("PROTOCOL", "local");
        }
        StringBuilder inner = new StringBuilder(text.length() + 32);
        inner.append("{\"role\":");
        appendJsonString(inner, role);
        inner.append(",\"text\":");
        appendJsonString(inner, text);
        inner.append('}');
        return textBlock(inner.toString());
    }

    /**
     * Appends a JSON-encoded string literal using MCP-01 canonical escaping rules: quote,
     * backslash, named C0 escapes ({@code \b}, {@code \t}, {@code \n}, {@code \f}, {@code \r}),
     * other C0 controls as lowercase hex Unicode escapes, and all remaining scalars literally.
     *
     * @param sb target builder
     * @param value well-formed Java string
     */
    public static void appendJsonString(StringBuilder sb, String value) {
        sb.append('"');
        int len = value.length();
        for (int i = 0; i < len; i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\t' -> sb.append("\\t");
                case '\n' -> sb.append("\\n");
                case '\f' -> sb.append("\\f");
                case '\r' -> sb.append("\\r");
                default -> {
                    if (c < 0x20) {
                        sb.append("\\u00");
                        sb.append(Character.forDigit((c >> 4) & 0xF, 16));
                        sb.append(Character.forDigit(c & 0xF, 16));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
    }

    /**
     * Checks whether {@code value} contains any unpaired UTF-16 surrogate code unit.
     *
     * @param value string to inspect
     * @return {@code true} if an unpaired surrogate is present
     */
    public static boolean hasUnpairedSurrogate(String value) {
        int len = value.length();
        for (int i = 0; i < len; i++) {
            char c = value.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= len || !Character.isLowSurrogate(value.charAt(i + 1))) {
                    return true;
                }
                i++;
            } else if (Character.isLowSurrogate(c)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Computes exact UTF-8 byte length of a well-formed string without allocating a byte array.
     *
     * @param value non-null well-formed string
     * @return UTF-8 byte length
     */
    public static int utf8ByteLength(String value) {
        long bytes = 0;
        for (int i = 0; i < value.length(); ) {
            int cp = value.codePointAt(i);
            bytes += cp < 0x80 ? 1 : cp < 0x800 ? 2 : cp < 0x10000 ? 3 : 4;
            i += Character.charCount(cp);
        }
        return Math.toIntExact(bytes);
    }

    /**
     * Unwraps completion exceptions and classifies an arbitrary failure into a sanitized
     * {@link McpFailure} without leaking exception causes or upstream messages.
     *
     * @param throwable observed throwable
     * @param fallbackCode default safe code if not already an {@link McpFailure}
     * @param traceId trace identifier for newly created failures
     * @return sanitized {@link McpFailure}
     */
    public static McpFailure classifyFailure(Throwable throwable, String fallbackCode, String traceId) {
        Throwable t = unwrap(throwable);
        if (t instanceof McpFailure failure) {
            return failure;
        }
        if (t instanceof TimeoutException) {
            return new McpFailure("DEADLINE", traceId);
        }
        if (t != null) {
            String className = t.getClass().getName();
            if (className.endsWith("MaxSizeExceededException")) {
                return new McpFailure("LIMIT", traceId);
            }
            if (className.endsWith("McpHttpStatusException")
                    || className.endsWith("McpHttpClientTransportAuthorizationException")) {
                String msg = t.getMessage();
                if (msg != null && (msg.contains("401") || msg.contains("403"))) {
                    return new McpFailure("AUTH", traceId);
                }
                if (msg != null && (msg.contains("301") || msg.contains("302") || msg.contains("303")
                        || msg.contains("307") || msg.contains("308"))) {
                    return new McpFailure("PROTOCOL", traceId);
                }
                if (msg != null && msg.contains("413")) {
                    return new McpFailure("LIMIT", traceId);
                }
            }
        }
        return new McpFailure(fallbackCode, traceId);
    }

    /**
     * Unwraps {@link CompletionException} and {@link ExecutionException} wrappers.
     *
     * @param throwable candidate throwable
     * @return underlying cause or original throwable
     */
    public static Throwable unwrap(Throwable throwable) {
        Throwable cur = throwable;
        while (cur instanceof CompletionException || cur instanceof ExecutionException) {
            if (cur.getCause() == null) {
                break;
            }
            cur = cur.getCause();
        }
        return cur;
    }

    /** Creates a fresh SHA-256 {@link MessageDigest} instance. */
    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /** Tests whether {@code c} is in {@code [A-Za-z0-9_-]}. */
    private static boolean isOpaqueIdChar(char c) {
        return (c >= 'A' && c <= 'Z')
                || (c >= 'a' && c <= 'z')
                || (c >= '0' && c <= '9')
                || c == '_'
                || c == '-';
    }
}
