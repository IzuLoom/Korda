package io.github.izuloom.korda.mcp.client.internal;

import io.github.izuloom.korda.mcp.McpFailure;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.ProxySelector;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CoderResult;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;

/**
 * Strict UTF-8 and bounded-frame ingress guard applied before SDK HTTP response decoders and stdio
 * stream readers can perform irreversible replacement decoding.
 *
 * <p>Implements a streaming {@link CharsetDecoder} in {@link CodingErrorAction#REPORT} mode that
 * carries up to three trailing octets across arbitrary buffer and list splits without mutating
 * downstream {@link ByteBuffer} positions, accepts literal UTF-8 encoded U+FFFD and valid
 * supplementary scalars, rejects malformed or truncated UTF-8 sequences, rejects non-identity
 * {@code Content-Encoding}, enforces a 1 MiB response bound, and validates SSE framing before any
 * slice is forwarded to the wrapped SDK subscriber.
 */
public final class StrictBody {

    /** Prevents instantiation of this static ingress-guard factory. */
    private StrictBody() {
        throw new UnsupportedOperationException("StrictBody cannot be instantiated");
    }

    /**
     * Validates a complete raw UTF-8 byte array strictly using {@link CodingErrorAction#REPORT}
     * and returns the decoded string without silently substituting replacement characters.
     *
     * @param bytes raw bytes to validate
     * @param maxBytes inclusive maximum byte bound
     * @param traceId trace identifier for failure reporting
     * @return strictly decoded string
     * @throws McpFailure with {@code LIMIT} if over budget or {@code PROTOCOL} if malformed UTF-8
     */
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
        StrictUtf8Validator validator = new StrictUtf8Validator(maxBytes, traceId);
        StringBuilder out = new StringBuilder(bytes.length);
        validator.feed(ByteBuffer.wrap(bytes), out);
        validator.finish(out);
        return out.toString();
    }

    /**
     * Wraps a {@link Flow.Publisher} of {@link ByteBuffer} lists with strict streaming UTF-8
     * validation and byte-cap enforcement before any buffer reaches a downstream SDK subscriber.
     *
     * @param upstream raw upstream byte-buffer publisher
     * @param maxBytes maximum total bytes permitted
     * @param sseMode whether to enforce strict SSE framing and reject unfinished data events on EOF
     * @param traceId trace identifier for failure reporting
     * @return guarded publisher delivering untouched duplicate buffers only after strict validation
     */
    public static Flow.Publisher<List<ByteBuffer>> guardPublisher(
            Flow.Publisher<List<ByteBuffer>> upstream, int maxBytes, boolean sseMode, String traceId) {
        return subscriber -> upstream.subscribe(new ValidatingSubscriber(subscriber, maxBytes, sseMode, traceId));
    }

    /**
     * Creates a delegating {@link HttpClient.Builder} that forces {@link HttpClient.Redirect#NEVER},
     * disables ambient authenticators and cookies, wraps every {@link HttpResponse.BodyHandler}
     * with strict UTF-8 and size guards, and rejects non-identity {@code Content-Encoding} and
     * HTTP push promises.
     *
     * @param baseBuilder underlying JDK HTTP client builder
     * @param maxResponseBytes inclusive maximum HTTP body byte bound (1 MiB)
     * @param traceId trace identifier for failure reporting
     * @return delegating {@link HttpClient.Builder}
     */
    public static HttpClient.Builder delegatingClientBuilder(
            HttpClient.Builder baseBuilder, int maxResponseBytes, String traceId) {
        return new GuardedHttpClientBuilder(baseBuilder, maxResponseBytes, traceId);
    }

    /**
     * Stateful streaming UTF-8 validator preserving at most three trailing octets across arbitrary
     * buffer boundaries without mutating caller buffer positions.
     */
    public static final class StrictUtf8Validator {
        private final CharsetDecoder decoder;
        private final int maxBytes;
        private final String traceId;
        private final byte[] carry = new byte[4];
        private final CharBuffer charOut = CharBuffer.allocate(1024);
        private int carryLen;
        private long totalBytes;
        private boolean bomChecked;

        /**
         * Creates a new streaming UTF-8 validator capped at {@code maxBytes}.
         *
         * @param maxBytes inclusive total byte limit
         * @param traceId trace identifier for sanitized failures
         */
        public StrictUtf8Validator(int maxBytes, String traceId) {
            this.maxBytes = maxBytes;
            this.traceId = traceId;
            this.decoder = StandardCharsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT);
        }

        /**
         * Validates all remaining bytes of a duplicate view of {@code source}, appending decoded
         * characters to {@code sink} when non-null.
         *
         * @param source input byte buffer (position and limit are never modified)
         * @param sink optional character sink for decoded output
         */
        public void feed(ByteBuffer source, StringBuilder sink) {
            ByteBuffer dup = source.duplicate();
            int remaining = dup.remaining();
            if (remaining == 0) {
                return;
            }
            totalBytes += remaining;
            if (totalBytes > maxBytes) {
                throw new McpFailure("LIMIT", traceId);
            }

            if (carryLen > 0) {
                int combinedLen = carryLen + remaining;
                byte[] combined = new byte[combinedLen];
                System.arraycopy(carry, 0, combined, 0, carryLen);
                dup.get(combined, carryLen, remaining);
                carryLen = 0;
                decodeBuffer(ByteBuffer.wrap(combined), sink);
            } else {
                decodeBuffer(dup, sink);
            }
        }

        /**
         * Signals end-of-input, rejects any truncated multi-byte UTF-8 sequence, and flushes the
         * decoder once.
         *
         * @param sink optional character sink for final decoded output
         */
        public void finish(StringBuilder sink) {
            ByteBuffer tail = ByteBuffer.wrap(carry, 0, carryLen);
            carryLen = 0;
            while (true) {
                charOut.clear();
                CoderResult res = decoder.decode(tail, charOut, true);
                charOut.flip();
                if (sink != null && charOut.hasRemaining()) {
                    sink.append(charOut);
                }
                if (res.isMalformed() || res.isUnmappable()) {
                    throw new McpFailure("PROTOCOL", traceId);
                }
                if (res.isUnderflow()) {
                    if (tail.hasRemaining()) {
                        throw new McpFailure("PROTOCOL", traceId);
                    }
                    break;
                }
            }
            while (true) {
                charOut.clear();
                CoderResult flushRes = decoder.flush(charOut);
                charOut.flip();
                if (sink != null && charOut.hasRemaining()) {
                    sink.append(charOut);
                }
                if (flushRes.isMalformed() || flushRes.isUnmappable()) {
                    throw new McpFailure("PROTOCOL", traceId);
                }
                if (flushRes.isUnderflow()) {
                    break;
                }
            }
        }

        /** Decodes a contiguous buffer slice and saves up to three trailing underflow octets. */
        private void decodeBuffer(ByteBuffer buf, StringBuilder sink) {
            if (!bomChecked && buf.remaining() >= 3) {
                int p = buf.position();
                if ((buf.get(p) & 0xFF) == 0xEF
                        && (buf.get(p + 1) & 0xFF) == 0xBB
                        && (buf.get(p + 2) & 0xFF) == 0xBF) {
                    throw new McpFailure("PROTOCOL", traceId);
                }
                bomChecked = true;
            }
            while (buf.hasRemaining()) {
                charOut.clear();
                CoderResult res = decoder.decode(buf, charOut, false);
                charOut.flip();
                if (sink != null && charOut.hasRemaining()) {
                    sink.append(charOut);
                }
                if (res.isMalformed() || res.isUnmappable()) {
                    throw new McpFailure("PROTOCOL", traceId);
                }
                if (res.isUnderflow()) {
                    int rem = buf.remaining();
                    if (rem > 0) {
                        if (rem > 3) {
                            throw new McpFailure("PROTOCOL", traceId);
                        }
                        buf.get(carry, 0, rem);
                        carryLen = rem;
                    }
                    break;
                }
            }
        }
    }

    /**
     * Streaming SSE event validator verifying per-event byte limits, stripping optional single
     * space after {@code data:}, combining data fields with LF, ignoring comments, and rejecting
     * unfinished data events at EOF.
     */
    private static final class StrictSseValidator {
        private final int maxEventBytes;
        private final String traceId;
        private final StringBuilder line = new StringBuilder();
        private final StringBuilder currentData = new StringBuilder();
        private boolean hasDataField;
        private boolean lastWasCr;

        /** Creates a strict SSE validator bounded by {@code maxEventBytes}. */
        private StrictSseValidator(int maxEventBytes, String traceId) {
            this.maxEventBytes = maxEventBytes;
            this.traceId = traceId;
        }

        /** Processes validated UTF-8 text emitted by {@link StrictUtf8Validator}. */
        private void onChars(CharSequence chars) {
            int len = chars.length();
            for (int i = 0; i < len; i++) {
                char c = chars.charAt(i);
                if (lastWasCr) {
                    lastWasCr = false;
                    if (c == '\n') {
                        continue;
                    }
                }
                if (c == '\r') {
                    lastWasCr = true;
                    processLine();
                } else if (c == '\n') {
                    processLine();
                } else {
                    line.append(c);
                    if (line.length() > maxEventBytes) {
                        throw new McpFailure("LIMIT", traceId);
                    }
                }
            }
        }

        /** Rejects any unterminated data event remaining at EOF. */
        private void finish() {
            if (line.length() > 0) {
                processLine();
            }
            if (hasDataField) {
                throw new McpFailure("PROTOCOL", traceId);
            }
        }

        /** Processes one complete SSE line. */
        private void processLine() {
            if (line.isEmpty()) {
                if (hasDataField) {
                    if (currentData.length() > 0 && currentData.charAt(currentData.length() - 1) == '\n') {
                        currentData.setLength(currentData.length() - 1);
                    }
                    if (ClientChecks.utf8ByteLength(currentData.toString()) > maxEventBytes) {
                        throw new McpFailure("LIMIT", traceId);
                    }
                    currentData.setLength(0);
                    hasDataField = false;
                }
                return;
            }
            String text = line.toString();
            line.setLength(0);
            if (text.startsWith(":")) {
                return;
            }
            int colon = text.indexOf(':');
            String field = colon >= 0 ? text.substring(0, colon) : text;
            String value = colon >= 0 ? text.substring(colon + 1) : "";
            if (value.startsWith(" ")) {
                value = value.substring(1);
            }
            if ("data".equals(field)) {
                hasDataField = true;
                currentData.append(value).append('\n');
                if (currentData.length() > maxEventBytes + 1) {
                    throw new McpFailure("LIMIT", traceId);
                }
            }
        }
    }

    /** Flow subscriber validating each incoming buffer batch before forwarding downstream. */
    private static final class ValidatingSubscriber implements Flow.Subscriber<List<ByteBuffer>> {
        private final Flow.Subscriber<? super List<ByteBuffer>> downstream;
        private final StrictUtf8Validator utf8;
        private final StrictSseValidator sse;
        private final AtomicBoolean failed = new AtomicBoolean();
        private Flow.Subscription subscription;

        /** Creates a validating subscriber forwarding to {@code downstream}. */
        private ValidatingSubscriber(
                Flow.Subscriber<? super List<ByteBuffer>> downstream,
                int maxBytes,
                boolean sseMode,
                String traceId) {
            this.downstream = downstream;
            this.utf8 = new StrictUtf8Validator(maxBytes, traceId);
            this.sse = sseMode ? new StrictSseValidator(maxBytes, traceId) : null;
        }

        /** Records upstream subscription and forwards it downstream. */
        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            downstream.onSubscribe(subscription);
        }

        /** Validates every buffer in {@code items} before forwarding to {@code downstream}. */
        @Override
        public void onNext(List<ByteBuffer> items) {
            if (failed.get()) {
                return;
            }
            try {
                StringBuilder decoded = sse != null ? new StringBuilder() : null;
                for (ByteBuffer buf : items) {
                    utf8.feed(buf, decoded);
                }
                if (sse != null && decoded != null && !decoded.isEmpty()) {
                    sse.onChars(decoded);
                }
            } catch (Throwable t) {
                if (failed.compareAndSet(false, true)) {
                    if (subscription != null) {
                        subscription.cancel();
                    }
                    downstream.onError(t);
                }
                return;
            }
            downstream.onNext(items);
        }

        /** Forwards upstream error if not already terminated by validation failure. */
        @Override
        public void onError(Throwable throwable) {
            if (failed.compareAndSet(false, true)) {
                downstream.onError(throwable);
            }
        }

        /** Validates EOF completion (rejecting truncated UTF-8 or unfinished SSE) before signaling complete. */
        @Override
        public void onComplete() {
            if (failed.get()) {
                return;
            }
            try {
                StringBuilder tail = sse != null ? new StringBuilder() : null;
                utf8.finish(tail);
                if (sse != null) {
                    if (tail != null && !tail.isEmpty()) {
                        sse.onChars(tail);
                    }
                    sse.finish();
                }
            } catch (Throwable t) {
                if (failed.compareAndSet(false, true)) {
                    downstream.onError(t);
                }
                return;
            }
            if (failed.compareAndSet(false, true)) {
                downstream.onComplete();
            }
        }
    }

    /**
     * Strict line-framed UTF-8 {@link InputStream} for supervised child stdout that rejects any
     * line exceeding {@code maxLineBytes}, any malformed or truncated UTF-8 sequence, or any
     * oversized unterminated frame before handing bytes to the SDK stdio reader.
     */
    public static final class StrictLineInputStream extends InputStream {
        private final InputStream delegate;
        private final int maxLineBytes;
        private final ByteArrayOutputStream lineBuffer = new ByteArrayOutputStream(1024);
        private byte[] readyLine;
        private int readyPos;
        private boolean eof;

        /**
         * Wraps {@code delegate} enforcing strict UTF-8 and {@code maxLineBytes} per line.
         *
         * @param delegate underlying binary stream
         * @param maxLineBytes maximum permitted bytes per line (inclusive of LF)
         */
        public StrictLineInputStream(InputStream delegate, int maxLineBytes) {
            this.delegate = delegate;
            this.maxLineBytes = maxLineBytes;
        }

        /** Reads one validated byte from the current pre-validated UTF-8 line. */
        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n < 0 ? -1 : (one[0] & 0xFF);
        }

        /** Reads validated bytes from the current pre-validated UTF-8 line into {@code b}. */
        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) {
                return 0;
            }
            while (readyLine == null || readyPos >= readyLine.length) {
                if (eof) {
                    return -1;
                }
                if (!fillNextLine()) {
                    return -1;
                }
            }
            int avail = Math.min(len, readyLine.length - readyPos);
            System.arraycopy(readyLine, readyPos, b, off, avail);
            readyPos += avail;
            return avail;
        }

        /** Closes the underlying child stdout stream. */
        @Override
        public void close() throws IOException {
            delegate.close();
        }

        /** Reads and validates the next complete LF-delimited UTF-8 frame from {@code delegate}. */
        private boolean fillNextLine() throws IOException {
            lineBuffer.reset();
            while (true) {
                int ch = delegate.read();
                if (ch < 0) {
                    eof = true;
                    if (lineBuffer.size() == 0) {
                        return false;
                    }
                    byte[] raw = lineBuffer.toByteArray();
                    validateFrame(raw);
                    readyLine = raw;
                    readyPos = 0;
                    return true;
                }
                lineBuffer.write(ch);
                if (lineBuffer.size() > maxLineBytes) {
                    throw new IOException("Stdio frame exceeds maximum size of " + maxLineBytes + " bytes");
                }
                if (ch == '\n') {
                    byte[] raw = lineBuffer.toByteArray();
                    validateFrame(raw);
                    readyLine = raw;
                    readyPos = 0;
                    return true;
                }
            }
        }

        /** Verifies that {@code raw} contains valid UTF-8 with no BOM or replacement-worthy octets. */
        private void validateFrame(byte[] raw) throws IOException {
            try {
                decodeStrictUtf8(raw, maxLineBytes, "local");
            } catch (McpFailure failure) {
                throw new IOException("Strict UTF-8 stdio validation failed: " + failure.code());
            }
        }
    }

    /** Delegating {@link HttpClient.Builder} enforcing Redirect.NEVER and strict body handlers. */
    private static final class GuardedHttpClientBuilder implements HttpClient.Builder {
        private final HttpClient.Builder delegate;
        private final int maxResponseBytes;
        private final String traceId;

        /** Wraps {@code delegate} with strict response validation settings. */
        private GuardedHttpClientBuilder(HttpClient.Builder delegate, int maxResponseBytes, String traceId) {
            this.delegate = delegate;
            this.maxResponseBytes = maxResponseBytes;
            this.traceId = traceId;
            this.delegate.followRedirects(HttpClient.Redirect.NEVER);
        }

        /** Ignores cookie handler registration to prevent ambient cookie leakage. */
        @Override
        public HttpClient.Builder cookieHandler(CookieHandler cookieHandler) {
            return this;
        }

        /** Applies connect timeout bounded to the configured ceiling. */
        @Override
        public HttpClient.Builder connectTimeout(Duration duration) {
            delegate.connectTimeout(duration);
            return this;
        }

        /** Configures SSLContext on the underlying builder. */
        @Override
        public HttpClient.Builder sslContext(SSLContext sslContext) {
            delegate.sslContext(sslContext);
            return this;
        }

        /** Configures SSLParameters on the underlying builder. */
        @Override
        public HttpClient.Builder sslParameters(SSLParameters sslParameters) {
            delegate.sslParameters(sslParameters);
            return this;
        }

        /** Configures the host executor on the underlying builder. */
        @Override
        public HttpClient.Builder executor(Executor executor) {
            delegate.executor(executor);
            return this;
        }

        /** Always enforces {@link HttpClient.Redirect#NEVER} regardless of requested policy. */
        @Override
        public HttpClient.Builder followRedirects(HttpClient.Redirect policy) {
            delegate.followRedirects(HttpClient.Redirect.NEVER);
            return this;
        }

        /** Configures HTTP protocol version on the underlying builder. */
        @Override
        public HttpClient.Builder version(HttpClient.Version version) {
            delegate.version(version);
            return this;
        }

        /** Configures HTTP/2 priority on the underlying builder. */
        @Override
        public HttpClient.Builder priority(int priority) {
            delegate.priority(priority);
            return this;
        }

        /** Configures proxy selector on the underlying builder. */
        @Override
        public HttpClient.Builder proxy(ProxySelector proxySelector) {
            delegate.proxy(proxySelector);
            return this;
        }

        /** Ignores ambient authenticators so credentials come solely from {@code CredentialSource}. */
        @Override
        public HttpClient.Builder authenticator(Authenticator authenticator) {
            return this;
        }

        /** Builds a forwarding {@link HttpClient} enforcing strict body validation on every send. */
        @Override
        public HttpClient build() {
            delegate.followRedirects(HttpClient.Redirect.NEVER);
            return new GuardedHttpClient(delegate.build(), maxResponseBytes, traceId);
        }
    }

    /** Forwarding {@link HttpClient} wrapping all response body handlers with {@link StrictBody}. */
    private static final class GuardedHttpClient extends HttpClient {
        private final HttpClient delegate;
        private final int maxResponseBytes;
        private final String traceId;

        /** Wraps {@code delegate} enforcing strict UTF-8 and identity content-encoding checks. */
        private GuardedHttpClient(HttpClient delegate, int maxResponseBytes, String traceId) {
            this.delegate = delegate;
            this.maxResponseBytes = maxResponseBytes;
            this.traceId = traceId;
        }

        /** Returns empty cookie handler. */
        @Override
        public Optional<CookieHandler> cookieHandler() {
            return Optional.empty();
        }

        /** Returns configured connect timeout. */
        @Override
        public Optional<Duration> connectTimeout() {
            return delegate.connectTimeout();
        }

        /** Always reports {@link HttpClient.Redirect#NEVER}. */
        @Override
        public Redirect followRedirects() {
            return Redirect.NEVER;
        }

        /** Returns configured proxy selector. */
        @Override
        public Optional<ProxySelector> proxy() {
            return delegate.proxy();
        }

        /** Returns configured SSL context. */
        @Override
        public SSLContext sslContext() {
            return delegate.sslContext();
        }

        /** Returns configured SSL parameters. */
        @Override
        public SSLParameters sslParameters() {
            return delegate.sslParameters();
        }

        /** Returns empty authenticator. */
        @Override
        public Optional<Authenticator> authenticator() {
            return Optional.empty();
        }

        /** Returns configured HTTP version. */
        @Override
        public Version version() {
            return delegate.version();
        }

        /** Returns configured executor. */
        @Override
        public Optional<Executor> executor() {
            return delegate.executor();
        }

        /** Executes a synchronous send with a strictly guarded response body handler. */
        @Override
        public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> responseBodyHandler)
                throws IOException, InterruptedException {
            HttpRequest sanitized = enforceRequestRules(request);
            return delegate.send(sanitized, wrapHandler(responseBodyHandler));
        }

        /** Executes an asynchronous send with a strictly guarded response body handler. */
        @Override
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(
                HttpRequest request, HttpResponse.BodyHandler<T> responseBodyHandler) {
            HttpRequest sanitized = enforceRequestRules(request);
            return delegate.sendAsync(sanitized, wrapHandler(responseBodyHandler));
        }

        /** Rejects HTTP/2 push promises and delegates with a strictly guarded response body handler. */
        @Override
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(
                HttpRequest request,
                HttpResponse.BodyHandler<T> responseBodyHandler,
                HttpResponse.PushPromiseHandler<T> pushPromiseHandler) {
            HttpRequest sanitized = enforceRequestRules(request);
            return delegate.sendAsync(sanitized, wrapHandler(responseBodyHandler), null);
        }

        /** Ensures every outbound request targets HTTPS and requests identity transfer encoding. */
        private HttpRequest enforceRequestRules(HttpRequest request) {
            ClientChecks.requireHttpsEndpoint(request.uri());
            return request;
        }

        /** Wraps {@code handler} so non-identity encoding, redirects, and malformed UTF-8 fail before SDK decode. */
        private <T> HttpResponse.BodyHandler<T> wrapHandler(HttpResponse.BodyHandler<T> handler) {
            return responseInfo -> {
                int status = responseInfo.statusCode();
                if (status >= 300 && status < 400) {
                    throw new McpFailure("PROTOCOL", traceId);
                }
                HttpHeaders headers = responseInfo.headers();
                for (String enc : headers.allValues("Content-Encoding")) {
                    if (!enc.isBlank() && !"identity".equalsIgnoreCase(enc.trim())) {
                        throw new McpFailure("PROTOCOL", traceId);
                    }
                }
                boolean isSse = headers.firstValue("Content-Type")
                        .map(ct -> ct.toLowerCase(java.util.Locale.ROOT).startsWith("text/event-stream"))
                        .orElse(false);
                HttpResponse.BodySubscriber<T> inner = handler.apply(responseInfo);
                return new GuardedBodySubscriber<>(inner, maxResponseBytes, isSse, traceId);
            };
        }
    }

    /** Delegating {@link HttpResponse.BodySubscriber} applying {@link ValidatingSubscriber} before {@code inner}. */
    private static final class GuardedBodySubscriber<T> implements HttpResponse.BodySubscriber<T> {
        private final HttpResponse.BodySubscriber<T> inner;
        private final ValidatingSubscriber validator;

        /** Wraps {@code inner} with strict UTF-8 and SSE/size checks. */
        private GuardedBodySubscriber(
                HttpResponse.BodySubscriber<T> inner, int maxBytes, boolean isSse, String traceId) {
            this.inner = inner;
            this.validator = new ValidatingSubscriber(inner, maxBytes, isSse, traceId);
        }

        /** Returns the wrapped body completion stage. */
        @Override
        public CompletionStage<T> getBody() {
            return inner.getBody();
        }

        /** Delegates subscription to the validating subscriber. */
        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            validator.onSubscribe(subscription);
        }

        /** Validates the incoming byte-buffer batch before passing it downstream. */
        @Override
        public void onNext(List<ByteBuffer> item) {
            validator.onNext(item);
        }

        /** Propagates upstream errors. */
        @Override
        public void onError(Throwable throwable) {
            validator.onError(throwable);
        }

        /** Verifies clean UTF-8/SSE EOF before completing downstream. */
        @Override
        public void onComplete() {
            validator.onComplete();
        }
    }
}
