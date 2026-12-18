package io.github.izuloom.korda.mcp.server.internal;

import io.github.izuloom.korda.mcp.Block;
import io.github.izuloom.korda.mcp.McpFailure;
import io.github.izuloom.korda.mcp.ToolKey;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CoderResult;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Objects;

/**
 * Shared validation, hashing, canonical JSON escaping, strict UTF-8 decoding, and token generation
 * helpers for {@code mcp-server}.
 */
public final class ServerChecks {
    /** Fixed local origin label used for server-side synthetic resource and prompt policy keys. */
    public static final String SERVER_SYNTHETIC_ORIGIN = "server";

    /** Synthetic operation name for resource read authorization. */
    public static final String RESOURCE_READ_OP = "resource_read";

    /** Synthetic operation name for prompt get authorization. */
    public static final String PROMPT_GET_OP = "prompt_get";

    /** Maximum MCP identifier length. */
    public static final int MAX_IDENTIFIER_LENGTH = 128;

    /** Maximum description UTF-8 byte length. */
    public static final int MAX_DESCRIPTION_BYTES = 2_048;

    /** Maximum prompt argument count. */
    public static final int MAX_PROMPT_ARGS = 16;

    /** Maximum UTF-8 byte length per prompt argument value. */
    public static final int MAX_PROMPT_ARG_BYTES = 1_024;

    /** Maximum UTF-8 byte length per prompt message text. */
    public static final int MAX_MESSAGE_TEXT_BYTES = 65_536;

    /** Maximum number of prompt messages or content blocks per response. */
    public static final int MAX_RESULT_ITEMS = 64;

    /** Maximum serialized page or result byte budget (256 KiB). */
    public static final int MAX_PAGE_OR_RESULT_BYTES = 262_144;

    /** Maximum protocol frame or HTTP body size (1 MiB). */
    public static final int MAX_FRAME_BYTES = 1_048_576;

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder BASE64URL = Base64.getUrlEncoder().withoutPadding();
    private static final HexFormat HEX = HexFormat.of();

    /** Prevents instantiation of this static utility class. */
    private ServerChecks() {
        throw new UnsupportedOperationException("ServerChecks cannot be instantiated");
    }

    /** Validates a case-sensitive MCP name matching {@code [A-Za-z0-9_.-]{1,128}}. */
    public static String requireMcpName(String value, String field) {
        Objects.requireNonNull(value, field);
        int len = value.length();
        if (len == 0 || len > MAX_IDENTIFIER_LENGTH) {
            throw new IllegalArgumentException(field + " length must be between 1 and 128");
        }
        for (int i = 0; i < len; i++) {
            char c = value.charAt(i);
            if (!isNameChar(c)) {
                throw new IllegalArgumentException(field + " contains an invalid MCP name character");
            }
        }
        return value;
    }

    /** Validates an explicit absolute {@code korda:} URI without userinfo or fragment. */
    public static URI requireKordaResourceUri(URI uri) {
        Objects.requireNonNull(uri, "uri");
        if (!uri.isAbsolute() || !"korda".equals(uri.getScheme())) {
            throw new IllegalArgumentException("resource uri must use exact korda scheme");
        }
        if (uri.getRawUserInfo() != null || uri.getRawFragment() != null) {
            throw new IllegalArgumentException("resource uri must not contain userinfo or fragment");
        }
        String raw = uri.toString();
        if (raw.length() <= "korda:".length() || hasUnpairedSurrogate(raw) || utf8ByteLength(raw) > 2048) {
            throw new IllegalArgumentException("resource uri is empty, malformed, or exceeds 2048 bytes");
        }
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c <= 0x20 || c >= 0x7F) {
                throw new IllegalArgumentException("resource uri must be printable ASCII");
            }
        }
        return uri;
    }

    /** Requires exact media type {@code text/plain}. */
    public static String requireTextPlainMediaType(String mediaType) {
        Objects.requireNonNull(mediaType, "mediaType");
        if (!"text/plain".equals(mediaType)) {
            throw new IllegalArgumentException("mediaType must equal text/plain");
        }
        return mediaType;
    }

    /** Requires exact lowercase prompt role {@code user} or {@code assistant}. */
    public static String requirePromptRole(String role) {
        Objects.requireNonNull(role, "role");
        if (!"user".equals(role) && !"assistant".equals(role)) {
            throw new IllegalArgumentException("role must be user or assistant");
        }
        return role;
    }

    /** Validates bounded UTF-8 text without unpaired surrogates. */
    public static String requireBoundedUtf8(String value, String field, int maxBytes, boolean allowEmpty) {
        Objects.requireNonNull(value, field);
        if (!allowEmpty && value.isEmpty()) {
            throw new IllegalArgumentException(field + " must not be empty");
        }
        if (hasUnpairedSurrogate(value)) {
            throw new IllegalArgumentException(field + " contains an unpaired surrogate");
        }
        if (value.length() > maxBytes || utf8ByteLength(value) > maxBytes) {
            throw new IllegalArgumentException(field + " exceeds UTF-8 limit of " + maxBytes);
        }
        return value;
    }

    /** Validates an exact absolute Servlet route path without wildcards, query, fragment, or traversal. */
    public static String requireExactServletPath(String path) {
        Objects.requireNonNull(path, "path");
        if (path.isEmpty() || !path.startsWith("/") || path.length() > 256) {
            throw new IllegalArgumentException("Servlet path must be a bounded absolute path starting with '/'");
        }
        if (path.contains("*") || path.contains("?") || path.contains("#") || path.contains("..")
                || path.contains("//") || path.contains("\\")) {
            throw new IllegalArgumentException("Servlet path must be an exact route without wildcards or query");
        }
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (c <= 0x20 || c >= 0x7F) {
                throw new IllegalArgumentException("Servlet path contains invalid characters");
            }
        }
        return path;
    }

    /** Generates a 192-bit random unpadded base64url token. */
    public static String randomToken192() {
        byte[] bytes = new byte[24];
        RANDOM.nextBytes(bytes);
        return BASE64URL.encodeToString(bytes);
    }

    /** Generates a 128-bit random lowercase hexadecimal identifier (32 characters). */
    public static String randomHex128() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        return HEX.formatHex(bytes);
    }

    /** Computes the server synthetic policy key: origin {@code server}, version {@code SHA-256("v1\0" + target)}. */
    public static ToolKey syntheticKey(String opName, String target) {
        MessageDigest sha = sha256();
        sha.update((byte) 'v');
        sha.update((byte) '1');
        sha.update((byte) 0);
        sha.update(target.getBytes(StandardCharsets.UTF_8));
        return new ToolKey(SERVER_SYNTHETIC_ORIGIN, opName, HEX.formatHex(sha.digest()));
    }

    /** Builds a text {@link Block} wrapping {@code {"role":"<role>","text":"<text>"}} using canonical JSON escaping. */
    public static Block promptMessageBlock(String role, String text) {
        requirePromptRole(role);
        StringBuilder inner = new StringBuilder(text.length() + 32);
        inner.append("{\"role\":");
        appendJsonString(inner, role);
        inner.append(",\"text\":");
        appendJsonString(inner, text);
        inner.append('}');
        StringBuilder outer = new StringBuilder(inner.length() + 32);
        outer.append("{\"type\":\"text\",\"text\":");
        appendJsonString(outer, inner.toString());
        outer.append('}');
        return new Block("text", outer.toString());
    }

    /** Builds a text {@link Block} carrying a bounded safe code or text value. */
    public static Block textBlock(String text) {
        StringBuilder sb = new StringBuilder(text.length() + 24);
        sb.append("{\"type\":\"text\",\"text\":");
        appendJsonString(sb, text);
        sb.append('}');
        return new Block("text", sb.toString());
    }

    /** Appends a canonical JSON string literal per MCP-01 escaping rules. */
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

    /** Strictly decodes UTF-8 bytes in REPORT mode, rejecting BOMs, malformed octets, and size overflow. */
    public static String decodeStrictUtf8(byte[] bytes, int maxBytes, String traceId) {
        if (bytes.length > maxBytes) {
            throw new McpFailure("LIMIT", traceId);
        }
        if (bytes.length >= 3
                && (bytes[0] & 0xFF) == 0xEF
                && (bytes[1] & 0xFF) == 0xBB
                && (bytes[2] & 0xFF) == 0xBF) {
            throw new McpFailure("PROTOCOL", traceId);
        }
        CharsetDecoder decoder = StandardCharsets.UTF_8
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        ByteBuffer in = ByteBuffer.wrap(bytes);
        CharBuffer out = CharBuffer.allocate(Math.max(16, bytes.length));
        CoderResult cr = decoder.decode(in, out, true);
        if (cr.isError() || in.hasRemaining()) {
            throw new McpFailure("PROTOCOL", traceId);
        }
        cr = decoder.flush(out);
        if (cr.isError()) {
            throw new McpFailure("PROTOCOL", traceId);
        }
        out.flip();
        return out.toString();
    }

    /** Compares two strings lexicographically by unsigned ASCII/UTF-8 bytes. */
    public static int compareUnsignedUtf8(String a, String b) {
        byte[] ab = a.getBytes(StandardCharsets.UTF_8);
        byte[] bb = b.getBytes(StandardCharsets.UTF_8);
        int len = Math.min(ab.length, bb.length);
        for (int i = 0; i < len; i++) {
            int diff = (ab[i] & 0xFF) - (bb[i] & 0xFF);
            if (diff != 0) {
                return diff;
            }
        }
        return Integer.compare(ab.length, bb.length);
    }

    /** Checks whether {@code value} contains any unpaired UTF-16 surrogate code unit. */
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

    /** Computes exact UTF-8 byte length of a well-formed string without allocating a byte array. */
    public static int utf8ByteLength(String value) {
        long bytes = 0;
        for (int i = 0; i < value.length(); ) {
            int cp = value.codePointAt(i);
            bytes += cp < 0x80 ? 1 : cp < 0x800 ? 2 : cp < 0x10000 ? 3 : 4;
            i += Character.charCount(cp);
        }
        return Math.toIntExact(bytes);
    }

    /** Computes lowercase SHA-256 hex digest of UTF-8 bytes. */
    public static String sha256Hex(byte[] bytes) {
        return HEX.formatHex(sha256().digest(bytes));
    }

    /** Unwraps {@link java.util.concurrent.CompletionException} and {@link java.util.concurrent.ExecutionException}. */
    public static Throwable unwrap(Throwable throwable) {
        Throwable cur = throwable;
        while (cur instanceof java.util.concurrent.CompletionException
                || cur instanceof java.util.concurrent.ExecutionException) {
            if (cur.getCause() == null) {
                break;
            }
            cur = cur.getCause();
        }
        return cur;
    }

    /** Creates a fresh SHA-256 {@link MessageDigest}. */
    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /** Checks whether {@code c} is in {@code [A-Za-z0-9_.-]}. */
    private static boolean isNameChar(char c) {
        return (c >= 'A' && c <= 'Z')
                || (c >= 'a' && c <= 'z')
                || (c >= '0' && c <= '9')
                || c == '_'
                || c == '-'
                || c == '.';
    }

    /**
     * Strict line-framed UTF-8 {@link InputStream} enforcing 1 MiB line bounds and strict UTF-8
     * decoding before SDK stdio parsing.
     */
    public static final class StrictStdioInputStream extends InputStream {
        private final InputStream delegate;
        private final int maxLineBytes;
        private final ByteArrayOutputStream buf = new ByteArrayOutputStream(1024);
        private byte[] ready;
        private int pos;
        private boolean eof;

        /** Wraps {@code delegate} enforcing {@code maxLineBytes} and strict UTF-8 per line. */
        public StrictStdioInputStream(InputStream delegate, int maxLineBytes) {
            this.delegate = delegate;
            this.maxLineBytes = maxLineBytes;
        }

        /** Reads one validated byte. */
        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n < 0 ? -1 : (one[0] & 0xFF);
        }

        /** Reads validated bytes from the current pre-validated UTF-8 line. */
        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) {
                return 0;
            }
            while (ready == null || pos >= ready.length) {
                if (eof) {
                    return -1;
                }
                if (!fillLine()) {
                    return -1;
                }
            }
            int n = Math.min(len, ready.length - pos);
            System.arraycopy(ready, pos, b, off, n);
            pos += n;
            return n;
        }

        /** Closes the underlying input stream. */
        @Override
        public void close() throws IOException {
            delegate.close();
        }

        /** Reads and validates the next complete UTF-8 line. */
        private boolean fillLine() throws IOException {
            buf.reset();
            while (true) {
                int ch = delegate.read();
                if (ch < 0) {
                    eof = true;
                    if (buf.size() == 0) {
                        return false;
                    }
                    byte[] raw = buf.toByteArray();
                    validate(raw);
                    ready = raw;
                    pos = 0;
                    return true;
                }
                buf.write(ch);
                if (buf.size() > maxLineBytes) {
                    throw new IOException("Stdio frame exceeds maximum size");
                }
                if (ch == '\n') {
                    byte[] raw = buf.toByteArray();
                    validate(raw);
                    ready = raw;
                    pos = 0;
                    return true;
                }
            }
        }

        /** Verifies strict UTF-8 decoding on {@code raw}. */
        private void validate(byte[] raw) throws IOException {
            try {
                decodeStrictUtf8(raw, maxLineBytes, "local");
            } catch (McpFailure failure) {
                throw new IOException("Strict UTF-8 validation failed: " + failure.code());
            }
        }
    }
}
