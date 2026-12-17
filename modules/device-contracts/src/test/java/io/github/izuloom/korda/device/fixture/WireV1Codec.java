package io.github.izuloom.korda.device.fixture;

import io.github.izuloom.korda.device.Ack;
import io.github.izuloom.korda.device.Capability;
import io.github.izuloom.korda.device.Endpoint;
import io.github.izuloom.korda.device.Manifest;
import io.github.izuloom.korda.device.TransferOffer;
import io.github.izuloom.korda.device.internal.FieldLimits;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;

/**
 * Pure-JDK deterministic Wire v1 compact JSON writer for verifying all ten canonical DEV-C01
 * transcript and control vectors without external JSON dependencies.
 */
public final class WireV1Codec {
    /** Prevents instantiation of this stateless wire fixture encoder. */
    private WireV1Codec() {}

    /**
     * Encodes a Wire v1 {@code Register} message in canonical field order.
     *
     * @param min minimum wire version
     * @param max maximum wire version
     * @param manifest manifest carrying endpoint, methods and revision
     * @param maxBytes offered envelope ceiling in {@code 8192..65536}
     * @param resume bounded list of resume Ack hints
     * @return compact UTF-8 JSON bytes
     */
    public static byte[] encodeRegister(
            int min, int max, Manifest manifest, int maxBytes, List<Ack> resume) {
        Objects.requireNonNull(manifest, "manifest");
        Objects.requireNonNull(resume, "resume");
        StringBuilder sb = new StringBuilder(256);
        sb.append("{\"kind\":\"Register\",\"min\":").append(min)
                .append(",\"max\":").append(max)
                .append(",\"instance\":");
        appendEndpoint(sb, manifest.instance());
        sb.append(",\"maxBytes\":").append(maxBytes)
                .append(",\"revision\":\"").append(manifest.revision()).append('"')
                .append(",\"methods\":[");
        for (int i = 0; i < manifest.methods().size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            appendCapability(sb, manifest.methods().get(i));
        }
        sb.append("],\"resume\":[");
        appendAcks(sb, resume);
        sb.append("]}");
        return validateEnvelope(sb.toString());
    }

    /**
     * Encodes a Wire v1 {@code Registered} message (minimum or extended with paired owner fields).
     *
     * @param connectionId connection identifier
     * @param epoch positive fencing epoch
     * @param maxBytes negotiated max envelope size
     * @param heartbeatMs heartbeat interval in milliseconds
     * @param ttlMs lease TTL in milliseconds
     * @param revision installed manifest revision
     * @param ownerNode optional owner node (must be paired with {@code ownerExpiresMs})
     * @param ownerExpiresMs optional owner expiry timestamp (must be paired with {@code ownerNode})
     * @return compact UTF-8 JSON bytes
     */
    public static byte[] encodeRegistered(
            String connectionId,
            long epoch,
            int maxBytes,
            long heartbeatMs,
            long ttlMs,
            long revision,
            String ownerNode,
            Long ownerExpiresMs) {
        if ((ownerNode == null) != (ownerExpiresMs == null)) {
            throw new IllegalArgumentException("ownerNode and ownerExpiresMs must be supplied together");
        }
        StringBuilder sb = new StringBuilder(192);
        sb.append("{\"v\":1,\"kind\":\"Registered\",\"connectionId\":\"").append(connectionId)
                .append("\",\"epoch\":\"").append(epoch)
                .append("\",\"maxBytes\":").append(maxBytes)
                .append(",\"heartbeatMs\":\"").append(heartbeatMs)
                .append("\",\"ttlMs\":\"").append(ttlMs)
                .append("\",\"revision\":\"").append(revision).append('"');
        if (ownerNode != null) {
            sb.append(",\"ownerNode\":\"").append(ownerNode)
                    .append("\",\"ownerExpiresMs\":\"").append(ownerExpiresMs).append('"');
        }
        sb.append('}');
        return validateEnvelope(sb.toString());
    }

    /**
     * Encodes a Wire v1 {@code Invoke} message in canonical field order.
     *
     * @param connectionId connection ID
     * @param epoch fencing epoch
     * @param direction {@code "up"} or {@code "down"}
     * @param requestId attempt request ID
     * @param target resolved target endpoint
     * @param capability invoked capability
     * @param deadlineMs UTC deadline milliseconds
     * @param idempotencyKey stable effect key
     * @param traceId trace identifier
     * @param grantRef opaque grant reference
     * @param payload raw UTF-8 JSON payload bytes
     * @return compact UTF-8 JSON bytes
     */
    public static byte[] encodeInvoke(
            String connectionId,
            long epoch,
            String direction,
            String requestId,
            Endpoint target,
            Capability capability,
            long deadlineMs,
            String idempotencyKey,
            String traceId,
            String grantRef,
            byte[] payload) {
        StringBuilder sb = new StringBuilder(384);
        sb.append("{\"v\":1,\"kind\":\"Invoke\",\"connectionId\":\"").append(connectionId)
                .append("\",\"epoch\":\"").append(epoch)
                .append("\",\"direction\":\"").append(direction)
                .append("\",\"requestId\":\"").append(requestId)
                .append("\",\"target\":");
        appendEndpoint(sb, target);
        sb.append(",\"service\":\"").append(capability.service())
                .append("\",\"methodId\":\"").append(capability.methodId())
                .append("\",\"version\":").append(capability.version())
                .append(",\"deadlineMs\":\"").append(deadlineMs)
                .append("\",\"idempotencyKey\":\"").append(idempotencyKey)
                .append("\",\"traceId\":\"").append(traceId)
                .append("\",\"grantRef\":\"").append(grantRef)
                .append("\",\"payload\":\"").append(FieldLimits.encodeBase64Url(payload))
                .append("\"}");
        return validateEnvelope(sb.toString());
    }

    /**
     * Encodes a Wire v1 {@code Accepted} message in canonical field order.
     *
     * @param connectionId connection ID
     * @param epoch fencing epoch
     * @param direction {@code "up"} or {@code "down"}
     * @param requestId correlated request ID
     * @param stage reservation stage name (such as {@code "RESERVED"})
     * @return compact UTF-8 JSON bytes
     */
    public static byte[] encodeAccepted(
            String connectionId, long epoch, String direction, String requestId, String stage) {
        String json = "{\"v\":1,\"kind\":\"Accepted\",\"connectionId\":\"" + connectionId
                + "\",\"epoch\":\"" + epoch
                + "\",\"direction\":\"" + direction
                + "\",\"requestId\":\"" + requestId
                + "\",\"stage\":\"" + stage + "\"}";
        return validateEnvelope(json);
    }

    /**
     * Encodes a Wire v1 {@code Result} message in canonical field order.
     *
     * @param connectionId connection ID
     * @param epoch fencing epoch
     * @param direction {@code "up"} or {@code "down"}
     * @param requestId correlated request ID
     * @param payload raw UTF-8 JSON result payload bytes
     * @return compact UTF-8 JSON bytes
     */
    public static byte[] encodeResult(
            String connectionId, long epoch, String direction, String requestId, byte[] payload) {
        String json = "{\"v\":1,\"kind\":\"Result\",\"connectionId\":\"" + connectionId
                + "\",\"epoch\":\"" + epoch
                + "\",\"direction\":\"" + direction
                + "\",\"requestId\":\"" + requestId
                + "\",\"payload\":\"" + FieldLimits.encodeBase64Url(payload) + "\"}";
        return validateEnvelope(json);
    }

    /**
     * Encodes a Wire v1 {@code Resume} control message in canonical field order.
     *
     * @param connectionId connection ID
     * @param epoch fencing epoch
     * @param streams sorted stream Ack watermarks
     * @param revision known manifest revision
     * @return compact UTF-8 JSON bytes
     */
    public static byte[] encodeResume(String connectionId, long epoch, List<Ack> streams, long revision) {
        StringBuilder sb = new StringBuilder(192);
        sb.append("{\"v\":1,\"kind\":\"Resume\",\"connectionId\":\"").append(connectionId)
                .append("\",\"epoch\":\"").append(epoch)
                .append("\",\"streams\":[");
        appendAcks(sb, streams);
        sb.append("],\"revision\":\"").append(revision).append("\"}");
        return validateEnvelope(sb.toString());
    }

    /**
     * Encodes a Wire v1 {@code Snapshot} control message in canonical field order.
     *
     * @param connectionId connection ID
     * @param epoch fencing epoch
     * @param revision installed manifest revision
     * @param streams sorted server Ack positions
     * @param refreshRequired whether an out-of-band authorized host refresh is required
     * @return compact UTF-8 JSON bytes
     */
    public static byte[] encodeSnapshot(
            String connectionId, long epoch, long revision, List<Ack> streams, boolean refreshRequired) {
        StringBuilder sb = new StringBuilder(192);
        sb.append("{\"v\":1,\"kind\":\"Snapshot\",\"connectionId\":\"").append(connectionId)
                .append("\",\"epoch\":\"").append(epoch)
                .append("\",\"revision\":\"").append(revision)
                .append("\",\"streams\":[");
        appendAcks(sb, streams);
        sb.append("],\"refreshRequired\":").append(refreshRequired).append('}');
        return validateEnvelope(sb.toString());
    }

    /**
     * Encodes a Wire v1 {@code TransferOffer} control message in canonical field order.
     *
     * @param connectionId connection ID
     * @param epoch fencing epoch
     * @param offer transfer metadata offer
     * @return compact UTF-8 JSON bytes
     */
    public static byte[] encodeTransferOffer(String connectionId, long epoch, TransferOffer offer) {
        Objects.requireNonNull(offer, "offer");
        String json = "{\"v\":1,\"kind\":\"TransferOffer\",\"connectionId\":\"" + connectionId
                + "\",\"epoch\":\"" + epoch
                + "\",\"direction\":\"up\",\"requestId\":\"" + offer.requestId()
                + "\",\"transferId\":\"" + offer.transferId()
                + "\",\"directionOfBytes\":\"" + offer.directionOfBytes().name()
                + "\",\"length\":\"" + offer.length()
                + "\",\"digest\":\"" + offer.digest()
                + "\",\"expiresMs\":\"" + offer.expiresMs()
                + "\",\"grantRef\":\"" + offer.grantRef() + "\"}";
        return validateEnvelope(json);
    }

    /**
     * Encodes a Wire v1 {@code TransferReady} control response in canonical field order.
     *
     * @param connectionId connection ID
     * @param epoch fencing epoch
     * @param offer echoed transfer offer metadata
     * @param partBytes agreed Wire v1 part size in bytes ({@code 4194304})
     * @return compact UTF-8 JSON bytes
     */
    public static byte[] encodeTransferReady(
            String connectionId, long epoch, TransferOffer offer, long partBytes) {
        Objects.requireNonNull(offer, "offer");
        String json = "{\"v\":1,\"kind\":\"TransferReady\",\"connectionId\":\"" + connectionId
                + "\",\"epoch\":\"" + epoch
                + "\",\"direction\":\"up\",\"requestId\":\"" + offer.requestId()
                + "\",\"transferId\":\"" + offer.transferId()
                + "\",\"directionOfBytes\":\"" + offer.directionOfBytes().name()
                + "\",\"length\":\"" + offer.length()
                + "\",\"digest\":\"" + offer.digest()
                + "\",\"expiresMs\":\"" + offer.expiresMs()
                + "\",\"grantRef\":\"" + offer.grantRef()
                + "\",\"partBytes\":\"" + partBytes + "\"}";
        return validateEnvelope(json);
    }

    /**
     * Appends an {@link Endpoint} JSON object in canonical field order.
     *
     * @param sb target string builder
     * @param ep endpoint to serialize
     */
    private static void appendEndpoint(StringBuilder sb, Endpoint ep) {
        sb.append("{\"deviceId\":\"").append(ep.deviceId())
                .append("\",\"applicationId\":\"").append(ep.applicationId())
                .append("\",\"instanceId\":\"").append(ep.instanceId()).append("\"}");
    }

    /**
     * Appends a {@link Capability} JSON object in canonical field order.
     *
     * @param sb target string builder
     * @param c capability to serialize
     */
    private static void appendCapability(StringBuilder sb, Capability c) {
        sb.append("{\"service\":\"").append(c.service())
                .append("\",\"methodId\":\"").append(c.methodId())
                .append("\",\"version\":").append(c.version())
                .append(",\"scope\":\"").append(c.scope())
                .append("\",\"maxParallel\":").append(c.maxParallel())
                .append(",\"progress\":").append(c.progress())
                .append(",\"cancellable\":").append(c.cancellable())
                .append(",\"inputSchema\":\"").append(c.inputSchema())
                .append("\",\"outputSchema\":\"").append(c.outputSchema()).append("\"}");
    }

    /**
     * Appends comma-separated {@link Ack} JSON objects in canonical field order.
     *
     * @param sb target string builder
     * @param acks list of Ack records
     */
    private static void appendAcks(StringBuilder sb, List<Ack> acks) {
        for (int i = 0; i < acks.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            Ack ack = acks.get(i);
            sb.append("{\"streamId\":\"").append(ack.streamId())
                    .append("\",\"through\":\"").append(ack.through()).append("\"}");
        }
    }

    /**
     * Encodes to UTF-8 and validates against Wire v1 envelope bounds (<= 65536 bytes).
     *
     * @param json compact JSON envelope text
     * @return validated UTF-8 bytes
     */
    private static byte[] validateEnvelope(String json) {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        FieldLimits.validateJsonObjectBytes(bytes, FieldLimits.MAX_ENVELOPE_BYTES, "envelope");
        return bytes;
    }
}
