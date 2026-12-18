/**
 * Public API for Korda release verification, candidate sealing, deterministic scenario execution,
 * external evidence ingestion, release gate adjudication, and atomic report output (REL-1.1–1.3).
 *
 * <h2>Getting started</h2>
 * Add {@code io.github.izuloom.korda:release-verification} to the application and use Java 21 or later.
 * Resolve a {@link ReleasePlan}, seal the candidate and run the checks in a try-with-resources
 * block. Closing the context sends the evidence to the sink. The example uses local fixtures.
 * In a release job the host must authenticate assignments, process exit and cleanup before calling
 * {@link ReleaseGate#evaluate}.
 *
 * <p>Save the following file as {@code consumer/ReleaseVerificationConsumer.java} under the application's Java source root
 * and run {@code consumer.ReleaseVerificationConsumer.main}.
 *
 * {@snippet file="consumer/ReleaseVerificationConsumer.java"}
 */
package io.github.izuloom.korda.release;
