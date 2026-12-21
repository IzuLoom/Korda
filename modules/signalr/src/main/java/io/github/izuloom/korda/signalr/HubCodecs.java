package io.github.izuloom.korda.signalr;

import io.github.izuloom.korda.signalr.internal.binding.BuiltinCodecs;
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
        return BuiltinCodecs.value();
    }

    /**
     * Returns a codec for {@link HubValue.Text} values.
     *
     * @return reusable text codec
     */
    public static HubCodec<String> text() {
        return BuiltinCodecs.text();
    }

    /**
     * Returns a codec for {@link HubValue.Bool} values.
     *
     * @return reusable boolean codec
     */
    public static HubCodec<Boolean> bool() {
        return BuiltinCodecs.bool();
    }

    /**
     * Returns a codec for exact signed 32-bit integer {@link HubValue.Int} values.
     *
     * @return reusable 32-bit integer codec
     */
    public static HubCodec<Integer> int32() {
        return BuiltinCodecs.int32();
    }

    /**
     * Returns a codec for exact signed 64-bit integer {@link HubValue.Int} values.
     *
     * @return reusable 64-bit integer codec
     */
    public static HubCodec<Long> int64() {
        return BuiltinCodecs.int64();
    }

    /**
     * Returns a codec for {@link HubValue.Binary} values and canonical standard padded Base64 {@link HubValue.Text}.
     * Encoding snapshots the caller's bytes. Each decode returns an independent array. Noncanonical text,
     * including omitted required padding or nonzero unused bits, fails with {@link IllegalArgumentException}.
     *
     * @return reusable binary codec
     */
    public static HubCodec<byte[]> binary() {
        return BuiltinCodecs.binary();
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
        return BuiltinCodecs.nullable(element);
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
        return BuiltinCodecs.list(element);
    }
}
