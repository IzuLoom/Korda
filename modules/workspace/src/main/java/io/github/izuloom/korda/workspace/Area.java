package io.github.izuloom.korda.workspace;

/**
 * Logical workspace areas mapped as six distinct sibling roots in declaration order.
 *
 * <p>No aliasing is permitted between areas. Declaration order fixes the six mapping triples in the
 * workspace lease protocol: {@code work}, {@code home}, {@code tmp}, {@code cache}, {@code logs},
 * and {@code artifacts}.
 */
public enum Area {
    /** Primary workspace tree ({@code work}). */
    WORKSPACE,
    /** Job-private home directory ({@code home}). */
    HOME,
    /** Job-private temporary scratch directory ({@code tmp}). */
    TEMP,
    /** Job-private cache directory ({@code cache}). */
    CACHE,
    /** Job-private log directory ({@code logs}). */
    LOGS,
    /** Job-private exportable artifacts directory ({@code artifacts}). */
    ARTIFACTS
}
