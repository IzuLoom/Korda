package io.github.izuloom.korda.harness;

/**
 * Sort direction for retrieval hit scores within their declared scoring metric.
 */
public enum Direction {

    /** Larger numerical scores indicate higher relevance. */
    HIGHER_FIRST,

    /** Smaller numerical scores (such as distances) indicate higher relevance. */
    LOWER_FIRST
}
