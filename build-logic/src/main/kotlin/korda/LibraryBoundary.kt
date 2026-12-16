package korda

import org.gradle.api.Project
import org.gradle.api.artifacts.Configuration
import org.gradle.api.artifacts.ExternalModuleDependency
import org.gradle.api.artifacts.FileCollectionDependency
import org.gradle.api.artifacts.ProjectDependency
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.artifacts.repositories.MavenArtifactRepository
import org.gradle.api.artifacts.result.ResolvedComponentResult
import org.gradle.api.artifacts.result.ResolvedDependencyResult
import org.gradle.api.tasks.SourceSetContainer
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.PriorityQueue

/** Closure calculation result for compile (C) and acceptance (Q) phases of one artifact. */
internal data class ClosureReadiness(
    val artifactId: String,
    val compileClosure: List<String>,
    val acceptClosure: List<String>,
    val compileMissing: List<String>,
    val acceptMissing: List<String>,
)

/** Explicit blocked status returned when a required public or upstream artifact/file is missing. */
internal class BlockedPublicException(
    val artifactId: String,
    val coordinate: String,
    val missingFile: String,
    val observation: String,
) : IllegalStateException("BLOCKED_PUBLIC($artifactId): $coordinate [$missingFile] - $observation")

/** One normalized resolved dependency record for resolver-parity and lock verification. */
internal data class ResolvedArtifactTuple(
    val lane: String,
    val scope: String,
    val group: String,
    val artifact: String,
    val version: String,
    val extension: String,
    val classifier: String,
    val sha256: String,
    val origin: String,
) : Comparable<ResolvedArtifactTuple> {
    override fun compareTo(other: ResolvedArtifactTuple): Int = compareValuesBy(
        this,
        other,
        { it.lane },
        { it.scope },
        { it.group },
        { it.artifact },
        { it.version },
        { it.extension },
        { it.classifier },
        { it.sha256 },
    )
}

/** Combined availability view pairing verified Maven Central public inputs with verified local upstream inputs. */
internal data class CombinedInventories(
    val publicInventory: ArtifactInventory,
    val localUpstreamInventory: ArtifactInventory?,
    val localUpstreamRepo: Path?,
) {
    /** Looks up an artifact ID and its origin label (`MavenRepo` or `LocalUpstream`). */
    fun lookup(id: String): Pair<InventoryArtifact, String>? {
        val pub = publicInventory.artifacts[id]
        val local = localUpstreamInventory?.artifacts?.get(id)
        require(!(pub != null && local != null)) {
            "Artifact '$id' appears in both public inventory and local upstream inventory"
        }
        return when {
            pub != null -> pub to "MavenRepo"
            local != null -> local to "LocalUpstream"
            else -> null
        }
    }

    /** Returns the union of all verified artifact IDs across public and local upstream inventories. */
    fun availableIds(): Set<String> =
        publicInventory.artifacts.keys + (localUpstreamInventory?.artifacts?.keys ?: emptySet())
}

/**
 * Computes compile closure (C) and acceptance closure (Q) per ENG-01.
 *
 * C begins with direct `public` roots; Q begins with `public + acceptAlso`. Every subsequent hop
 * follows ONLY `public` edges of the referenced artifact (never transitive `acceptAlso`). External
 * leaves (`existing`, e.g. `mxc`) terminate traversal. Cycles, self-edges and unknown IDs fail.
 */
internal fun computeClosures(
    catalog: LibraryCatalog,
    artifactId: String,
    availableIds: Set<String>,
): ClosureReadiness {
    val target = catalog.artifacts[artifactId]
        ?: throw IllegalArgumentException("Unknown catalog artifact '$artifactId'")
    val compileSet = traverseClosure(catalog, artifactId, target.publicDeps)
    val acceptSet = traverseClosure(catalog, artifactId, target.publicDeps + target.acceptAlso)
    return ClosureReadiness(
        artifactId = artifactId,
        compileClosure = compileSet.sorted(),
        acceptClosure = acceptSet.sorted(),
        compileMissing = (compileSet - availableIds).sorted(),
        acceptMissing = (acceptSet - availableIds).sorted(),
    )
}

private fun traverseClosure(
    catalog: LibraryCatalog,
    ownerId: String,
    directRoots: List<String>,
): Set<String> {
    val visited = linkedSetOf<String>()
    val queue = PriorityQueue<String>()
    for (root in directRoots) {
        require(root != ownerId) { "Self-edge in catalog for '$ownerId'" }
        queue.add(root)
    }
    while (queue.isNotEmpty()) {
        val current = queue.poll()
        require(current != ownerId) { "Dependency cycle back to '$ownerId'" }
        if (!visited.add(current)) continue
        when {
            current in catalog.existing -> Unit // Known external leaf (e.g. mxc)
            current in catalog.artifacts -> {
                val next = catalog.artifacts.getValue(current)
                for (dep in next.publicDeps) {
                    require(dep != current) { "Self-edge in catalog for '$current'" }
                    if (dep !in visited) queue.add(dep)
                }
            }
            else -> throw IllegalArgumentException("Unknown Korda artifact '$current' referenced from '$ownerId'")
        }
    }
    return visited
}

/**
 * Verifies every direct and transitive Korda input for [lane] ("compile" or "acceptance") against
 * [inventories]. Returns the ordered allowed GAV map (`id -> version`) or throws [BlockedPublicException].
 */
internal fun verifyClosureAvailability(
    catalog: LibraryCatalog,
    artifactId: String,
    inventories: CombinedInventories,
    includeAcceptanceRoots: Boolean,
): Map<String, Pair<InventoryArtifact, String>> {
    val target = catalog.artifacts[artifactId]
        ?: throw IllegalArgumentException("Unknown catalog artifact '$artifactId'")
    val roots = if (includeAcceptanceRoots) target.publicDeps + target.acceptAlso else target.publicDeps
    val closure = traverseClosure(catalog, artifactId, roots).sorted()
    val allowed = linkedMapOf<String, Pair<InventoryArtifact, String>>()
    for (id in closure) {
        val found = inventories.lookup(id)
            ?: throw BlockedPublicException(
                artifactId = id,
                coordinate = "${catalog.group}:$id:<missing>",
                missingFile = "<inventory entry>",
                observation = "Required by $artifactId (${if (includeAcceptanceRoots) "acceptance" else "compile"} lane) " +
                    "but absent from verified public and local upstream inventories",
            )
        val (entry, origin) = found
        if (origin == "LocalUpstream") {
            val repo = requireNotNull(inventories.localUpstreamRepo) {
                "localUpstreamRepo is required when resolving local upstream '$id'"
            }
            verifyLocalInventoryFiles(repo, entry, catalog.group)
        }
        allowed[id] = entry to origin
    }
    return allowed
}

/** Verifies every file listed in [entry] exists cleanly in [repo] with exact byte size and SHA-256. */
internal fun verifyLocalInventoryFiles(repo: Path, entry: InventoryArtifact, group: String) {
    require(Files.isDirectory(repo) && !Files.isSymbolicLink(repo)) {
        "Local upstream repository is missing or symbolic: $repo"
    }
    val realRepo = repo.toRealPath()
    for (fileSpec in entry.files) {
        val resolved = repo.resolve(fileSpec.path)
        if (!Files.exists(resolved)) {
            throw BlockedPublicException(
                artifactId = entry.id,
                coordinate = "$group:${entry.id}:${entry.version}",
                missingFile = fileSpec.path,
                observation = "Missing verified local upstream file in $repo",
            )
        }
        require(!Files.isSymbolicLink(resolved) && resolved.toRealPath().startsWith(realRepo)) {
            "Local upstream file escapes repository or is a symlink: $resolved"
        }
        val (actualBytes, actualSha) = streamHashRegularFile(resolved)
        require(actualBytes == fileSpec.bytes && actualSha == fileSpec.sha256) {
            "Tampered local upstream file ${fileSpec.path} (origin=LocalUpstream, expected=${fileSpec.bytes}/${fileSpec.sha256}, " +
                "actual=$actualBytes/$actualSha)"
        }
    }
}

/**
 * Validates that a module's declared source roots, repositories, and dependencies obey E5/ENG-01
 * boundaries BEFORE compilation starts.
 */
internal fun validateDeclaredBoundaries(
    project: Project,
    catalog: LibraryCatalog,
    artifactId: String,
    isPlatform: Boolean = false,
) {
    val spec = catalog.artifacts[artifactId]
        ?: throw IllegalArgumentException("Unknown catalog artifact '$artifactId'")

    // 1. Reject any project-level repository (including mavenLocal and private repos).
    val projectRepos = project.repositories.toList()
    require(projectRepos.isEmpty()) {
        "Project :$artifactId must not declare project-level repositories: " +
            projectRepos.joinToString { it.name }
    }

    // 2. Reject any source or resource directory escaping the module's own projectDir.
    val moduleRoot = if (project.projectDir.exists()) {
        project.projectDir.toPath().toRealPath()
    } else {
        project.projectDir.toPath().toAbsolutePath().normalize()
    }
    val sourceSets = project.extensions.findByType(SourceSetContainer::class.java)
    sourceSets?.forEach { set ->
        for (dir in set.allSource.srcDirs) {
            if (!dir.exists()) {
                val normalized = dir.toPath().toAbsolutePath().normalize()
                require(normalized.startsWith(moduleRoot)) {
                    "Source directory outside module root in :$artifactId (${set.name}): $dir"
                }
            } else {
                val real = dir.toPath().toRealPath()
                require(real.startsWith(moduleRoot)) {
                    "Source directory outside module root in :$artifactId (${set.name}): $dir -> $real"
                }
            }
        }
    }

    // 3. Reject project(...), files(...), dynamic/snapshot versions, and unauthorized direct Korda edges.
    val allowedDirectKorda = spec.publicDeps.toSet()
    val kordaGroup = catalog.group
    for (config in project.configurations) {
        if (config.name.startsWith("kordaTool")) continue
        for (dep in config.dependencies) {
            require(dep !is ProjectDependency) {
                "Sibling Gradle project dependency '${dep.name}' is forbidden in :$artifactId (${config.name})"
            }
            require(dep !is FileCollectionDependency) {
                "File/FileTree/bare-JAR dependency is forbidden in :$artifactId (${config.name}): $dep"
            }
            if (isPlatform) {
                throw IllegalArgumentException(
                    "Platform module :$artifactId must not declare runtime/compile dependency $dep in ${config.name}"
                )
            }
            if (dep is ExternalModuleDependency) {
                require(!dep.isChanging) {
                    "Changing dependency ${dep.group}:${dep.name}:${dep.version} is forbidden in :$artifactId (${config.name})"
                }
                val ver = dep.version
                if (ver != null) {
                    require(!isDynamicOrSnapshotVersion(ver)) {
                        "Dynamic or snapshot version '${dep.group}:${dep.name}:$ver' is forbidden in :$artifactId (${config.name})"
                    }
                }
                if (dep.group == kordaGroup) {
                    require(dep.name in allowedDirectKorda) {
                        "Unauthorized direct Korda dependency '${dep.group}:${dep.name}' in :$artifactId (${config.name}); " +
                            "allowed direct public roots: ${allowedDirectKorda.sorted()}"
                    }
                }
            }
        }
        // Validate BOM dependency constraints on platform projects.
        if (isPlatform) {
            val seen = mutableSetOf<String>()
            for (constraint in config.dependencyConstraints) {
                val group = constraint.group
                val name = constraint.name
                val version = constraint.version ?: error("Platform constraint $group:$name must pin an exact version")
                require(group == kordaGroup) { "Platform :$artifactId forbids third-party constraint $group:$name" }
                require(name != artifactId) { "Platform :$artifactId cannot constrain itself" }
                require(name in allowedDirectKorda) {
                    "Platform :$artifactId constraint '$name' is outside reviewed set ${allowedDirectKorda.sorted()}"
                }
                require(semverPattern.matches(version)) {
                    "Platform constraint $group:$name:$version must be an immutable stable version"
                }
                require(constraint.versionConstraint.strictVersion.isEmpty() &&
                    constraint.versionConstraint.rejectedVersions.isEmpty()) {
                    "Platform constraint $group:$name must not use strict or rejected overrides"
                }
                require(seen.add("$group:$name")) { "Duplicate platform constraint $group:$name" }
            }
        }
    }
}

/** Returns true for version ranges, plus-versions, latest.*, or SNAPSHOT coordinates. */
internal fun isDynamicOrSnapshotVersion(version: String): Boolean {
    val trimmed = version.trim()
    return trimmed.isEmpty() ||
        trimmed.endsWith("-SNAPSHOT", ignoreCase = true) ||
        '+' in trimmed ||
        '[' in trimmed ||
        ']' in trimmed ||
        '(' in trimmed ||
        ')' in trimmed ||
        trimmed.startsWith("latest.", ignoreCase = true)
}

/**
 * Inspects resolved dependency graphs and artifact files of [configurations], verifying:
 * - No project or composite substitution occurred (even if file hashes match).
 * - Every resolved Korda artifact is inside [allowedKorda] with exact version and SHA-256.
 * - Optional per-module reviewed verification manifest [verificationFile] matches every resolved file, scope and origin.
 * - Optional bytecode floor check at [floor] passes on every resolved runtime JAR.
 */
internal fun verifyResolvedConfigurations(
    artifactId: String,
    catalog: LibraryCatalog,
    configurations: List<Configuration>,
    allowedKorda: Map<String, Pair<InventoryArtifact, String>>,
    verificationFile: Path?,
    floor: Int?,
): List<ResolvedArtifactTuple> {
    val expectedPins: Map<String, Map<String, String>> = if (verificationFile != null && Files.isRegularFile(verificationFile)) {
        loadDependencyVerificationPins(verificationFile)
    } else {
        emptyMap()
    }
    val tuples = mutableListOf<ResolvedArtifactTuple>()

    for (config in configurations) {
        if (!config.isCanBeResolved) continue
        val result = config.incoming.resolutionResult
        val allComponents = result.allComponents
        for (component in allComponents) {
            if (component == result.root) continue
            val id = component.id
            require(id !is ProjectComponentIdentifier) {
                "Resolved sibling project component '$id' is forbidden in :$artifactId (${config.name})"
            }
            val reason = component.selectionReason
            require(!reason.isCompositeSubstitution) {
                "Composite build substitution is forbidden for '$id' in :$artifactId (${config.name})"
            }
            for (desc in reason.descriptions) {
                val text = desc.description.lowercase()
                require("substituted" !in text && "substitution" !in text) {
                    "Dependency substitution is forbidden for '$id' in :$artifactId (${config.name}): ${desc.description}"
                }
            }
            if (id is ModuleComponentIdentifier) {
                require(!isDynamicOrSnapshotVersion(id.version)) {
                    "Resolved mutable/snapshot version '$id' in :$artifactId (${config.name})"
                }
                if (id.group == catalog.group) {
                    val allowed = allowedKorda[id.module]
                        ?: throw IllegalArgumentException(
                            "Transitive or direct Korda edge '${id.group}:${id.module}:${id.version}' in :$artifactId " +
                                "(${config.name}) is outside reviewed closure ${allowedKorda.keys.sorted()}"
                        )
                    require(allowed.first.version == id.version) {
                        "Korda version mismatch for '${id.module}' in :$artifactId (${config.name}): " +
                            "expected ${allowed.first.version}, resolved ${id.version}"
                    }
                }
            }
        }
        // Check that direct Korda requests of the root match declared direct public roots.
        val directAllowed = catalog.artifacts.getValue(artifactId).publicDeps.toSet()
        for (dep in result.root.dependencies) {
            if (dep is ResolvedDependencyResult) {
                val selectedId = dep.selected.id
                if (selectedId is ModuleComponentIdentifier && selectedId.group == catalog.group) {
                    require(selectedId.module in directAllowed) {
                        "Direct Korda request '${selectedId.module}' in :$artifactId (${config.name}) is not in direct roots ${directAllowed.sorted()}"
                    }
                }
            }
        }

        // Verify actual resolved artifact files and SHA-256 digests.
        val resolvedArtifacts = config.resolvedConfiguration.resolvedArtifacts
        for (artifact in resolvedArtifacts) {
            val mv = artifact.moduleVersion.id
            val file = artifact.file.toPath()
            val (_, sha) = streamHashRegularFile(file)
            val ext = artifact.extension ?: "jar"
            val classifier = artifact.classifier.orEmpty()
            val origin = if (mv.group == catalog.group) {
                val (entry, expectedOrigin) = allowedKorda[mv.name]
                    ?: error("Unapproved Korda artifact ${mv.group}:${mv.name}:${mv.version} in ${config.name}")
                val fileName = file.fileName.toString()
                val invFile = entry.files.find { it.path.substringAfterLast('/') == fileName }
                    ?: error("Unexpected Korda file '$fileName' for ${mv.name}:${mv.version} (origin=$expectedOrigin)")
                require(sha == invFile.sha256) {
                    "SHA-256 mismatch for Korda artifact $fileName in :$artifactId (scope=${config.name}, origin=$expectedOrigin): " +
                        "expected=${invFile.sha256}, actual=$sha"
                }
                expectedOrigin
            } else {
                "MavenRepo"
            }

            if (expectedPins.isNotEmpty()) {
                val key = "${config.name}|${mv.group}:${mv.name}:${mv.version}|$ext|$classifier"
                val pin = expectedPins[key]
                    ?: throw IllegalArgumentException(
                        "Unapproved dependency in :$artifactId (file=${file.fileName}, scope=${config.name}, origin=$origin): " +
                            "${mv.group}:${mv.name}:${mv.version} not present in dependency-verification.json"
                    )
                require(pin["sha256"] == sha && pin["origin"] == origin) {
                    "Dependency verification failed for :$artifactId (file=${file.fileName}, scope=${config.name}, origin=$origin): " +
                        "expected sha256=${pin["sha256"]}/origin=${pin["origin"]}, actual sha256=$sha/origin=$origin"
                }
            }

            if (floor != null && ext == "jar" && config.name == "runtimeClasspath") {
                inspectJarFloor(file, floor)
            }

            tuples += ResolvedArtifactTuple(
                lane = "gradle",
                scope = config.name,
                group = mv.group,
                artifact = mv.name,
                version = mv.version,
                extension = ext,
                classifier = classifier,
                sha256 = sha,
                origin = origin,
            )
        }
    }
    return tuples.sorted()
}

private fun loadDependencyVerificationPins(path: Path): Map<String, Map<String, String>> {
    val root = readStrictJsonFile(path)
    require((root["schema"] as? Long) == 1L) { "Unsupported dependency-verification.json schema in $path" }
    val entries = root["dependencies"] as? List<*> ?: error("Missing dependencies array in $path")
    val map = linkedMapOf<String, Map<String, String>>()
    for (entry in entries) {
        val obj = entry as? Map<*, *> ?: error("Invalid dependency verification entry in $path")
        val scope = obj["scope"] as String
        val gav = obj["gav"] as String
        val ext = (obj["extension"] as? String) ?: "jar"
        val classifier = (obj["classifier"] as? String).orEmpty()
        val sha = obj["sha256"] as String
        val origin = obj["origin"] as String
        require(sha256Pattern.matches(sha)) { "Invalid sha256 in $path for $gav" }
        val key = "$scope|$gav|$ext|$classifier"
        require(key !in map) { "Duplicate verification entry '$key' in $path" }
        map[key] = mapOf("sha256" to sha, "origin" to origin)
    }
    return map
}

/** Verifies that Gradle settings repositories allow only HTTPS Maven Central plus optional verified LocalUpstream. */
internal fun validateSettingsRepositories(repositories: List<MavenArtifactRepository>, allowedLocalRepo: Path?) {
    val allowedCentral = setOf("https://repo.maven.apache.org/maven2", "https://repo.maven.apache.org/maven2/")
    for (repo in repositories) {
        val url = repo.url.toString()
        val isCentral = url in allowedCentral
        val isAllowedLocal = allowedLocalRepo != null &&
            repo.url.scheme == "file" &&
            Path.of(repo.url).toRealPath() == allowedLocalRepo.toRealPath()
        require(isCentral || isAllowedLocal) {
            "Unapproved Maven repository '${repo.name}' ($url); only HTTPS Maven Central or verified LocalUpstream is permitted"
        }
        require(!repo.name.equals("MavenLocal", ignoreCase = true) && !url.contains("/.m2/repository")) {
            "mavenLocal() repository is forbidden: ${repo.name} ($url)"
        }
    }
}
