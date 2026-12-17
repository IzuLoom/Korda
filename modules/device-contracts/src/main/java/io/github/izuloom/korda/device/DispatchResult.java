package io.github.izuloom.korda.device;

import io.github.izuloom.korda.device.internal.FieldLimits;

import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;

/**
 * Terminal outcome of a dispatched invocation carrying either validated UTF-8 JSON output bytes or
 * a sanitized {@link Problem}, never both and never neither.
 *
 * <p>Present output bytes are defensively copied on construction and access and compared
 * byte-for-byte.
 *
 * @param output optional bounded UTF-8 JSON object output bytes (up to 32768 bytes)
 * @param failure optional sanitized operational problem
 */
public record DispatchResult(Optional<byte[]> output, Optional<Problem> failure) {
    /**
     * Requires exactly one present alternative and defensively copies and validates any output
     * JSON payload bytes.
     *
     * @throws NullPointerException if {@code output} or {@code failure} is null
     * @throws IllegalArgumentException if both or neither optionals are present, or if output bytes
     *     are not a valid bounded UTF-8 JSON object
     */
    public DispatchResult {
        Objects.requireNonNull(output, "output");
        Objects.requireNonNull(failure, "failure");
        if (output.isPresent() == failure.isPresent()) {
            throw new IllegalArgumentException("DispatchResult must have exactly one of output or failure");
        }
        if (output.isPresent()) {
            output = Optional.of(FieldLimits.copyAndValidateJsonPayload(output.get(), "output"));
        }
    }

    /**
     * Returns a sanitized type-name representation omitting output payloads and problem metadata.
     *
     * @return {@code "DispatchResult"}
     */
    @Override
    public final String toString() {
        return "DispatchResult";
    }

    /**
     * Computes a hash code consistent with content-based byte equality.
     *
     * @return hash code consistent with {@link #equals(Object)}
     */
    @Override
    public final int hashCode() {
        int outputHash = output.map(Arrays::hashCode).orElse(0);
        return 31 * outputHash + failure.hashCode();
    }

    /**
     * Compares this result to another object using content-based equality for optional output bytes.
     *
     * @param other candidate object for equality comparison
     * @return {@code true} if {@code other} is a {@code DispatchResult} with identical outcome
     */
    @Override
    public final boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof DispatchResult that)) {
            return false;
        }
        if (!failure.equals(that.failure)) {
            return false;
        }
        if (output.isPresent() != that.output.isPresent()) {
            return false;
        }
        return output.isEmpty() || Arrays.equals(output.get(), that.output.get());
    }

    /**
     * Returns an optional defensive copy of the validated UTF-8 JSON output payload bytes.
     *
     * @return optional copy of output payload bytes
     */
    @Override
    public Optional<byte[]> output() {
        return output.map(byte[]::clone);
    }
}
