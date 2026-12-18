/**
 * Session, run, approval and tool execution contracts for Java applications.
 *
 * <h2>Getting started</h2>
 * Add {@code io.github.izuloom.korda:harness-api} to the application and use Java 25 or later.
 * Start with {@link Harnesses} to assemble a registry and an in-memory run store. The example
 * supplies the driver and host ports, handles a tool approval and accounts for usage. For durable
 * sessions provide a persistent {@link RunStore} and recover before accepting requests.
 *
 * <p>Save the following file as {@code example/korda/harness/HarnessApiConsumerApp.java} under the application's Java source root
 * and run {@code example.korda.harness.HarnessApiConsumerApp.main}.
 *
 * {@snippet file="example/korda/harness/HarnessApiConsumerApp.java"}
 */
package io.github.izuloom.korda.harness;
