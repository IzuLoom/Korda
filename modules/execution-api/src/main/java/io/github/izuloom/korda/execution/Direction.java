package io.github.izuloom.korda.execution;

/**
 * Transfer direction between caller and target; the receiving store owns quota, staging, expiry,
 * and atomic commit.
 */
public enum Direction {
    /** Transfer bytes from caller to the target workspace receiving store. */
    UPLOAD,
    /** Transfer bytes from target to the caller receiving store. */
    DOWNLOAD
}
