package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import java.util.OptionalInt;

/**
 * Position anchor within a retrieved source using half-open Unicode scalar offsets.
 *
 * @param page optional 1-based page index
 * @param block optional 0-based block index
 * @param start nonnegative inclusive start Unicode scalar offset
 * @param end exclusive end Unicode scalar offset greater than or equal to {@code start}
 * @param anchorDigest lowercase SHA-256 hex digest of the anchored span
 */
public record Locator(
        OptionalInt page,
        OptionalInt block,
        long start,
        long end,
        String anchorDigest) {

    /** Validates optional page/block bounds, half-open offset ordering, and anchor digest. */
    public Locator {
        Validation.requireOptionalInt(page, "page");
        if (page.isPresent()) {
            Validation.requirePositive(page.getAsInt(), "page");
        }
        Validation.requireOptionalInt(block, "block");
        if (block.isPresent()) {
            Validation.requireNonNegative(block.getAsInt(), "block");
        }
        Validation.requireNonNegative(start, "start");
        Validation.requireNonNegative(end, "end");
        if (end < start) {
            throw new IllegalArgumentException("end must be greater than or equal to start");
        }
        Validation.requireSha256(anchorDigest, "anchorDigest");
    }
}
