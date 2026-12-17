package io.github.izuloom.korda.device;

import io.github.izuloom.korda.device.internal.FieldLimits;

import java.util.Objects;

/**
 * Execution context passed by trusted transport code to an authorized {@link ServiceHandler}.
 *
 * <p>Construction validates field shape only and confers no authorization on its own. Callbacks are
 * scoped to the lifetime of the single invocation.
 *
 * @param target resolved target endpoint executing the handler
 * @param principal verified invoking principal
 * @param options attenuated invocation options
 * @param epoch positive lease fencing epoch
 * @param cancellation nonblocking monotonic cancellation view
 * @param sink nonblocking progress notification sink
 */
public record InvocationContext(
        Endpoint target,
        Principal principal,
        CallOptions options,
        long epoch,
        Cancellation cancellation,
        ProgressSink sink) {
    /**
     * Validates non-null components and requires a positive fencing epoch.
     *
     * @throws NullPointerException if any reference component is null
     * @throws IllegalArgumentException if {@code epoch <= 0}
     */
    public InvocationContext {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(principal, "principal");
        Objects.requireNonNull(options, "options");
        FieldLimits.requirePositiveLong(epoch, "epoch");
        Objects.requireNonNull(cancellation, "cancellation");
        Objects.requireNonNull(sink, "sink");
    }

    /**
     * Returns a sanitized type-name representation omitting caller and grant metadata.
     *
     * @return {@code "InvocationContext"}
     */
    @Override
    public final String toString() {
        return "InvocationContext";
    }
}
