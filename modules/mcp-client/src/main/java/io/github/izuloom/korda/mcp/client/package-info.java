/**
 * Authenticated, bounded Model Context Protocol (MCP) client sessions for the Korda MCP libraries.
 *
 * <p>This package exposes the caller-selected transport targets ({@link HttpTarget} and
 * {@link ChildTarget}), peer specification ({@link ServerSpec}), negotiated capabilities
 * ({@link Capabilities}), host credential and process supervision SPIs ({@link CredentialSource},
 * {@link McpProcessSupervisor}, {@link Child}), factory ({@link McpClientFactory}), and
 * thread-safe session handle ({@link McpPeer}). All underlying MCP SDK, Reactor, and JSON
 * implementation types remain private behind the module boundary.
 *
 * <p>All public parameters, record components, collection elements, {@link java.util.Optional}
 * references, and successful non-void completion values are non-null (except {@code Void}). Passing
 * {@code null} raises a synchronous {@link NullPointerException}, and invalid value shapes or
 * ranges raise {@link IllegalArgumentException} before any I/O. Every record defensively snapshots
 * collections and redacts {@link Object#toString()} to its simple type name.
 *
 * <h2>Getting started</h2>
 * Add {@code io.github.izuloom.korda:mcp-client} on Java 25 or later. Provide a
 * {@link CredentialSource}, optional {@link McpProcessSupervisor}, {@link io.github.izuloom.korda.mcp.ToolPolicy},
 * host {@link java.util.concurrent.Executor}, and UTC {@link java.time.Clock} to
 * {@link McpClientFactory}, then connect to an approved endpoint, traverse its directory, invoke a
 * tool pinned to {@link McpPeer#directoryRevision()}, and await {@link McpPeer#drain}.
 *
 * <p>Save the following file as {@code consumer/McpClientConsumer.java} under the application's
 * Java source root and run {@code consumer.McpClientConsumer.main}.
 *
 * {@snippet file="consumer/McpClientConsumer.java"}
 */
package io.github.izuloom.korda.mcp.client;
