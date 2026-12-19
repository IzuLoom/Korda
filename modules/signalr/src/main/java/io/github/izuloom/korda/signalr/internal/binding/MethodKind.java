package io.github.izuloom.korda.signalr.internal.binding;

/**
 * Invocation dispatch kind for a registered hub target.
 */
public enum MethodKind {
    /** Unary method returning a typed encoded value. */
    METHOD,
    /** Unary action completing with void. */
    ACTION,
    /** Server-to-client streaming method emitting encoded items. */
    STREAM
}
