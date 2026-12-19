package io.github.izuloom.korda.signalr.internal.binding;

import io.github.izuloom.korda.signalr.Arguments;
import io.github.izuloom.korda.signalr.HubCodec;
import io.github.izuloom.korda.signalr.HubMethod;
import io.github.izuloom.korda.signalr.HubStream;
import io.github.izuloom.korda.signalr.HubValue;
import java.util.List;

/**
 * Immutable generic hub target registration preserving argument decoder, handler, and output codec without reflection.
 */
public final class TargetRegistration {

    /**
     * Prevents direct instantiation outside static factory methods.
     */
    private TargetRegistration() {}

    /**
     * Creates a unary method registration.
     *
     * @param <A> decoded arguments type
     * @param <R> result value type
     * @param canonicalTarget canonical ASCII target name
     * @param args argument decoder
     * @param resultCodec result codec
     * @param handler method handler
     * @return immutable target registration
     */
    public static <A, R> TargetRegistration method(
            String canonicalTarget,
            Arguments<A> args,
            HubCodec<R> resultCodec,
            HubMethod<A, R> handler) {
        throw new UnsupportedOperationException("Not yet implemented");
    }

    /**
     * Creates a void action registration.
     *
     * @param <A> decoded arguments type
     * @param canonicalTarget canonical ASCII target name
     * @param args argument decoder
     * @param handler action handler
     * @return immutable target registration
     */
    public static <A> TargetRegistration action(
            String canonicalTarget,
            Arguments<A> args,
            HubMethod<A, Void> handler) {
        throw new UnsupportedOperationException("Not yet implemented");
    }

    /**
     * Creates a server-to-client streaming registration.
     *
     * @param <A> decoded arguments type
     * @param <T> stream item type
     * @param canonicalTarget canonical ASCII target name
     * @param args argument decoder
     * @param elementCodec stream item codec
     * @param handler stream handler
     * @return immutable target registration
     */
    public static <A, T> TargetRegistration stream(
            String canonicalTarget,
            Arguments<A> args,
            HubCodec<T> elementCodec,
            HubStream<A, T> handler) {
        throw new UnsupportedOperationException("Not yet implemented");
    }

    /**
     * Returns the original registered canonical target spelling.
     *
     * @return canonical target name
     */
    public String canonicalTarget() {
        throw new UnsupportedOperationException("Not yet implemented");
    }

    /**
     * Returns the ASCII-folded lookup key for this target.
     *
     * @return ASCII-folded target name
     */
    public String foldedTarget() {
        throw new UnsupportedOperationException("Not yet implemented");
    }

    /**
     * Returns the invocation dispatch kind of this target.
     *
     * @return method kind
     */
    public MethodKind kind() {
        throw new UnsupportedOperationException("Not yet implemented");
    }

    /**
     * Binds ordered ordinary wire arguments and upload stream identifiers into a type-safe {@link BoundInvocation}.
     *
     * @param ordinaryArguments non-null list of ordinary wire values
     * @param uploadStreamIds non-null list of upload stream identifiers
     * @param uploadFactory non-null upload publisher factory
     * @return bound invocation ready for handler execution
     */
    public BoundInvocation bind(
            List<HubValue> ordinaryArguments,
            List<String> uploadStreamIds,
            UploadStreamFactory uploadFactory) {
        throw new UnsupportedOperationException("Not yet implemented");
    }
}
