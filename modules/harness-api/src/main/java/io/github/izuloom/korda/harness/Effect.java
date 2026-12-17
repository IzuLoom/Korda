package io.github.izuloom.korda.harness;

/**
 * Side-effect classification declared by a tool definition to govern preparation and approval rules.
 */
public enum Effect {

    /** Read-only inspection that does not mutate external state. */
    READ,

    /** Mutates data or workspace state and requires effect preparation and approval. */
    WRITE,

    /** Executes code, commands, or external actions and requires effect preparation and approval. */
    EXECUTE
}
