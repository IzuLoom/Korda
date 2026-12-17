/**
 * Core contracts, immutable value types, service registration bridge and host SPIs for the Korda
 * Device protocol (DEV-C01 Wire v1).
 *
 * <p>All types in this package target Java 17 with zero external runtime dependencies. Value types
 * validate all DEV-C01 bounds synchronously on construction, defensively copy byte arrays and
 * collections on entry and access, compare byte array contents by value, and sanitize
 * {@code toString()} output to the type name.
 */
package io.github.izuloom.korda.device;
