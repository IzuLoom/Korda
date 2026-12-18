/**
 * Core contracts, immutable value types, service registration bridge and host SPIs for the Korda
 * Device protocol (DEV-C01 Wire v1).
 *
 * <p>All types in this package target Java 17 with zero external runtime dependencies. Value types
 * validate all DEV-C01 bounds synchronously on construction, defensively copy byte arrays and
 * collections on entry and access, compare byte array contents by value, and sanitize
 * {@code toString()} output to the type name.
 *
 * <h2>Getting started</h2>
 * Add {@code io.github.izuloom.korda:device-contracts} to the application and use Java 17 or later.
 * Register a typed echo handler with {@link Services}, freeze the manifest and invoke it with
 * an authenticated {@link InvocationContext}. A transport must authenticate the caller and
 * enforce the advertised permission before dispatch.
 *
 * <p>Save the following file as {@code consumer/DeviceContractsConsumer.java} under the application's Java source root
 * and run {@code consumer.DeviceContractsConsumer.main}.
 *
 * {@snippet file="consumer/DeviceContractsConsumer.java"}
 */
package io.github.izuloom.korda.device;
