package io.github.izuloom.korda.workspace;

/**
 * Subtree access rights enforced on workspace directories and files.
 *
 * <p>{@link #EXPORT} is valid only under {@link Area#ARTIFACTS} and requires {@link #READ}.
 * {@link #EXECUTE} does not imply {@link #WRITE}.
 */
public enum Access {
    /** Read access to directories or regular files. */
    READ,
    /** Write and file-creation access within an authorized subtree. */
    WRITE,
    /** Execution access for launch preparation within an authorized subtree. */
    EXECUTE,
    /** Export access for artifacts, always paired with {@link #READ}. */
    EXPORT
}
