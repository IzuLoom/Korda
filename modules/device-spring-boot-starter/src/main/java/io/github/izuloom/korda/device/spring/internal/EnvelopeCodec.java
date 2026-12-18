package io.github.izuloom.korda.device.spring.internal;

import io.github.izuloom.korda.device.Ack;
import io.github.izuloom.korda.device.CancelState;
import io.github.izuloom.korda.device.Capability;
import io.github.izuloom.korda.device.Endpoint;
import io.github.izuloom.korda.device.Manifest;
import io.github.izuloom.korda.device.Problem;
import io.github.izuloom.korda.device.Progress;
import io.github.izuloom.korda.device.Receipt;
import io.github.izuloom.korda.device.TransferOffer;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;

/**
 * Strict DEV-C01 Wire v1 streaming JSON envelope codec backed by Jackson Core 3.1.8.
 *
 * <p>Enforces every Wire v1 byte, depth, token, string, duplicate-key, null, unpaired-surrogate,
 * trailing-root, decimal-long and canonical unpadded base64url rule. Writers produce deterministic
 * compact UTF-8 JSON with mandatory field order matching all DEV-C01 SHA-256 wire vectors.
 */
public final class EnvelopeCodec {

    /** Wire protocol major version supported by this implementation. */
    public static final int WIRE_VERSION = 1;

    /** Minimum negotiated envelope size in UTF-8 bytes. */
    public static final int MIN_MAX_BYTES = 8_192;

    /** Maximum assembled envelope size in UTF-8 bytes. */
    public static final int MAX_ENVELOPE_BYTES = 65_536;

    /** Maximum decoded JSON payload size in bytes. */
    public static final int MAX_PAYLOAD_BYTES = 32_768;

    /** Maximum canonical unpadded base64url text length for a 32 KiB payload. */
    public static final int MAX_BASE64URL_CHARS = 43_691;

    /** Maximum JSON nesting depth permitted by Wire v1. */
    public static final int MAX_DEPTH = 16;

    /** Maximum JSON token budget permitted by Wire v1. */
    public static final int MAX_TOKENS = 4_096;

    /** Maximum JSON property name length permitted by Wire v1. */
    public static final int MAX_NAME_CHARS = 128;

    /** Maximum JSON string value length permitted by Wire v1. */
    public static final int MAX_STRING_CHARS = 49_152;

    /** Maximum number of stream positions carried in Register or Resume. */
    public static final int MAX_RESUME_STREAMS = 64;

    private static final Set<String> KNOWN_REQUIRED_OPTIONS = Set.of();

    private static final JsonFactory JSON_FACTORY = JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder()
                    .maxNestingDepth(MAX_DEPTH)
                    .maxStringLength(MAX_STRING_CHARS)
                    .maxNameLength(MAX_NAME_CHARS)
                    .maxNumberLength(256)
                    .build())
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .build();

    /** Prevents instantiation of this static Wire v1 codec utility. */
    private EnvelopeCodec() {}

    /**
     * Sealed union of all decoded DEV-C01 Wire v1 envelopes.
     */
    public sealed interface WireFrame permits
            RegisterFrame,
            RegisteredFrame,
            InvokeFrame,
            AcceptedFrame,
            ResultFrame,
            ErrorFrame,
            ProgressFrame,
            ReceiptFrame,
            AckFrame,
            CancelFrame,
            CancelAckFrame,
            HeartbeatFrame,
            ResumeFrame,
            SnapshotFrame,
            TransferOfferFrame,
            TransferReadyFrame {
        /**
         * Returns the exact Wire v1 message kind name.
         *
         * @return message kind
         */
        String kind();
    }

    /**
     * Decoded {@code Register} frame.
     *
     * @param min minimum offered wire version
     * @param max maximum offered wire version
     * @param instance endpoint incarnation registering capabilities
     * @param maxBytes offered maximum UTF-8 envelope size
     * @param revision positive manifest revision
     * @param methods ordered capability list (0..64)
     * @param resume ordered stream recovery hints (0..64)
     */
    public record RegisterFrame(
            int min,
            int max,
            Endpoint instance,
            int maxBytes,
            long revision,
            List<Capability> methods,
            List<Ack> resume) implements WireFrame {
        /** Returns {@code "Register"}. */
        @Override
        public String kind() {
            return "Register";
        }
    }

    /**
     * Decoded {@code Registered} frame, supporting both minimum and extended owner-paired forms.
     *
     * @param v negotiated wire version (1)
     * @param connectionId server-assigned connection ID
     * @param epoch positive monotonic lease epoch
     * @param maxBytes negotiated envelope limit
     * @param heartbeatMs heartbeat cadence in milliseconds
     * @param ttlMs lease TTL in milliseconds
     * @param revision accepted manifest revision
     * @param ownerNode optional owner node ID paired with {@code ownerExpiresMs}
     * @param ownerExpiresMs optional lease expiry epoch ms paired with {@code ownerNode}
     */
    public record RegisteredFrame(
            int v,
            String connectionId,
            long epoch,
            int maxBytes,
            long heartbeatMs,
            long ttlMs,
            long revision,
            Optional<String> ownerNode,
            Optional<Long> ownerExpiresMs) implements WireFrame {
        /** Returns {@code "Registered"}. */
        @Override
        public String kind() {
            return "Registered";
        }
    }

    /**
     * Decoded {@code Invoke} frame.
     *
     * @param v wire version
     * @param connectionId active connection ID
     * @param epoch active lease epoch
     * @param direction {@code "up"} or {@code "down"}
     * @param requestId originating attempt ID
     * @param target resolved target endpoint
     * @param service capability service name
     * @param methodId capability method ID
     * @param version capability integer version
     * @param deadlineMs absolute UTC epoch deadline in ms
     * @param idempotencyKey stable effect key
     * @param traceId correlation trace ID
     * @param grantRef opaque host grant reference
     * @param payload validated decoded UTF-8 JSON object bytes
     */
    public record InvokeFrame(
            int v,
            String connectionId,
            long epoch,
            String direction,
            String requestId,
            Endpoint target,
            String service,
            String methodId,
            int version,
            long deadlineMs,
            String idempotencyKey,
            String traceId,
            String grantRef,
            byte[] payload) implements WireFrame {
        /** Returns {@code "Invoke"}. */
        @Override
        public String kind() {
            return "Invoke";
        }
    }

    /**
     * Decoded {@code Accepted} frame.
     *
     * @param v wire version
     * @param connectionId active connection ID
     * @param epoch active lease epoch
     * @param direction {@code "up"} or {@code "down"}
     * @param requestId originating attempt ID
     * @param stage reservation stage token (e.g. {@code "RESERVED"})
     */
    public record AcceptedFrame(
            int v, String connectionId, long epoch, String direction, String requestId, String stage)
            implements WireFrame {
        /** Returns {@code "Accepted"}. */
        @Override
        public String kind() {
            return "Accepted";
        }
    }

    /**
     * Decoded {@code Result} frame.
     *
     * @param v wire version
     * @param connectionId active connection ID
     * @param epoch active lease epoch
     * @param direction {@code "up"} or {@code "down"}
     * @param requestId originating attempt ID
     * @param payload validated decoded UTF-8 JSON object bytes
     */
    public record ResultFrame(
            int v, String connectionId, long epoch, String direction, String requestId, byte[] payload)
            implements WireFrame {
        /** Returns {@code "Result"}. */
        @Override
        public String kind() {
            return "Result";
        }
    }

    /**
     * Decoded {@code Error} frame.
     *
     * @param v wire version
     * @param connectionId active connection ID
     * @param epoch active lease epoch
     * @param direction {@code "up"} or {@code "down"}
     * @param requestId originating attempt ID
     * @param problem validated sanitized problem payload
     */
    public record ErrorFrame(
            int v, String connectionId, long epoch, String direction, String requestId, Problem problem)
            implements WireFrame {
        /** Returns {@code "Error"}. */
        @Override
        public String kind() {
            return "Error";
        }
    }

    /**
     * Decoded {@code Progress} frame.
     *
     * @param v wire version
     * @param connectionId active connection ID
     * @param epoch active lease epoch
     * @param direction {@code "up"} or {@code "down"}
     * @param requestId originating attempt ID
     * @param progress validated progress value
     */
    public record ProgressFrame(
            int v, String connectionId, long epoch, String direction, String requestId, Progress progress)
            implements WireFrame {
        /** Returns {@code "Progress"}. */
        @Override
        public String kind() {
            return "Progress";
        }
    }

    /**
     * Decoded {@code Receipt} frame.
     *
     * @param v wire version
     * @param connectionId active connection ID
     * @param epoch active lease epoch
     * @param receipt validated durable receipt value
     */
    public record ReceiptFrame(int v, String connectionId, long epoch, Receipt receipt) implements WireFrame {
        /** Returns {@code "Receipt"}. */
        @Override
        public String kind() {
            return "Receipt";
        }
    }

    /**
     * Decoded {@code Ack} frame.
     *
     * @param v wire version
     * @param connectionId active connection ID
     * @param epoch active lease epoch
     * @param ack validated stream acknowledgment
     */
    public record AckFrame(int v, String connectionId, long epoch, Ack ack) implements WireFrame {
        /** Returns {@code "Ack"}. */
        @Override
        public String kind() {
            return "Ack";
        }
    }

    /**
     * Decoded {@code Cancel} frame.
     *
     * @param v wire version
     * @param connectionId active connection ID
     * @param epoch active lease epoch
     * @param direction {@code "up"} or {@code "down"}
     * @param requestId originating attempt ID
     * @param reason safe reason code
     */
    public record CancelFrame(
            int v, String connectionId, long epoch, String direction, String requestId, String reason)
            implements WireFrame {
        /** Returns {@code "Cancel"}. */
        @Override
        public String kind() {
            return "Cancel";
        }
    }

    /**
     * Decoded {@code CancelAck} frame.
     *
     * @param v wire version
     * @param connectionId active connection ID
     * @param epoch active lease epoch
     * @param direction {@code "up"} or {@code "down"}
     * @param requestId originating attempt ID
     * @param state cancellation state
     */
    public record CancelAckFrame(
            int v, String connectionId, long epoch, String direction, String requestId, CancelState state)
            implements WireFrame {
        /** Returns {@code "CancelAck"}. */
        @Override
        public String kind() {
            return "CancelAck";
        }
    }

    /**
     * Decoded {@code Heartbeat} request or renewal response frame.
     *
     * @param v wire version
     * @param connectionId active connection ID
     * @param epoch active lease epoch
     * @param revision manifest revision
     * @param load nonnegative active load count
     * @param nonce unique challenge nonce
     * @param ttlMs optional renewed TTL ms (present on gateway echoes)
     * @param ownerNode optional paired owner node ID
     * @param ownerExpiresMs optional paired owner expiry epoch ms
     */
    public record HeartbeatFrame(
            int v,
            String connectionId,
            long epoch,
            long revision,
            long load,
            String nonce,
            Optional<Long> ttlMs,
            Optional<String> ownerNode,
            Optional<Long> ownerExpiresMs) implements WireFrame {
        /** Returns {@code "Heartbeat"}. */
        @Override
        public String kind() {
            return "Heartbeat";
        }
    }

    /**
     * Decoded {@code Resume} frame.
     *
     * @param v wire version
     * @param connectionId active connection ID
     * @param epoch active lease epoch
     * @param streams lexically sorted distinct stream positions
     * @param revision manifest revision
     */
    public record ResumeFrame(int v, String connectionId, long epoch, List<Ack> streams, long revision)
            implements WireFrame {
        /** Returns {@code "Resume"}. */
        @Override
        public String kind() {
            return "Resume";
        }
    }

    /**
     * Decoded {@code Snapshot} frame.
     *
     * @param v wire version
     * @param connectionId active connection ID
     * @param epoch active lease epoch
     * @param revision echoed manifest revision
     * @param streams server-verified stream positions (empty when {@code refreshRequired})
     * @param refreshRequired whether out-of-band authenticated HTTP refresh is required
     */
    public record SnapshotFrame(
            int v, String connectionId, long epoch, long revision, List<Ack> streams, boolean refreshRequired)
            implements WireFrame {
        /** Returns {@code "Snapshot"}. */
        @Override
        public String kind() {
            return "Snapshot";
        }
    }

    /**
     * Decoded {@code TransferOffer} frame.
     *
     * @param v wire version
     * @param connectionId active connection ID
     * @param epoch active lease epoch
     * @param direction wire direction ({@code "up"})
     * @param offer validated transfer offer value
     */
    public record TransferOfferFrame(
            int v, String connectionId, long epoch, String direction, TransferOffer offer) implements WireFrame {
        /** Returns {@code "TransferOffer"}. */
        @Override
        public String kind() {
            return "TransferOffer";
        }
    }

    /**
     * Decoded {@code TransferReady} frame.
     *
     * @param v wire version
     * @param connectionId active connection ID
     * @param epoch active lease epoch
     * @param direction wire direction ({@code "up"})
     * @param offer echoed transfer offer metadata
     * @param partBytes approved positive part size in bytes
     */
    public record TransferReadyFrame(
            int v, String connectionId, long epoch, String direction, TransferOffer offer, long partBytes)
            implements WireFrame {
        /** Returns {@code "TransferReady"}. */
        @Override
        public String kind() {
            return "TransferReady";
        }
    }

    /**
     * Encodes a {@code Register} frame in exact Wire v1 canonical field order.
     *
     * @param manifest frozen endpoint capability manifest
     * @param maxBytes offered envelope ceiling in {@code 8192..65536}
     * @param resume sorted stream recovery hints (0..64)
     * @return compact canonical UTF-8 JSON bytes
     */
    public static byte[] encodeRegister(Manifest manifest, int maxBytes, List<Ack> resume) {
        Objects.requireNonNull(manifest, "manifest");
        Objects.requireNonNull(resume, "resume");
        requireRange(maxBytes, MIN_MAX_BYTES, MAX_ENVELOPE_BYTES, "maxBytes");
        if (resume.size() > MAX_RESUME_STREAMS) {
            throw new IllegalArgumentException("resume exceeds 64 streams");
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(512);
        out.write('{');
        writeField(out, "kind", "Register", true);
        writeIntField(out, "min", WIRE_VERSION, false);
        writeIntField(out, "max", WIRE_VERSION, false);
        out.write(',');
        writeQuoted(out, "instance");
        out.write(':');
        writeEndpoint(out, manifest.instance());
        writeIntField(out, "maxBytes", maxBytes, false);
        writeField(out, "revision", Long.toString(manifest.revision()), false);
        out.write(',');
        writeQuoted(out, "methods");
        out.write(':');
        out.write('[');
        for (int i = 0; i < manifest.methods().size(); i++) {
            if (i > 0) {
                out.write(',');
            }
            writeCapability(out, manifest.methods().get(i));
        }
        out.write(']');
        out.write(',');
        writeQuoted(out, "resume");
        out.write(':');
        writeAckArray(out, resume);
        out.write('}');
        return out.toByteArray();
    }

    /**
     * Encodes a {@code Registered} frame in exact Wire v1 canonical field order, emitting the
     * paired optional {@code ownerNode} and {@code ownerExpiresMs} fields when both are present.
     *
     * @param frame registered frame values
     * @return compact canonical UTF-8 JSON bytes
     */
    public static byte[] encodeRegistered(RegisteredFrame frame) {
        Objects.requireNonNull(frame, "frame");
        if (frame.ownerNode().isPresent() != frame.ownerExpiresMs().isPresent()) {
            throw new IllegalArgumentException("ownerNode and ownerExpiresMs must be paired");
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(256);
        out.write('{');
        writeIntField(out, "v", WIRE_VERSION, true);
        writeField(out, "kind", "Registered", false);
        writeField(out, "connectionId", requirePlainId(frame.connectionId(), "connectionId"), false);
        writeField(out, "epoch", Long.toString(requirePositive(frame.epoch(), "epoch")), false);
        writeIntField(out, "maxBytes", requireRange(frame.maxBytes(), MIN_MAX_BYTES, MAX_ENVELOPE_BYTES, "maxBytes"), false);
        writeField(out, "heartbeatMs", Long.toString(requirePositive(frame.heartbeatMs(), "heartbeatMs")), false);
        writeField(out, "ttlMs", Long.toString(requirePositive(frame.ttlMs(), "ttlMs")), false);
        writeField(out, "revision", Long.toString(requirePositive(frame.revision(), "revision")), false);
        if (frame.ownerNode().isPresent()) {
            writeField(out, "ownerNode", requirePlainId(frame.ownerNode().get(), "ownerNode"), false);
            writeField(out, "ownerExpiresMs", Long.toString(requirePositive(frame.ownerExpiresMs().get(), "ownerExpiresMs")), false);
        }
        out.write('}');
        return out.toByteArray();
    }

    /**
     * Encodes an {@code Invoke} frame in exact Wire v1 canonical field order.
     *
     * @param frame invoke frame values
     * @return compact canonical UTF-8 JSON bytes
     */
    public static byte[] encodeInvoke(InvokeFrame frame) {
        Objects.requireNonNull(frame, "frame");
        validateDirection(frame.direction());
        ByteArrayOutputStream out = new ByteArrayOutputStream(512);
        out.write('{');
        writeIntField(out, "v", WIRE_VERSION, true);
        writeField(out, "kind", "Invoke", false);
        writeField(out, "connectionId", requirePlainId(frame.connectionId(), "connectionId"), false);
        writeField(out, "epoch", Long.toString(requirePositive(frame.epoch(), "epoch")), false);
        writeField(out, "direction", frame.direction(), false);
        writeField(out, "requestId", requirePlainId(frame.requestId(), "requestId"), false);
        out.write(',');
        writeQuoted(out, "target");
        out.write(':');
        writeEndpoint(out, frame.target());
        writeField(out, "service", requireDottedId(frame.service(), "service"), false);
        writeField(out, "methodId", requirePlainId(frame.methodId(), "methodId"), false);
        writeIntField(out, "version", requireRange(frame.version(), 1, 65_535, "version"), false);
        writeField(out, "deadlineMs", Long.toString(requirePositive(frame.deadlineMs(), "deadlineMs")), false);
        writeField(out, "idempotencyKey", requirePlainId(frame.idempotencyKey(), "idempotencyKey"), false);
        writeField(out, "traceId", requirePlainId(frame.traceId(), "traceId"), false);
        writeField(out, "grantRef", requirePlainId(frame.grantRef(), "grantRef"), false);
        writeField(out, "payload", encodeBase64Url(frame.payload()), false);
        out.write('}');
        return out.toByteArray();
    }

    /**
     * Encodes an {@code Accepted} frame in exact Wire v1 canonical field order.
     *
     * @param frame accepted frame values
     * @return compact canonical UTF-8 JSON bytes
     */
    public static byte[] encodeAccepted(AcceptedFrame frame) {
        Objects.requireNonNull(frame, "frame");
        validateDirection(frame.direction());
        ByteArrayOutputStream out = new ByteArrayOutputStream(160);
        out.write('{');
        writeIntField(out, "v", WIRE_VERSION, true);
        writeField(out, "kind", "Accepted", false);
        writeField(out, "connectionId", requirePlainId(frame.connectionId(), "connectionId"), false);
        writeField(out, "epoch", Long.toString(requirePositive(frame.epoch(), "epoch")), false);
        writeField(out, "direction", frame.direction(), false);
        writeField(out, "requestId", requirePlainId(frame.requestId(), "requestId"), false);
        writeField(out, "stage", requirePlainId(frame.stage(), "stage"), false);
        out.write('}');
        return out.toByteArray();
    }

    /**
     * Encodes a {@code Result} frame in exact Wire v1 canonical field order.
     *
     * @param frame result frame values
     * @return compact canonical UTF-8 JSON bytes
     */
    public static byte[] encodeResult(ResultFrame frame) {
        Objects.requireNonNull(frame, "frame");
        validateDirection(frame.direction());
        ByteArrayOutputStream out = new ByteArrayOutputStream(256);
        out.write('{');
        writeIntField(out, "v", WIRE_VERSION, true);
        writeField(out, "kind", "Result", false);
        writeField(out, "connectionId", requirePlainId(frame.connectionId(), "connectionId"), false);
        writeField(out, "epoch", Long.toString(requirePositive(frame.epoch(), "epoch")), false);
        writeField(out, "direction", frame.direction(), false);
        writeField(out, "requestId", requirePlainId(frame.requestId(), "requestId"), false);
        writeField(out, "payload", encodeBase64Url(frame.payload()), false);
        out.write('}');
        return out.toByteArray();
    }

    /**
     * Encodes an {@code Error} frame in exact Wire v1 canonical field order.
     *
     * @param frame error frame values
     * @return compact canonical UTF-8 JSON bytes
     */
    public static byte[] encodeError(ErrorFrame frame) {
        Objects.requireNonNull(frame, "frame");
        validateDirection(frame.direction());
        Problem p = Objects.requireNonNull(frame.problem(), "problem");
        ByteArrayOutputStream out = new ByteArrayOutputStream(256);
        out.write('{');
        writeIntField(out, "v", WIRE_VERSION, true);
        writeField(out, "kind", "Error", false);
        writeField(out, "connectionId", requirePlainId(frame.connectionId(), "connectionId"), false);
        writeField(out, "epoch", Long.toString(requirePositive(frame.epoch(), "epoch")), false);
        writeField(out, "direction", frame.direction(), false);
        writeField(out, "requestId", requirePlainId(frame.requestId(), "requestId"), false);
        out.write(',');
        writeQuoted(out, "problem");
        out.write(':');
        out.write('{');
        writeField(out, "code", p.code(), true);
        writeField(out, "message", p.message(), false);
        writeBoolField(out, "retryable", p.retryable(), false);
        writeField(out, "retryAfterMs", Long.toString(p.retryAfterMs()), false);
        writeField(out, "traceId", p.traceId(), false);
        out.write('}');
        out.write('}');
        return out.toByteArray();
    }

    /**
     * Encodes a {@code Progress} frame in exact Wire v1 canonical field order.
     *
     * @param frame progress frame values
     * @return compact canonical UTF-8 JSON bytes
     */
    public static byte[] encodeProgress(ProgressFrame frame) {
        Objects.requireNonNull(frame, "frame");
        validateDirection(frame.direction());
        Progress p = Objects.requireNonNull(frame.progress(), "progress");
        ByteArrayOutputStream out = new ByteArrayOutputStream(256);
        out.write('{');
        writeIntField(out, "v", WIRE_VERSION, true);
        writeField(out, "kind", "Progress", false);
        writeField(out, "connectionId", requirePlainId(frame.connectionId(), "connectionId"), false);
        writeField(out, "epoch", Long.toString(requirePositive(frame.epoch(), "epoch")), false);
        writeField(out, "direction", frame.direction(), false);
        writeField(out, "requestId", requirePlainId(frame.requestId(), "requestId"), false);
        writeField(out, "streamId", p.streamId(), false);
        writeField(out, "seq", Long.toString(p.seq()), false);
        writeField(out, "payload", encodeBase64Url(p.payload()), false);
        out.write('}');
        return out.toByteArray();
    }

    /**
     * Encodes a {@code Receipt} frame in exact Wire v1 canonical field order.
     *
     * @param frame receipt frame values
     * @return compact canonical UTF-8 JSON bytes
     */
    public static byte[] encodeReceipt(ReceiptFrame frame) {
        Objects.requireNonNull(frame, "frame");
        Receipt r = Objects.requireNonNull(frame.receipt(), "receipt");
        ByteArrayOutputStream out = new ByteArrayOutputStream(512);
        out.write('{');
        writeIntField(out, "v", WIRE_VERSION, true);
        writeField(out, "kind", "Receipt", false);
        writeField(out, "connectionId", requirePlainId(frame.connectionId(), "connectionId"), false);
        writeField(out, "epoch", Long.toString(requirePositive(frame.epoch(), "epoch")), false);
        writeField(out, "streamId", r.streamId(), false);
        writeField(out, "seq", Long.toString(r.seq()), false);
        writeField(out, "receiptId", r.receiptId(), false);
        writeField(out, "revision", Long.toString(r.revision()), false);
        writeField(out, "digest", r.digest(), false);
        writeField(out, "payload", encodeBase64Url(r.payload()), false);
        out.write('}');
        return out.toByteArray();
    }

    /**
     * Encodes an {@code Ack} frame in exact Wire v1 canonical field order.
     *
     * @param frame ack frame values
     * @return compact canonical UTF-8 JSON bytes
     */
    public static byte[] encodeAck(AckFrame frame) {
        Objects.requireNonNull(frame, "frame");
        Ack a = Objects.requireNonNull(frame.ack(), "ack");
        ByteArrayOutputStream out = new ByteArrayOutputStream(160);
        out.write('{');
        writeIntField(out, "v", WIRE_VERSION, true);
        writeField(out, "kind", "Ack", false);
        writeField(out, "connectionId", requirePlainId(frame.connectionId(), "connectionId"), false);
        writeField(out, "epoch", Long.toString(requirePositive(frame.epoch(), "epoch")), false);
        writeField(out, "streamId", a.streamId(), false);
        writeField(out, "through", Long.toString(a.through()), false);
        out.write('}');
        return out.toByteArray();
    }

    /**
     * Encodes a {@code Cancel} frame in exact Wire v1 canonical field order.
     *
     * @param frame cancel frame values
     * @return compact canonical UTF-8 JSON bytes
     */
    public static byte[] encodeCancel(CancelFrame frame) {
        Objects.requireNonNull(frame, "frame");
        validateDirection(frame.direction());
        ByteArrayOutputStream out = new ByteArrayOutputStream(160);
        out.write('{');
        writeIntField(out, "v", WIRE_VERSION, true);
        writeField(out, "kind", "Cancel", false);
        writeField(out, "connectionId", requirePlainId(frame.connectionId(), "connectionId"), false);
        writeField(out, "epoch", Long.toString(requirePositive(frame.epoch(), "epoch")), false);
        writeField(out, "direction", frame.direction(), false);
        writeField(out, "requestId", requirePlainId(frame.requestId(), "requestId"), false);
        writeField(out, "reason", requirePlainId(frame.reason(), "reason"), false);
        out.write('}');
        return out.toByteArray();
    }

    /**
     * Encodes a {@code CancelAck} frame in exact Wire v1 canonical field order.
     *
     * @param frame cancel-ack frame values
     * @return compact canonical UTF-8 JSON bytes
     */
    public static byte[] encodeCancelAck(CancelAckFrame frame) {
        Objects.requireNonNull(frame, "frame");
        validateDirection(frame.direction());
        ByteArrayOutputStream out = new ByteArrayOutputStream(160);
        out.write('{');
        writeIntField(out, "v", WIRE_VERSION, true);
        writeField(out, "kind", "CancelAck", false);
        writeField(out, "connectionId", requirePlainId(frame.connectionId(), "connectionId"), false);
        writeField(out, "epoch", Long.toString(requirePositive(frame.epoch(), "epoch")), false);
        writeField(out, "direction", frame.direction(), false);
        writeField(out, "requestId", requirePlainId(frame.requestId(), "requestId"), false);
        writeField(out, "state", Objects.requireNonNull(frame.state(), "state").name(), false);
        out.write('}');
        return out.toByteArray();
    }

    /**
     * Encodes a {@code Heartbeat} request or renewal response frame in exact Wire v1 field order.
     *
     * @param frame heartbeat frame values
     * @return compact canonical UTF-8 JSON bytes
     */
    public static byte[] encodeHeartbeat(HeartbeatFrame frame) {
        Objects.requireNonNull(frame, "frame");
        if (frame.ownerNode().isPresent() != frame.ownerExpiresMs().isPresent()) {
            throw new IllegalArgumentException("ownerNode and ownerExpiresMs must be paired");
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(256);
        out.write('{');
        writeIntField(out, "v", WIRE_VERSION, true);
        writeField(out, "kind", "Heartbeat", false);
        writeField(out, "connectionId", requirePlainId(frame.connectionId(), "connectionId"), false);
        writeField(out, "epoch", Long.toString(requirePositive(frame.epoch(), "epoch")), false);
        writeField(out, "revision", Long.toString(requirePositive(frame.revision(), "revision")), false);
        writeField(out, "load", Long.toString(requireNonNegative(frame.load(), "load")), false);
        writeField(out, "nonce", requirePlainId(frame.nonce(), "nonce"), false);
        if (frame.ttlMs().isPresent()) {
            writeField(out, "ttlMs", Long.toString(requirePositive(frame.ttlMs().get(), "ttlMs")), false);
        }
        if (frame.ownerNode().isPresent()) {
            writeField(out, "ownerNode", requirePlainId(frame.ownerNode().get(), "ownerNode"), false);
            writeField(out, "ownerExpiresMs", Long.toString(requirePositive(frame.ownerExpiresMs().get(), "ownerExpiresMs")), false);
        }
        out.write('}');
        return out.toByteArray();
    }

    /**
     * Encodes a {@code Resume} control frame in exact Wire v1 canonical field order.
     *
     * @param frame resume frame values
     * @return compact canonical UTF-8 JSON bytes
     */
    public static byte[] encodeResume(ResumeFrame frame) {
        Objects.requireNonNull(frame, "frame");
        validateSortedDistinctAcks(frame.streams());
        ByteArrayOutputStream out = new ByteArrayOutputStream(256);
        out.write('{');
        writeIntField(out, "v", WIRE_VERSION, true);
        writeField(out, "kind", "Resume", false);
        writeField(out, "connectionId", requirePlainId(frame.connectionId(), "connectionId"), false);
        writeField(out, "epoch", Long.toString(requirePositive(frame.epoch(), "epoch")), false);
        out.write(',');
        writeQuoted(out, "streams");
        out.write(':');
        writeAckArray(out, frame.streams());
        writeField(out, "revision", Long.toString(requirePositive(frame.revision(), "revision")), false);
        out.write('}');
        return out.toByteArray();
    }

    /**
     * Encodes a {@code Snapshot} control frame in exact Wire v1 canonical field order.
     *
     * @param frame snapshot frame values
     * @return compact canonical UTF-8 JSON bytes
     */
    public static byte[] encodeSnapshot(SnapshotFrame frame) {
        Objects.requireNonNull(frame, "frame");
        if (frame.refreshRequired() && !frame.streams().isEmpty()) {
            throw new IllegalArgumentException("Snapshot with refreshRequired=true must have empty streams");
        }
        validateSortedDistinctAcks(frame.streams());
        ByteArrayOutputStream out = new ByteArrayOutputStream(256);
        out.write('{');
        writeIntField(out, "v", WIRE_VERSION, true);
        writeField(out, "kind", "Snapshot", false);
        writeField(out, "connectionId", requirePlainId(frame.connectionId(), "connectionId"), false);
        writeField(out, "epoch", Long.toString(requirePositive(frame.epoch(), "epoch")), false);
        writeField(out, "revision", Long.toString(requirePositive(frame.revision(), "revision")), false);
        out.write(',');
        writeQuoted(out, "streams");
        out.write(':');
        writeAckArray(out, frame.streams());
        writeBoolField(out, "refreshRequired", frame.refreshRequired(), false);
        out.write('}');
        return out.toByteArray();
    }

    /**
     * Encodes a {@code TransferOffer} control frame in exact Wire v1 canonical field order.
     *
     * @param frame transfer offer frame values
     * @return compact canonical UTF-8 JSON bytes
     */
    public static byte[] encodeTransferOffer(TransferOfferFrame frame) {
        Objects.requireNonNull(frame, "frame");
        if (!"up".equals(frame.direction())) {
            throw new IllegalArgumentException("TransferOffer direction must be up");
        }
        TransferOffer o = Objects.requireNonNull(frame.offer(), "offer");
        ByteArrayOutputStream out = new ByteArrayOutputStream(320);
        out.write('{');
        writeIntField(out, "v", WIRE_VERSION, true);
        writeField(out, "kind", "TransferOffer", false);
        writeField(out, "connectionId", requirePlainId(frame.connectionId(), "connectionId"), false);
        writeField(out, "epoch", Long.toString(requirePositive(frame.epoch(), "epoch")), false);
        writeField(out, "direction", "up", false);
        writeField(out, "requestId", o.requestId(), false);
        writeField(out, "transferId", o.transferId(), false);
        writeField(out, "directionOfBytes", o.directionOfBytes().name(), false);
        writeField(out, "length", Long.toString(o.length()), false);
        writeField(out, "digest", o.digest(), false);
        writeField(out, "expiresMs", Long.toString(o.expiresMs()), false);
        writeField(out, "grantRef", o.grantRef(), false);
        out.write('}');
        return out.toByteArray();
    }

    /**
     * Encodes a {@code TransferReady} control frame in exact Wire v1 canonical field order.
     *
     * @param frame transfer ready frame values
     * @return compact canonical UTF-8 JSON bytes
     */
    public static byte[] encodeTransferReady(TransferReadyFrame frame) {
        Objects.requireNonNull(frame, "frame");
        if (!"up".equals(frame.direction())) {
            throw new IllegalArgumentException("TransferReady direction must be up");
        }
        TransferOffer o = Objects.requireNonNull(frame.offer(), "offer");
        long partBytes = requirePositive(frame.partBytes(), "partBytes");
        ByteArrayOutputStream out = new ByteArrayOutputStream(352);
        out.write('{');
        writeIntField(out, "v", WIRE_VERSION, true);
        writeField(out, "kind", "TransferReady", false);
        writeField(out, "connectionId", requirePlainId(frame.connectionId(), "connectionId"), false);
        writeField(out, "epoch", Long.toString(requirePositive(frame.epoch(), "epoch")), false);
        writeField(out, "direction", "up", false);
        writeField(out, "requestId", o.requestId(), false);
        writeField(out, "transferId", o.transferId(), false);
        writeField(out, "directionOfBytes", o.directionOfBytes().name(), false);
        writeField(out, "length", Long.toString(o.length()), false);
        writeField(out, "digest", o.digest(), false);
        writeField(out, "expiresMs", Long.toString(o.expiresMs()), false);
        writeField(out, "grantRef", o.grantRef(), false);
        writeField(out, "partBytes", Long.toString(partBytes), false);
        out.write('}');
        return out.toByteArray();
    }

    /**
     * Strictly decodes and validates one complete UTF-8 JSON Wire v1 envelope within
     * {@code maxBytes}.
     *
     * @param bytes raw UTF-8 frame bytes
     * @param maxBytes negotiated inclusive envelope limit ({@code 8192..65536})
     * @return strongly typed decoded {@link WireFrame}
     * @throws IllegalArgumentException if any structural, UTF-8, base64url, range or protocol
     *     constraint is violated
     */
    public static WireFrame decode(byte[] bytes, int maxBytes) {
        Objects.requireNonNull(bytes, "bytes");
        requireRange(maxBytes, MIN_MAX_BYTES, MAX_ENVELOPE_BYTES, "maxBytes");
        if (bytes.length == 0 || bytes.length > maxBytes) {
            throw new IllegalArgumentException("Envelope byte length outside negotiated bound");
        }
        if (bytes.length >= 3
                && (bytes[0] & 0xFF) == 0xEF
                && (bytes[1] & 0xFF) == 0xBB
                && (bytes[2] & 0xFF) == 0xBF) {
            throw new IllegalArgumentException("UTF-8 BOM is forbidden");
        }
        validateStrictUtf8(bytes);
        Map<String, Object> root = parseStrictRootObject(bytes);
        checkRequiredOptions(root);
        String kind = requireString(root, "kind");
        return switch (kind) {
            case "Register" -> decodeRegister(root);
            case "Registered" -> decodeRegistered(root);
            case "Invoke" -> decodeInvoke(root);
            case "Accepted" -> decodeAccepted(root);
            case "Result" -> decodeResult(root);
            case "Error" -> decodeError(root);
            case "Progress" -> decodeProgress(root);
            case "Receipt" -> decodeReceipt(root);
            case "Ack" -> decodeAck(root);
            case "Cancel" -> decodeCancel(root);
            case "CancelAck" -> decodeCancelAck(root);
            case "Heartbeat" -> decodeHeartbeat(root);
            case "Resume" -> decodeResume(root);
            case "Snapshot" -> decodeSnapshot(root);
            case "TransferOffer" -> decodeTransferOffer(root);
            case "TransferReady" -> decodeTransferReady(root);
            default -> throw new IllegalArgumentException("Unknown Wire v1 frame kind");
        };
    }

    /**
     * Validates that {@code payload} is a single strict UTF-8 Wire v1 JSON object within 32 KiB.
     *
     * @param payload raw decoded payload bytes
     * @throws IllegalArgumentException if the payload violates Wire v1 JSON or UTF-8 bounds
     */
    public static void validateDecodedJsonPayload(byte[] payload) {
        Objects.requireNonNull(payload, "payload");
        if (payload.length == 0 || payload.length > MAX_PAYLOAD_BYTES) {
            throw new IllegalArgumentException("Payload byte length out of range");
        }
        if (payload.length >= 3
                && (payload[0] & 0xFF) == 0xEF
                && (payload[1] & 0xFF) == 0xBB
                && (payload[2] & 0xFF) == 0xBF) {
            throw new IllegalArgumentException("Payload must not contain UTF-8 BOM");
        }
        validateStrictUtf8(payload);
        parseStrictRootObject(payload);
    }

    /**
     * Computes the lowercase 64-character SHA-256 hex digest of the given byte array.
     *
     * @param bytes input bytes
     * @return lowercase 64-hex SHA-256 digest
     */
    public static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    /**
     * Computes the DEV-C01 eight-field length-prefixed SHA-256 dispatch digest.
     *
     * @param subject authenticated principal subject
     * @param target resolved target endpoint
     * @param method invoked capability
     * @param input exact decoded UTF-8 JSON input bytes
     * @return lowercase 64-hex SHA-256 digest
     */
    public static String dispatchDigest(String subject, Endpoint target, Capability method, byte[] input) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(128 + input.length);
        writeFramedUtf8(out, subject);
        writeFramedUtf8(out, target.deviceId());
        writeFramedUtf8(out, target.applicationId());
        writeFramedUtf8(out, target.instanceId());
        writeFramedUtf8(out, method.service());
        writeFramedUtf8(out, method.methodId());
        writeFramedUtf8(out, Integer.toString(method.version()));
        writeFramedBytes(out, input);
        return sha256Hex(out.toByteArray());
    }

    /**
     * Encodes bytes into canonical unpadded base64url.
     *
     * @param raw bytes to encode
     * @return unpadded base64url string
     */
    public static String encodeBase64Url(byte[] raw) {
        Objects.requireNonNull(raw, "raw");
        if (raw.length > MAX_PAYLOAD_BYTES) {
            throw new IllegalArgumentException("Payload exceeds 32768 bytes");
        }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
    }

    /**
     * Decodes canonical unpadded base64url and validates the inner JSON object payload.
     *
     * @param encoded canonical unpadded base64url string
     * @return validated decoded payload bytes
     */
    public static byte[] decodeBase64UrlPayload(String encoded) {
        Objects.requireNonNull(encoded, "encoded");
        int len = encoded.length();
        if (len == 0 || len > MAX_BASE64URL_CHARS || (len & 3) == 1) {
            throw new IllegalArgumentException("Invalid base64url payload length");
        }
        for (int i = 0; i < len; i++) {
            char c = encoded.charAt(i);
            if (!isPlainIdChar(c)) {
                throw new IllegalArgumentException("Invalid base64url character");
            }
        }
        byte[] decoded = Base64.getUrlDecoder().decode(encoded);
        if (decoded.length == 0 || decoded.length > MAX_PAYLOAD_BYTES) {
            throw new IllegalArgumentException("Decoded payload size out of range");
        }
        String reencoded = Base64.getUrlEncoder().withoutPadding().encodeToString(decoded);
        if (!reencoded.equals(encoded)) {
            throw new IllegalArgumentException("Non-canonical base64url encoding");
        }
        validateDecodedJsonPayload(decoded);
        return decoded;
    }

    /**
     * Checks that a payload of {@code decodedBytes} fits inside an envelope whose empty-payload
     * header size is {@code headerBytes} under negotiated limit {@code maxBytes}.
     *
     * @param headerBytes UTF-8 byte length of the serialized envelope with empty payload string
     * @param decodedBytes decoded payload byte length
     * @param maxBytes negotiated envelope limit
     * @return {@code true} if both the 32 KiB payload cap and negotiated envelope limit hold
     */
    public static boolean fitsEnvelope(int headerBytes, int decodedBytes, int maxBytes) {
        if (headerBytes > maxBytes || decodedBytes < 0 || decodedBytes > MAX_PAYLOAD_BYTES) {
            return false;
        }
        long encodedLen = (4L * decodedBytes + 2L) / 3L;
        return headerBytes + encodedLen <= maxBytes;
    }

    /**
     * Parses a strict Wire v1 JSON root object using Jackson streaming parser plus explicit
     * token, null, unpaired-surrogate, and trailing-root validation.
     *
     * @param bytes validated UTF-8 JSON bytes
     * @return parsed root object map
     */
    private static Map<String, Object> parseStrictRootObject(byte[] bytes) {
        int[] tokenCount = new int[1];
        try (JsonParser parser = JSON_FACTORY.createParser(ObjectReadContext.empty(), bytes)) {
            JsonToken first = parser.nextToken();
            if (first != JsonToken.START_OBJECT) {
                throw new IllegalArgumentException("Wire v1 envelope must be a JSON object");
            }
            Map<String, Object> root = readObject(parser, 1, tokenCount);
            if (parser.nextToken() != null) {
                throw new IllegalArgumentException("Trailing JSON token after root object");
            }
            return root;
        } catch (JacksonException ex) {
            throw new IllegalArgumentException("Malformed JSON envelope");
        }
    }

    /**
     * Reads one JSON object while enforcing depth, token count, duplicate keys, scalar Unicode
     * and null-forbidding rules.
     *
     * @param parser active Jackson parser positioned at {@code START_OBJECT}
     * @param depth current 1-based nesting depth
     * @param tokenCount mutable token counter
     * @return ordered property map
     */
    private static Map<String, Object> readObject(JsonParser parser, int depth, int[] tokenCount) {
        if (depth > MAX_DEPTH) {
            throw new IllegalArgumentException("JSON nesting depth exceeds 16");
        }
        bumpToken(tokenCount); // '{'
        Map<String, Object> map = new LinkedHashMap<>();
        while (true) {
            JsonToken next = parser.nextToken();
            if (next == null) {
                throw new IllegalArgumentException("Unterminated JSON object");
            }
            if (next == JsonToken.END_OBJECT) {
                bumpToken(tokenCount); // '}'
                return map;
            }
            if (next != JsonToken.PROPERTY_NAME) {
                throw new IllegalArgumentException("Expected JSON property name");
            }
            bumpToken(tokenCount);
            String key = parser.currentName();
            validateScalarUnicode(key, "key");
            if (key.length() > MAX_NAME_CHARS) {
                throw new IllegalArgumentException("Property name exceeds 128 chars");
            }
            if (map.containsKey(key)) {
                throw new IllegalArgumentException("Duplicate JSON property");
            }
            JsonToken valToken = parser.nextToken();
            if (valToken == null) {
                throw new IllegalArgumentException("Missing value for JSON property");
            }
            map.put(key, readValue(parser, valToken, depth, tokenCount));
        }
    }

    /**
     * Reads one JSON array while enforcing depth, token count and value constraints.
     *
     * @param parser active Jackson parser positioned at {@code START_ARRAY}
     * @param depth current 1-based nesting depth
     * @param tokenCount mutable token counter
     * @return element list
     */
    private static List<Object> readArray(JsonParser parser, int depth, int[] tokenCount) {
        if (depth > MAX_DEPTH) {
            throw new IllegalArgumentException("JSON nesting depth exceeds 16");
        }
        bumpToken(tokenCount); // '['
        List<Object> list = new ArrayList<>();
        while (true) {
            JsonToken next = parser.nextToken();
            if (next == null) {
                throw new IllegalArgumentException("Unterminated JSON array");
            }
            if (next == JsonToken.END_ARRAY) {
                bumpToken(tokenCount); // ']'
                return list;
            }
            list.add(readValue(parser, next, depth, tokenCount));
        }
    }

    /**
     * Reads a single JSON value, rejecting JSON null and unpaired surrogates everywhere.
     *
     * @param parser active Jackson parser
     * @param token current token
     * @param parentDepth enclosing container depth
     * @param tokenCount mutable token counter
     * @return decoded value
     */
    private static Object readValue(JsonParser parser, JsonToken token, int parentDepth, int[] tokenCount) {
        return switch (token) {
            case START_OBJECT -> readObject(parser, parentDepth + 1, tokenCount);
            case START_ARRAY -> readArray(parser, parentDepth + 1, tokenCount);
            case VALUE_STRING -> {
                bumpToken(tokenCount);
                String s = parser.getString();
                if (s.length() > MAX_STRING_CHARS) {
                    throw new IllegalArgumentException("JSON string exceeds 49152 chars");
                }
                validateScalarUnicode(s, "string");
                yield s;
            }
            case VALUE_NUMBER_INT -> {
                bumpToken(tokenCount);
                String rawNum = parser.getString();
                if (rawNum.length() > 1 && rawNum.charAt(0) == '0') {
                    throw new IllegalArgumentException("Leading zero in JSON integer");
                }
                yield parser.getLongValue();
            }
            case VALUE_NUMBER_FLOAT -> {
                bumpToken(tokenCount);
                yield parser.getDecimalValue();
            }
            case VALUE_TRUE -> {
                bumpToken(tokenCount);
                yield Boolean.TRUE;
            }
            case VALUE_FALSE -> {
                bumpToken(tokenCount);
                yield Boolean.FALSE;
            }
            case VALUE_NULL -> throw new IllegalArgumentException("JSON null is forbidden in Wire v1");
            default -> throw new IllegalArgumentException("Unexpected JSON token");
        };
    }

    /**
     * Increments and checks the 4096-token budget.
     *
     * @param tokenCount single-element counter array
     */
    private static void bumpToken(int[] tokenCount) {
        if (++tokenCount[0] > MAX_TOKENS) {
            throw new IllegalArgumentException("JSON token count exceeds 4096");
        }
    }

    /**
     * Fails closed if a frame carries a {@code required} extension list containing any unknown name.
     *
     * @param root parsed root object
     */
    private static void checkRequiredOptions(Map<String, Object> root) {
        Object reqObj = root.get("required");
        if (reqObj == null) {
            return;
        }
        if (!(reqObj instanceof List<?> list)) {
            throw new IllegalArgumentException("required must be a JSON array");
        }
        for (Object item : list) {
            if (!(item instanceof String opt) || !KNOWN_REQUIRED_OPTIONS.contains(opt)) {
                throw new IllegalArgumentException("Unknown required Wire v1 option");
            }
        }
    }

    /** Decodes a {@code Register} object. */
    private static RegisterFrame decodeRegister(Map<String, Object> root) {
        int min = requireInt(root, "min", 1, 65_535);
        int max = requireInt(root, "max", 1, 65_535);
        if (min > max) {
            throw new IllegalArgumentException("Register min > max");
        }
        Endpoint instance = decodeEndpoint(requireObject(root, "instance"));
        int maxBytes = requireInt(root, "maxBytes", MIN_MAX_BYTES, MAX_ENVELOPE_BYTES);
        long revision = parsePositiveLong(requireString(root, "revision"), "revision");
        List<Object> rawMethods = requireList(root, "methods");
        if (rawMethods.size() > 64) {
            throw new IllegalArgumentException("Register methods exceeds 64");
        }
        List<Capability> methods = new ArrayList<>(rawMethods.size());
        for (Object item : rawMethods) {
            if (!(item instanceof Map<?, ?> m)) {
                throw new IllegalArgumentException("Capability entry must be an object");
            }
            methods.add(decodeCapability(asStringMap(m)));
        }
        List<Ack> resume = decodeAckList(requireList(root, "resume"));
        return new RegisterFrame(min, max, instance, maxBytes, revision, List.copyOf(methods), resume);
    }

    /** Decodes a {@code Registered} object. */
    private static RegisteredFrame decodeRegistered(Map<String, Object> root) {
        int v = requireWireVersion(root);
        String connId = requirePlainId(requireString(root, "connectionId"), "connectionId");
        long epoch = parsePositiveLong(requireString(root, "epoch"), "epoch");
        int maxBytes = requireInt(root, "maxBytes", MIN_MAX_BYTES, MAX_ENVELOPE_BYTES);
        long heartbeatMs = parsePositiveLong(requireString(root, "heartbeatMs"), "heartbeatMs");
        long ttlMs = parsePositiveLong(requireString(root, "ttlMs"), "ttlMs");
        long revision = parsePositiveLong(requireString(root, "revision"), "revision");
        boolean hasNode = root.containsKey("ownerNode");
        boolean hasExp = root.containsKey("ownerExpiresMs");
        if (hasNode != hasExp) {
            throw new IllegalArgumentException("Registered ownerNode and ownerExpiresMs must be paired");
        }
        Optional<String> ownerNode = hasNode
                ? Optional.of(requirePlainId(requireString(root, "ownerNode"), "ownerNode"))
                : Optional.empty();
        Optional<Long> ownerExp = hasExp
                ? Optional.of(parsePositiveLong(requireString(root, "ownerExpiresMs"), "ownerExpiresMs"))
                : Optional.empty();
        return new RegisteredFrame(v, connId, epoch, maxBytes, heartbeatMs, ttlMs, revision, ownerNode, ownerExp);
    }

    /** Decodes an {@code Invoke} object. */
    private static InvokeFrame decodeInvoke(Map<String, Object> root) {
        int v = requireWireVersion(root);
        String connId = requirePlainId(requireString(root, "connectionId"), "connectionId");
        long epoch = parsePositiveLong(requireString(root, "epoch"), "epoch");
        String dir = validateDirection(requireString(root, "direction"));
        String reqId = requirePlainId(requireString(root, "requestId"), "requestId");
        Endpoint target = decodeEndpoint(requireObject(root, "target"));
        String service = requireDottedId(requireString(root, "service"), "service");
        String methodId = requirePlainId(requireString(root, "methodId"), "methodId");
        int version = requireInt(root, "version", 1, 65_535);
        long deadlineMs = parsePositiveLong(requireString(root, "deadlineMs"), "deadlineMs");
        String idemKey = requirePlainId(requireString(root, "idempotencyKey"), "idempotencyKey");
        String traceId = requirePlainId(requireString(root, "traceId"), "traceId");
        String grantRef = requirePlainId(requireString(root, "grantRef"), "grantRef");
        byte[] payload = decodeBase64UrlPayload(requireString(root, "payload"));
        return new InvokeFrame(v, connId, epoch, dir, reqId, target, service, methodId, version,
                deadlineMs, idemKey, traceId, grantRef, payload);
    }

    /** Decodes an {@code Accepted} object. */
    private static AcceptedFrame decodeAccepted(Map<String, Object> root) {
        int v = requireWireVersion(root);
        String connId = requirePlainId(requireString(root, "connectionId"), "connectionId");
        long epoch = parsePositiveLong(requireString(root, "epoch"), "epoch");
        String dir = validateDirection(requireString(root, "direction"));
        String reqId = requirePlainId(requireString(root, "requestId"), "requestId");
        String stage = requirePlainId(requireString(root, "stage"), "stage");
        return new AcceptedFrame(v, connId, epoch, dir, reqId, stage);
    }

    /** Decodes a {@code Result} object. */
    private static ResultFrame decodeResult(Map<String, Object> root) {
        int v = requireWireVersion(root);
        String connId = requirePlainId(requireString(root, "connectionId"), "connectionId");
        long epoch = parsePositiveLong(requireString(root, "epoch"), "epoch");
        String dir = validateDirection(requireString(root, "direction"));
        String reqId = requirePlainId(requireString(root, "requestId"), "requestId");
        byte[] payload = decodeBase64UrlPayload(requireString(root, "payload"));
        return new ResultFrame(v, connId, epoch, dir, reqId, payload);
    }

    /** Decodes an {@code Error} object. */
    private static ErrorFrame decodeError(Map<String, Object> root) {
        int v = requireWireVersion(root);
        String connId = requirePlainId(requireString(root, "connectionId"), "connectionId");
        long epoch = parsePositiveLong(requireString(root, "epoch"), "epoch");
        String dir = validateDirection(requireString(root, "direction"));
        String reqId = requirePlainId(requireString(root, "requestId"), "requestId");
        Map<String, Object> pObj = requireObject(root, "problem");
        Problem problem = new Problem(
                requireString(pObj, "code"),
                requireString(pObj, "message"),
                requireBoolean(pObj, "retryable"),
                parseNonNegativeLong(requireString(pObj, "retryAfterMs"), "retryAfterMs"),
                requireString(pObj, "traceId"));
        return new ErrorFrame(v, connId, epoch, dir, reqId, problem);
    }

    /** Decodes a {@code Progress} object. */
    private static ProgressFrame decodeProgress(Map<String, Object> root) {
        int v = requireWireVersion(root);
        String connId = requirePlainId(requireString(root, "connectionId"), "connectionId");
        long epoch = parsePositiveLong(requireString(root, "epoch"), "epoch");
        String dir = validateDirection(requireString(root, "direction"));
        String reqId = requirePlainId(requireString(root, "requestId"), "requestId");
        String streamId = requirePlainId(requireString(root, "streamId"), "streamId");
        long seq = parsePositiveLong(requireString(root, "seq"), "seq");
        byte[] payload = decodeBase64UrlPayload(requireString(root, "payload"));
        return new ProgressFrame(v, connId, epoch, dir, reqId, new Progress(streamId, seq, payload));
    }

    /** Decodes a {@code Receipt} object. */
    private static ReceiptFrame decodeReceipt(Map<String, Object> root) {
        int v = requireWireVersion(root);
        String connId = requirePlainId(requireString(root, "connectionId"), "connectionId");
        long epoch = parsePositiveLong(requireString(root, "epoch"), "epoch");
        String streamId = requirePlainId(requireString(root, "streamId"), "streamId");
        long seq = parsePositiveLong(requireString(root, "seq"), "seq");
        String receiptId = requirePlainId(requireString(root, "receiptId"), "receiptId");
        long revision = parsePositiveLong(requireString(root, "revision"), "revision");
        String digest = requireString(root, "digest");
        byte[] payload = decodeBase64UrlPayload(requireString(root, "payload"));
        return new ReceiptFrame(v, connId, epoch, new Receipt(streamId, seq, receiptId, revision, digest, payload));
    }

    /** Decodes an {@code Ack} object. */
    private static AckFrame decodeAck(Map<String, Object> root) {
        int v = requireWireVersion(root);
        String connId = requirePlainId(requireString(root, "connectionId"), "connectionId");
        long epoch = parsePositiveLong(requireString(root, "epoch"), "epoch");
        String streamId = requirePlainId(requireString(root, "streamId"), "streamId");
        long through = parseNonNegativeLong(requireString(root, "through"), "through");
        return new AckFrame(v, connId, epoch, new Ack(streamId, through));
    }

    /** Decodes a {@code Cancel} object. */
    private static CancelFrame decodeCancel(Map<String, Object> root) {
        int v = requireWireVersion(root);
        String connId = requirePlainId(requireString(root, "connectionId"), "connectionId");
        long epoch = parsePositiveLong(requireString(root, "epoch"), "epoch");
        String dir = validateDirection(requireString(root, "direction"));
        String reqId = requirePlainId(requireString(root, "requestId"), "requestId");
        String reason = requirePlainId(requireString(root, "reason"), "reason");
        return new CancelFrame(v, connId, epoch, dir, reqId, reason);
    }

    /** Decodes a {@code CancelAck} object. */
    private static CancelAckFrame decodeCancelAck(Map<String, Object> root) {
        int v = requireWireVersion(root);
        String connId = requirePlainId(requireString(root, "connectionId"), "connectionId");
        long epoch = parsePositiveLong(requireString(root, "epoch"), "epoch");
        String dir = validateDirection(requireString(root, "direction"));
        String reqId = requirePlainId(requireString(root, "requestId"), "requestId");
        CancelState state = CancelState.valueOf(requireString(root, "state"));
        return new CancelAckFrame(v, connId, epoch, dir, reqId, state);
    }

    /** Decodes a {@code Heartbeat} object. */
    private static HeartbeatFrame decodeHeartbeat(Map<String, Object> root) {
        int v = requireWireVersion(root);
        String connId = requirePlainId(requireString(root, "connectionId"), "connectionId");
        long epoch = parsePositiveLong(requireString(root, "epoch"), "epoch");
        long revision = parsePositiveLong(requireString(root, "revision"), "revision");
        long load = parseNonNegativeLong(requireString(root, "load"), "load");
        String nonce = requirePlainId(requireString(root, "nonce"), "nonce");
        Optional<Long> ttlMs = root.containsKey("ttlMs")
                ? Optional.of(parsePositiveLong(requireString(root, "ttlMs"), "ttlMs"))
                : Optional.empty();
        boolean hasNode = root.containsKey("ownerNode");
        boolean hasExp = root.containsKey("ownerExpiresMs");
        if (hasNode != hasExp) {
            throw new IllegalArgumentException("Heartbeat ownerNode and ownerExpiresMs must be paired");
        }
        Optional<String> ownerNode = hasNode
                ? Optional.of(requirePlainId(requireString(root, "ownerNode"), "ownerNode"))
                : Optional.empty();
        Optional<Long> ownerExp = hasExp
                ? Optional.of(parsePositiveLong(requireString(root, "ownerExpiresMs"), "ownerExpiresMs"))
                : Optional.empty();
        return new HeartbeatFrame(v, connId, epoch, revision, load, nonce, ttlMs, ownerNode, ownerExp);
    }

    /** Decodes a {@code Resume} object. */
    private static ResumeFrame decodeResume(Map<String, Object> root) {
        int v = requireWireVersion(root);
        String connId = requirePlainId(requireString(root, "connectionId"), "connectionId");
        long epoch = parsePositiveLong(requireString(root, "epoch"), "epoch");
        List<Ack> streams = decodeAckList(requireList(root, "streams"));
        validateSortedDistinctAcks(streams);
        long revision = parsePositiveLong(requireString(root, "revision"), "revision");
        return new ResumeFrame(v, connId, epoch, streams, revision);
    }

    /** Decodes a {@code Snapshot} object. */
    private static SnapshotFrame decodeSnapshot(Map<String, Object> root) {
        int v = requireWireVersion(root);
        String connId = requirePlainId(requireString(root, "connectionId"), "connectionId");
        long epoch = parsePositiveLong(requireString(root, "epoch"), "epoch");
        long revision = parsePositiveLong(requireString(root, "revision"), "revision");
        List<Ack> streams = decodeAckList(requireList(root, "streams"));
        boolean refreshRequired = requireBoolean(root, "refreshRequired");
        if (refreshRequired && !streams.isEmpty()) {
            throw new IllegalArgumentException("Snapshot refreshRequired=true forbids stream list");
        }
        validateSortedDistinctAcks(streams);
        return new SnapshotFrame(v, connId, epoch, revision, streams, refreshRequired);
    }

    /** Decodes a {@code TransferOffer} object. */
    private static TransferOfferFrame decodeTransferOffer(Map<String, Object> root) {
        int v = requireWireVersion(root);
        String connId = requirePlainId(requireString(root, "connectionId"), "connectionId");
        long epoch = parsePositiveLong(requireString(root, "epoch"), "epoch");
        String dir = requireString(root, "direction");
        if (!"up".equals(dir)) {
            throw new IllegalArgumentException("TransferOffer direction must be up");
        }
        TransferOffer offer = decodeTransferOfferFields(root);
        return new TransferOfferFrame(v, connId, epoch, dir, offer);
    }

    /** Decodes a {@code TransferReady} object. */
    private static TransferReadyFrame decodeTransferReady(Map<String, Object> root) {
        int v = requireWireVersion(root);
        String connId = requirePlainId(requireString(root, "connectionId"), "connectionId");
        long epoch = parsePositiveLong(requireString(root, "epoch"), "epoch");
        String dir = requireString(root, "direction");
        if (!"up".equals(dir)) {
            throw new IllegalArgumentException("TransferReady direction must be up");
        }
        TransferOffer offer = decodeTransferOfferFields(root);
        long partBytes = parsePositiveLong(requireString(root, "partBytes"), "partBytes");
        return new TransferReadyFrame(v, connId, epoch, dir, offer, partBytes);
    }

    /** Decodes shared {@link TransferOffer} fields from a wire frame object. */
    private static TransferOffer decodeTransferOfferFields(Map<String, Object> root) {
        String reqId = requireString(root, "requestId");
        String transferId = requireString(root, "transferId");
        TransferOffer.Direction dirBytes = TransferOffer.Direction.valueOf(requireString(root, "directionOfBytes"));
        long length = parseNonNegativeLong(requireString(root, "length"), "length");
        String digest = requireString(root, "digest");
        long expiresMs = parsePositiveLong(requireString(root, "expiresMs"), "expiresMs");
        String grantRef = requireString(root, "grantRef");
        return new TransferOffer(reqId, transferId, dirBytes, length, digest, expiresMs, grantRef);
    }

    /** Decodes an {@link Endpoint} JSON object. */
    private static Endpoint decodeEndpoint(Map<String, Object> obj) {
        return new Endpoint(
                requireString(obj, "deviceId"),
                requireString(obj, "applicationId"),
                requireString(obj, "instanceId"));
    }

    /** Decodes a {@link Capability} JSON object. */
    private static Capability decodeCapability(Map<String, Object> obj) {
        return new Capability(
                requireString(obj, "service"),
                requireString(obj, "methodId"),
                requireInt(obj, "version", 1, 65_535),
                requireString(obj, "scope"),
                requireInt(obj, "maxParallel", 1, 65_535),
                requireBoolean(obj, "progress"),
                requireBoolean(obj, "cancellable"),
                requireString(obj, "inputSchema"),
                requireString(obj, "outputSchema"));
    }

    /** Decodes an array of {@link Ack} JSON objects bounded to 64 items. */
    private static List<Ack> decodeAckList(List<Object> raw) {
        if (raw.size() > MAX_RESUME_STREAMS) {
            throw new IllegalArgumentException("Ack stream list exceeds 64 entries");
        }
        List<Ack> acks = new ArrayList<>(raw.size());
        for (Object item : raw) {
            if (!(item instanceof Map<?, ?> m)) {
                throw new IllegalArgumentException("Ack entry must be a JSON object");
            }
            Map<String, Object> obj = asStringMap(m);
            acks.add(new Ack(
                    requireString(obj, "streamId"),
                    parseNonNegativeLong(requireString(obj, "through"), "through")));
        }
        return List.copyOf(acks);
    }

    /** Validates that stream IDs in {@code acks} are strictly ascending in unsigned ASCII order. */
    private static void validateSortedDistinctAcks(List<Ack> acks) {
        if (acks.size() > MAX_RESUME_STREAMS) {
            throw new IllegalArgumentException("Stream count exceeds 64");
        }
        for (int i = 1; i < acks.size(); i++) {
            if (acks.get(i - 1).streamId().compareTo(acks.get(i).streamId()) >= 0) {
                throw new IllegalArgumentException("Stream IDs must be strictly sorted and distinct");
            }
        }
    }

    /** Writes an {@link Endpoint} JSON object in canonical field order. */
    private static void writeEndpoint(ByteArrayOutputStream out, Endpoint ep) {
        out.write('{');
        writeField(out, "deviceId", ep.deviceId(), true);
        writeField(out, "applicationId", ep.applicationId(), false);
        writeField(out, "instanceId", ep.instanceId(), false);
        out.write('}');
    }

    /** Writes a {@link Capability} JSON object in canonical field order. */
    private static void writeCapability(ByteArrayOutputStream out, Capability c) {
        out.write('{');
        writeField(out, "service", c.service(), true);
        writeField(out, "methodId", c.methodId(), false);
        writeIntField(out, "version", c.version(), false);
        writeField(out, "scope", c.scope(), false);
        writeIntField(out, "maxParallel", c.maxParallel(), false);
        writeBoolField(out, "progress", c.progress(), false);
        writeBoolField(out, "cancellable", c.cancellable(), false);
        writeField(out, "inputSchema", c.inputSchema(), false);
        writeField(out, "outputSchema", c.outputSchema(), false);
        out.write('}');
    }

    /** Writes a JSON array of {@link Ack} objects. */
    private static void writeAckArray(ByteArrayOutputStream out, List<Ack> acks) {
        out.write('[');
        for (int i = 0; i < acks.size(); i++) {
            if (i > 0) {
                out.write(',');
            }
            Ack ack = acks.get(i);
            out.write('{');
            writeField(out, "streamId", ack.streamId(), true);
            writeField(out, "through", Long.toString(ack.through()), false);
            out.write('}');
        }
        out.write(']');
    }

    /** Writes a string JSON field with optional leading comma. */
    private static void writeField(ByteArrayOutputStream out, String name, String value, boolean first) {
        if (!first) {
            out.write(',');
        }
        writeQuoted(out, name);
        out.write(':');
        writeQuoted(out, value);
    }

    /** Writes an integer JSON field with optional leading comma. */
    private static void writeIntField(ByteArrayOutputStream out, String name, int value, boolean first) {
        if (!first) {
            out.write(',');
        }
        writeQuoted(out, name);
        out.write(':');
        byte[] digits = Integer.toString(value).getBytes(StandardCharsets.US_ASCII);
        out.write(digits, 0, digits.length);
    }

    /** Writes a boolean JSON field with optional leading comma. */
    private static void writeBoolField(ByteArrayOutputStream out, String name, boolean value, boolean first) {
        if (!first) {
            out.write(',');
        }
        writeQuoted(out, name);
        out.write(':');
        byte[] lit = (value ? "true" : "false").getBytes(StandardCharsets.US_ASCII);
        out.write(lit, 0, lit.length);
    }

    /** Writes a canonical DEV-C01 JSON string (literal UTF-8 except quote, backslash and U+0000..001F). */
    private static void writeQuoted(ByteArrayOutputStream out, String text) {
        validateScalarUnicode(text, "jsonString");
        out.write('"');
        int len = text.length();
        for (int i = 0; i < len; i++) {
            char c = text.charAt(i);
            if (c == '"') {
                out.write('\\');
                out.write('"');
            } else if (c == '\\') {
                out.write('\\');
                out.write('\\');
            } else if (c < 0x20) {
                byte[] esc = String.format("\\u%04x", (int) c).getBytes(StandardCharsets.US_ASCII);
                out.write(esc, 0, esc.length);
            } else if (Character.isHighSurrogate(c)) {
                byte[] utf8 = text.substring(i, i + 2).getBytes(StandardCharsets.UTF_8);
                out.write(utf8, 0, utf8.length);
                i++;
            } else if (c < 0x80) {
                out.write(c);
            } else {
                byte[] utf8 = Character.toString(c).getBytes(StandardCharsets.UTF_8);
                out.write(utf8, 0, utf8.length);
            }
        }
        out.write('"');
    }

    /** Validates strict UTF-8 decoding with malformed/unmappable reporting. */
    private static void validateStrictUtf8(byte[] bytes) {
        try {
            CharBuffer ignored = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes));
            if (ignored.length() == 0) {
                throw new IllegalArgumentException("Empty UTF-8 payload");
            }
        } catch (CharacterCodingException ex) {
            throw new IllegalArgumentException("Malformed UTF-8 sequence");
        }
    }

    /** Validates that every UTF-16 code unit in {@code text} is a valid Unicode scalar value. */
    public static void validateScalarUnicode(String text, String field) {
        Objects.requireNonNull(text, field);
        int len = text.length();
        for (int i = 0; i < len; i++) {
            char c = text.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= len || !Character.isLowSurrogate(text.charAt(i + 1))) {
                    throw new IllegalArgumentException(field + " contains unpaired high surrogate");
                }
                i++;
            } else if (Character.isLowSurrogate(c)) {
                throw new IllegalArgumentException(field + " contains unpaired low surrogate");
            }
        }
    }

    /** Validates {@code v == 1} in a post-registration envelope. */
    private static int requireWireVersion(Map<String, Object> root) {
        int v = requireInt(root, "v", WIRE_VERSION, WIRE_VERSION);
        if (v != WIRE_VERSION) {
            throw new IllegalArgumentException("Unsupported wire version");
        }
        return v;
    }

    /** Extracts a required string field from a decoded object map. */
    private static String requireString(Map<String, Object> map, String key) {
        Object val = map.get(key);
        if (!(val instanceof String s)) {
            throw new IllegalArgumentException("Missing or non-string field: " + key);
        }
        return s;
    }

    /** Extracts a required bounded integer field from a decoded object map. */
    private static int requireInt(Map<String, Object> map, String key, int min, int max) {
        Object val = map.get(key);
        if (!(val instanceof Long l) || l < min || l > max) {
            throw new IllegalArgumentException("Invalid integer field: " + key);
        }
        return l.intValue();
    }

    /** Extracts a required boolean field from a decoded object map. */
    private static boolean requireBoolean(Map<String, Object> map, String key) {
        Object val = map.get(key);
        if (!(val instanceof Boolean b)) {
            throw new IllegalArgumentException("Missing or non-boolean field: " + key);
        }
        return b;
    }

    /** Extracts a required nested object from a decoded object map. */
    private static Map<String, Object> requireObject(Map<String, Object> map, String key) {
        Object val = map.get(key);
        if (!(val instanceof Map<?, ?> m)) {
            throw new IllegalArgumentException("Missing or non-object field: " + key);
        }
        return asStringMap(m);
    }

    /** Extracts a required list from a decoded object map. */
    @SuppressWarnings("unchecked")
    private static List<Object> requireList(Map<String, Object> map, String key) {
        Object val = map.get(key);
        if (!(val instanceof List<?> list)) {
            throw new IllegalArgumentException("Missing or non-array field: " + key);
        }
        return (List<Object>) list;
    }

    /** Casts a parsed map with verified string keys. */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> asStringMap(Map<?, ?> raw) {
        return (Map<String, Object>) raw;
    }

    /** Parses a strict nonnegative Wire v1 decimal long string. */
    public static long parseNonNegativeLong(String text, String field) {
        Objects.requireNonNull(text, field);
        int len = text.length();
        if (len == 0 || len > 19) {
            throw new IllegalArgumentException(field + " invalid decimal long");
        }
        if (len > 1 && text.charAt(0) == '0') {
            throw new IllegalArgumentException(field + " leading zero forbidden");
        }
        long acc = 0L;
        for (int i = 0; i < len; i++) {
            char c = text.charAt(i);
            if (c < '0' || c > '9') {
                throw new IllegalArgumentException(field + " non-digit character");
            }
            int d = c - '0';
            if (acc > (Long.MAX_VALUE - d) / 10L) {
                throw new IllegalArgumentException(field + " long overflow");
            }
            acc = acc * 10L + d;
        }
        return acc;
    }

    /** Parses a strict positive Wire v1 decimal long string. */
    public static long parsePositiveLong(String text, String field) {
        long v = parseNonNegativeLong(text, field);
        if (v <= 0L) {
            throw new IllegalArgumentException(field + " must be positive");
        }
        return v;
    }

    /** Validates {@code direction} is {@code "up"} or {@code "down"}. */
    private static String validateDirection(String dir) {
        if (!"up".equals(dir) && !"down".equals(dir)) {
            throw new IllegalArgumentException("direction must be up or down");
        }
        return dir;
    }

    /** Validates a plain Wire v1 identifier {@code [A-Za-z0-9_-]{1,128}}. */
    public static String requirePlainId(String value, String field) {
        Objects.requireNonNull(value, field);
        if (value.isEmpty() || value.length() > MAX_NAME_CHARS) {
            throw new IllegalArgumentException(field + " length out of range");
        }
        for (int i = 0; i < value.length(); i++) {
            if (!isPlainIdChar(value.charAt(i))) {
                throw new IllegalArgumentException(field + " invalid character");
            }
        }
        return value;
    }

    /** Validates a dotted Wire v1 identifier {@code [A-Za-z0-9._-]{1,128}}. */
    public static String requireDottedId(String value, String field) {
        Objects.requireNonNull(value, field);
        if (value.isEmpty() || value.length() > MAX_NAME_CHARS) {
            throw new IllegalArgumentException(field + " length out of range");
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (!isPlainIdChar(c) && c != '.') {
                throw new IllegalArgumentException(field + " invalid character");
            }
        }
        return value;
    }

    /** Checks plain identifier ASCII membership. */
    private static boolean isPlainIdChar(char c) {
        return (c >= 'A' && c <= 'Z')
                || (c >= 'a' && c <= 'z')
                || (c >= '0' && c <= '9')
                || c == '_'
                || c == '-';
    }

    /** Validates an inclusive integer range. */
    private static int requireRange(int value, int min, int max, String field) {
        if (value < min || value > max) {
            throw new IllegalArgumentException(field + " out of range");
        }
        return value;
    }

    /** Validates a strictly positive long value. */
    private static long requirePositive(long value, String field) {
        if (value <= 0L) {
            throw new IllegalArgumentException(field + " must be positive");
        }
        return value;
    }

    /** Validates a nonnegative long value. */
    private static long requireNonNegative(long value, String field) {
        if (value < 0L) {
            throw new IllegalArgumentException(field + " must be nonnegative");
        }
        return value;
    }

    /** Writes a 4-byte unsigned big-endian length-prefixed UTF-8 string. */
    private static void writeFramedUtf8(ByteArrayOutputStream out, String value) {
        writeFramedBytes(out, value.getBytes(StandardCharsets.UTF_8));
    }

    /** Writes a 4-byte unsigned big-endian length-prefixed byte array. */
    private static void writeFramedBytes(ByteArrayOutputStream out, byte[] bytes) {
        int len = bytes.length;
        out.write((len >>> 24) & 0xFF);
        out.write((len >>> 16) & 0xFF);
        out.write((len >>> 8) & 0xFF);
        out.write(len & 0xFF);
        out.write(bytes, 0, len);
    }
}
