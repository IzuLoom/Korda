/**
 * Policy-first headless sandbox admission, deterministic digest framing, lifecycle interfaces, and
 * fenced crash-recovery contracts for Korda.
 *
 * <p>This artifact depends solely on {@code io.github.izuloom.korda:workspace} at runtime and
 * deliberately excludes backend SDKs, embedded databases, Spring, and ambient global state.
 *
 * <h2>Standalone external consumer example</h2>
 * {@snippet file="consumer/SandboxConsumer.java"}
 */
package io.github.izuloom.korda.sandbox;
