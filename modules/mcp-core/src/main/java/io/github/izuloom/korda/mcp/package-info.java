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
 *
 * <h2>Getting started</h2>
 * Add {@code io.github.izuloom.korda:mcp-core} to the application and use Java 25 or later.
 * Use {@link McpValidation} to check a pinned tool definition, validate the caller's arguments
 * before invoking the tool and check its output before returning it. This example runs offline
 * and handles a rejected request through {@link McpFailure}.
 *
 * <p>Save the following file as {@code consumer/McpCoreConsumer.java} under the application's Java source root
 * and run {@code consumer.McpCoreConsumer.main}.
 *
 * {@snippet file="consumer/McpCoreConsumer.java"}
 */
package io.github.izuloom.korda.mcp;
