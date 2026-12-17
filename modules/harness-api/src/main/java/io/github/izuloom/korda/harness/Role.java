package io.github.izuloom.korda.harness;

/**
 * Authoritative participant role of a committed {@link Message} or {@link MessageDraft}.
 *
 * <p>A caller-supplied role never authenticates a subject or grants authorization privileges.
 */
public enum Role {
    /** System-level policy or framing instruction. */
    SYSTEM,
    /** Developer-authored application instruction. */
    DEVELOPER,
    /** End-user input message. */
    USER,
    /** Model-generated assistant response. */
    ASSISTANT,
    /** Tool invocation result message. */
    TOOL
}
