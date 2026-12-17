package io.github.izuloom.korda.device.internal;

import io.github.izuloom.korda.device.Capability;
import io.github.izuloom.korda.device.DeviceException;
import io.github.izuloom.korda.device.Dispatch;
import io.github.izuloom.korda.device.Endpoint;
import io.github.izuloom.korda.device.Lease;
import io.github.izuloom.korda.device.Manifest;
import io.github.izuloom.korda.device.Problem;
import io.github.izuloom.korda.device.Selection;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Pure DEV-C01 canonical digest, reservation key, hop and route selection helpers.
 */
public final class IntentDigest {
    /** Prevents instantiation of this stateless digest utility. */
    private IntentDigest() {}

    /**
     * Builds the exact eight-field length-prefixed preimage for the DEV-C01 dispatch digest.
     *
     * <p>Fields in order are UTF-8 subject, device ID, application ID, instance ID, service,
     * method ID, ASCII decimal method version and exact decoded input bytes, each prefixed by its
     * 4-byte unsigned big-endian byte length.
     *
     * @param subject authenticated subject ID
     * @param target resolved target endpoint
     * @param method invoked capability
     * @param input exact decoded UTF-8 JSON input bytes
     * @return freshly allocated preimage byte array
     */
    public static byte[] dispatchPreimage(String subject, Endpoint target, Capability method, byte[] input) {
        FieldLimits.requirePlainId(subject, "subject");
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(method, "method");
        Objects.requireNonNull(input, "input");
        ByteArrayOutputStream out = new ByteArrayOutputStream(128 + input.length);
        writeFramedUtf8(out, subject);
        writeFramedUtf8(out, target.deviceId());
        writeFramedUtf8(out, target.applicationId());
        writeFramedUtf8(out, target.instanceId());
        writeFramedUtf8(out, method.service());
        writeFramedUtf8(out, method.methodId());
        writeFramedUtf8(out, Integer.toString(method.version()));
        writeFramedBytes(out, input);
        return out.toByteArray();
    }

    /**
     * Computes the lowercase 64-character SHA-256 dispatch digest over the eight DEV-C01 fields.
     *
     * @param subject authenticated subject ID
     * @param target resolved target endpoint
     * @param method invoked capability
     * @param input exact decoded UTF-8 JSON input bytes
     * @return lowercase 64-character SHA-256 hex string
     */
    public static String dispatchDigest(String subject, Endpoint target, Capability method, byte[] input) {
        return sha256Hex(dispatchPreimage(subject, target, method, input));
    }

    /**
     * Builds the exact three-field length-prefixed preimage for a DEV-C01 reservation key over
     * tenant, subject and idempotency key.
     *
     * @param tenant authenticated tenant ID
     * @param subject authenticated subject ID
     * @param idempotencyKey stable effect idempotency key
     * @return freshly allocated preimage byte array
     */
    public static byte[] reservationKeyPreimage(String tenant, String subject, String idempotencyKey) {
        FieldLimits.requirePlainId(tenant, "tenant");
        FieldLimits.requirePlainId(subject, "subject");
        FieldLimits.requirePlainId(idempotencyKey, "idempotencyKey");
        ByteArrayOutputStream out = new ByteArrayOutputStream(64);
        writeFramedUtf8(out, tenant);
        writeFramedUtf8(out, subject);
        writeFramedUtf8(out, idempotencyKey);
        return out.toByteArray();
    }

    /**
     * Computes the lowercase 64-character SHA-256 reservation key handle over length-framed tenant,
     * subject and idempotency key.
     *
     * @param tenant authenticated tenant ID
     * @param subject authenticated subject ID
     * @param idempotencyKey stable effect idempotency key
     * @return lowercase 64-character SHA-256 hex string
     */
    public static String reservationKey(String tenant, String subject, String idempotencyKey) {
        return sha256Hex(reservationKeyPreimage(tenant, subject, idempotencyKey));
    }

    /**
     * Computes the lowercase 64-character SHA-256 digest of exact raw bytes.
     *
     * @param bytes input bytes
     * @return lowercase 64-character SHA-256 hex string
     */
    public static String sha256Hex(byte[] bytes) {
        Objects.requireNonNull(bytes, "bytes");
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", ex);
        }
    }

    /**
     * Validates that {@code hops} is {@code 0} (ingress) or {@code 1} (authenticated relay).
     *
     * @param hops hop count to validate
     * @return validated hop count
     * @throws IllegalArgumentException if {@code hops} is not {@code 0} or {@code 1}
     */
    public static int requireValidHops(int hops) {
        if (hops != 0 && hops != 1) {
            throw new IllegalArgumentException("hops must be 0 or 1");
        }
        return hops;
    }

    /**
     * Produces the next-hop {@link Dispatch} for a single authorized gateway relay, or throws a
     * retryable {@link DeviceException} with {@code STALE_ROUTE} if the dispatch already relayed.
     *
     * @param request current dispatch
     * @return dispatch with {@code hops = 1}
     * @throws DeviceException with {@code STALE_ROUTE} when {@code request.hops() >= 1}
     */
    public static Dispatch advanceRelayHop(Dispatch request) {
        Objects.requireNonNull(request, "request");
        if (request.hops() >= 1) {
            throw new DeviceException(new Problem(
                    "STALE_ROUTE",
                    "Relay hop limit exceeded",
                    true,
                    FieldLimits.DEFAULT_RETRY_AFTER_MS,
                    request.options().traceId()));
        }
        return new Dispatch(
                request.caller(),
                request.target(),
                request.method(),
                request.options(),
                request.digest(),
                request.input(),
                1);
    }

    /**
     * Validates the {@link Selection} and {@code origin} pairing before route resolution.
     *
     * <p>{@link Selection.Mode#LOCAL} requires a present origin lease; {@link Selection.Mode#FIXED}
     * and {@link Selection.Mode#AUTO} require an absent origin lease.
     *
     * @param choice route selection request
     * @param origin optional authenticated origin lease
     * @throws NullPointerException if {@code choice} or {@code origin} is null
     * @throws IllegalArgumentException if origin presence mismatches {@code choice.mode()}
     */
    public static void validateRouteInput(Selection choice, Optional<Lease> origin) {
        Objects.requireNonNull(choice, "choice");
        Objects.requireNonNull(origin, "origin");
        if (choice.mode() == Selection.Mode.LOCAL) {
            if (origin.isEmpty()) {
                throw new IllegalArgumentException("LOCAL selection requires an authenticated origin lease");
            }
        } else if (origin.isPresent()) {
            throw new IllegalArgumentException(choice.mode() + " selection forbids an origin lease");
        }
    }

    /**
     * Selects the lexically first authorized endpoint matching the complete {@code requirement}
     * under unsigned ASCII {@code (deviceId, applicationId, instanceId)} ordering.
     *
     * @param eligibleManifests live authorized manifests
     * @param requirement exact capability required
     * @return first matching endpoint, or empty if no candidate matches
     */
    public static Optional<Endpoint> selectAutoEndpoint(List<Manifest> eligibleManifests, Capability requirement) {
        Objects.requireNonNull(eligibleManifests, "eligibleManifests");
        Objects.requireNonNull(requirement, "requirement");
        Endpoint best = null;
        for (Manifest manifest : eligibleManifests) {
            if (manifest != null && manifest.methods().contains(requirement)) {
                Endpoint candidate = manifest.instance();
                if (best == null || FieldLimits.compareEndpoints(candidate, best) < 0) {
                    best = candidate;
                }
            }
        }
        return Optional.ofNullable(best);
    }

    /**
     * Writes a UTF-8 string prefixed by its 4-byte unsigned big-endian byte length.
     *
     * @param out target byte buffer
     * @param value UTF-8 string to write
     */
    private static void writeFramedUtf8(ByteArrayOutputStream out, String value) {
        writeFramedBytes(out, value.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Writes raw bytes prefixed by a 4-byte unsigned big-endian byte length.
     *
     * @param out target byte buffer
     * @param bytes raw byte content
     */
    private static void writeFramedBytes(ByteArrayOutputStream out, byte[] bytes) {
        int len = bytes.length;
        out.write((len >>> 24) & 0xFF);
        out.write((len >>> 16) & 0xFF);
        out.write((len >>> 8) & 0xFF);
        out.write(len & 0xFF);
        out.write(bytes, 0, len);
    }
}
