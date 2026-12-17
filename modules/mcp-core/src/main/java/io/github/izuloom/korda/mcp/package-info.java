/**
 * Standalone core value types, policy and directory contracts, and offline validation for the
 * Korda Model Context Protocol (MCP) libraries.
 *
 * <p>All public parameters, record components, collection elements, {@link java.util.Optional}
 * references, and successful non-void return values are non-null. Passing {@code null} raises a
 * synchronous {@link NullPointerException}, and invalid value shapes, sizes, ranges, or enum names
 * raise {@link IllegalArgumentException} before any I/O. Every record defensively snapshots
 * collections into unmodifiable views and overrides {@link Object#toString()} to emit only its
 * simple type name so caller and authority data never leak into diagnostics.
 */
package io.github.izuloom.korda.mcp;
