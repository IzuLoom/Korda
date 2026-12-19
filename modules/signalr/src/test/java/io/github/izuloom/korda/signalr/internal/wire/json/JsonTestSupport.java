package io.github.izuloom.korda.signalr.internal.wire.json;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.izuloom.korda.signalr.HubValue;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireMessage;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireValue;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.json.JsonFactory;

/**
 * Shared read-only vector loaders, reference F01..F16 message builders, guarded buffers, and hex/hash utilities
 * for SR-JSON tests.
 */
final class JsonTestSupport {

    /** ASCII Record Separator byte delimiting SignalR JSON frames. */
    static final byte RECORD_SEPARATOR = 0x1E;

    /** Guard byte placed before the visible buffer slice. */
    static final byte GUARD_BEFORE = 0x5A;

    /** Guard byte placed after the visible buffer slice. */
    static final byte GUARD_AFTER = (byte) 0xA5;

    /** Reference JSON F12 Ping unframed bytes. */
    static final byte[] F12_JSON_UNFRAMED = utf8("{\"type\":6}");

    /** Reference JSON F12 Ping framed bytes including trailing {@code 0x1E}. */
    static final byte[] F12_JSON_FRAMED = appendRs(F12_JSON_UNFRAMED);

    private static final JsonFactory VECTOR_JSON_FACTORY = JsonFactory.builder().build();

    /**
     * Prevents instantiation of this static test utility class.
     */
    private JsonTestSupport() {}

    /**
     * Buffer layout variants exercised against {@link JsonBodyCodec#read(ByteBuffer)} and {@code WireDecoder}.
     */
    enum BufferKind {
        /** Heap-backed buffer at position 0. */
        HEAP,
        /** Direct off-heap buffer with no backing array. */
        DIRECT,
        /** Read-only heap buffer that rejects {@link ByteBuffer#array()}. */
        READ_ONLY,
        /** Nonzero-position slice with leading and trailing guard bytes. */
        NONZERO_SLICE
    }

    /**
     * Guarded {@link ByteBuffer} wrapper verifying non-mutation of caller bounds and surrounding memory.
     */
    static final class GuardedBuffer {
        private final ByteBuffer backing;
        private final ByteBuffer view;
        private final int initialPosition;
        private final int initialLimit;
        private final int prefixGuardLen;
        private final int suffixGuardStart;

        /**
         * Creates a guarded buffer snapshot around {@code view}.
         *
         * @param backing underlying buffer holding guard bytes and payload
         * @param view buffer view passed to the code under test
         * @param prefixGuardLen count of leading guard bytes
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
         * Returns the buffer view to pass to the codec or decoder.
         *
         * @return readable buffer view
         */
        ByteBuffer buffer() {
            return view;
        }

        /**
         * Asserts that {@code position()}, {@code limit()}, and all surrounding guard bytes are untouched.
         */
        void assertUnchanged() {
            assertEquals(initialPosition, view.position(), "Codec must not mutate caller buffer position");
            assertGuardsIntact();
        }

        /**
         * Asserts that {@code limit()} and all surrounding guard bytes are untouched.
         */
        void assertGuardsIntact() {
            assertEquals(initialLimit, view.limit(), "Must not mutate caller buffer limit");
            for (int i = 0; i < prefixGuardLen; i++) {
                assertEquals(GUARD_BEFORE, backing.get(i), "Leading guard corrupted at " + i);
            }
            for (int i = suffixGuardStart; i < backing.capacity(); i++) {
                assertEquals(GUARD_AFTER, backing.get(i), "Trailing guard corrupted at " + i);
            }
        }
    }

    /**
     * Allocates a guarded {@link ByteBuffer} of the requested {@link BufferKind} holding {@code payload}.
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
     * Builds the canonical {@link WireMessage} corresponding to SR-WIRE reference case {@code F01} through {@code F16}.
     *
     * @param caseId reference case identifier ({@code "F01"} through {@code "F16"})
     * @return canonical immutable wire message
     */
    static WireMessage buildReferenceMessage(String caseId) {
        return switch (caseId) {
            case "F01" -> new WireMessage.Invocation(
                    Map.of(), Optional.of("i"), "Echo", List.of(WireValue.of(new HubValue.Text("a"))), List.of());
            case "F02" -> new WireMessage.Invocation(
                    Map.of(), Optional.empty(), "Echo", List.of(WireValue.of(new HubValue.Text("a"))), List.of());
            case "F03" -> new WireMessage.Invocation(
                    Map.of("h", "v"),
                    Optional.of("i"),
                    "Echo",
                    List.of(WireValue.of(new HubValue.Text("a"))),
                    List.of("u"));
            case "F04" -> new WireMessage.StreamItem(Map.of(), "i", WireValue.of(new HubValue.Text("a")));
            case "F05" -> new WireMessage.StreamItem(Map.of(), "i", WireValue.of(HubValue.Null.INSTANCE));
            case "F06" -> new WireMessage.Completion(Map.of(), "i", new WireMessage.Completion.Outcome.Error("E"));
            case "F07" -> new WireMessage.Completion(Map.of(), "i", WireMessage.Completion.Outcome.VoidResult.INSTANCE);
            case "F08" -> new WireMessage.Completion(
                    Map.of(), "i", new WireMessage.Completion.Outcome.Result(WireValue.of(new HubValue.Text("a"))));
            case "F09" -> new WireMessage.Completion(
                    Map.of(), "i", new WireMessage.Completion.Outcome.Result(WireValue.of(HubValue.Null.INSTANCE)));
            case "F10" -> new WireMessage.StreamInvocation(
                    Map.of(), "i", "Echo", List.of(WireValue.of(new HubValue.Text("a"))), List.of());
            case "F11" -> new WireMessage.CancelInvocation(Map.of(), "i");
            case "F12" -> WireMessage.Ping.INSTANCE;
            case "F13" -> new WireMessage.Close(Optional.empty(), false);
            case "F14" -> new WireMessage.Close(Optional.of("E"), true);
            case "F15" -> new WireMessage.Ack(1L);
            case "F16" -> new WireMessage.Sequence(1L);
            default -> throw new IllegalArgumentException("Unknown reference caseId: " + caseId);
        };
    }

    /**
     * Locates the frozen {@code tests/signalr/vectors} directory by walking up from the current working directory.
     *
     * @return path to {@code tests/signalr/vectors}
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
     * @param family roster family name such as {@code "json_protocol"}
     * @return ordered list of parsed JSONL row maps
     * @throws IOException if the roster file cannot be read
     */
    static List<Map<String, Object>> loadFamilyRows(String family) throws IOException {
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
     * @return parsed root JSON object map
     * @throws IOException if the file cannot be read
     */
    static Map<String, Object> loadWireFCases() throws IOException {
        Path file = vectorsDir().resolve("wire-f-cases.json");
        return asMap(parseVectorJson(Files.readString(file, StandardCharsets.UTF_8)));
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
     * Appends the ASCII record separator byte {@code 0x1E} to an unframed JSON body.
     *
     * @param unframed unframed JSON bytes
     * @return framed bytes ending in {@code 0x1E}
     */
    static byte[] appendRs(byte[] unframed) {
        byte[] out = Arrays.copyOf(unframed, unframed.length + 1);
        out[unframed.length] = RECORD_SEPARATOR;
        return out;
    }

    /**
     * Concatenates multiple byte arrays in order.
     *
     * @param parts byte array segments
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
     * Decodes an even-length hexadecimal string into bytes.
     *
     * @param hex hexadecimal string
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
     * Formats bytes as lowercase hexadecimal text.
     *
     * @param bytes raw bytes
     * @return lowercase hex representation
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
     * @return 64-character lowercase SHA-256 hex string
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
     * Parses a trusted frozen vector JSON document into plain Java collections and primitives.
     *
     * @param json JSON document text
     * @return parsed Java object graph
     */
    static Object parseVectorJson(String json) {
        try (JsonParser parser = VECTOR_JSON_FACTORY.createParser(ObjectReadContext.empty(), json)) {
            return readJsonValue(parser, parser.nextToken());
        }
    }

    /**
     * Materializes a single JSON value from a trusted local vector file.
     *
     * @param parser active Jackson parser
     * @param token current token
     * @return materialized Java value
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
            case VALUE_NUMBER_INT -> new BigInteger(parser.getString());
            case VALUE_NUMBER_FLOAT -> new BigDecimal(parser.getString());
            case VALUE_TRUE -> Boolean.TRUE;
            case VALUE_FALSE -> Boolean.FALSE;
            case VALUE_NULL -> null;
            default -> throw new IllegalStateException("Unexpected token: " + token);
        };
    }

    /**
     * Casts a parsed vector object to a string-keyed map.
     *
     * @param obj parsed JSON object
     * @return typed map view
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> asMap(Object obj) {
        return (Map<String, Object>) obj;
    }

    /**
     * Casts a parsed vector object to a list.
     *
     * @param obj parsed JSON array
     * @return typed list view
     */
    @SuppressWarnings("unchecked")
    static List<Object> asList(Object obj) {
        return (List<Object>) obj;
    }

    /**
     * Builds a nested {@link HubValue.Sequence} with {@code levels} nested arrays wrapping {@code leaf}.
     *
     * @param levels number of array wrappers to apply
     * @param leaf innermost value
     * @return nested hub value
     */
    static HubValue nestedArrays(int levels, HubValue leaf) {
        HubValue current = leaf;
        for (int i = 0; i < levels; i++) {
            current = new HubValue.Sequence(List.of(current));
        }
        return current;
    }

    /**
     * Builds a JSON string containing {@code levels} nested arrays wrapping {@code leafJson}.
     *
     * @param levels number of {@code [...]} wrappers
     * @param leafJson raw JSON leaf expression
     * @return nested JSON fragment
     */
    static String nestedArraysJson(int levels, String leafJson) {
        return "[".repeat(levels) + leafJson + "]".repeat(levels);
    }
}
