package io.github.izuloom.korda.signalr;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;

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
     * Immutable boolean hub value.
     *
     * @param value boolean payload
     */
    record Bool(boolean value) implements HubValue {}

    /**
     * Immutable Unicode text hub value containing only scalar values.
     *
     * @param value non-null Unicode scalar string payload
     */
    record Text(String value) implements HubValue {}

    /**
     * Immutable arbitrary-precision integer hub value.
     *
     * @param value non-null integer payload
     */
    record Int(BigInteger value) implements HubValue {}

    /**
     * Immutable exact decimal hub value.
     *
     * @param value non-null decimal payload
     */
    record Decimal(BigDecimal value) implements HubValue {}

    /**
     * Immutable binary payload value using defensive copies and content-based equality.
     *
     * @param value non-null binary payload
     */
    record Binary(byte[] value) implements HubValue {}

    /**
     * Immutable ordered sequence of hub values.
     *
     * @param values non-null list of non-null element values
     */
    record Sequence(List<HubValue> values) implements HubValue {}

    /**
     * Immutable ordered object mapping exact Unicode scalar keys to non-null hub values.
     *
     * @param fields non-null map of exact field names to non-null values
     */
    record ObjectValue(Map<String, HubValue> fields) implements HubValue {}
}
