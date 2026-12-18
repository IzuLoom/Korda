/**
 * Independent Korda skill discovery, verification, activation, and bounded read contracts.
 *
 * <p>All value types in this package are immutable snapshots. Blocking source operations execute on
 * caller-supplied executors, and all diagnostic messages exclude paths, scripts, and secrets.
 *
 * <h2>Getting started</h2>
 * Add {@code io.github.izuloom.korda:skills} to the application and use Java 25 or later.
 * Open a catalog with {@link SkillCatalogs#open}, a trusted source and a caller-owned executor.
 * The example discovers a skill, verifies the pinned manifest, activates it for one scope and reads
 * a resource. Close the catalog before shutting down the executor.
 *
 * <p>Save the following file as {@code example/korda/skills/SkillsConsumerApp.java} under the application's Java source root
 * and run {@code example.korda.skills.SkillsConsumerApp.main}.
 *
 * {@snippet file="example/korda/skills/SkillsConsumerApp.java"}
 */
package io.github.izuloom.korda.skills;
