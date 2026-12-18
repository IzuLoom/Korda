/**
 * Authenticated, bounded Model Context Protocol (MCP) server, directory, Servlet mount, and
 * explicit tool-alias gateway for the Korda MCP libraries.
 *
 * <p>This package exposes resource and prompt descriptors ({@link ResourceDef}, {@link PromptDef},
 * {@link Message}), host read/prompt callbacks ({@link ResourceReader}, {@link PromptProvider}),
 * registration and endpoint lifetimes ({@link Registration}, {@link RunningServer},
 * {@link McpServerBuilder}), explicit alias forwarding ({@link McpGateway}), and the optional
 * provided-scope Jakarta Servlet entry point ({@link ServletMount}). Plain stdio consumers load
 * and execute without Jakarta Servlet classes on the runtime classpath.
 *
 * <p>All public parameters, record components, collection elements, and successful non-void return
 * values are non-null. Passing {@code null} raises a synchronous {@link NullPointerException}, and
 * invalid shapes, duplicates, or bounds raise {@link IllegalArgumentException} or
 * {@link io.github.izuloom.korda.mcp.McpFailure} before exposing any endpoint.
 *
 * <h2>Getting started</h2>
 * Add {@code io.github.izuloom.korda:mcp-server} on Java 25 or later. Register tools, resources,
 * or prompts on {@link McpServerBuilder}, serve an authenticated stdio endpoint with
 * {@link McpServerBuilder#serve}, or mount an authenticated HTTPS Servlet endpoint with
 * {@link ServletMount#mount}, and await {@link RunningServer#drain} on shutdown.
 *
 * <p>Save the following file as {@code consumer/McpServerConsumer.java} under the application's
 * Java source root and run {@code consumer.McpServerConsumer.main}.
 *
 * {@snippet file="consumer/McpServerConsumer.java"}
 */
package io.github.izuloom.korda.mcp.server;
