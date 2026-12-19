package io.github.izuloom.korda.signalr;

import java.util.List;
import java.util.Optional;

/**
 * Built-in explicit {@link HubCodec} factories for primitive, binary, nullable, and sequence values.
 */
public final class HubCodecs {

    /** Prevents external instantiation of this utility class. */
    private HubCodecs() {}

    /**
     * Returns a passthrough codec that preserves every {@link HubValue}, including {@link HubValue.Null#INSTANCE}.
     *
     * @return reusable value codec
     */
    public static HubCodec<HubValue> value() {
        throw new UnsupportedOperationException("Not yet implemented");
    }

    /**
     * Returns a codec for {@link HubValue.Text} values.
     *
     * @return reusable text codec
     */
    public static HubCodec<String> text() {
        throw new UnsupportedOperationException("Not yet implemented");
    }

    /**
     * Returns a codec for {@link HubValue.Bool} values.
     *
     * @return reusable boolean codec
     */
    public static HubCodec<Boolean> bool() {
        throw new UnsupportedOperationException("Not yet implemented");
    }

    /**
     * Returns a codec for exact signed 32-bit integer {@link HubValue.Int} values.
     *
     * @return reusable 32-bit integer codec
     */
    public static HubCodec<Integer> int32() {
        throw new UnsupportedOperationException("Not yet implemented");
    }

    /**
     * Returns a codec for exact signed 64-bit integer {@link HubValue.Int} values.
     *
     * @return reusable 64-bit integer codec
     */
    public static HubCodec<Long> int64() {
        throw new UnsupportedOperationException("Not yet implemented");
    }

    /**
     * Returns a codec for {@link HubValue.Binary} values and canonical standard padded Base64 {@link HubValue.Text}.
     *
     * @return reusable binary codec
     */
    public static HubCodec<byte[]> binary() {
        throw new UnsupportedOperationException("Not yet implemented");
    }

    /**
     * Returns a codec mapping {@link HubValue.Null#INSTANCE} to {@link Optional#empty()} and delegating non-null
     * values to {@code element}.
     *
     * @param <T> underlying non-null element type
     * @param element non-null element codec that must not be {@link #value()} or another nullable codec
     * @return reusable nullable codec
     * @throws NullPointerException if {@code element} is null
     * @throws IllegalArgumentException if {@code element} is {@link #value()} or another nullable codec
     */
    public static <T> HubCodec<Optional<T>> nullable(HubCodec<T> element) {
        throw new UnsupportedOperationException("Not yet implemented");
    }

    /**
     * Returns a codec mapping {@link HubValue.Sequence} elements in order using {@code element}.
     *
     * @param <T> element type
     * @param element non-null element codec
     * @return reusable sequence codec
     * @throws NullPointerException if {@code element} is null
     */
    public static <T> HubCodec<List<T>> list(HubCodec<T> element) {
        throw new UnsupportedOperationException("Not yet implemented");
    }
}
