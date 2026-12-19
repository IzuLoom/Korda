package lab.raw;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * SignalR wire frame model, protocol builders, and incremental stream reassembler for both
 * JSON (0x1E record-separated) and MessagePack (varint length-prefixed) encodings.
 */
public final class SignalRFrame {
    /** ASCII Record Separator byte delimiting SignalR JSON frames and handshakes. */
    public static final byte RECORD_SEPARATOR = 0x1E;
    /** Synthetic message type code assigned to handshake request and response frames. */
    public static final int TYPE_HANDSHAKE = 0;
    /** SignalR Invocation message type (1). */
    public static final int TYPE_INVOCATION = 1;
    /** SignalR StreamItem message type (2). */
    public static final int TYPE_STREAM_ITEM = 2;
    /** SignalR Completion message type (3). */
    public static final int TYPE_COMPLETION = 3;
    /** SignalR StreamInvocation message type (4). */
    public static final int TYPE_STREAM_INVOCATION = 4;
    /** SignalR CancelInvocation message type (5). */
    public static final int TYPE_CANCEL_INVOCATION = 5;
    /** SignalR Ping message type (6). */
    public static final int TYPE_PING = 6;
    /** SignalR Close message type (7). */
    public static final int TYPE_CLOSE = 7;
    /** SignalR Ack message type (8). */
    public static final int TYPE_ACK = 8;
    /** SignalR Sequence message type (9). */
    public static final int TYPE_SEQUENCE = 9;

    /** Wire encoding label ({@code json} or {@code messagepack}). */
    private final String encoding;
    /** Whether this frame is a Hub handshake request or response. */
    private final boolean handshake;
    /** SignalR message type (0 for handshake, 1..9 for standard frames, or future integer types). */
    private final int messageType;
    /** Handshake protocol name when present on a handshake request. */
    private final String handshakeProtocol;
    /** Handshake protocol version when present on a handshake request. */
    private final Integer handshakeVersion;
    /** Invocation or stream identifier when present. */
    private final String invocationId;
    /** Target method name when present (types 1 and 4). */
    private final String target;
    /** Sequence identifier when present (types 8 and 9). */
    private final Long sequenceId;
    /** Completion discriminant ({@code error}, {@code void}, {@code result}) or null. */
    private final String resultKind;
    /** Error string on handshake error, Completion error, or Close error. */
    private final String error;
    /** Decoded payload body (Map for JSON, List for MessagePack, or null if unparsed raw). */
    private final Object parsedBody;
    /** Exact immutable framed wire bytes including delimiter or varint prefix. */
    private final byte[] rawBytes;

    /**
     * Constructs an immutable SignalR frame descriptor.
     *
     * @param encoding wire encoding ({@code json} or {@code messagepack})
     * @param handshake true if this frame is a handshake record
     * @param messageType SignalR message type code (0 for handshake)
     * @param handshakeProtocol negotiated protocol name if handshake request
     * @param handshakeVersion negotiated protocol version if handshake request
     * @param invocationId invocation or stream identifier if present
     * @param target hub method target if present
     * @param sequenceId sequence identifier for Ack/Sequence frames
     * @param resultKind completion kind ({@code error}, {@code void}, {@code result}) if Completion
     * @param error error string if present
     * @param parsedBody decoded JSON map or MessagePack array
     * @param rawBytes exact framed wire bytes
     */
    public SignalRFrame(
            String encoding,
            boolean handshake,
            int messageType,
            String handshakeProtocol,
            Integer handshakeVersion,
            String invocationId,
            String target,
            Long sequenceId,
            String resultKind,
            String error,
            Object parsedBody,
            byte[] rawBytes) {
        this.encoding = encoding;
        this.handshake = handshake;
        this.messageType = messageType;
        this.handshakeProtocol = handshakeProtocol;
        this.handshakeVersion = handshakeVersion;
        this.invocationId = invocationId;
        this.target = target;
        this.sequenceId = sequenceId;
        this.resultKind = resultKind;
        this.error = error;
        this.parsedBody = parsedBody;
        this.rawBytes = rawBytes.clone();
    }

    /**
     * Returns the wire encoding of this frame ({@code json} or {@code messagepack}).
     *
     * @return encoding name
     */
    public String encoding() {
        return encoding;
    }

    /**
     * Reports whether this frame is a handshake request or response.
     *
     * @return true for handshake records
     */
    public boolean isHandshake() {
        return handshake;
    }

    /**
     * Returns the SignalR message type (0 for handshake, 1..9 for Hub frames).
     *
     * @return integer message type
     */
    public int messageType() {
        return messageType;
    }

    /**
     * Returns whether this message type belongs to the numbered HubInvocationMessage family (1..5).
     *
     * @return true if messageType is 1, 2, 3, 4, or 5
     */
    public boolean isCountedInvocationFamily() {
        return !handshake && messageType >= TYPE_INVOCATION && messageType <= TYPE_CANCEL_INVOCATION;
    }

    /**
     * Returns the protocol name advertised in a handshake request, or null.
     *
     * @return handshake protocol name or null
     */
    public String handshakeProtocol() {
        return handshakeProtocol;
    }

    /**
     * Returns the protocol version advertised in a handshake request, or null.
     *
     * @return handshake protocol version or null
     */
    public Integer handshakeVersion() {
        return handshakeVersion;
    }

    /**
     * Returns the invocation or stream identifier, or null when absent.
     *
     * @return invocation identifier or null
     */
    public String invocationId() {
        return invocationId;
    }

    /**
     * Returns the hub method target name, or null when absent.
     *
     * @return target method name or null
     */
    public String target() {
        return target;
    }

    /**
     * Returns the sequence ID on Ack or Sequence frames, or null.
     *
     * @return 64-bit sequence identifier or null
     */
    public Long sequenceId() {
        return sequenceId;
    }

    /**
     * Returns the completion kind ({@code error}, {@code void}, or {@code result}), or null.
     *
     * @return completion discriminant or null
     */
    public String resultKind() {
        return resultKind;
    }

    /**
     * Returns the error text on a handshake failure, error completion, or close frame, or null.
     *
     * @return error text or null
     */
    public String error() {
        return error;
    }

    /**
     * Returns the parsed structural body (Map for JSON, List for MessagePack, or null).
     *
     * @return parsed body object
     */
    public Object parsedBody() {
        return parsedBody;
    }

    /**
     * Returns a defensive copy of the exact framed bytes on the wire.
     *
     * @return exact framed bytes
     */
    public byte[] rawBytes() {
        return rawBytes.clone();
    }

    /**
     * Returns the total byte length of the framed wire record.
     *
     * @return framed length in bytes
     */
    public int frameLength() {
        return rawBytes.length;
    }

    /**
     * Computes the lowercase hexadecimal SHA-256 digest of the framed wire bytes.
     *
     * @return 64-character lowercase SHA-256 digest
     */
    public String payloadDigest() {
        return RawJson.sha256Hex(rawBytes);
    }

    /**
     * Extracts the completion result value when this frame is a Completion with kind {@code result}.
     *
     * @return result value (which may be null when an explicit null result was encoded)
     */
    public Object completionResult() {
        if (messageType != TYPE_COMPLETION || !"result".equals(resultKind)) {
            return null;
        }
        if (parsedBody instanceof Map<?, ?> map) {
            return map.get("result");
        }
        if (parsedBody instanceof List<?> list && list.size() >= 5) {
            return list.get(4);
        }
        return null;
    }

    /**
     * Extracts the stream item payload when this frame is a StreamItem (type 2).
     *
     * @return item value (which may be null)
     */
    public Object streamItemValue() {
        if (messageType != TYPE_STREAM_ITEM) {
            return null;
        }
        if (parsedBody instanceof Map<?, ?> map) {
            return map.get("item");
        }
        if (parsedBody instanceof List<?> list && list.size() >= 4) {
            return list.get(3);
        }
        return null;
    }

    /**
     * Extracts the invocation arguments list when this frame is an Invocation (1) or StreamInvocation (4).
     *
     * @return list of arguments or empty list
     */
    @SuppressWarnings("unchecked")
    public List<Object> arguments() {
        if (messageType != TYPE_INVOCATION && messageType != TYPE_STREAM_INVOCATION) {
            return List.of();
        }
        if (parsedBody instanceof Map<?, ?> map && map.get("arguments") instanceof List<?> list) {
            return (List<Object>) list;
        }
        if (parsedBody instanceof List<?> list && list.size() >= 5 && list.get(4) instanceof List<?> args) {
            return (List<Object>) args;
        }
        return List.of();
    }

    /**
     * Encodes a SignalR JSON record by appending the literal 0x1E separator to compact UTF-8 JSON.
     *
     * @param jsonObject JSON object map to serialize
     * @return framed UTF-8 JSON bytes terminated with 0x1E
     */
    public static byte[] encodeJsonRecord(Map<String, Object> jsonObject) {
        return encodeJsonText(RawJson.stringify(jsonObject));
    }

    /**
     * Encodes raw JSON text followed by a single 0x1E record separator.
     *
     * @param jsonText unframed JSON text
     * @return UTF-8 bytes terminated with 0x1E
     */
    public static byte[] encodeJsonText(String jsonText) {
        byte[] body = jsonText.getBytes(StandardCharsets.UTF_8);
        byte[] framed = new byte[body.length + 1];
        System.arraycopy(body, 0, framed, 0, body.length);
        framed[body.length] = RECORD_SEPARATOR;
        return framed;
    }

    /**
     * Encodes a Hub handshake request record (always JSON + 0x1E even for MessagePack).
     *
     * @param protocol protocol name ({@code json} or {@code messagepack})
     * @param version protocol version (typically 1 or 2)
     * @return framed handshake request bytes
     */
    public static byte[] handshakeRequest(String protocol, int version) {
        Map<String, Object> obj = new LinkedHashMap<>();
        obj.put("protocol", protocol);
        obj.put("version", version);
        return encodeJsonRecord(obj);
    }

    /**
     * Encodes a successful Hub handshake response record ({@code {}\u001e}).
     *
     * @return exact three-byte handshake success record {@code 7B 7D 1E}
     */
    public static byte[] handshakeSuccess() {
        return new byte[] { '{', '}', RECORD_SEPARATOR };
    }

    /**
     * Encodes an Invocation (type 1) frame in either {@code json} or {@code messagepack}.
     *
     * @param encoding {@code json} or {@code messagepack}
     * @param invocationId optional invocation identifier (null for notification)
     * @param target hub method name
     * @param arguments ordered argument list
     * @param streamIds optional upload stream IDs (null or empty if none)
     * @return complete framed bytes
     */
    public static byte[] invocation(
            String encoding,
            String invocationId,
            String target,
            List<?> arguments,
            List<String> streamIds) {
        List<Object> args = arguments == null ? List.of() : new ArrayList<>(arguments);
        List<String> streams = streamIds == null ? List.of() : streamIds;
        if ("messagepack".equalsIgnoreCase(encoding)) {
            List<Object> arr = new ArrayList<>(6);
            arr.add(TYPE_INVOCATION);
            arr.add(Map.of());
            arr.add(invocationId);
            arr.add(target);
            arr.add(args);
            arr.add(streams);
            return RawMsgPack.encodeFramed(arr);
        }
        Map<String, Object> obj = new LinkedHashMap<>();
        obj.put("type", TYPE_INVOCATION);
        if (invocationId != null) {
            obj.put("invocationId", invocationId);
        }
        obj.put("target", target);
        obj.put("arguments", args);
        if (!streams.isEmpty()) {
            obj.put("streamIds", streams);
        }
        return encodeJsonRecord(obj);
    }

    /**
     * Encodes a StreamInvocation (type 4) frame in either {@code json} or {@code messagepack}.
     *
     * @param encoding {@code json} or {@code messagepack}
     * @param invocationId required stream invocation identifier
     * @param target hub method name
     * @param arguments ordered argument list
     * @param streamIds optional upload stream IDs
     * @return complete framed bytes
     */
    public static byte[] streamInvocation(
            String encoding,
            String invocationId,
            String target,
            List<?> arguments,
            List<String> streamIds) {
        List<Object> args = arguments == null ? List.of() : new ArrayList<>(arguments);
        List<String> streams = streamIds == null ? List.of() : streamIds;
        if ("messagepack".equalsIgnoreCase(encoding)) {
            List<Object> arr = new ArrayList<>(6);
            arr.add(TYPE_STREAM_INVOCATION);
            arr.add(Map.of());
            arr.add(invocationId);
            arr.add(target);
            arr.add(args);
            arr.add(streams);
            return RawMsgPack.encodeFramed(arr);
        }
        Map<String, Object> obj = new LinkedHashMap<>();
        obj.put("type", TYPE_STREAM_INVOCATION);
        obj.put("invocationId", invocationId);
        obj.put("target", target);
        obj.put("arguments", args);
        if (!streams.isEmpty()) {
            obj.put("streamIds", streams);
        }
        return encodeJsonRecord(obj);
    }

    /**
     * Encodes a StreamItem (type 2) frame in either {@code json} or {@code messagepack}.
     *
     * @param encoding {@code json} or {@code messagepack}
     * @param invocationId stream identifier
     * @param item item payload (may be null)
     * @return complete framed bytes
     */
    public static byte[] streamItem(String encoding, String invocationId, Object item) {
        if ("messagepack".equalsIgnoreCase(encoding)) {
            List<Object> arr = new ArrayList<>(4);
            arr.add(TYPE_STREAM_ITEM);
            arr.add(Map.of());
            arr.add(invocationId);
            arr.add(item);
            return RawMsgPack.encodeFramed(arr);
        }
        Map<String, Object> obj = new LinkedHashMap<>();
        obj.put("type", TYPE_STREAM_ITEM);
        obj.put("invocationId", invocationId);
        obj.put("item", item);
        return encodeJsonRecord(obj);
    }

    /**
     * Encodes a Completion (type 3) with a value (including explicit null) in either encoding.
     *
     * @param encoding {@code json} or {@code messagepack}
     * @param invocationId invocation or upload stream identifier
     * @param result completion value (may be null)
     * @return complete framed bytes
     */
    public static byte[] completionWithResult(String encoding, String invocationId, Object result) {
        if ("messagepack".equalsIgnoreCase(encoding)) {
            List<Object> arr = new ArrayList<>(5);
            arr.add(TYPE_COMPLETION);
            arr.add(Map.of());
            arr.add(invocationId);
            arr.add(3);
            arr.add(result);
            return RawMsgPack.encodeFramed(arr);
        }
        Map<String, Object> obj = new LinkedHashMap<>();
        obj.put("type", TYPE_COMPLETION);
        obj.put("invocationId", invocationId);
        obj.put("result", result);
        return encodeJsonRecord(obj);
    }

    /**
     * Encodes a VOID Completion (type 3 with neither result nor error) in either encoding.
     *
     * @param encoding {@code json} or {@code messagepack}
     * @param invocationId invocation or upload stream identifier
     * @return complete framed bytes
     */
    public static byte[] completionVoid(String encoding, String invocationId) {
        if ("messagepack".equalsIgnoreCase(encoding)) {
            List<Object> arr = new ArrayList<>(4);
            arr.add(TYPE_COMPLETION);
            arr.add(Map.of());
            arr.add(invocationId);
            arr.add(2);
            return RawMsgPack.encodeFramed(arr);
        }
        Map<String, Object> obj = new LinkedHashMap<>();
        obj.put("type", TYPE_COMPLETION);
        obj.put("invocationId", invocationId);
        return encodeJsonRecord(obj);
    }

    /**
     * Encodes an ERROR Completion (type 3 with error text) in either encoding.
     *
     * @param encoding {@code json} or {@code messagepack}
     * @param invocationId invocation or upload stream identifier
     * @param error error message text
     * @return complete framed bytes
     */
    public static byte[] completionError(String encoding, String invocationId, String error) {
        if ("messagepack".equalsIgnoreCase(encoding)) {
            List<Object> arr = new ArrayList<>(5);
            arr.add(TYPE_COMPLETION);
            arr.add(Map.of());
            arr.add(invocationId);
            arr.add(1);
            arr.add(error);
            return RawMsgPack.encodeFramed(arr);
        }
        Map<String, Object> obj = new LinkedHashMap<>();
        obj.put("type", TYPE_COMPLETION);
        obj.put("invocationId", invocationId);
        obj.put("error", error);
        return encodeJsonRecord(obj);
    }

    /**
     * Encodes a CancelInvocation (type 5) frame in either encoding.
     *
     * @param encoding {@code json} or {@code messagepack}
     * @param invocationId target invocation identifier to cancel
     * @return complete framed bytes
     */
    public static byte[] cancelInvocation(String encoding, String invocationId) {
        if ("messagepack".equalsIgnoreCase(encoding)) {
            List<Object> arr = new ArrayList<>(3);
            arr.add(TYPE_CANCEL_INVOCATION);
            arr.add(Map.of());
            arr.add(invocationId);
            return RawMsgPack.encodeFramed(arr);
        }
        Map<String, Object> obj = new LinkedHashMap<>();
        obj.put("type", TYPE_CANCEL_INVOCATION);
        obj.put("invocationId", invocationId);
        return encodeJsonRecord(obj);
    }

    /**
     * Encodes a Ping (type 6) frame in either encoding.
     *
     * @param encoding {@code json} or {@code messagepack}
     * @return complete framed bytes
     */
    public static byte[] ping(String encoding) {
        if ("messagepack".equalsIgnoreCase(encoding)) {
            return RawMsgPack.encodeFramed(List.of(TYPE_PING));
        }
        Map<String, Object> obj = new LinkedHashMap<>();
        obj.put("type", TYPE_PING);
        return encodeJsonRecord(obj);
    }

    /**
     * Encodes a Close (type 7) frame in either encoding.
     *
     * @param encoding {@code json} or {@code messagepack}
     * @param error optional error text (null for normal close)
     * @param allowReconnect whether reconnect advisory flag is true
     * @return complete framed bytes
     */
    public static byte[] close(String encoding, String error, boolean allowReconnect) {
        if ("messagepack".equalsIgnoreCase(encoding)) {
            List<Object> arr = new ArrayList<>(3);
            arr.add(TYPE_CLOSE);
            arr.add(error);
            arr.add(allowReconnect);
            return RawMsgPack.encodeFramed(arr);
        }
        Map<String, Object> obj = new LinkedHashMap<>();
        obj.put("type", TYPE_CLOSE);
        if (error != null) {
            obj.put("error", error);
        }
        if (allowReconnect) {
            obj.put("allowReconnect", true);
        }
        return encodeJsonRecord(obj);
    }

    /**
     * Encodes an Ack (type 8) frame in either encoding.
     *
     * @param encoding {@code json} or {@code messagepack}
     * @param sequenceId cumulative acknowledged sequence number
     * @return complete framed bytes
     */
    public static byte[] ack(String encoding, long sequenceId) {
        if ("messagepack".equalsIgnoreCase(encoding)) {
            return RawMsgPack.encodeFramed(List.of(TYPE_ACK, sequenceId));
        }
        Map<String, Object> obj = new LinkedHashMap<>();
        obj.put("type", TYPE_ACK);
        obj.put("sequenceId", sequenceId);
        return encodeJsonRecord(obj);
    }

    /**
     * Encodes a Sequence (type 9) frame in either encoding.
     *
     * @param encoding {@code json} or {@code messagepack}
     * @param sequenceId starting sequence number for replay
     * @return complete framed bytes
     */
    public static byte[] sequence(String encoding, long sequenceId) {
        if ("messagepack".equalsIgnoreCase(encoding)) {
            return RawMsgPack.encodeFramed(List.of(TYPE_SEQUENCE, sequenceId));
        }
        Map<String, Object> obj = new LinkedHashMap<>();
        obj.put("type", TYPE_SEQUENCE);
        obj.put("sequenceId", sequenceId);
        return encodeJsonRecord(obj);
    }

    /**
     * Parses a complete framed JSON SignalR record (including trailing 0x1E) into metadata.
     *
     * @param framedBytes exact framed bytes ending in 0x1E
     * @param expectHandshake true if this record is expected to be a handshake record
     * @return parsed {@link SignalRFrame}
     */
    public static SignalRFrame parseJsonFrame(byte[] framedBytes, boolean expectHandshake) {
        if (framedBytes.length == 0 || framedBytes[framedBytes.length - 1] != RECORD_SEPARATOR) {
            throw new IllegalArgumentException("JSON SignalR frame missing trailing 0x1E separator");
        }
        byte[] body = Arrays.copyOf(framedBytes, framedBytes.length - 1);
        Map<String, Object> obj = RawJson.parseObjectUtf8(body);
        boolean looksLikeHandshake = !obj.containsKey("type")
            && (expectHandshake || obj.containsKey("protocol") || obj.isEmpty() || obj.containsKey("error"));
        if (looksLikeHandshake) {
            String proto = RawJson.optionalString(obj, "protocol");
            Integer ver = RawJson.optionalInt(obj, "version");
            String err = RawJson.optionalString(obj, "error");
            return new SignalRFrame("json", true, TYPE_HANDSHAKE, proto, ver, null, null, null, null, err, obj, framedBytes);
        }
        Integer type = RawJson.optionalInt(obj, "type");
        if (type == null) {
            throw new IllegalArgumentException("SignalR JSON frame missing integer 'type'");
        }
        String invId = RawJson.optionalString(obj, "invocationId");
        String target = RawJson.optionalString(obj, "target");
        Long seqId = RawJson.optionalLong(obj, "sequenceId");
        String err = RawJson.optionalString(obj, "error");
        String resKind = null;
        if (type == TYPE_COMPLETION) {
            if (obj.containsKey("error")) {
                resKind = "error";
            } else if (obj.containsKey("result")) {
                resKind = "result";
            } else {
                resKind = "void";
            }
        }
        return new SignalRFrame("json", false, type, null, null, invId, target, seqId, resKind, err, obj, framedBytes);
    }

    /**
     * Parses a complete framed MessagePack SignalR record (varint prefix + array) into metadata.
     *
     * @param framedBytes exact framed bytes starting with varint length prefix
     * @return parsed {@link SignalRFrame}
     */
    public static SignalRFrame parseMsgPackFrame(byte[] framedBytes) {
        Object root = RawMsgPack.decodeFramed(framedBytes, RawMsgPack.DEFAULT_MAX_FRAME_BYTES * 4);
        if (!(root instanceof List<?> arr) || arr.isEmpty()) {
            throw new IllegalArgumentException("SignalR MessagePack frame root must be a non-empty array");
        }
        Object rawType = arr.get(0);
        if (!(rawType instanceof Long lType) || lType < Integer.MIN_VALUE || lType > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("SignalR MessagePack message type must be an integer");
        }
        int type = lType.intValue();
        String invId = null;
        String target = null;
        Long seqId = null;
        String resKind = null;
        String err = null;
        switch (type) {
            case TYPE_INVOCATION, TYPE_STREAM_INVOCATION -> {
                if (arr.size() >= 3 && arr.get(2) instanceof String s) {
                    invId = s;
                }
                if (arr.size() >= 4 && arr.get(3) instanceof String t) {
                    target = t;
                }
            }
            case TYPE_STREAM_ITEM -> {
                if (arr.size() >= 3 && arr.get(2) instanceof String s) {
                    invId = s;
                }
            }
            case TYPE_COMPLETION -> {
                if (arr.size() >= 3 && arr.get(2) instanceof String s) {
                    invId = s;
                }
                if (arr.size() >= 4 && arr.get(3) instanceof Long rk) {
                    if (rk == 1L) {
                        resKind = "error";
                        if (arr.size() >= 5 && arr.get(4) instanceof String e) {
                            err = e;
                        }
                    } else if (rk == 2L) {
                        resKind = "void";
                    } else if (rk == 3L) {
                        resKind = "result";
                    }
                }
            }
            case TYPE_CANCEL_INVOCATION -> {
                if (arr.size() >= 3 && arr.get(2) instanceof String s) {
                    invId = s;
                }
            }
            case TYPE_CLOSE -> {
                if (arr.size() >= 2 && arr.get(1) instanceof String e) {
                    err = e;
                }
            }
            case TYPE_ACK, TYPE_SEQUENCE -> {
                if (arr.size() >= 2 && arr.get(1) instanceof Long s) {
                    seqId = s;
                }
            }
            default -> {
                // Unknown future integer message type is preserved without failure.
            }
        }
        return new SignalRFrame("messagepack", false, type, null, null, invId, target, seqId, resKind, err, arr, framedBytes);
    }

    /**
     * Incremental per-direction SignalR frame reassembler supporting JSON (0x1E) and MessagePack (varint)
     * framing, including automatic transition from the initial JSON handshake record to MessagePack.
     */
    public static final class StreamReassembler {
        /** Retained unconsumed byte buffer across incremental reads. */
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        /** Current active framing mode ({@code true} for MessagePack varint, {@code false} for JSON 0x1E). */
        private boolean binaryMode;
        /** Whether the next frame is expected to be the initial JSON handshake record. */
        private boolean expectingHandshake;
        /** Maximum accepted single framed record size in bytes. */
        private final int maxFrameBytes;

        /**
         * Creates a new incremental reassembler.
         *
         * @param initialBinaryMode true when starting directly in MessagePack varint mode (e.g., replacement WS)
         * @param expectingHandshake true when the first record is a JSON handshake
         * @param maxFrameBytes maximum permitted framed record size (or {@code <= 0} for unbounded)
         */
        public StreamReassembler(boolean initialBinaryMode, boolean expectingHandshake, int maxFrameBytes) {
            this.binaryMode = initialBinaryMode;
            this.expectingHandshake = expectingHandshake;
            this.maxFrameBytes = maxFrameBytes;
        }

        /**
         * Switches the reassembler to MessagePack varint framing for all subsequent frames.
         *
         * @param enabled true for MessagePack varint framing, false for JSON 0x1E framing
         */
        public void setBinaryMode(boolean enabled) {
            this.binaryMode = enabled;
            if (enabled) {
                this.expectingHandshake = false;
            }
        }

        /**
         * Selects MessagePack for the bytes after a pending JSON response handshake, including
         * bytes in the same input chunk. Has no effect after the first record has been read.
         */
        void expectBinaryAfterHandshake() {
            if (expectingHandshake) {
                binaryMode = true;
            }
        }

        /**
         * Reports whether this reassembler currently expects MessagePack binary framing.
         *
         * @return true when in MessagePack varint mode
         */
        public boolean isBinaryMode() {
            return binaryMode;
        }

        /**
         * Reports the number of buffered partial bytes waiting for more input.
         *
         * @return pending partial byte count
         */
        public int bufferedBytes() {
            return buffer.size();
        }

        /**
         * Feeds an arbitrary chunk of bytes and extracts all complete SignalR frames now available.
         * Unconsumed trailing bytes are preserved for subsequent calls.
         *
         * @param chunk incoming byte array
         * @return ordered list of complete decoded {@link SignalRFrame} records
         */
        public List<SignalRFrame> feed(byte[] chunk) {
            return feed(chunk, 0, chunk.length);
        }

        /**
         * Feeds a slice of incoming bytes and extracts all complete SignalR frames now available.
         *
         * @param chunk incoming byte buffer
         * @param offset start offset
         * @param length slice length
         * @return ordered list of complete decoded {@link SignalRFrame} records
         */
        public List<SignalRFrame> feed(byte[] chunk, int offset, int length) {
            if (length > 0) {
                buffer.write(chunk, offset, length);
            }
            byte[] all = buffer.toByteArray();
            int pos = 0;
            List<SignalRFrame> frames = new ArrayList<>();
            while (pos < all.length) {
                if (!binaryMode || expectingHandshake) {
                    // JSON 0x1E delimited frame (or handshake).
                    int sep = -1;
                    int limit = maxFrameBytes > 0 ? Math.min(all.length, pos + maxFrameBytes) : all.length;
                    for (int i = pos; i < limit; i++) {
                        if (all[i] == RECORD_SEPARATOR) {
                            sep = i;
                            break;
                        }
                    }
                    if (sep < 0) {
                        if (maxFrameBytes > 0 && (all.length - pos) >= maxFrameBytes) {
                            throw new IllegalArgumentException("JSON frame exceeds maxFrameBytes " + maxFrameBytes);
                        }
                        break;
                    }
                    byte[] raw = Arrays.copyOfRange(all, pos, sep + 1);
                    pos = sep + 1;
                    SignalRFrame frame = parseJsonFrameSafe(raw, expectingHandshake);
                    if (expectingHandshake) {
                        expectingHandshake = false;
                        if ("messagepack".equalsIgnoreCase(frame.handshakeProtocol())) {
                            binaryMode = true;
                        }
                    }
                    frames.add(frame);
                } else {
                    // MessagePack varint-prefixed frame.
                    int avail = all.length - pos;
                    RawMsgPack.VarintResult vr = RawMsgPack.parseVarint(all, pos, avail, maxFrameBytes, false);
                    if (!vr.complete()) {
                        break;
                    }
                    long total = vr.prefixLength() + vr.bodyLength();
                    if (total > avail) {
                        break;
                    }
                    byte[] raw = Arrays.copyOfRange(all, pos, pos + (int) total);
                    pos += (int) total;
                    frames.add(parseMsgPackFrameSafe(raw));
                }
            }
            buffer.reset();
            if (pos < all.length) {
                buffer.write(all, pos, all.length - pos);
            }
            return Collections.unmodifiableList(frames);
        }

        /**
         * Parses a framed JSON record without throwing on intentionally malformed hostile frames inside the relay.
         *
         * @param raw framed bytes ending in 0x1E
         * @param expectHs whether a handshake record is expected
         * @return parsed or raw-fallback {@link SignalRFrame}
         */
        private static SignalRFrame parseJsonFrameSafe(byte[] raw, boolean expectHs) {
            try {
                return parseJsonFrame(raw, expectHs);
            } catch (RuntimeException ex) {
                return new SignalRFrame("json", expectHs, expectHs ? TYPE_HANDSHAKE : -1,
                    null, null, null, null, null, null, ex.getMessage(), null, raw);
            }
        }

        /**
         * Parses a framed MessagePack record without throwing on intentionally malformed hostile frames inside the relay.
         *
         * @param raw framed binary bytes
         * @return parsed or raw-fallback {@link SignalRFrame}
         */
        private static SignalRFrame parseMsgPackFrameSafe(byte[] raw) {
            try {
                return parseMsgPackFrame(raw);
            } catch (RuntimeException ex) {
                return new SignalRFrame("messagepack", false, -1,
                    null, null, null, null, null, null, ex.getMessage(), null, raw);
            }
        }
    }
}
