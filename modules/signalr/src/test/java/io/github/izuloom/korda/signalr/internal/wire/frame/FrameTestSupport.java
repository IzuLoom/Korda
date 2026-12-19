package io.github.izuloom.korda.signalr.internal.wire.frame;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.signalr.HubValue;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.LongSupplier;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.json.JsonFactory;

/**
 * Shared read-only fixtures, guarded buffer factories, clock controls, and recording codec doubles for SR-FRAME tests.
 */
final class FrameTestSupport {

    /** Sentinel byte placed outside active slice bounds to detect out-of-range buffer reads. */
    static final byte GUARD_BEFORE = 0x5A;

    /** Sentinel byte placed after active slice limits to detect out-of-range buffer reads. */
    static final byte GUARD_AFTER = (byte) 0xA5;

    /** Reference JSON F01 Invocation unframed bytes. */
    static final byte[] F01_JSON_UNFRAMED =
            utf8("{\"type\":1,\"invocationId\":\"i\",\"target\":\"Echo\",\"arguments\":[\"a\"]}");

    /** Reference JSON F01 Invocation framed bytes including trailing 0x1E. */
    static final byte[] F01_JSON_FRAMED = appendRs(F01_JSON_UNFRAMED);

    /** Reference MessagePack F01 Invocation unframed bytes. */
    static final byte[] F01_MSGPACK_UNFRAMED = fromHex("960180a169a44563686f91a16190");

    /** Reference MessagePack F01 Invocation framed bytes. */
    static final byte[] F01_MSGPACK_FRAMED = fromHex("0e960180a169a44563686f91a16190");

    /** Reference JSON F12 Ping unframed bytes. */
    static final byte[] F12_JSON_UNFRAMED = utf8("{\"type\":6}");

    /** Reference JSON F12 Ping framed bytes. */
    static final byte[] F12_JSON_FRAMED = appendRs(F12_JSON_UNFRAMED);

    /** Reference MessagePack F12 Ping unframed bytes. */
    static final byte[] F12_MSGPACK_UNFRAMED = fromHex("9106");

    /** Reference MessagePack F12 Ping framed bytes. */
    static final byte[] F12_MSGPACK_FRAMED = fromHex("029106");

    /** Expected WireMessage for reference F01 Invocation. */
    static final WireMessage.Invocation F01_MESSAGE = new WireMessage.Invocation(
            Map.of(),
            Optional.of("i"),
            "Echo",
            List.of(WireValue.of(new HubValue.Text("a"))),
            List.of());

    private static final JsonFactory VECTOR_JSON_FACTORY = JsonFactory.builder().build();

    /**
     * Prevents instantiation of this test helper class.
     */
    private FrameTestSupport() {}

    /**
     * Buffer layout variations exercised across framing and handshake tests.
     */
    enum BufferKind {
        /** Heap-backed writable buffer starting at position 0. */
        HEAP,
        /** Direct off-heap buffer with no backing Java array. */
        DIRECT,
        /** Read-only heap buffer that throws on {@link ByteBuffer#array()}. */
        READ_ONLY,
        /** Nonzero-position guarded slice with sentinel bytes before position and after limit. */
        NONZERO_SLICE
    }

    /**
     * Mutable monotonic nanosecond clock for deterministic deadline boundary tests.
     */
    static final class ManualClock implements LongSupplier {
        private long nowNanos;

        /**
         * Initializes the manual clock at a chosen starting nanosecond instant.
         *
         * @param initialNanos initial monotonic clock reading
         */
        ManualClock(long initialNanos) {
            this.nowNanos = initialNanos;
        }

        /**
         * Returns the current monotonic timestamp in nanoseconds.
         *
         * @return current nanosecond instant
         */
        @Override
        public long getAsLong() {
            return nowNanos;
        }

        /**
         * Advances the clock by the given number of milliseconds.
         *
         * @param millis milliseconds to add
         */
        void advanceMillis(long millis) {
            nowNanos += millis * 1_000_000L;
        }

        /**
         * Advances the clock by the given number of nanoseconds.
         *
         * @param nanos nanoseconds to add
         */
        void advanceNanos(long nanos) {
            nowNanos += nanos;
        }
    }

    /**
     * Guarded buffer wrapper verifying that decoder calls never mutate limit or bytes outside the active slice.
     */
    static final class GuardedBuffer {
        private final ByteBuffer backing;
        private final ByteBuffer view;
        private final int initialLimit;
        private final int prefixGuardLen;
        private final int suffixGuardStart;

        /**
         * Creates a guarded buffer tracking invariants on the backing storage and visible slice.
         *
         * @param backing underlying buffer containing guard bytes
         * @param view buffer passed to the code under test
         * @param prefixGuardLen number of leading guard bytes in {@code backing}
         * @param suffixGuardStart starting index of trailing guard bytes in {@code backing}
         */
        private GuardedBuffer(ByteBuffer backing, ByteBuffer view, int prefixGuardLen, int suffixGuardStart) {
            this.backing = backing;
            this.view = view;
            this.initialLimit = view.limit();
            this.prefixGuardLen = prefixGuardLen;
            this.suffixGuardStart = suffixGuardStart;
        }

        /**
         * Returns the buffer view to pass to parser or decoder methods.
         *
         * @return active buffer view
         */
        ByteBuffer buffer() {
            return view;
        }

        /**
         * Asserts that {@code limit()} and all out-of-range guard bytes remained unchanged.
         */
        void assertGuardsIntact() {
            assertEquals(initialLimit, view.limit(), "Parser must not mutate caller buffer limit");
            for (int i = 0; i < prefixGuardLen; i++) {
                assertEquals(GUARD_BEFORE, backing.get(i), "Leading guard byte corrupted at " + i);
            }
            for (int i = suffixGuardStart; i < backing.capacity(); i++) {
                assertEquals(GUARD_AFTER, backing.get(i), "Trailing guard byte corrupted at " + i);
            }
        }
    }

    /**
     * Allocates a guarded {@link ByteBuffer} of the requested kind containing {@code payload}.
     *
     * @param payload readable bytes to expose
     * @param kind buffer layout variant
     * @return guarded buffer wrapper
     */
    static GuardedBuffer guarded(byte[] payload, BufferKind kind) {
        int prefix = 4;
        int suffix = 4;
        int total = prefix + payload.length + suffix;
        ByteBuffer backing = (kind == BufferKind.DIRECT)
                ? ByteBuffer.allocateDirect(total)
                : ByteBuffer.allocate(total);
        for (int i = 0; i < prefix; i++) {
            backing.put(i, GUARD_BEFORE);
        }
        for (int i = 0; i < payload.length; i++) {
            backing.put(prefix + i, payload[i]);
        }
        for (int i = prefix + payload.length; i < total; i++) {
            backing.put(i, GUARD_AFTER);
        }

        ByteBuffer view;
        switch (kind) {
            case HEAP -> {
                ByteBuffer dup = backing.duplicate();
                dup.position(prefix).limit(prefix + payload.length);
                view = dup.slice();
            }
            case DIRECT -> {
                ByteBuffer dup = backing.duplicate();
                dup.position(prefix).limit(prefix + payload.length);
                view = dup.slice();
            }
            case READ_ONLY -> {
                ByteBuffer dup = backing.duplicate();
                dup.position(prefix).limit(prefix + payload.length);
                view = dup.slice().asReadOnlyBuffer();
            }
            case NONZERO_SLICE -> {
                ByteBuffer dup = backing.duplicate();
                dup.position(prefix).limit(prefix + payload.length);
                view = dup;
            }
            default -> throw new AssertionError("Unhandled kind: " + kind);
        }
        return new GuardedBuffer(backing, view, prefix, prefix + payload.length);
    }

    /**
     * Recording {@link BodyCodec} test double verifying read-only bounded buffer contracts and recording every read body.
     */
    static final class RecordingBodyCodec implements BodyCodec {
        private final HubProtocol protocol;
        private final Function<byte[], BodyReadResult> reader;
        private final BiFunction<WireMessage, Integer, BodyWriteResult> writer;
        private final List<byte[]> receivedBodies = new ArrayList<>();

        /**
         * Creates a recording body codec with custom read and write functions.
         *
         * @param protocol Hub protocol reported by this codec
         * @param reader function decoding unframed body bytes into a {@link BodyReadResult}
         * @param writer function encoding a {@link WireMessage} within the given body byte cap
         */
        RecordingBodyCodec(
                HubProtocol protocol,
                Function<byte[], BodyReadResult> reader,
                BiFunction<WireMessage, Integer, BodyWriteResult> writer) {
            this.protocol = protocol;
            this.reader = reader;
            this.writer = writer;
        }

        /**
         * Creates a recording codec recognizing F01, F12, and type 99 frames for the given protocol.
         *
         * @param protocol Hub protocol to emulate
         * @return recording codec double
         */
        static RecordingBodyCodec forReferenceFrames(HubProtocol protocol) {
            byte[] f01 = (protocol == HubProtocol.JSON) ? F01_JSON_UNFRAMED : F01_MSGPACK_UNFRAMED;
            byte[] f12 = (protocol == HubProtocol.JSON) ? F12_JSON_UNFRAMED : F12_MSGPACK_UNFRAMED;
            byte[] type99 = (protocol == HubProtocol.JSON) ? utf8("{\"type\":99}") : fromHex("9163");
            return new RecordingBodyCodec(
                    protocol,
                    body -> {
                        if (Arrays.equals(body, f01)) {
                            return new BodyReadResult.Decoded(F01_MESSAGE);
                        }
                        if (Arrays.equals(body, f12)) {
                            return new BodyReadResult.Decoded(WireMessage.Ping.INSTANCE);
                        }
                        if (Arrays.equals(body, type99)) {
                            return new BodyReadResult.Skipped(99);
                        }
                        return new BodyReadResult.Decoded(WireMessage.Ping.INSTANCE);
                    },
                    (msg, maxBodyBytes) -> {
                        byte[] encoded = (msg instanceof WireMessage.Ping) ? f12 : f01;
                        if (encoded.length > maxBodyBytes) {
                            return new BodyWriteResult.Failure(WireErrorCode.FRAME_TOO_LARGE, "Body exceeds cap");
                        }
                        return new BodyWriteResult.Encoded(encoded);
                    });
        }

        /**
         * Returns the protocol implemented by this recording double.
         *
         * @return configured Hub protocol
         */
        @Override
        public HubProtocol protocol() {
            return protocol;
        }

        /**
         * Verifies buffer invariants, copies and records the body bytes, and delegates to the configured reader.
         *
         * @param unframedBody read-only buffer positioned at 0 containing one unframed body
         * @return configured body read result
         */
        @Override
        public BodyReadResult read(ByteBuffer unframedBody) {
            assertTrue(unframedBody.isReadOnly(), "BodyCodec.read must receive a read-only ByteBuffer");
            assertEquals(0, unframedBody.position(), "BodyCodec.read buffer must start at position 0");
            byte[] copy = new byte[unframedBody.remaining()];
            unframedBody.get(copy);
            receivedBodies.add(copy);
            return reader.apply(copy);
        }

        /**
         * Delegates outbound message encoding to the configured writer function.
         *
         * @param message message to encode
         * @param maxBodyBytes body byte ceiling supplied by {@link WireEncoder}
         * @return configured body write result
         */
        @Override
        public BodyWriteResult write(WireMessage message, int maxBodyBytes) {
            return writer.apply(message, maxBodyBytes);
        }

        /**
         * Returns the recorded list of unframed bodies passed to {@link #read(ByteBuffer)}.
         *
         * @return list of received unframed body byte arrays
         */
        List<byte[]> receivedBodies() {
            return receivedBodies;
        }
    }

    /**
     * Locates the frozen {@code tests/signalr/vectors} directory by walking up from the test working directory.
     *
     * @return path to the frozen vector directory
     */
    static Path vectorsDir() {
        Path cur = Path.of("").toAbsolutePath();
        while (cur != null) {
            Path candidate = cur.resolve("tests/signalr/vectors");
            if (Files.isRegularFile(candidate.resolve("wire-f-cases.json"))) {
                return candidate;
            }
            cur = cur.getParent();
        }
        throw new IllegalStateException("Unable to locate tests/signalr/vectors from " + Path.of("").toAbsolutePath());
    }

    /**
     * Encodes a string as UTF-8 bytes.
     *
     * @param text string to encode
     * @return UTF-8 bytes
     */
    static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Appends the ASCII record separator byte {@code 0x1E} to an unframed text payload.
     *
     * @param unframed unframed UTF-8 payload bytes
     * @return framed text record ending with {@code 0x1E}
     */
    static byte[] appendRs(byte[] unframed) {
        byte[] out = Arrays.copyOf(unframed, unframed.length + 1);
        out[unframed.length] = TextFrameParser.RECORD_SEPARATOR;
        return out;
    }

    /**
     * Concatenates multiple byte arrays into a single newly allocated byte array.
     *
     * @param parts byte arrays to concatenate in order
     * @return combined byte array
     */
    static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            baos.writeBytes(part);
        }
        return baos.toByteArray();
    }

    /**
     * Decodes an even-length hexadecimal string into raw bytes.
     *
     * @param hex hexadecimal string (may be empty)
     * @return decoded bytes
     */
    static byte[] fromHex(String hex) {
        if ((hex.length() & 1) != 0) {
            throw new IllegalArgumentException("Odd-length hex string: " + hex);
        }
        byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < out.length; i++) {
            int hi = Character.digit(hex.charAt(i * 2), 16);
            int lo = Character.digit(hex.charAt(i * 2 + 1), 16);
            if (hi < 0 || lo < 0) {
                throw new IllegalArgumentException("Invalid hex at index " + (i * 2) + ": " + hex);
            }
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }

    /**
     * Formats bytes as lowercase hexadecimal.
     *
     * @param bytes raw bytes
     * @return lowercase hex string
     */
    static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >>> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    /**
     * Parses a trusted local vector JSON document into plain Java maps, lists, strings, numbers, and booleans.
     *
     * @param json JSON source text from a frozen test vector file
     * @return parsed JSON object or value
     * @throws IOException if parsing fails
     */
    static Object parseVectorJson(String json) throws IOException {
        try (JsonParser parser = VECTOR_JSON_FACTORY.createParser(ObjectReadContext.empty(), json)) {
            JsonToken token = parser.nextToken();
            return readJsonValue(parser, token);
        }
    }

    /**
     * Recursively materializes a JSON token tree for frozen test vector loading.
     *
     * @param parser active Jackson parser
     * @param token current JSON token
     * @return materialized Java representation
     */
    private static Object readJsonValue(JsonParser parser, JsonToken token) {
        if (token == null) {
            return null;
        }
        return switch (token) {
            case START_OBJECT -> {
                Map<String, Object> map = new LinkedHashMap<>();
                while (parser.nextToken() != JsonToken.END_OBJECT) {
                    String name = parser.currentName();
                    JsonToken valToken = parser.nextToken();
                    map.put(name, readJsonValue(parser, valToken));
                }
                yield map;
            }
            case START_ARRAY -> {
                List<Object> list = new ArrayList<>();
                while (parser.nextToken() != JsonToken.END_ARRAY) {
                    list.add(readJsonValue(parser, parser.currentToken()));
                }
                yield list;
            }
            case VALUE_STRING -> parser.getString();
            case VALUE_NUMBER_INT -> parser.getLongValue();
            case VALUE_NUMBER_FLOAT -> parser.getDoubleValue();
            case VALUE_TRUE -> Boolean.TRUE;
            case VALUE_FALSE -> Boolean.FALSE;
            case VALUE_NULL -> null;
            default -> throw new IllegalStateException("Unexpected JSON token: " + token);
        };
    }

    /**
     * Casts a parsed vector JSON value to a string-keyed map.
     *
     * @param obj parsed JSON object
     * @return typed map view
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> asMap(Object obj) {
        return (Map<String, Object>) obj;
    }

    /**
     * Casts a parsed vector JSON value to a list.
     *
     * @param obj parsed JSON array
     * @return typed list view
     */
    @SuppressWarnings("unchecked")
    static List<Object> asList(Object obj) {
        return (List<Object>) obj;
    }
}
