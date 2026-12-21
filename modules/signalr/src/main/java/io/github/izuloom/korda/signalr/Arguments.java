package io.github.izuloom.korda.signalr;

/**
 * Single-pass synchronous argument decoder converting wire arguments and upload stream identifiers into a typed value.
 *
 * @param <A> non-null bound arguments value type
 */
public interface Arguments<A> {

    /**
     * Decodes all expected ordinary arguments and upload streams from {@code args} in order.
     * Read both sequences exactly once on the calling thread. A failed read rejects the binding
     * even if this method catches the exception. Subscribe to uploads only after binding succeeds.
     *
     * @param args invocation-scoped argument cursor valid only for the duration of this call
     * @return non-null bound arguments value
     * @throws IllegalArgumentException if the inputs cannot be bound to the requested type
     */
    A decode(HubArguments args);
}
