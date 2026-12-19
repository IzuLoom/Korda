package io.github.izuloom.korda.signalr.internal.binding;

import io.github.izuloom.korda.signalr.Arguments;
import io.github.izuloom.korda.signalr.HubCodec;
import io.github.izuloom.korda.signalr.HubMethod;
import io.github.izuloom.korda.signalr.HubStream;
import io.github.izuloom.korda.signalr.HubValue;
import java.util.List;
import java.util.Objects;

/**
 * Immutable generic hub target registration preserving argument decoder, handler, and output codec without reflection.
 */
public final class TargetRegistration {

    private final String canonicalTarget;
    private final String foldedTarget;
    private final MethodKind kind;
    private final BinderClosure binderClosure;

    /**
     * Internal functional closure preserving exact generic type parameters {@code <A, R>} or {@code <A, T>}.
     */
    private interface BinderClosure {

        /**
         * Binds wire arguments and uploads into a concrete {@link BoundInvocation}.
         *
         * @param registration owning registration
         * @param cursor single-pass argument cursor
         * @return bound invocation
         */
        BoundInvocation bind(TargetRegistration registration, ArgumentCursor cursor);
    }

    /**
     * Constructs a target registration with its validated target name, kind, and typed binding closure.
     *
     * @param canonicalTarget validated canonical ASCII target name
     * @param kind invocation kind
     * @param binderClosure typed binding closure
     */
    private TargetRegistration(String canonicalTarget, MethodKind kind, BinderClosure binderClosure) {
        this.canonicalTarget = canonicalTarget;
        this.foldedTarget = ValueChecks.foldAscii(canonicalTarget);
        this.kind = kind;
        this.binderClosure = binderClosure;
    }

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
        Objects.requireNonNull(canonicalTarget, "target");
        Objects.requireNonNull(args, "args");
        Objects.requireNonNull(resultCodec, "result");
        Objects.requireNonNull(handler, "method");
        ValueChecks.requireTargetName(canonicalTarget);
        return new TargetRegistration(canonicalTarget, MethodKind.METHOD, (reg, cursor) -> {
            ArgumentCursor.BindResult<A> bound = cursor.bind(args);
            A decoded = bound.arguments();
            return new BoundInvocation.BoundMethod<>(
                    reg, bound.uploads(), call -> handler.invoke(call, decoded), resultCodec);
        });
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
        Objects.requireNonNull(canonicalTarget, "target");
        Objects.requireNonNull(args, "args");
        Objects.requireNonNull(handler, "method");
        ValueChecks.requireTargetName(canonicalTarget);
        return new TargetRegistration(canonicalTarget, MethodKind.ACTION, (reg, cursor) -> {
            ArgumentCursor.BindResult<A> bound = cursor.bind(args);
            A decoded = bound.arguments();
            return new BoundInvocation.BoundAction(
                    reg, bound.uploads(), call -> handler.invoke(call, decoded));
        });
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
        Objects.requireNonNull(canonicalTarget, "target");
        Objects.requireNonNull(args, "args");
        Objects.requireNonNull(elementCodec, "element");
        Objects.requireNonNull(handler, "method");
        ValueChecks.requireTargetName(canonicalTarget);
        return new TargetRegistration(canonicalTarget, MethodKind.STREAM, (reg, cursor) -> {
            ArgumentCursor.BindResult<A> bound = cursor.bind(args);
            A decoded = bound.arguments();
            return new BoundInvocation.BoundStream<>(
                    reg, bound.uploads(), call -> handler.invoke(call, decoded), elementCodec);
        });
    }

    /**
     * Returns the original registered canonical target spelling.
     *
     * @return canonical target name
     */
    public String canonicalTarget() {
        return canonicalTarget;
    }

    /**
     * Returns the ASCII-folded lookup key for this target.
     *
     * @return ASCII-folded target name
     */
    public String foldedTarget() {
        return foldedTarget;
    }

    /**
     * Returns the invocation dispatch kind of this target.
     *
     * @return method kind
     */
    public MethodKind kind() {
        return kind;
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
        ArgumentCursor cursor = new ArgumentCursor(ordinaryArguments, uploadStreamIds, uploadFactory);
        return binderClosure.bind(this, cursor);
    }
}
