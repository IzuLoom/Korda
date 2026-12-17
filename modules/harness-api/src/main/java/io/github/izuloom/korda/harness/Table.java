package io.github.izuloom.korda.harness;

/**
 * Logical table namespace within a partitioned {@link RunStore}.
 *
 * <p>Rows are keyed by {@link RowKey} and scanned in deterministic {@code (table, key)} order.
 */
public enum Table {
    /** Session metadata and lifecycle state rows. */
    SESSION,
    /** Conversation branch metadata and head pointers. */
    BRANCH,
    /** Committed immutable message nodes. */
    MESSAGE,
    /** Run state, revision, and snapshot metadata rows. */
    RUN,
    /** Idempotent admission request reservation rows. */
    REQUEST,
    /** Tool call intent, proposal, correlation, and receipt rows. */
    TOOL,
    /** Pending and decided approval request rows. */
    APPROVAL,
    /** Durable checkpoint metadata and state digest rows. */
    CHECKPOINT,
    /** Scoped user memory rows. */
    MEMORY,
    /** Versioned artifact metadata and retention rows. */
    ARTIFACT,
    /** Protected outbox and mutation proof rows. */
    OUTBOX
}
