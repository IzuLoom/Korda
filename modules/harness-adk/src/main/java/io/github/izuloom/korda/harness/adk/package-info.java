/**
 * Google Cloud ADK implementation of the Korda {@link io.github.izuloom.korda.harness.Harness}.
 *
 * <p>This {@code ai-jvm} module exports only the 26 public composition, identity, policy, and
 * durable journal SPI types in {@code io.github.izuloom.korda.harness.adk} alongside the published
 * {@code harness-api} and {@code skills} contracts. All Google ADK ({@code com.google.adk}),
 * Google Gen AI ({@code com.google.genai}), Google Auth, RxJava, and Jackson classes remain
 * strictly behind the implementation boundary.</p>
 *
 * <h2>Standalone assembly</h2>
 * {@snippet file="consumer/HarnessAdkConsumer.java"}
 */
package io.github.izuloom.korda.harness.adk;
