/**
 * Gradle plugin orchestrating headless release candidate staging, isolated candidate resolution,
 * evidence collection, and release gate evaluation under REL-1.
 *
 * <p>Apply plugin ID {@code io.github.izuloom.korda.release-verification} in consumer builds via
 * explicit {@code pluginManagement.repositories}. The plugin registers the project-local
 * {@link io.github.izuloom.korda.release.gradle.ReleaseVerificationExtension} extension under name
 * {@code releaseVerification} and declares lazy lifecycle tasks {@code stageCandidates},
 * {@code verifyCandidateResolution}, {@code releaseScenarios}, {@code collectEvidence}, and
 * {@code releaseGate}.
 *
 * <h2>Standalone external consumer example</h2>
 * {@snippet file="consumer/ReleaseGradlePluginConsumer.java"}
 */
package io.github.izuloom.korda.release.gradle;
