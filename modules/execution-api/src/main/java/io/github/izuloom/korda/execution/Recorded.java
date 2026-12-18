package io.github.izuloom.korda.execution;

import java.util.Objects;

/**
 * Terminal event detail announcing the durable initial {@link ExecutionReceipt} for an execution
 * observation stream.
 *
 * @param receipt durable initial execution receipt
 */
public record Recorded(ExecutionReceipt receipt) implements Detail {
    /**
     * Validates that {@code receipt} is non-null.
     *
     * @throws NullPointerException if {@code receipt} is null
     */
    public Recorded {
        Objects.requireNonNull(receipt, "receipt");
    }

    /**
     * Renders this recorded receipt detail in redacted form.
     *
     * @return {@code "Recorded[redacted]"}
     */
    @Override
    public final String toString() {
        return "Recorded[redacted]";
    }
}
