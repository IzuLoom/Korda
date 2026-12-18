package io.github.izuloom.korda.mcp.device.internal;

import io.github.izuloom.korda.device.Capability;
import io.github.izuloom.korda.device.Endpoint;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;

/**
 * Pure eight-field DEV-C01 dispatch digest and canonical output SHA-256 helper for
 * {@code mcp-device}.
 */
public final class DispatchDigest {

    /** Prevents instantiation of this static digest utility. */
    private DispatchDigest() {}

    /**
     * Builds the exact eight-field length-prefixed preimage per DEV-C01 using four-byte unsigned
     * big-endian byte lengths over subject, target endpoint triple, capability service/method/version
     * and canonical {@code DeviceInput} UTF-8 bytes.
     *
     * @param subject authenticated subject reference
     * @param target resolved target endpoint
     * @param capability invoked {@code mcp.invoke} capability
     * @param canonicalInputBytes exact canonical UTF-8 {@code DeviceInput} bytes
     * @return framed preimage bytes (122 bytes for the {@code r1/v1} {@code s1} fixture)
     */
    public static byte[] preimage(
            String subject, Endpoint target, Capability capability, byte[] canonicalInputBytes) {
        Objects.requireNonNull(subject, "subject");
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(capability, "capability");
        Objects.requireNonNull(canonicalInputBytes, "canonicalInputBytes");
        ByteArrayOutputStream out = new ByteArrayOutputStream(96 + canonicalInputBytes.length);
        writeFramedUtf8(out, subject);
        writeFramedUtf8(out, target.deviceId());
        writeFramedUtf8(out, target.applicationId());
        writeFramedUtf8(out, target.instanceId());
        writeFramedUtf8(out, capability.service());
        writeFramedUtf8(out, capability.methodId());
        writeFramedUtf8(out, Integer.toString(capability.version()));
        writeFramedBytes(out, canonicalInputBytes);
        return out.toByteArray();
    }

    /**
     * Computes the lowercase 64-character SHA-256 dispatch digest over the eight DEV-C01 fields.
     *
     * @param subject authenticated subject reference
     * @param target resolved target endpoint
     * @param capability invoked {@code mcp.invoke} capability
     * @param canonicalInputBytes exact canonical UTF-8 {@code DeviceInput} bytes
     * @return lowercase 64-hex SHA-256 digest
     */
    public static String compute(
            String subject, Endpoint target, Capability capability, byte[] canonicalInputBytes) {
        return sha256Hex(preimage(subject, target, capability, canonicalInputBytes));
    }

    /**
     * Computes the lowercase 64-character SHA-256 hex digest of raw bytes.
     *
     * @param bytes raw input bytes
     * @return lowercase 64-hex SHA-256 digest
     */
    public static String sha256Hex(byte[] bytes) {
        Objects.requireNonNull(bytes, "bytes");
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", ex);
        }
    }

    /** Writes a 4-byte unsigned big-endian length-prefixed UTF-8 string. */
    private static void writeFramedUtf8(ByteArrayOutputStream out, String value) {
        writeFramedBytes(out, value.getBytes(StandardCharsets.UTF_8));
    }

    /** Writes a 4-byte unsigned big-endian length-prefixed byte slice. */
    private static void writeFramedBytes(ByteArrayOutputStream out, byte[] bytes) {
        int len = bytes.length;
        out.write((len >>> 24) & 0xFF);
        out.write((len >>> 16) & 0xFF);
        out.write((len >>> 8) & 0xFF);
        out.write(len & 0xFF);
        out.write(bytes, 0, len);
    }
}
