package io.github.izuloom.korda.signalr;

/**
 * Explicit, synchronous, thread-safe bidirectional codec between {@link HubValue} and a Java type.
 *
 * @param <T> decoded Java value type
 */
public interface HubCodec<T> {

    /**
     * Decodes a validated {@link HubValue} into a non-null Java value.
     *
     * @param value non-null wire value to decode
     * @return decoded non-null value
     * @throws NullPointerException if {@code value} is null
     * @throws IllegalArgumentException if {@code value} does not match this codec's expected shape or bounds
     */
    T decode(HubValue value);

    /**
     * Encodes a non-null Java value into an immutable {@link HubValue}.
     *
     * @param value non-null Java value to encode
     * @return encoded non-null wire value
     * @throws NullPointerException if {@code value} is null
     * @throws IllegalArgumentException if {@code value} cannot be represented by this codec
     */
    HubValue encode(T value);
}
