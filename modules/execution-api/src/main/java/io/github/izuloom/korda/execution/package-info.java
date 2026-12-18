/**
 * Replayable execution contract, canonical specification digests, service ports, callable
 * coordinator, and multipart content transfer coordinator for Korda.
 *
 * <p>All public parameters, record components, and collection elements are non-null. Null inputs
 * fail with {@link NullPointerException} and shape violations fail with
 * {@link IllegalArgumentException} before any I/O. Operational failures surface as
 * {@link io.github.izuloom.korda.execution.ExecutionException} carrying only a sanitized
 * {@link io.github.izuloom.korda.execution.Problem} with recognized stable codes, correlation trace
 * identity, and allowlisted details.
 *
 * <h2>Getting started</h2>
 * Add {@code io.github.izuloom.korda:execution-api} (which depends only on
 * {@code io.github.izuloom.korda:workspace} and the JDK) and use Java 25 or later. Supply explicit
 * host ports through {@link HostServices} and open a coordinator with
 * {@link ExecutionRuntime#open(ExecutionBackend, HostServices)}. The example below runs the full
 * plan, approval, submit, output observation, receipt completion, denial, and recovery flow using
 * standalone ports without any process runner or SDK dependency.
 *
 * <p>Save the following file as {@code consumer/ExecutionApiConsumer.java} under the application's
 * Java source root and run {@code consumer.ExecutionApiConsumer.main}.
 *
 * {@snippet file="consumer/ExecutionApiConsumer.java"}
 */
package io.github.izuloom.korda.execution;
