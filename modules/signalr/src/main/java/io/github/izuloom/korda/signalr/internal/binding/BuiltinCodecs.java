package io.github.izuloom.korda.signalr.internal.binding;

import io.github.izuloom.korda.signalr.HubCodec;
import io.github.izuloom.korda.signalr.HubValue;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Built-in thread-safe {@link HubCodec} implementations backing {@link io.github.izuloom.korda.signalr.HubCodecs}.
 */
public final class BuiltinCodecs {

    private static final HubCodec<HubValue> VALUE = new ValueCodec();
    private static final HubCodec<String> TEXT = new TextCodec();
    private static final HubCodec<Boolean> BOOL = new BoolCodec();
    private static final HubCodec<Integer> INT32 = new Int32Codec();
    private static final HubCodec<Long> INT64 = new Int64Codec();
    private static final HubCodec<byte[]> BINARY = new BinaryCodec();

    /** Prevents instantiation of this codec factory holder. */
    private BuiltinCodecs() {}

    /**
     * Returns the singleton passthrough {@link HubValue} codec.
     *
     * @return value codec
     */
    public static HubCodec<HubValue> value() {
        return VALUE;
    }

    /**
     * Returns the singleton {@link String} text codec.
     *
     * @return text codec
     */
    public static HubCodec<String> text() {
        return TEXT;
    }

    /**
     * Returns the singleton {@link Boolean} codec.
     *
     * @return boolean codec
     */
    public static HubCodec<Boolean> bool() {
        return BOOL;
    }

    /**
     * Returns the singleton signed 32-bit integer codec.
     *
     * @return int32 codec
     */
    public static HubCodec<Integer> int32() {
        return INT32;
    }

    /**
     * Returns the singleton signed 64-bit integer codec.
     *
     * @return int64 codec
     */
    public static HubCodec<Long> int64() {
        return INT64;
    }

    /**
     * Returns the singleton binary and canonical Base64 codec.
     *
     * @return binary codec
     */
    public static HubCodec<byte[]> binary() {
        return BINARY;
    }

    /**
     * Creates a nullable codec wrapping {@code element}, rejecting {@link #value()} and nested nullable codecs.
     *
     * @param <T> underlying non-null element type
     * @param element non-null element codec
     * @return nullable codec
     */
    public static <T> HubCodec<Optional<T>> nullable(HubCodec<T> element) {
        Objects.requireNonNull(element, "element");
        if (element == VALUE || element instanceof NullableCodec<?>) {
            throw new IllegalArgumentException("Nullable codec cannot wrap value() or another nullable() codec");
        }
        return new NullableCodec<>(element);
    }

    /**
     * Creates an ordered sequence codec wrapping {@code element}.
     *
     * @param <T> element type
     * @param element non-null element codec
     * @return list codec
     */
    public static <T> HubCodec<List<T>> list(HubCodec<T> element) {
        Objects.requireNonNull(element, "element");
        return new ListCodec<>(element);
    }

    /** Passthrough codec preserving every {@link HubValue} variant including {@link HubValue.Null#INSTANCE}. */
    private static final class ValueCodec implements HubCodec<HubValue> {

        /** Creates the singleton value codec. */
        private ValueCodec() {}

        /**
         * Returns {@code value} unchanged after null verification.
         *
         * @param value non-null hub value
         * @return same {@code value}
         */
        @Override
        public HubValue decode(HubValue value) {
            return Objects.requireNonNull(value, "value");
        }

        /**
         * Returns {@code value} unchanged after null verification.
         *
         * @param value non-null hub value
         * @return same {@code value}
         */
        @Override
        public HubValue encode(HubValue value) {
            return Objects.requireNonNull(value, "value");
        }
    }

    /** Codec mapping {@link HubValue.Text} to and from Unicode scalar strings. */
    private static final class TextCodec implements HubCodec<String> {

        /** Creates the singleton text codec. */
        private TextCodec() {}

        /**
         * Decodes a {@link HubValue.Text} into its string value.
         *
         * @param value wire value
         * @return decoded string
         */
        @Override
        public String decode(HubValue value) {
            Objects.requireNonNull(value, "value");
            if (value instanceof HubValue.Text text) {
                return text.value();
            }
            throw new IllegalArgumentException("Expected HubValue.Text");
        }

        /**
         * Encodes a Unicode scalar string into a {@link HubValue.Text}.
         *
         * @param value string to encode
         * @return encoded text value
         */
        @Override
        public HubValue encode(String value) {
            Objects.requireNonNull(value, "value");
            return new HubValue.Text(value);
        }
    }

    /** Codec mapping {@link HubValue.Bool} to and from {@link Boolean}. */
    private static final class BoolCodec implements HubCodec<Boolean> {

        /** Creates the singleton boolean codec. */
        private BoolCodec() {}

        /**
         * Decodes a {@link HubValue.Bool} into a boolean value.
         *
         * @param value wire value
         * @return decoded boolean
         */
        @Override
        public Boolean decode(HubValue value) {
            Objects.requireNonNull(value, "value");
            if (value instanceof HubValue.Bool bool) {
                return bool.value();
            }
            throw new IllegalArgumentException("Expected HubValue.Bool");
        }

        /**
         * Encodes a non-null boolean into a {@link HubValue.Bool}.
         *
         * @param value boolean to encode
         * @return encoded boolean value
         */
        @Override
        public HubValue encode(Boolean value) {
            Objects.requireNonNull(value, "value");
            return new HubValue.Bool(value);
        }
    }

    /** Codec mapping exact 32-bit signed {@link HubValue.Int} values to and from {@link Integer}. */
    private static final class Int32Codec implements HubCodec<Integer> {

        /** Creates the singleton 32-bit integer codec. */
        private Int32Codec() {}

        /**
         * Decodes a {@link HubValue.Int} if it fits exactly within signed 32-bit integer bounds.
         *
         * @param value wire value
         * @return exact signed 32-bit integer
         */
        @Override
        public Integer decode(HubValue value) {
            Objects.requireNonNull(value, "value");
            if (value instanceof HubValue.Int intVal) {
                try {
                    return intVal.value().intValueExact();
                } catch (ArithmeticException _) {
                    throw new IllegalArgumentException("Integer value out of signed 32-bit range");
                }
            }
            throw new IllegalArgumentException("Expected HubValue.Int");
        }

        /**
         * Encodes a non-null integer into a {@link HubValue.Int}.
         *
         * @param value integer to encode
         * @return encoded integer value
         */
        @Override
        public HubValue encode(Integer value) {
            Objects.requireNonNull(value, "value");
            return new HubValue.Int(BigInteger.valueOf(value));
        }
    }

    /** Codec mapping exact 64-bit signed {@link HubValue.Int} values to and from {@link Long}. */
    private static final class Int64Codec implements HubCodec<Long> {

        /** Creates the singleton 64-bit integer codec. */
        private Int64Codec() {}

        /**
         * Decodes a {@link HubValue.Int} if it fits exactly within signed 64-bit integer bounds.
         *
         * @param value wire value
         * @return exact signed 64-bit integer
         */
        @Override
        public Long decode(HubValue value) {
            Objects.requireNonNull(value, "value");
            if (value instanceof HubValue.Int intVal) {
                try {
                    return intVal.value().longValueExact();
                } catch (ArithmeticException _) {
                    throw new IllegalArgumentException("Integer value out of signed 64-bit range");
                }
            }
            throw new IllegalArgumentException("Expected HubValue.Int");
        }

        /**
         * Encodes a non-null long into a {@link HubValue.Int}.
         *
         * @param value long to encode
         * @return encoded integer value
         */
        @Override
        public HubValue encode(Long value) {
            Objects.requireNonNull(value, "value");
            return new HubValue.Int(BigInteger.valueOf(value));
        }
    }

    /** Codec mapping {@link HubValue.Binary} or canonical padded standard Base64 {@link HubValue.Text} to byte arrays. */
    private static final class BinaryCodec implements HubCodec<byte[]> {

        /** Creates the singleton binary codec. */
        private BinaryCodec() {}

        /**
         * Decodes a cloned byte array from {@link HubValue.Binary} or strictly canonical padded standard Base64 text.
         *
         * @param value wire value
         * @return newly allocated byte array
         */
        @Override
        public byte[] decode(HubValue value) {
            Objects.requireNonNull(value, "value");
            if (value instanceof HubValue.Binary binary) {
                return binary.value();
            }
            if (value instanceof HubValue.Text text) {
                String encoded = text.value();
                byte[] decoded;
                try {
                    decoded = Base64.getDecoder().decode(encoded);
                } catch (IllegalArgumentException _) {
                    // The JDK decoder may include an input byte in its diagnostic.
                    throw new IllegalArgumentException("Malformed Base64 text for binary codec");
                }
                if (!Base64.getEncoder().encodeToString(decoded).equals(encoded)) {
                    throw new IllegalArgumentException("Non-canonical Base64 text for binary codec");
                }
                return decoded;
            }
            throw new IllegalArgumentException("Expected HubValue.Binary or canonical Base64 HubValue.Text");
        }

        /**
         * Encodes a non-null byte array into a defensively copied {@link HubValue.Binary}.
         *
         * @param value byte array to encode
         * @return encoded binary value
         */
        @Override
        public HubValue encode(byte[] value) {
            Objects.requireNonNull(value, "value");
            return new HubValue.Binary(value);
        }
    }

    /**
     * Codec mapping {@link HubValue.Null#INSTANCE} to {@link Optional#empty()} and rejecting ambiguous null encodings.
     *
     * @param <T> underlying non-null element type
     */
    private static final class NullableCodec<T> implements HubCodec<Optional<T>> {

        private final HubCodec<T> element;

        /**
         * Wraps {@code element} in a nullable codec.
         *
         * @param element validated non-null element codec
         */
        private NullableCodec(HubCodec<T> element) {
            this.element = element;
        }

        /**
         * Decodes {@link HubValue.Null#INSTANCE} to empty or delegates non-null values to the element codec.
         *
         * @param value wire value
         * @return decoded optional value
         */
        @Override
        public Optional<T> decode(HubValue value) {
            Objects.requireNonNull(value, "value");
            if (value == HubValue.Null.INSTANCE) {
                return Optional.empty();
            }
            T decoded = element.decode(value);
            if (decoded == null) {
                throw new IllegalArgumentException("Element codec returned null for a non-null wire value");
            }
            return Optional.of(decoded);
        }

        /**
         * Encodes empty to {@link HubValue.Null#INSTANCE} and rejects any element codec encoding a present value as null.
         *
         * @param value optional value to encode
         * @return encoded wire value
         */
        @Override
        public HubValue encode(Optional<T> value) {
            Objects.requireNonNull(value, "value");
            if (value.isEmpty()) {
                return HubValue.Null.INSTANCE;
            }
            HubValue encoded = element.encode(value.get());
            if (encoded == null || encoded == HubValue.Null.INSTANCE) {
                throw new IllegalArgumentException("Element codec must not encode a present value as null");
            }
            return encoded;
        }
    }

    /**
     * Codec mapping {@link HubValue.Sequence} elements in order to immutable lists.
     *
     * @param <T> element type
     */
    private static final class ListCodec<T> implements HubCodec<List<T>> {

        private final HubCodec<T> element;

        /**
         * Wraps {@code element} in a sequence codec.
         *
         * @param element validated non-null element codec
         */
        private ListCodec(HubCodec<T> element) {
            this.element = element;
        }

        /**
         * Decodes every item of a {@link HubValue.Sequence} in order into an immutable list.
         *
         * @param value wire value
         * @return immutable list of decoded elements
         */
        @Override
        public List<T> decode(HubValue value) {
            Objects.requireNonNull(value, "value");
            if (!(value instanceof HubValue.Sequence sequence)) {
                throw new IllegalArgumentException("Expected HubValue.Sequence");
            }
            List<HubValue> raw = sequence.values();
            if (raw.isEmpty()) {
                return List.of();
            }
            ArrayList<T> decoded = new ArrayList<>(raw.size());
            for (HubValue item : raw) {
                T entry = element.decode(item);
                if (entry == null) {
                    throw new IllegalArgumentException("List element codec returned null");
                }
                decoded.add(entry);
            }
            return List.copyOf(decoded);
        }

        /**
         * Validates non-null list and elements first, then encodes each item in order into a {@link HubValue.Sequence}.
         *
         * @param value list of elements to encode
         * @return encoded sequence value
         */
        @Override
        public HubValue encode(List<T> value) {
            Objects.requireNonNull(value, "value");
            List<T> snapshot = List.copyOf(value);
            if (snapshot.isEmpty()) {
                return new HubValue.Sequence(List.of());
            }
            ArrayList<HubValue> encoded = new ArrayList<>(snapshot.size());
            for (T item : snapshot) {
                HubValue wire = element.encode(item);
                if (wire == null) {
                    throw new IllegalArgumentException("List element codec returned null");
                }
                encoded.add(wire);
            }
            return new HubValue.Sequence(encoded);
        }
    }
}
