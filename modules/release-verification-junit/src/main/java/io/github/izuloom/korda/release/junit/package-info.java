/**
 * JUnit Jupiter 6.1.3 integration for Korda release verification scenarios.
 *
 * <p>This package binds declarative {@link io.github.izuloom.korda.release.junit.ReleaseScenario}
 * test methods to the immutable release verification contract in {@code release-verification}. It
 * performs read-only discovery via {@link io.github.izuloom.korda.release.junit.ScenarioDiscovery},
 * captures the verified descriptor mapping in
 * {@link io.github.izuloom.korda.release.junit.ScenarioManifest}, and manages launch-scoped
 * {@link io.github.izuloom.korda.release.ScenarioRunner} and per-method
 * {@link io.github.izuloom.korda.release.ReleaseContext} lifetimes in
 * {@link io.github.izuloom.korda.release.junit.ReleaseExtension}.
 *
 * <h2>Standalone external consumer example</h2>
 * {@snippet file="consumer/ReleaseVerificationJunitConsumer.java"}
 */
package io.github.izuloom.korda.release.junit;
