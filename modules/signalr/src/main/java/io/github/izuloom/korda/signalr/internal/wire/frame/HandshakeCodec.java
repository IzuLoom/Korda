package io.github.izuloom.korda.signalr.internal.wire.frame;

import io.github.izuloom.korda.signalr.spi.Format;
import java.io.ByteArrayOutputStream;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonEncoding;
import tools.jackson.core.JsonGenerator;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.ObjectWriteContext;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.TokenStreamFactory;
import tools.jackson.core.exc.StreamConstraintsException;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.core.json.JsonWriteFeature;

/**
 * Strict UTF-8 JSON parser, admission evaluator, and response encoder for SignalR Hub handshakes.
 */
public final class HandshakeCodec {

    /** Maximum permitted JSON container nesting depth including the root object at depth 1. */
    public static final int MAX_DEPTH = 64;

    /** Maximum permitted ASCII character length of any JSON numeric token. */
    public static final int MAX_NUMBER_CHARS = 1_000;

    /** Maximum permitted absolute decimal scale of any JSON floating-point number. */
    public static final int MAX_DECIMAL_SCALE = 10_000;

    /** Canonical handshake error message returned when a handshake times out or exceeds the size ceiling. */
    public static final String HANDSHAKE_CANCELED_ERROR = "Handshake was canceled.";

    /** Canonical handshake error message returned for malformed or ambiguous handshake requests. */
    public static final String UNEXPECTED_HANDSHAKE_ERROR =
            "An unexpected error occurred during connection handshake.";

    private static final FramedPayload SUCCESS_RESPONSE_PAYLOAD =
            FramedPayload.wrapOwned(new byte[] { 0x7B, 0x7D, TextFrameParser.RECORD_SEPARATOR });
    private static final WireEncodeResult.Failure OVERSIZED_RESPONSE = new WireEncodeResult.Failure(
            WireErrorCode.FRAME_TOO_LARGE,
            "Handshake error response exceeds outbound ceiling of " + WireEncoder.MAX_OUTBOUND_FRAMED_BYTES + " bytes");

    private static final JsonFactory STRICT_JSON_FACTORY = JsonFactory.builder()
            .disable(TokenStreamFactory.Feature.CHARSET_DETECTION)
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(JsonWriteFeature.COMBINE_UNICODE_SURROGATES_IN_UTF8)
            .streamReadConstraints(StreamReadConstraints.builder()
                    .maxNestingDepth(MAX_DEPTH + 4)
                    .maxNumberLength(MAX_NUMBER_CHARS)
                    // Framing enforces the configured inbound limit, which can reach 1 MiB.
                    .maxStringLength(1_048_576)
                    .maxNameLength(1_048_576)
                    .build())
            .build();

    /**
     * Prevents instantiation of this stateless codec utility.
     */
    private HandshakeCodec() {}

    /**
     * Syntactically parsed SignalR handshake request before protocol/version/transport admission.
     *
     * @param protocol submitted protocol name string
     * @param version submitted signed 32-bit protocol version
     */
    public record Request(String protocol, int version) {
        /**
         * Validates that the protocol name is non-null.
         *
         * @param protocol submitted protocol name
         * @param version submitted protocol version
         */
        public Request {
            Objects.requireNonNull(protocol, "protocol");
        }

        /**
         * Omits the untrusted protocol name from diagnostics.
         *
         * @return version-only request summary
         */
        @Override
        public String toString() {
            return "Request[version=" + version + "]";
        }
    }

    /**
     * Syntactically parsed SignalR handshake response.
     *
     * @param error optional error message reported by the server
     */
    public record Response(Optional<String> error) {
        /**
         * Validates that the optional error container is non-null.
         *
         * @param error optional error message
         */
        public Response {
            Objects.requireNonNull(error, "error");
        }

        /**
         * Omits peer error text from diagnostics.
         *
         * @return whether this response carries an error
         */
        @Override
        public String toString() {
            return "Response[hasError=" + error.isPresent() + "]";
        }
    }

    /**
     * Closed result of syntactic handshake request parsing.
     */
    public sealed interface RequestParseResult permits RequestParseResult.Parsed, RequestParseResult.Failure {
        /**
         * Syntactically valid handshake request.
         *
         * @param request parsed request fields
         */
        record Parsed(Request request) implements RequestParseResult {
            /**
             * Validates that the parsed request is non-null.
             *
             * @param request parsed request
             */
            public Parsed {
                Objects.requireNonNull(request, "request");
            }
        }

        /**
         * Syntactically invalid handshake request.
         *
         * @param code typed wire error classification
         * @param detail safe diagnostic detail
         */
        record Failure(WireErrorCode code, String detail) implements RequestParseResult {
            /**
             * Validates that the error code and detail message are non-null.
             *
             * @param code typed error code
             * @param detail safe diagnostic detail
             */
            public Failure {
                Objects.requireNonNull(code, "code");
                Objects.requireNonNull(detail, "detail");
            }
        }
    }

    /**
     * Closed result of syntactic handshake response parsing.
     */
    public sealed interface ResponseParseResult permits ResponseParseResult.Parsed, ResponseParseResult.Failure {
        /**
         * Syntactically valid handshake response.
         *
         * @param response parsed response fields
         */
        record Parsed(Response response) implements ResponseParseResult {
            /**
             * Validates that the parsed response is non-null.
             *
             * @param response parsed response
             */
            public Parsed {
                Objects.requireNonNull(response, "response");
            }
        }

        /**
         * Syntactically invalid handshake response.
         *
         * @param code typed wire error classification
         * @param detail safe diagnostic detail
         */
        record Failure(WireErrorCode code, String detail) implements ResponseParseResult {
            /**
             * Validates that the error code and detail message are non-null.
             *
             * @param code typed error code
             * @param detail safe diagnostic detail
             */
            public Failure {
                Objects.requireNonNull(code, "code");
                Objects.requireNonNull(detail, "detail");
            }
        }
    }

    /**
     * Closed result of full server-side handshake parsing and admission evaluation.
     */
    public sealed interface AdmissionResult permits AdmissionResult.Accepted, AdmissionResult.Rejected {
        /**
         * Admitted Hub protocol and version.
         *
         * @param protocol canonical resolved protocol
         * @param version negotiated protocol version (1 or 2)
         */
        record Accepted(HubProtocol protocol, int version) implements AdmissionResult {
            /**
             * Validates that the protocol is non-null and version is 1 or 2.
             *
             * @param protocol canonical Hub protocol
             * @param version negotiated version
             */
            public Accepted {
                Objects.requireNonNull(protocol, "protocol");
                if (version != 1 && version != 2) {
                    throw new IllegalArgumentException("version must be 1 or 2");
                }
            }
        }

        /**
         * Rejected handshake request with both typed error code and exact wire error string.
         *
         * @param code typed wire error classification
         * @param detail safe internal diagnostic message
         * @param handshakeError exact client-visible handshake error message before JSON escaping
         */
        record Rejected(WireErrorCode code, String detail, String handshakeError) implements AdmissionResult {
            /**
             * Validates that all rejection fields are non-null.
             *
             * @param code typed error code
             * @param detail safe internal diagnostic message
             * @param handshakeError exact client-visible handshake error text
             */
            public Rejected {
                Objects.requireNonNull(code, "code");
                Objects.requireNonNull(detail, "detail");
                Objects.requireNonNull(handshakeError, "handshakeError");
            }

            /**
             * Keeps the wire error and its submitted protocol name out of diagnostics.
             *
             * @return rejection category
             */
            @Override
            public String toString() {
                return "Rejected[code=" + code + "]";
            }
        }
    }

    /**
     * Parses a single unframed UTF-8 JSON handshake request without running protocol or transport admission.
     *
     * @param unframedBody unframed handshake JSON bytes without the trailing {@code 0x1E}
     * @return syntactically parsed request or typed failure
     * @throws NullPointerException if the body is null
     */
    public static RequestParseResult parseRequest(byte[] unframedBody) {
        Objects.requireNonNull(unframedBody, "unframedBody");
        if (!Utf8Validator.hasValidTextContent(unframedBody)) {
            return new RequestParseResult.Failure(
                    WireErrorCode.MALFORMED_HANDSHAKE, "Handshake record is blank or contains a prohibited control byte");
        }
        if (!Utf8Validator.isValidBomFreeUtf8(unframedBody)) {
            return new RequestParseResult.Failure(
                    WireErrorCode.INVALID_UTF8, "Handshake record contained invalid UTF-8 or a prohibited BOM");
        }

        try (JsonParser parser = STRICT_JSON_FACTORY.createParser(
                ObjectReadContext.empty(), unframedBody, 0, unframedBody.length)) {
            JsonToken root = parser.nextToken();
            if (root != JsonToken.START_OBJECT) {
                return new RequestParseResult.Failure(
                        WireErrorCode.MALFORMED_HANDSHAKE, "Handshake request root must be a JSON object");
            }

            String protocol = null;
            boolean protocolSeen = false;
            int version = 0;
            boolean versionSeen = false;

            while (true) {
                JsonToken token = parser.nextToken();
                if (token == JsonToken.END_OBJECT) {
                    break;
                }
                if (token != JsonToken.PROPERTY_NAME) {
                    return new RequestParseResult.Failure(
                            WireErrorCode.MALFORMED_HANDSHAKE, "Expected property name in handshake object");
                }
                String name = parser.currentName();
                if (name == null || !Utf8Validator.hasOnlyUnicodeScalars(name)) {
                    return new RequestParseResult.Failure(
                            WireErrorCode.MALFORMED_HANDSHAKE, "Handshake property name contains invalid surrogates");
                }
                JsonToken valueToken = parser.nextToken();
                if (valueToken == null) {
                    return new RequestParseResult.Failure(
                            WireErrorCode.MALFORMED_HANDSHAKE, "Truncated handshake property value");
                }

                if ("protocol".equals(name)) {
                    if (protocolSeen || valueToken != JsonToken.VALUE_STRING) {
                        return new RequestParseResult.Failure(
                                WireErrorCode.MALFORMED_HANDSHAKE, "Handshake 'protocol' must be a single JSON string");
                    }
                    String val = parser.getString();
                    if (!Utf8Validator.hasOnlyUnicodeScalars(val)) {
                        return new RequestParseResult.Failure(
                                WireErrorCode.MALFORMED_HANDSHAKE, "Handshake 'protocol' contains invalid surrogates");
                    }
                    protocol = val;
                    protocolSeen = true;
                } else if ("version".equals(name)) {
                    if (versionSeen || valueToken != JsonToken.VALUE_NUMBER_INT) {
                        return new RequestParseResult.Failure(
                                WireErrorCode.MALFORMED_HANDSHAKE,
                                "Handshake 'version' must be a single exact 32-bit JSON integer");
                    }
                    String numText = parser.getString();
                    if (numText.length() > MAX_NUMBER_CHARS) {
                        return new RequestParseResult.Failure(
                                WireErrorCode.VALUE_LIMIT_EXCEEDED, "Handshake 'version' token exceeds numeric limit");
                    }
                    if (parser.getNumberType() != JsonParser.NumberType.INT) {
                        return new RequestParseResult.Failure(
                                WireErrorCode.MALFORMED_HANDSHAKE, "Handshake 'version' overflows signed 32-bit integer");
                    }
                    version = parser.getIntValue();
                    versionSeen = true;
                } else {
                    WireErrorCode skipError = validateIgnoredValue(parser, valueToken, 1);
                    if (skipError != null) {
                        return new RequestParseResult.Failure(
                                skipError, "Ignored handshake property failed validation: " + skipError);
                    }
                }
            }

            if (parser.nextToken() != null) {
                return new RequestParseResult.Failure(
                        WireErrorCode.MALFORMED_HANDSHAKE, "Handshake record must contain only a single JSON root");
            }
            if (!protocolSeen || !versionSeen) {
                return new RequestParseResult.Failure(
                        WireErrorCode.MALFORMED_HANDSHAKE, "Handshake request requires both 'protocol' and 'version'");
            }
            return new RequestParseResult.Parsed(new Request(protocol, version));
        } catch (StreamConstraintsException e) {
            return new RequestParseResult.Failure(classifyConstraintException(e), "Handshake exceeded JSON constraints");
        } catch (JacksonException e) {
            return new RequestParseResult.Failure(
                    WireErrorCode.MALFORMED_HANDSHAKE, "Malformed JSON in handshake request");
        }
    }

    /**
     * Parses a single unframed UTF-8 JSON handshake response.
     *
     * @param unframedBody unframed handshake response JSON bytes without the trailing {@code 0x1E}
     * @return syntactically parsed response or typed failure
     * @throws NullPointerException if the body is null
     */
    public static ResponseParseResult parseResponse(byte[] unframedBody) {
        Objects.requireNonNull(unframedBody, "unframedBody");
        if (!Utf8Validator.hasValidTextContent(unframedBody)) {
            return new ResponseParseResult.Failure(
                    WireErrorCode.MALFORMED_HANDSHAKE, "Handshake response is blank or contains a prohibited control byte");
        }
        if (!Utf8Validator.isValidBomFreeUtf8(unframedBody)) {
            return new ResponseParseResult.Failure(
                    WireErrorCode.INVALID_UTF8, "Handshake response contained invalid UTF-8 or a prohibited BOM");
        }

        try (JsonParser parser = STRICT_JSON_FACTORY.createParser(
                ObjectReadContext.empty(), unframedBody, 0, unframedBody.length)) {
            JsonToken root = parser.nextToken();
            if (root != JsonToken.START_OBJECT) {
                return new ResponseParseResult.Failure(
                        WireErrorCode.MALFORMED_HANDSHAKE, "Handshake response root must be a JSON object");
            }

            String error = null;
            boolean errorSeen = false;

            while (true) {
                JsonToken token = parser.nextToken();
                if (token == JsonToken.END_OBJECT) {
                    break;
                }
                if (token != JsonToken.PROPERTY_NAME) {
                    return new ResponseParseResult.Failure(
                            WireErrorCode.MALFORMED_HANDSHAKE, "Expected property name in handshake response");
                }
                String name = parser.currentName();
                if (name == null || !Utf8Validator.hasOnlyUnicodeScalars(name)) {
                    return new ResponseParseResult.Failure(
                            WireErrorCode.MALFORMED_HANDSHAKE, "Handshake response property name contains invalid surrogates");
                }
                JsonToken valueToken = parser.nextToken();
                if (valueToken == null) {
                    return new ResponseParseResult.Failure(
                            WireErrorCode.MALFORMED_HANDSHAKE, "Truncated handshake response property value");
                }

                if ("type".equals(name)) {
                    return new ResponseParseResult.Failure(
                            WireErrorCode.MALFORMED_HANDSHAKE, "Hub message cannot serve as a handshake response");
                }
                if ("error".equals(name)) {
                    if (errorSeen || valueToken != JsonToken.VALUE_STRING) {
                        return new ResponseParseResult.Failure(
                                WireErrorCode.MALFORMED_HANDSHAKE, "Handshake response 'error' must be a JSON string");
                    }
                    String val = parser.getString();
                    if (!Utf8Validator.hasOnlyUnicodeScalars(val)) {
                        return new ResponseParseResult.Failure(
                                WireErrorCode.MALFORMED_HANDSHAKE, "Handshake response 'error' contains invalid surrogates");
                    }
                    error = val;
                    errorSeen = true;
                } else {
                    WireErrorCode skipError = validateIgnoredValue(parser, valueToken, 1);
                    if (skipError != null) {
                        return new ResponseParseResult.Failure(
                                skipError, "Ignored handshake response property failed validation: " + skipError);
                    }
                }
            }

            if (parser.nextToken() != null) {
                return new ResponseParseResult.Failure(
                        WireErrorCode.MALFORMED_HANDSHAKE, "Handshake response must contain only a single JSON root");
            }
            return new ResponseParseResult.Parsed(new Response(Optional.ofNullable(error)));
        } catch (StreamConstraintsException e) {
            return new ResponseParseResult.Failure(classifyConstraintException(e), "Handshake response exceeded constraints");
        } catch (JacksonException e) {
            return new ResponseParseResult.Failure(
                    WireErrorCode.MALFORMED_HANDSHAKE, "Malformed JSON in handshake response");
        }
    }

    /**
     * Parses and evaluates a client handshake request against enabled Hub protocols and transport transfer formats.
     *
     * @param unframedBody unframed handshake JSON bytes without the trailing {@code 0x1E}
     * @param enabledProtocols set of Hub protocols enabled on the server endpoint
     * @param supportedFormats set of transfer formats supported by the active transport
     * @return admitted protocol/version or typed rejection with exact wire error message
     */
    public static AdmissionResult admit(
            byte[] unframedBody, Set<HubProtocol> enabledProtocols, Set<Format> supportedFormats) {
        Objects.requireNonNull(unframedBody, "unframedBody");
        Objects.requireNonNull(enabledProtocols, "enabledProtocols");
        Objects.requireNonNull(supportedFormats, "supportedFormats");

        RequestParseResult parsed = parseRequest(unframedBody);
        if (parsed instanceof RequestParseResult.Failure failure) {
            return new AdmissionResult.Rejected(failure.code(), failure.detail(), UNEXPECTED_HANDSHAKE_ERROR);
        }

        Request request = ((RequestParseResult.Parsed) parsed).request();
        String safeName = sanitizeProtocolName(request.protocol());
        Optional<HubProtocol> resolvedOpt = HubProtocol.resolve(request.protocol());
        if (resolvedOpt.isEmpty() || !enabledProtocols.contains(resolvedOpt.get())) {
            return new AdmissionResult.Rejected(
                    WireErrorCode.UNSUPPORTED_PROTOCOL,
                    "Requested protocol is unknown or disabled",
                    "The protocol '" + safeName + "' is not supported.");
        }

        int version = request.version();
        if (version != 1 && version != 2) {
            return new AdmissionResult.Rejected(
                    WireErrorCode.UNSUPPORTED_VERSION,
                    "Requested protocol version is not supported",
                    "The server does not support version " + version + " of the '" + safeName + "' protocol.");
        }

        HubProtocol resolved = resolvedOpt.get();
        if (!supportedFormats.contains(resolved.transferFormat())) {
            String formatLabel = resolved.transferFormat() == Format.BINARY ? "Binary" : "Text";
            return new AdmissionResult.Rejected(
                    WireErrorCode.TRANSFER_FORMAT_MISMATCH,
                    "Transport does not support negotiated transfer format",
                    "Cannot use the '" + resolved.wireName()
                            + "' protocol on the current transport. The transport does not support '"
                            + formatLabel + "' transfer format.");
        }

        return new AdmissionResult.Accepted(resolved, version);
    }

    /**
     * Encodes a handshake response JSON record terminated by {@code 0x1E}.
     *
     * @param error absent for success ({@code 7B 7D 1E}), or present for an error response
     * @return framed handshake response or serialization/size failure
     * @throws NullPointerException if the optional container is null
     */
    public static WireEncodeResult encodeResponse(Optional<String> error) {
        Objects.requireNonNull(error, "error");
        if (error.isEmpty()) {
            return new WireEncodeResult.Encoded(SUCCESS_RESPONSE_PAYLOAD);
        }
        String message = error.get();
        if (message.length() > WireEncoder.MAX_OUTBOUND_FRAMED_BYTES) {
            return OVERSIZED_RESPONSE;
        }
        if (!Utf8Validator.hasOnlyUnicodeScalars(message)) {
            return new WireEncodeResult.Failure(
                    WireErrorCode.SERIALIZATION_FAILED, "Handshake error message contains unpaired surrogates");
        }
        ReplyBuffer out = new ReplyBuffer(message.length());
        try (JsonGenerator gen = STRICT_JSON_FACTORY.createGenerator(
                ObjectWriteContext.empty(), out, JsonEncoding.UTF8)) {
            gen.writeStartObject();
            gen.writeStringProperty("error", message);
            gen.writeEndObject();
        } catch (JacksonException e) {
            return new WireEncodeResult.Failure(
                    WireErrorCode.SERIALIZATION_FAILED, "Failed to encode handshake error JSON");
        }
        out.write(TextFrameParser.RECORD_SEPARATOR);
        if (out.overflow) {
            return OVERSIZED_RESPONSE;
        }
        return new WireEncodeResult.Encoded(FramedPayload.wrapOwned(out.toByteArray()));
    }

    /** Private single-use scratch space. Overflow invalidates the entire reply, including any buffered prefix. */
    private static final class ReplyBuffer extends ByteArrayOutputStream {
        private boolean overflow;

        /**
         * Reserves space for the 13-byte empty error envelope including RS and at most six bytes per UTF-16 unit.
         *
         * @param units error string length, already bounded by the outbound ceiling
         */
        private ReplyBuffer(int units) {
            super(Math.min(WireEncoder.MAX_OUTBOUND_FRAMED_BYTES, 13 + 6 * units));
        }

        /**
         * Stages one byte if space remains, otherwise rejects the reply.
         *
         * @param value byte to stage
         */
        @Override
        public void write(int value) {
            if (count == buf.length) {
                overflow = true;
            } else {
                super.write(value);
            }
        }

        /**
         * Stages a complete generator chunk only when it fits without growing the buffer.
         *
         * @param bytes generator-owned scratch bytes
         * @param offset first byte of the chunk
         * @param length number of bytes to copy
         */
        @Override
        public void write(byte[] bytes, int offset, int length) {
            if (length > buf.length - count) {
                overflow = true;
            } else {
                super.write(bytes, offset, length);
            }
        }
    }

    /**
     * Sanitizes a submitted protocol name for safe inclusion in a handshake error message, returning {@code "unknown"}
     * unless it matches {@code ^[A-Za-z0-9_.-]{1,64}$}.
     *
     * @param submitted raw submitted protocol name
     * @return sanitized protocol token
     */
    private static String sanitizeProtocolName(String submitted) {
        int len = submitted.length();
        if (len < 1 || len > 64) {
            return "unknown";
        }
        for (int i = 0; i < len; i++) {
            char c = submitted.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z')
                    || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9')
                    || c == '_'
                    || c == '.'
                    || c == '-';
            if (!ok) {
                return "unknown";
            }
        }
        return submitted;
    }

    /**
     * Traverses and validates an ignored JSON value within nesting, numeric token length, decimal scale, duplicate key,
     * and Unicode scalar budgets.
     *
     * @param parser active Jackson parser positioned at {@code token}
     * @param token current JSON value token
     * @param currentDepth nesting depth of the enclosing container (root object = 1)
     * @return {@code null} when valid, or the first violated {@link WireErrorCode}
     */
    private static WireErrorCode validateIgnoredValue(JsonParser parser, JsonToken token, int currentDepth) {
        return switch (token) {
            case START_OBJECT -> {
                int nextDepth = currentDepth + 1;
                if (nextDepth > MAX_DEPTH) {
                    yield WireErrorCode.DEPTH_EXCEEDED;
                }
                while (true) {
                    JsonToken fieldToken = parser.nextToken();
                    if (fieldToken == JsonToken.END_OBJECT) {
                        yield null;
                    }
                    if (fieldToken != JsonToken.PROPERTY_NAME) {
                        yield WireErrorCode.MALFORMED_HANDSHAKE;
                    }
                    String fieldName = parser.currentName();
                    if (fieldName == null || !Utf8Validator.hasOnlyUnicodeScalars(fieldName)) {
                        yield WireErrorCode.MALFORMED_HANDSHAKE;
                    }
                    JsonToken valToken = parser.nextToken();
                    if (valToken == null) {
                        yield WireErrorCode.MALFORMED_HANDSHAKE;
                    }
                    WireErrorCode err = validateIgnoredValue(parser, valToken, nextDepth);
                    if (err != null) {
                        yield err;
                    }
                }
            }
            case START_ARRAY -> {
                int nextDepth = currentDepth + 1;
                if (nextDepth > MAX_DEPTH) {
                    yield WireErrorCode.DEPTH_EXCEEDED;
                }
                while (true) {
                    JsonToken elemToken = parser.nextToken();
                    if (elemToken == JsonToken.END_ARRAY) {
                        yield null;
                    }
                    if (elemToken == null) {
                        yield WireErrorCode.MALFORMED_HANDSHAKE;
                    }
                    WireErrorCode err = validateIgnoredValue(parser, elemToken, nextDepth);
                    if (err != null) {
                        yield err;
                    }
                }
            }
            case VALUE_STRING -> {
                String text = parser.getString();
                yield Utf8Validator.hasOnlyUnicodeScalars(text) ? null : WireErrorCode.MALFORMED_HANDSHAKE;
            }
            case VALUE_NUMBER_INT -> {
                String text = parser.getString();
                yield text.length() <= MAX_NUMBER_CHARS ? null : WireErrorCode.VALUE_LIMIT_EXCEEDED;
            }
            case VALUE_NUMBER_FLOAT -> validateDecimalToken(parser.getString());
            case VALUE_TRUE, VALUE_FALSE, VALUE_NULL -> null;
            default -> WireErrorCode.MALFORMED_HANDSHAKE;
        };
    }

    /**
     * Validates a JSON floating-point token against the 1,000-character token limit and 10,000 absolute decimal scale
     * ceiling without instantiating an unbounded {@link java.math.BigDecimal}.
     *
     * @param numText raw JSON numeric token text
     * @return {@code null} if within bounds, or {@link WireErrorCode#VALUE_LIMIT_EXCEEDED}
     */
    private static WireErrorCode validateDecimalToken(String numText) {
        int len = numText.length();
        if (len > MAX_NUMBER_CHARS) {
            return WireErrorCode.VALUE_LIMIT_EXCEEDED;
        }
        int dotIdx = -1;
        int expIdx = -1;
        for (int i = 0; i < len; i++) {
            char c = numText.charAt(i);
            if (c == '.') {
                dotIdx = i;
            } else if (c == 'e' || c == 'E') {
                expIdx = i;
                break;
            }
        }
        int fracEnd = (expIdx >= 0) ? expIdx : len;
        int fracLen = (dotIdx >= 0) ? (fracEnd - dotIdx - 1) : 0;

        long exp = 0L;
        if (expIdx >= 0) {
            int pos = expIdx + 1;
            boolean negative = false;
            if (pos < len && (numText.charAt(pos) == '+' || numText.charAt(pos) == '-')) {
                negative = numText.charAt(pos) == '-';
                pos++;
            }
            long mag = 0L;
            long cap = MAX_DECIMAL_SCALE + MAX_NUMBER_CHARS + 1L;
            for (int i = pos; i < len; i++) {
                int digit = numText.charAt(i) - '0';
                if (digit < 0 || digit > 9) {
                    return WireErrorCode.MALFORMED_HANDSHAKE;
                }
                mag = mag * 10L + digit;
                if (mag > cap) {
                    return WireErrorCode.VALUE_LIMIT_EXCEEDED;
                }
            }
            exp = negative ? -mag : mag;
        }

        long scale = (long) fracLen - exp;
        if (Math.abs(scale) > MAX_DECIMAL_SCALE) {
            return WireErrorCode.VALUE_LIMIT_EXCEEDED;
        }
        return null;
    }

    /**
     * Maps a Jackson {@link StreamConstraintsException} to either {@link WireErrorCode#DEPTH_EXCEEDED} or
     * {@link WireErrorCode#VALUE_LIMIT_EXCEEDED}.
     *
     * @param exception Jackson stream constraints exception
     * @return matching wire error classification
     */
    private static WireErrorCode classifyConstraintException(StreamConstraintsException exception) {
        String msg = exception.getMessage();
        if (msg != null && msg.toLowerCase(java.util.Locale.ROOT).contains("depth")) {
            return WireErrorCode.DEPTH_EXCEEDED;
        }
        return WireErrorCode.VALUE_LIMIT_EXCEEDED;
    }
}
