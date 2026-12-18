/**
 * Transport-neutral MCP-to-Device bridge connecting {@code io.github.izuloom.korda:mcp-core}
 * {@link io.github.izuloom.korda.mcp.ToolHandler} endpoints to
 * {@code io.github.izuloom.korda:device-contracts} {@link io.github.izuloom.korda.device.DeviceClient}
 * and {@link io.github.izuloom.korda.device.Services} handlers with locked Jackson Core 3.2.1
 * streaming codecs.
 *
 * <p>Routes fix one validated {@link io.github.izuloom.korda.mcp.ToolDef} and exact
 * {@link io.github.izuloom.korda.device.Endpoint} before approval. Outbound and receiver sides
 * enforce strict 32 KiB canonical UTF-8 payload limits, eight-field DEV-C01 dispatch digests,
 * per-hop grant issuance and disclosure checks, durable {@link Correlations} audit transitions,
 * single-slot coalesced progress, and cooperative cancellation polling without depending on any
 * WebSocket transport, Spring Boot, or MCP SDK implementation.
 *
 * <h2>Getting started</h2>
 * Add {@code io.github.izuloom.korda:mcp-device} to the application and use Java 25 or later.
 * Register {@link McpDeviceBridge#method()} with {@link McpDeviceBridge#receiver(java.util.Map)}
 * on a {@link io.github.izuloom.korda.device.Services} instance before freezing its manifest,
 * expose explicit {@link DeviceRoute} handlers through {@link McpDeviceBridge#expose(DeviceRoute)},
 * and drain cleanly on shutdown.
 *
 * <p>Save the following file as {@code consumer/McpDeviceConsumer.java} under the application's
 * Java source root and run {@code consumer.McpDeviceConsumer.main}.
 *
 * {@snippet file="consumer/McpDeviceConsumer.java"}
 */
package io.github.izuloom.korda.mcp.device;
