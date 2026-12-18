package io.github.izuloom.korda.harness.adk;

/**
 * Protected payload roles stored in a {@link SessionJournal} under a {@link JournalSlot}.
 *
 * <p>Each role is bound into the authenticated encryption associated data (AAD) so ciphertext
 * cannot be substituted across roles.</p>
 */
public enum ValueRole {
    /** Encrypted canonical session state snapshot (seed at sequence {@code 0} or post-event state). */
    STATE,
    /** Encrypted canonical ADK event envelope containing content parts and replay-safe actions. */
    EVENT,
    /** Optional encrypted canonical state delta produced by a single final event. */
    DELTA
}
