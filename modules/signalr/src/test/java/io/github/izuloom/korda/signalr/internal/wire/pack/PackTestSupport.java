package io.github.izuloom.korda.signalr.internal.wire.pack;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.izuloom.korda.signalr.HubCodec;
import io.github.izuloom.korda.signalr.HubValue;
import io.github.izuloom.korda.signalr.internal.binding.BoundedUploadPublisher;
import io.github.izuloom.korda.signalr.internal.binding.FailureFactory;
import io.github.izuloom.korda.signalr.internal.binding.UploadStreamFactory;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireMessage;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireValue;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.json.JsonFactory;

/**
 * Shared read-only vector loaders, guarded buffer builders, hex/digest helpers, and reference fixtures for SR-PACK
 * tests.
 */
final class PackTestSupport {

    /** Leading guard byte written before active buffer slice bounds. */
    static final byte GUARD_BEFORE = 0x5A;

    /** Trailing guard byte written after active buffer slice bounds. */
    static final byte GUARD_AFTER = (byte) 0xA5;

    /** Reference MessagePack F12 Ping framed bytes ({@code 02 91 06}). */
    static final byte[] F12_FRAMED = fromHex("029106");

    /** Reference MessagePack F12 Ping unframed bytes ({@code 91 06}). */
    static final byte[] F12_UNFRAMED = fromHex("9106");

    private static final JsonFactory VECTOR_JSON_FACTORY = JsonFactory.builder().build();

    /**
     * Prevents instantiation of this test utility class.
     */
    private PackTestSupport() {}

    /**
     * Buffer storage layouts exercised to verify non-mutating, heap-independent decoding.
     */
    enum BufferKind {
        /** Heap-backed buffer positioned at zero. */
        HEAP,
        /** Off-heap direct buffer with no backing Java byte array. */
        DIRECT,
        /** Read-only buffer rejecting {@link ByteBuffer#array()}. */
        READ_ONLY,
        /** Nonzero-position slice bounded by guard bytes before position and after limit. */
        NONZERO_SLICE
    }

    /**
     * Guarded {@link ByteBuffer} wrapper checking that decoding never mutates position, limit, or surrounding bytes.
     */
    static final class GuardedBuffer {
        private final ByteBuffer backing;
        private final ByteBuffer view;
        private final int initialPosition;
        private final int initialLimit;
        private final int prefixGuardLen;
        private final int suffixGuardStart;

        /**
         * Creates a guarded buffer snapshot around the exposed view.
         *
         * @param backing underlying buffer containing guard bytes
         * @param view buffer view passed to the code under test
         * @param prefixGuardLen number of leading guard bytes
         * @param suffixGuardStart start index of trailing guard bytes
         */
        private GuardedBuffer(ByteBuffer backing, ByteBuffer view, int prefixGuardLen, int suffixGuardStart) {
            this.backing = backing;
            this.view = view;
            this.initialPosition = view.position();
            this.initialLimit = view.limit();
            this.prefixGuardLen = prefixGuardLen;
            this.suffixGuardStart = suffixGuardStart;
        }

        /**
         * Returns the active buffer view.
         *
         * @return buffer view to pass to codecs or decoders
         */
        ByteBuffer buffer() {
            return view;
        }

        /**
         * Verifies that surrounding guard bytes and buffer limit remained intact, and optionally checks position.
         *
         * @param expectUnchangedPosition {@code true} when testing {@code BodyCodec.read} which must not advance position
         */
        void assertIntact(boolean expectUnchangedPosition) {
            if (expectUnchangedPosition) {
                assertEquals(initialPosition, view.position(), "Codec must not mutate caller buffer position");
            }
            assertEquals(initialLimit, view.limit(), "Caller buffer limit must not change");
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
     * @param payload readable payload bytes
     * @param kind buffer layout kind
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

        ByteBuffer dup = backing.duplicate();
        dup.position(prefix).limit(prefix + payload.length);
        ByteBuffer view = switch (kind) {
            case HEAP, DIRECT -> dup.slice();
            case READ_ONLY -> dup.slice().asReadOnlyBuffer();
            case NONZERO_SLICE -> dup;
        };
        return new GuardedBuffer(backing, view, prefix, prefix + payload.length);
    }

    /**
     * Builds the canonical expected {@link WireMessage} for each reference case F01 through F16.
     *
     * @param caseId reference case identifier ({@code "F01"} .. {@code "F16"})
     * @return immutable expected wire message
     */
    static WireMessage expectedReferenceMessage(String caseId) {
        return switch (caseId) {
            case "F01" -> new WireMessage.Invocation(
                    Map.of(),
                    Optional.of("i"),
                    "Echo",
                    List.of(WireValue.of(new HubValue.Text("a"))),
                    List.of());
            case "F02" -> new WireMessage.Invocation(
                    Map.of(),
                    Optional.empty(),
                    "Echo",
                    List.of(WireValue.of(new HubValue.Text("a"))),
                    List.of());
            case "F03" -> new WireMessage.Invocation(
                    Map.of("h", "v"),
                    Optional.of("i"),
                    "Echo",
                    List.of(WireValue.of(new HubValue.Text("a"))),
                    List.of("u"));
            case "F04" -> new WireMessage.StreamItem(
                    Map.of(), "i", WireValue.of(new HubValue.Text("a")));
            case "F05" -> new WireMessage.StreamItem(
                    Map.of(), "i", WireValue.of(HubValue.Null.INSTANCE));
            case "F06" -> new WireMessage.Completion(
                    Map.of(), "i", new WireMessage.Completion.Outcome.Error("E"));
            case "F07" -> new WireMessage.Completion(
                    Map.of(), "i", WireMessage.Completion.Outcome.VoidResult.INSTANCE);
            case "F08" -> new WireMessage.Completion(
                    Map.of(), "i", new WireMessage.Completion.Outcome.Result(WireValue.of(new HubValue.Text("a"))));
            case "F09" -> new WireMessage.Completion(
                    Map.of(), "i", new WireMessage.Completion.Outcome.Result(WireValue.of(HubValue.Null.INSTANCE)));
            case "F10" -> new WireMessage.StreamInvocation(
                    Map.of(),
                    "i",
                    "Echo",
                    List.of(WireValue.of(new HubValue.Text("a"))),
                    List.of());
            case "F11" -> new WireMessage.CancelInvocation(Map.of(), "i");
            case "F12" -> WireMessage.Ping.INSTANCE;
            case "F13" -> new WireMessage.Close(Optional.empty(), false);
            case "F14" -> new WireMessage.Close(Optional.of("E"), true);
            case "F15" -> new WireMessage.Ack(1L);
            case "F16" -> new WireMessage.Sequence(1L);
            default -> throw new IllegalArgumentException("Unknown reference case ID: " + caseId);
        };
    }

    /**
     * Locates the frozen {@code tests/signalr/vectors} directory by walking upward from the test working directory.
     *
     * @return absolute path to {@code tests/signalr/vectors}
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
     * Loads all rows matching {@code family} from {@code tests/signalr/vectors/upstream-roster.jsonl}.
     *
     * @param family roster family name
     * @return ordered list of parsed JSONL objects
     * @throws IOException if the roster cannot be read
     */
    static List<Map<String, Object>> loadRosterFamily(String family) throws IOException {
        Path roster = vectorsDir().resolve("upstream-roster.jsonl");
        List<Map<String, Object>> rows = new ArrayList<>();
        for (String line : Files.readAllLines(roster, StandardCharsets.UTF_8)) {
            if (line.isBlank()) {
                continue;
            }
            Map<String, Object> row = asMap(parseVectorJson(line));
            if (family.equals(row.get("family"))) {
                rows.add(row);
            }
        }
        return rows;
    }

    /**
     * Loads and parses {@code tests/signalr/vectors/wire-f-cases.json}.
     *
     * @return parsed root JSON object
     * @throws IOException if the file cannot be read
     */
    static Map<String, Object> loadWireFCases() throws IOException {
        Path file = vectorsDir().resolve("wire-f-cases.json");
        return asMap(parseVectorJson(Files.readString(file, StandardCharsets.UTF_8)));
    }

    /**
     * Encodes an unframed MessagePack body with a minimal base-128 binary length prefix.
     *
     * @param unframed unframed MessagePack body bytes
     * @return framed binary record
     */
    static byte[] frameBinary(byte[] unframed) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(unframed.length + 5);
        int len = unframed.length;
        do {
            int part = len & 0x7F;
            len >>>= 7;
            if (len != 0) {
                part |= 0x80;
            }
            out.write(part);
        } while (len != 0);
        out.writeBytes(unframed);
        return out.toByteArray();
    }

    /**
     * Concatenates multiple byte arrays in order.
     *
     * @param parts arrays to concatenate
     * @return combined byte array
     */
    static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            out.writeBytes(part);
        }
        return out.toByteArray();
    }

    /**
     * Decodes a hexadecimal string into raw bytes.
     *
     * @param hex even-length hexadecimal string
     * @return decoded byte array
     */
    static byte[] fromHex(String hex) {
        if ((hex.length() & 1) != 0) {
            throw new IllegalArgumentException("Odd-length hex string");
        }
        byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < out.length; i++) {
            int hi = Character.digit(hex.charAt(i * 2), 16);
            int lo = Character.digit(hex.charAt(i * 2 + 1), 16);
            if (hi < 0 || lo < 0) {
                throw new IllegalArgumentException("Invalid hex digit at index " + (i * 2));
            }
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }

    /**
     * Encodes raw bytes as lowercase hexadecimal.
     *
     * @param bytes raw byte array
     * @return lowercase hexadecimal representation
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
     * Computes the lowercase hexadecimal SHA-256 digest of {@code bytes}.
     *
     * @param bytes input bytes
     * @return lowercase SHA-256 hex digest
     */
    static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return toHex(md.digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /**
     * Parses trusted frozen JSON vector documents into Java maps, lists, strings, numbers, and booleans.
     *
     * @param json JSON source text
     * @return parsed Java object graph
     * @throws IOException if parsing fails
     */
    static Object parseVectorJson(String json) throws IOException {
        try (JsonParser parser = VECTOR_JSON_FACTORY.createParser(ObjectReadContext.empty(), json)) {
            JsonToken token = parser.nextToken();
            return readJsonValue(parser, token);
        }
    }

    /**
     * Recursively materializes a JSON value tree from an active Jackson parser.
     *
     * @param parser active parser
     * @param token current token
     * @return materialized Java object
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
     * Casts a parsed JSON object to a string-keyed map.
     *
     * @param obj parsed JSON object
     * @return typed map view
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> asMap(Object obj) {
        return (Map<String, Object>) obj;
    }

    /**
     * Casts a parsed JSON array to a list.
     *
     * @param obj parsed JSON array
     * @return typed list view
     */
    @SuppressWarnings("unchecked")
    static List<Object> asList(Object obj) {
        return (List<Object>) obj;
    }

    /**
     * Builds the unframed {@code SkipResult_WithDeeplyNestedStructure} completion payload with {@code nestingDepth}
     * single-element arrays ending in {@code nil}.
     *
     * @param nestingDepth number of nested 1-element arrays inside the completion result
     * @return unframed MessagePack body bytes
     */
    static byte[] buildDeeplyNestedCompletionUnframed(int nestingDepth) {
        byte[] prefix = fromHex("950380a378797a03");
        byte[] body = new byte[prefix.length + nestingDepth + 1];
        System.arraycopy(prefix, 0, body, 0, prefix.length);
        for (int i = 0; i < nestingDepth; i++) {
            body[prefix.length + i] = (byte) 0x91;
        }
        body[body.length - 1] = (byte) 0xC0;
        return body;
    }

    /**
     * Creates a test {@link UploadStreamFactory} that records every bound stream identifier into {@code createdIds}.
     *
     * @param createdIds optional list recording bound stream IDs in order, or {@code null} to ignore
     * @return upload stream factory creating provisional bounded publishers
     */
    static UploadStreamFactory recordingUploadFactory(List<String> createdIds) {
        FailureFactory failures = (code, summary) -> {
            throw new AssertionError("Unexpected upload codec failure: " + code + " (" + summary + ")");
        };
        return new UploadStreamFactory() {
            /**
             * Creates a provisional bounded upload publisher and records its stream identifier when requested.
             *
             * @param <T> decoded item type
             * @param streamId non-empty upload stream identifier
             * @param itemCodec item codec
             * @return newly created provisional bounded upload publisher
             */
            @Override
            public <T> BoundedUploadPublisher<T> create(String streamId, HubCodec<T> itemCodec) {
                if (createdIds != null) {
                    createdIds.add(streamId);
                }
                return new BoundedUploadPublisher<>(streamId, itemCodec, 10, failures, true, null);
            }
        };
    }
}
