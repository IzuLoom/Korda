/**
 * Spring Boot 4.2 servlet WebSocket starter implementing the server-side DEV-C01 Wire v1
 * {@link DeviceGateway} and opt-in {@link DeviceGatewayAutoConfiguration}.
 *
 * <p>Exposes {@code io.github.izuloom.korda:device-contracts} as its public API and integrates
 * Spring Boot 4.2.0, Spring Framework 7.1.0, and Jackson Core 3.1.8 without adding any JDK
 * connector, AI, MCP, MXC or database driver dependency to the runtime closure. Auto-configuration
 * stays disabled by default ({@code korda.device.gateway.enabled=false}) and validates all
 * mandatory host SPIs, strict origin allowlists, and named executors before mapping the single
 * WebSocket route.
 *
 * <h2>Getting started</h2>
 * Add {@code io.github.izuloom.korda:device-spring-boot-starter} to a Spring Boot 4.2 servlet
 * application on Java 25 or later, supply the required DEV-C01 host SPI beans and executors
 * qualified {@code kordaDeviceWorkers} and {@code kordaDeviceTimers}, and enable
 * {@code korda.device.gateway.enabled=true} with an explicit {@code node-id} and origin or native
 * policy.
 *
 * <p>Save the following file as {@code consumer/DeviceSpringStarterConsumer.java} under the
 * application's Java source root and run {@code consumer.DeviceSpringStarterConsumer.main}.
 *
 * {@snippet file="consumer/DeviceSpringStarterConsumer.java"}
 */
package io.github.izuloom.korda.device.spring;
