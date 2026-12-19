package io.github.izuloom.korda.signalr.internal.wire.frame;

import io.github.izuloom.korda.signalr.HubValue;
import java.util.Objects;

/**
 * Validated representation of a single decoded Hub payload value prior to application codec binding.
 */
public sealed interface WireValue permits WireValue.Bound, WireValue.Unbindable {

    /**
     * Wraps a representable {@link HubValue} as a bindable wire value.
     *
     * @param value representable Hub value
     * @return bindable wire value wrapping the given value
     */
    static WireValue of(HubValue value) {
        return new Bound(value);
    }

    /**
     * Creates a placeholder representing a structurally valid wire payload that cannot be bound to a {@link HubValue}.
     *
     * @param reason safe diagnostic category explaining why binding is unavailable
     * @return unbindable wire value marker
     */
    static WireValue unbindable(String reason) {
        return new Unbindable(reason);
    }

    /**
     * Extracts the underlying {@link HubValue} if this wire value is bindable.
     *
     * @return bound Hub value
     * @throws IllegalStateException if this wire value is {@link Unbindable}
     */
    HubValue toHubValue();

    /**
     * Returns whether this wire value carries a bindable {@link HubValue}.
     *
     * @return {@code true} if bindable, {@code false} if unbindable
     */
    default boolean isBindable() {
        return this instanceof Bound;
    }

    /**
     * Structurally valid wire payload that converted cleanly into an immutable {@link HubValue}.
     *
     * @param value converted immutable Hub value
     */
    record Bound(HubValue value) implements WireValue {
        /**
         * Validates that the wrapped Hub value is non-null.
         *
         * @param value non-null Hub value
         */
        public Bound {
            Objects.requireNonNull(value, "value");
        }

        /**
         * Returns the wrapped immutable {@link HubValue}.
         *
         * @return wrapped Hub value
         */
        @Override
        public HubValue toHubValue() {
            return value;
        }

        /**
         * Returns a redacted diagnostic description without exposing payload contents.
         *
         * @return redacted representation naming only the value kind
         */
        @Override
        public String toString() {
            return "WireValue.Bound[" + value.getClass().getSimpleName() + "]";
        }
    }

    /**
     * Structurally valid wire payload (such as a MessagePack extension or non-finite float) that must trigger a
     * scoped binding failure while preserving stream framing alignment.
     *
     * @param reason non-empty safe failure reason
     */
    record Unbindable(String reason) implements WireValue {
        /**
         * Validates that the failure reason is non-null and non-empty.
         *
         * @param reason non-empty safe failure reason
         */
        public Unbindable {
            Objects.requireNonNull(reason, "reason");
            if (reason.isEmpty()) {
                throw new IllegalArgumentException("reason must not be empty");
            }
        }

        /**
         * Always throws because an unbindable payload has no representable {@link HubValue}.
         *
         * @return never returns normally
         * @throws IllegalStateException always thrown to indicate a scoped binding failure
         */
        @Override
        public HubValue toHubValue() {
            throw new IllegalStateException("Wire value is unbindable: " + reason);
        }

        /**
         * Returns a redacted diagnostic description without exposing peer payload bytes.
         *
         * @return redacted representation of this unbindable marker
         */
        @Override
        public String toString() {
            return "WireValue.Unbindable[redacted]";
        }
    }
}
