package io.github.izuloom.korda.signalr;

/**
 * Single-pass synchronous argument decoder converting wire arguments and upload stream identifiers into a typed value.
 *
 * @param <A> non-null bound arguments value type
 */
public interface Arguments<A> {

    /**
     * Decodes all expected ordinary arguments and upload streams from {@code args} in order.
     *
     * @param args invocation-scoped argument cursor valid only for the duration of this call
     * @return non-null bound arguments value
     */
    A decode(HubArguments args);
}
