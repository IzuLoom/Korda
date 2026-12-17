package io.github.izuloom.korda.device;

/**
 * Thread-safe, deterministic UTF-8 JSON object codec bound to an opaque immutable schema ID.
 *
 * <p>Implementations must return freshly owned byte copies from {@link #encode(Object)}, validate
 * bounded non-null UTF-8 JSON payloads in {@link #decode(byte[])}, never dispatch on peer-selected
 * class names, and throw {@link IllegalArgumentException} for malformed payloads.
 *
 * @param <T> domain value type encoded and decoded by this codec
 */
public interface Codec<T> {
    /**
     * Returns the opaque immutable schema identifier matching {@code [A-Za-z0-9._-]{1,128}}.
     *
     * @return validated dotted schema identifier
     */
    String schemaId();

    /**
     * Encodes a domain value into a newly allocated canonical UTF-8 JSON object byte array.
     *
     * @param value non-null value to encode
     * @return owned UTF-8 JSON object bytes of at most 32768 bytes
     * @throws NullPointerException if {@code value} is null
     * @throws IllegalArgumentException if {@code value} cannot be encoded within Wire v1 limits
     */
    byte[] encode(T value);

    /**
     * Validates and decodes a bounded UTF-8 JSON object payload into a domain value.
     *
     * @param payload non-null UTF-8 JSON object bytes
     * @return non-null decoded domain value
     * @throws NullPointerException if {@code payload} is null
     * @throws IllegalArgumentException if {@code payload} is malformed or exceeds schema bounds
     */
    T decode(byte[] payload);
}
