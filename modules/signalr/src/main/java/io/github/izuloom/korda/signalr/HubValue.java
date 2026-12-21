package io.github.izuloom.korda.signalr;

import io.github.izuloom.korda.signalr.internal.binding.ValueChecks;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable wire-level value tree exchanged across explicit SignalR codecs and hub operations.
 */
public sealed interface HubValue permits HubValue.Null, HubValue.Bool, HubValue.Text, HubValue.Int,
        HubValue.Decimal, HubValue.Binary, HubValue.Sequence, HubValue.ObjectValue {

    /**
     * Explicit wire null value, distinct from an absent object field or a void hub completion.
     */
    enum Null implements HubValue {
        /** Singleton explicit null instance. */
        INSTANCE
    }

    /**
     * Immutable boolean hub value with a redacted string representation.
     *
     * @param value boolean payload
     */
    record Bool(boolean value) implements HubValue {

        /**
         * Returns a redacted string representation that does not expose the boolean payload.
         *
         * @return redacted representation
         */
        @Override
        public String toString() {
            return "HubValue.Bool[REDACTED]";
        }
    }

    /**
     * Immutable Unicode text hub value containing only Unicode scalar values and a redacted string representation.
     *
     * @param value non-null Unicode scalar string payload
     */
    record Text(String value) implements HubValue {

        /**
         * Validates that {@code value} is non-null and contains only Unicode scalar values.
         *
         * @throws NullPointerException if {@code value} is null
         * @throws IllegalArgumentException if {@code value} contains an unpaired UTF-16 surrogate
         */
        public Text {
            ValueChecks.requireScalarString(value, "value");
        }

        /**
         * Returns a redacted string representation that does not expose the text payload.
         *
         * @return redacted representation
         */
        @Override
        public String toString() {
            return "HubValue.Text[REDACTED]";
        }
    }

    /**
     * Immutable arbitrary-precision integer hub value with a redacted string representation.
     *
     * @param value non-null integer payload
     */
    record Int(BigInteger value) implements HubValue {

        /**
         * Validates that {@code value} is non-null.
         *
         * @throws NullPointerException if {@code value} is null
         */
        public Int {
            Objects.requireNonNull(value, "value");
        }

        /**
         * Returns a redacted string representation that does not expose the integer payload.
         *
         * @return redacted representation
         */
        @Override
        public String toString() {
            return "HubValue.Int[REDACTED]";
        }
    }

    /**
     * Immutable exact decimal hub value with a redacted string representation.
     *
     * @param value non-null decimal payload
     */
    record Decimal(BigDecimal value) implements HubValue {

        /**
         * Validates that {@code value} is non-null.
         *
         * @throws NullPointerException if {@code value} is null
         */
        public Decimal {
            Objects.requireNonNull(value, "value");
        }

        /**
         * Returns a redacted string representation that does not expose the decimal payload.
         *
         * @return redacted representation
         */
        @Override
        public String toString() {
            return "HubValue.Decimal[REDACTED]";
        }
    }

    /**
     * Immutable binary payload value using defensive copies, content-based equality, and a redacted string representation.
     *
     * @param value non-null binary payload
     */
    record Binary(byte[] value) implements HubValue {

        /**
         * Validates that {@code value} is non-null and stores an independent defensive copy.
         *
         * @throws NullPointerException if {@code value} is null
         */
        public Binary {
            Objects.requireNonNull(value, "value");
            value = value.clone();
        }

        /**
         * Returns a defensive copy of the binary payload so callers cannot mutate this record.
         *
         * @return cloned binary payload
         */
        @Override
        public byte[] value() {
            return value.clone();
        }

        /**
         * Compares binary values by byte-array content equality.
         *
         * @param obj object to compare against
         * @return {@code true} if {@code obj} is a {@link Binary} with identical byte content
         */
        @Override
        public boolean equals(Object obj) {
            return obj instanceof Binary other && Arrays.equals(this.value, other.value);
        }

        /**
         * Computes a content-based hash code over the binary payload.
         *
         * @return content hash code
         */
        @Override
        public int hashCode() {
            return Arrays.hashCode(this.value);
        }

        /**
         * Returns a redacted string representation that does not expose the binary payload.
         *
         * @return redacted representation
         */
        @Override
        public String toString() {
            return "HubValue.Binary[REDACTED]";
        }
    }

    /**
     * Immutable ordered sequence of hub values with a redacted string representation.
     *
     * @param values non-null list of non-null element values
     */
    record Sequence(List<HubValue> values) implements HubValue {

        /**
         * Validates non-null list and elements and copies them into an immutable snapshot in iteration order.
         *
         * @throws NullPointerException if {@code values} or any entry is null
         */
        public Sequence {
            values = ValueChecks.copyHubValueList(values, "values");
        }

        /**
         * Returns a redacted string representation that does not expose sequence payloads.
         *
         * @return redacted representation
         */
        @Override
        public String toString() {
            return "HubValue.Sequence[REDACTED]";
        }
    }

    /**
     * Immutable ordered object mapping exact Unicode scalar keys to non-null hub values with a redacted string
     * representation.
     *
     * @param fields non-null map of exact field names to non-null values
     */
    record ObjectValue(Map<String, HubValue> fields) implements HubValue {

        /**
         * Validates non-null map, keys, and values first, checks Unicode scalar keys, and copies entries in iteration order.
         *
         * @throws NullPointerException if {@code fields} or any key or value is null
         * @throws IllegalArgumentException if a key contains an unpaired UTF-16 surrogate or two keys
         *         compare equal under {@link String#equals(Object)}
         */
        public ObjectValue {
            fields = ValueChecks.copyHubValueMap(fields, "fields");
        }

        /**
         * Returns a redacted string representation that does not expose object field keys or payloads.
         *
         * @return redacted representation
         */
        @Override
        public String toString() {
            return "HubValue.ObjectValue[REDACTED]";
        }
    }
}
