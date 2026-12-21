package io.github.izuloom.korda.signalr.internal.wire.frame;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Closed set of immutable SignalR Hub protocol messages (types 1 through 9).
 */
public sealed interface WireMessage
        permits WireMessage.Invocation,
                WireMessage.StreamItem,
                WireMessage.Completion,
                WireMessage.StreamInvocation,
                WireMessage.CancelInvocation,
                WireMessage.Ping,
                WireMessage.Close,
                WireMessage.Ack,
                WireMessage.Sequence {

    /**
     * Returns the numeric SignalR Hub message type identifier (1 through 9).
     *
     * @return Hub message type number
     */
    int type();

    /**
     * Returns whether this message participates in stateful reconnect sequence tracking (types 1 through 5).
     *
     * @return {@code true} for types 1 through 5, {@code false} for control messages 6 through 9
     */
    boolean isTrackable();

    /**
     * Normalizes an invocation identifier for type 1 invocations by mapping {@code null} or empty string to absent.
     *
     * @param invocationId raw invocation identifier, possibly null or empty
     * @return non-empty optional identifier, or empty for notifications
     * @throws IllegalArgumentException if the identifier contains an unpaired surrogate
     */
    static Optional<String> normalizeInvocationId(String invocationId) {
        if (invocationId == null || invocationId.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(requireScalars(invocationId, "invocationId"));
    }

    /**
     * Copies headers in iteration order using decoded string equality, regardless of the source map's key policy.
     *
     * @param headers source header map
     * @return unmodifiable ordered copy of the headers
     * @throws NullPointerException if the map, a key or a value is null
     * @throws IllegalArgumentException if names repeat or a name or value contains an unpaired surrogate
     */
    private static Map<String, String> copyHeaders(Map<String, String> headers) {
        Objects.requireNonNull(headers, "headers");
        if (headers.isEmpty()) {
            return Map.of();
        }
        LinkedHashMap<String, String> copy = new LinkedHashMap<>(headers.size());
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            String key = requireScalars(entry.getKey(), "header key");
            String value = requireScalars(entry.getValue(), "header value");
            if (copy.putIfAbsent(key, value) != null) {
                throw new IllegalArgumentException("Duplicate header name");
            }
        }
        return Collections.unmodifiableMap(copy);
    }

    /**
     * Checks an envelope string without normalizing, trimming or exposing its contents in diagnostics.
     *
     * @param value string to validate
     * @param fieldName field name for diagnostics
     * @return the original string
     * @throws NullPointerException if the string is null
     * @throws IllegalArgumentException if the string contains an unpaired surrogate
     */
    private static String requireScalars(String value, String fieldName) {
        Objects.requireNonNull(value, fieldName);
        if (!Utf8Validator.hasOnlyUnicodeScalars(value)) {
            throw new IllegalArgumentException(fieldName + " contains an unpaired surrogate");
        }
        return value;
    }

    /**
     * Validates a mandatory identifier or target without imposing application registration rules.
     *
     * @param value string to validate
     * @param fieldName parameter name for diagnostics
     * @return validated non-empty string
     * @throws NullPointerException if the string is null
     * @throws IllegalArgumentException if the string is empty or contains an unpaired surrogate
     */
    private static String requireNonEmpty(String value, String fieldName) {
        requireScalars(value, fieldName);
        if (value.isEmpty()) {
            throw new IllegalArgumentException(fieldName + " must not be empty");
        }
        return value;
    }

    /**
     * Copies stream identifiers into an immutable list while ensuring every element is non-null and non-empty.
     *
     * @param streamIds source stream identifier list
     * @return immutable validated list of stream identifiers
     * @throws NullPointerException if the list or an identifier is null
     * @throws IllegalArgumentException if an identifier is empty or contains an unpaired surrogate
     */
    private static List<String> copyStreamIds(List<String> streamIds) {
        Objects.requireNonNull(streamIds, "streamIds");
        List<String> copy = List.copyOf(streamIds);
        for (String streamId : copy) {
            requireNonEmpty(streamId, "streamId");
        }
        return copy;
    }

    /**
     * Hub invocation message (type 1), representing either a unary call (with ID) or a notification (without ID).
     *
     * @param headers immutable ordered metadata headers
     * @param invocationId optional non-empty invocation ID; empty strings are normalized to absent
     * @param target non-empty target method name preserving exact wire spelling
     * @param arguments immutable list of positional wire arguments
     * @param streamIds immutable list of non-empty upload stream identifiers
     */
    record Invocation(
            Map<String, String> headers,
            Optional<String> invocationId,
            String target,
            List<WireValue> arguments,
            List<String> streamIds)
            implements WireMessage {
        /**
         * Validates and defensively copies all invocation fields.
         *
         * @param headers metadata headers
         * @param invocationId optional invocation ID
         * @param target non-empty target name
         * @param arguments positional arguments
         * @param streamIds upload stream identifiers
         * @throws NullPointerException if any argument or collection entry is null
         * @throws IllegalArgumentException if a header name repeats, the target or a stream ID is empty,
         *     or an envelope string contains an unpaired surrogate
         */
        public Invocation {
            headers = copyHeaders(headers);
            invocationId = Objects.requireNonNull(invocationId, "invocationId")
                    .flatMap(WireMessage::normalizeInvocationId);
            target = requireNonEmpty(target, "target");
            Objects.requireNonNull(arguments, "arguments");
            arguments = List.copyOf(arguments);
            streamIds = copyStreamIds(streamIds);
        }

        /**
         * Returns type code 1 for invocation messages.
         *
         * @return {@code 1}
         */
        @Override
        public int type() {
            return 1;
        }

        /**
         * Returns {@code true} because invocation messages are trackable under stateful reconnect.
         *
         * @return {@code true}
         */
        @Override
        public boolean isTrackable() {
            return true;
        }

        /**
         * Returns a redacted diagnostic string omitting headers, IDs, target names, and argument values.
         *
         * @return redacted summary of this invocation
         */
        @Override
        public String toString() {
            return "Invocation[headers=" + headers.size()
                    + ", hasInvocationId=" + invocationId.isPresent()
                    + ", targetLength=" + target.length()
                    + ", arguments=" + arguments.size()
                    + ", streamIds=" + streamIds.size() + "]";
        }
    }

    /**
     * Stream item message (type 2) carrying a single payload element for an active stream.
     *
     * @param headers immutable ordered metadata headers
     * @param invocationId non-empty stream or parent invocation ID
     * @param item non-null wire value payload
     */
    record StreamItem(Map<String, String> headers, String invocationId, WireValue item) implements WireMessage {
        /**
         * Validates and defensively copies all stream item fields.
         *
         * @param headers metadata headers
         * @param invocationId non-empty invocation ID
         * @param item non-null wire payload
         * @throws NullPointerException if any argument or header entry is null
         * @throws IllegalArgumentException if a header name repeats, the ID is empty or a string has an unpaired surrogate
         */
        public StreamItem {
            headers = copyHeaders(headers);
            invocationId = requireNonEmpty(invocationId, "invocationId");
            Objects.requireNonNull(item, "item");
        }

        /**
         * Returns type code 2 for stream item messages.
         *
         * @return {@code 2}
         */
        @Override
        public int type() {
            return 2;
        }

        /**
         * Returns {@code true} because stream item messages are trackable under stateful reconnect.
         *
         * @return {@code true}
         */
        @Override
        public boolean isTrackable() {
            return true;
        }

        /**
         * Returns a redacted diagnostic string omitting headers, IDs, and item contents.
         *
         * @return redacted summary of this stream item
         */
        @Override
        public String toString() {
            return "StreamItem[headers=" + headers.size() + ", item=" + item + "]";
        }
    }

    /**
     * Completion message (type 3) terminating an invocation or stream with an error, void completion, or value result.
     *
     * @param headers immutable ordered metadata headers
     * @param invocationId non-empty invocation or stream ID
     * @param outcome discriminated completion outcome
     */
    record Completion(Map<String, String> headers, String invocationId, Outcome outcome) implements WireMessage {
        /**
         * Validates and defensively copies all completion fields.
         *
         * @param headers metadata headers
         * @param invocationId non-empty invocation ID
         * @param outcome discriminated completion outcome
         * @throws NullPointerException if any argument or header entry is null
         * @throws IllegalArgumentException if a header name repeats, the ID is empty or a string has an unpaired surrogate
         */
        public Completion {
            headers = copyHeaders(headers);
            invocationId = requireNonEmpty(invocationId, "invocationId");
            Objects.requireNonNull(outcome, "outcome");
        }

        /**
         * Returns type code 3 for completion messages.
         *
         * @return {@code 3}
         */
        @Override
        public int type() {
            return 3;
        }

        /**
         * Returns {@code true} because completion messages are trackable under stateful reconnect.
         *
         * @return {@code true}
         */
        @Override
        public boolean isTrackable() {
            return true;
        }

        /**
         * Returns a redacted diagnostic string omitting headers, IDs, and error or result values.
         *
         * @return redacted summary of this completion
         */
        @Override
        public String toString() {
            return "Completion[headers=" + headers.size() + ", outcome=" + outcome + "]";
        }

        /**
         * Discriminated completion outcome distinguishing error, void completion, and explicit value (including null).
         */
        public sealed interface Outcome permits Outcome.Error, Outcome.VoidResult, Outcome.Result {
            /**
             * Failed completion carrying an error string (MessagePack resultKind 1).
             *
             * @param error non-null error string
             */
            record Error(String error) implements Outcome {
                /**
                 * Accepts a peer error string, including an empty string.
                 *
                 * @param error non-null error string
                 * @throws NullPointerException if the error is null
                 * @throws IllegalArgumentException if the error contains an unpaired surrogate
                 */
                public Error {
                    requireScalars(error, "error");
                }

                /**
                 * Returns a redacted diagnostic string omitting the raw error text.
                 *
                 * @return redacted error outcome summary
                 */
                @Override
                public String toString() {
                    return "Outcome.Error[length=" + error.length() + "]";
                }
            }

            /**
             * Successful completion with no result value (MessagePack resultKind 2).
             */
            enum VoidResult implements Outcome {
                /** Singleton void completion outcome. */
                INSTANCE;

                /**
                 * Returns a concise diagnostic representation of the void outcome.
                 *
                 * @return {@code "Outcome.VoidResult"}
                 */
                @Override
                public String toString() {
                    return "Outcome.VoidResult";
                }
            }

            /**
             * Successful completion carrying a single wire value, including explicit null (MessagePack resultKind 3).
             *
             * @param value non-null wire value
             */
            record Result(WireValue value) implements Outcome {
                /**
                 * Validates that the result wire value is non-null.
                 *
                 * @param value non-null wire value
                 */
                public Result {
                    Objects.requireNonNull(value, "value");
                }

                /**
                 * Returns a redacted diagnostic string delegating to {@link WireValue}.
                 *
                 * @return redacted result outcome summary
                 */
                @Override
                public String toString() {
                    return "Outcome.Result[" + value + "]";
                }
            }
        }
    }

    /**
     * Stream invocation message (type 4) requesting a server-to-client stream, optionally with upload streams.
     *
     * @param headers immutable ordered metadata headers
     * @param invocationId non-empty invocation ID
     * @param target non-empty target method name
     * @param arguments immutable list of positional wire arguments
     * @param streamIds immutable list of non-empty upload stream identifiers
     */
    record StreamInvocation(
            Map<String, String> headers,
            String invocationId,
            String target,
            List<WireValue> arguments,
            List<String> streamIds)
            implements WireMessage {
        /**
         * Validates and defensively copies all stream invocation fields.
         *
         * @param headers metadata headers
         * @param invocationId non-empty invocation ID
         * @param target non-empty target name
         * @param arguments positional arguments
         * @param streamIds upload stream identifiers
         * @throws NullPointerException if any argument or collection entry is null
         * @throws IllegalArgumentException if a header name repeats, the target or an ID is empty,
         *     or an envelope string contains an unpaired surrogate
         */
        public StreamInvocation {
            headers = copyHeaders(headers);
            invocationId = requireNonEmpty(invocationId, "invocationId");
            target = requireNonEmpty(target, "target");
            Objects.requireNonNull(arguments, "arguments");
            arguments = List.copyOf(arguments);
            streamIds = copyStreamIds(streamIds);
        }

        /**
         * Returns type code 4 for stream invocation messages.
         *
         * @return {@code 4}
         */
        @Override
        public int type() {
            return 4;
        }

        /**
         * Returns {@code true} because stream invocation messages are trackable under stateful reconnect.
         *
         * @return {@code true}
         */
        @Override
        public boolean isTrackable() {
            return true;
        }

        /**
         * Returns a redacted diagnostic string omitting headers, IDs, target names, and argument values.
         *
         * @return redacted summary of this stream invocation
         */
        @Override
        public String toString() {
            return "StreamInvocation[headers=" + headers.size()
                    + ", targetLength=" + target.length()
                    + ", arguments=" + arguments.size()
                    + ", streamIds=" + streamIds.size() + "]";
        }
    }

    /**
     * Cancel invocation message (type 5) requesting cancellation of an active server stream.
     *
     * @param headers immutable ordered metadata headers
     * @param invocationId non-empty invocation ID to cancel
     */
    record CancelInvocation(Map<String, String> headers, String invocationId) implements WireMessage {
        /**
         * Validates and defensively copies all cancel invocation fields.
         *
         * @param headers metadata headers
         * @param invocationId non-empty invocation ID
         * @throws NullPointerException if any argument or header entry is null
         * @throws IllegalArgumentException if a header name repeats, the ID is empty or a string has an unpaired surrogate
         */
        public CancelInvocation {
            headers = copyHeaders(headers);
            invocationId = requireNonEmpty(invocationId, "invocationId");
        }

        /**
         * Returns type code 5 for cancel invocation messages.
         *
         * @return {@code 5}
         */
        @Override
        public int type() {
            return 5;
        }

        /**
         * Returns {@code true} because cancel invocation messages are trackable under stateful reconnect.
         *
         * @return {@code true}
         */
        @Override
        public boolean isTrackable() {
            return true;
        }

        /**
         * Returns a redacted diagnostic string omitting headers and invocation IDs.
         *
         * @return redacted summary of this cancel invocation
         */
        @Override
        public String toString() {
            return "CancelInvocation[headers=" + headers.size() + "]";
        }
    }

    /**
     * Keep-alive ping control message (type 6).
     */
    record Ping() implements WireMessage {
        /** Shared immutable ping instance. */
        public static final Ping INSTANCE = new Ping();

        /**
         * Returns type code 6 for ping messages.
         *
         * @return {@code 6}
         */
        @Override
        public int type() {
            return 6;
        }

        /**
         * Returns {@code false} because ping messages do not advance replay sequence counters.
         *
         * @return {@code false}
         */
        @Override
        public boolean isTrackable() {
            return false;
        }

        /**
         * Returns a concise representation of this ping message.
         *
         * @return {@code "Ping[]"}
         */
        @Override
        public String toString() {
            return "Ping[]";
        }
    }

    /**
     * Close control message (type 7) signaling graceful or error connection shutdown.
     *
     * @param error optional error message
     * @param allowReconnect advisory reconnect flag
     */
    record Close(Optional<String> error, boolean allowReconnect) implements WireMessage {
        /**
         * Checks the optional error text without interpreting its contents.
         *
         * @param error optional error message
         * @param allowReconnect advisory reconnect flag
         * @throws NullPointerException if the optional container is null
         * @throws IllegalArgumentException if the error contains an unpaired surrogate
         */
        public Close {
            Objects.requireNonNull(error, "error").ifPresent(text -> requireScalars(text, "error"));
        }

        /**
         * Returns type code 7 for close messages.
         *
         * @return {@code 7}
         */
        @Override
        public int type() {
            return 7;
        }

        /**
         * Returns {@code false} because close messages do not advance replay sequence counters.
         *
         * @return {@code false}
         */
        @Override
        public boolean isTrackable() {
            return false;
        }

        /**
         * Returns a redacted diagnostic string omitting any error text.
         *
         * @return redacted summary of this close message
         */
        @Override
        public String toString() {
            return "Close[hasError=" + error.isPresent() + ", allowReconnect=" + allowReconnect + "]";
        }
    }

    /**
     * Acknowledgment control message (type 8) reporting the highest contiguous received trackable sequence ID.
     *
     * @param sequenceId signed 64-bit sequence number
     */
    record Ack(long sequenceId) implements WireMessage {
        /**
         * Returns type code 8 for acknowledgment messages.
         *
         * @return {@code 8}
         */
        @Override
        public int type() {
            return 8;
        }

        /**
         * Returns {@code false} because acknowledgment messages do not advance replay sequence counters.
         *
         * @return {@code false}
         */
        @Override
        public boolean isTrackable() {
            return false;
        }

        /**
         * Returns a diagnostic representation including the sequence identifier.
         *
         * @return summary of this acknowledgment message
         */
        @Override
        public String toString() {
            return "Ack[sequenceId=" + sequenceId + "]";
        }
    }

    /**
     * Sequence control message (type 9) announcing the first message number after transport recovery.
     *
     * @param sequenceId signed 64-bit starting sequence number
     */
    record Sequence(long sequenceId) implements WireMessage {
        /**
         * Returns type code 9 for sequence messages.
         *
         * @return {@code 9}
         */
        @Override
        public int type() {
            return 9;
        }

        /**
         * Returns {@code false} because sequence messages do not advance replay sequence counters.
         *
         * @return {@code false}
         */
        @Override
        public boolean isTrackable() {
            return false;
        }

        /**
         * Returns a diagnostic representation including the sequence identifier.
         *
         * @return summary of this sequence message
         */
        @Override
        public String toString() {
            return "Sequence[sequenceId=" + sequenceId + "]";
        }
    }
}
