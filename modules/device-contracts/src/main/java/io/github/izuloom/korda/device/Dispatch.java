package io.github.izuloom.korda.device;

import io.github.izuloom.korda.device.internal.FieldLimits;
import io.github.izuloom.korda.device.internal.IntentDigest;

import java.util.Arrays;
import java.util.Objects;

/**
 * Trusted node dispatch record binding verified identity, target, capability, call options,
 * canonical eight-field SHA-256 dispatch digest, copied UTF-8 JSON input bytes and relay hop count.
 *
 * <p>{@code hops} must be {@code 0} on the originating node or {@code 1} after a single
 * authenticated gateway relay. Byte arrays are defensively copied on entry and access and compared
 * by content.
 *
 * <p>Compute {@code digest} with SHA-256 over the following fields in order. Encode the caller's
 * subject, target device ID, application ID, instance ID, service, method ID and decimal method
 * version as UTF-8. Append the exact input bytes as field eight. Prefix each of the eight fields
 * with its own four-byte big-endian byte count. Encode the digest as lowercase hex.
 * Preserve the original input bytes when observing or forwarding the same operation, since even
 * a whitespace change in JSON changes the digest. Delivery options and epoch are excluded.
 *
 * @param caller verified invoking principal
 * @param target resolved fixed target endpoint
 * @param method exact authorized capability
 * @param options call options carrying attempt ID, idempotency key, deadline, trace and grant ref
 * @param digest lowercase 64-character SHA-256 dispatch digest verified against the copied input
 * @param input bounded UTF-8 JSON object input bytes (up to 32768 bytes)
 * @param hops relay hop count, strictly {@code 0} or {@code 1}
 */
public record Dispatch(
        Principal caller,
        Endpoint target,
        Capability method,
        CallOptions options,
        String digest,
        byte[] input,
        int hops) {
    /**
     * Copies and validates the bounded UTF-8 JSON input, verifies {@code hops} and checks that
     * {@code digest} matches the canonical DEV-C01 eight-field SHA-256 dispatch digest.
     *
     * @throws NullPointerException if any reference component is null
     * @throws IllegalArgumentException if {@code input} is invalid, {@code hops} is not 0 or 1, or
     *     {@code digest} does not match the computed canonical dispatch digest
     */
    public Dispatch {
        Objects.requireNonNull(caller, "caller");
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(method, "method");
        Objects.requireNonNull(options, "options");
        FieldLimits.requireSha256Hex(digest, "digest");
        input = FieldLimits.copyAndValidateJsonPayload(input, "input");
        IntentDigest.requireValidHops(hops);
        String expected = IntentDigest.dispatchDigest(caller.subject(), target, method, input);
        if (!expected.equals(digest)) {
            throw new IllegalArgumentException("Dispatch digest does not match canonical eight-field input digest");
        }
    }

    /**
     * Returns a sanitized type-name representation omitting identities, grants and payload bytes.
     *
     * @return {@code "Dispatch"}
     */
    @Override
    public final String toString() {
        return "Dispatch";
    }

    /**
     * Computes a hash code from all fields using content-based hashing for {@code input}.
     *
     * @return hash code consistent with {@link #equals(Object)}
     */
    @Override
    public final int hashCode() {
        int result = Objects.hash(caller, target, method, options, digest, hops);
        result = 31 * result + Arrays.hashCode(input);
        return result;
    }

    /**
     * Compares all fields of this dispatch, comparing {@code input} bytes by content.
     *
     * @param other candidate object for equality comparison
     * @return {@code true} if {@code other} is a {@code Dispatch} with identical values and bytes
     */
    @Override
    public final boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof Dispatch that)) {
            return false;
        }
        return hops == that.hops
                && caller.equals(that.caller)
                && target.equals(that.target)
                && method.equals(that.method)
                && options.equals(that.options)
                && digest.equals(that.digest)
                && Arrays.equals(input, that.input);
    }

    /**
     * Returns the verified invoking principal.
     *
     * @return invoking principal
     */
    @Override
    public Principal caller() {
        return caller;
    }

    /**
     * Returns the resolved fixed target endpoint.
     *
     * @return target endpoint
     */
    @Override
    public Endpoint target() {
        return target;
    }

    /**
     * Returns the exact authorized capability descriptor.
     *
     * @return invoked capability
     */
    @Override
    public Capability method() {
        return method;
    }

    /**
     * Returns the invocation call options.
     *
     * @return call options
     */
    @Override
    public CallOptions options() {
        return options;
    }

    /**
     * Returns the verified lowercase 64-character SHA-256 dispatch digest.
     *
     * @return canonical dispatch digest
     */
    @Override
    public String digest() {
        return digest;
    }

    /**
     * Returns a freshly copied byte array of the validated UTF-8 JSON input payload.
     *
     * @return defensive copy of input payload bytes
     */
    @Override
    public byte[] input() {
        return input.clone();
    }

    /**
     * Returns the relay hop count ({@code 0} or {@code 1}).
     *
     * @return hop count
     */
    @Override
    public int hops() {
        return hops;
    }
}
