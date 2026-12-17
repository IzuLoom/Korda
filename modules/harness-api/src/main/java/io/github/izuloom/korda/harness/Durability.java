package io.github.izuloom.korda.harness;

/**
 * Persistence guarantee level advertised by a {@link RunStore} or {@link ReadyReport}.
 */
public enum Durability {

    /** In-memory or transient storage without restart resume or durable effect guarantees. */
    EPHEMERAL,

    /** Persistent transactional storage supporting restart recovery and durable checkpoints. */
    DURABLE
}
