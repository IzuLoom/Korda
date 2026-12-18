package io.github.izuloom.korda.execution;

/**
 * Independent raw process output byte streams tracked with separate offsets, retention caps,
 * digests, and EOF markers.
 */
public enum Channel {
    /** Standard output byte stream. */
    STDOUT,
    /** Standard error byte stream. */
    STDERR
}
