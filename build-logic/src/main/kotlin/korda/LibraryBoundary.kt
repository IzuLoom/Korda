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
import org.gradle.api.tasks.compile.JavaCompile
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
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
 * Rejects Kotlin compiler plugins on [project] regardless of application order. Checks selected
 * projects before task execution and checks generated sources again just before javac runs.
 * Build logic and CI run in separate projects and may use the Kotlin DSL.
 */
internal fun enforceJavaOnly(project: Project) {
    for (id in listOf(
        "org.jetbrains.kotlin.jvm", "org.jetbrains.kotlin.multiplatform", "org.jetbrains.kotlin.android",
        "org.jetbrains.kotlin.js", "org.gradle.kotlin.kotlin-dsl", "kotlin", "kotlin-android",
    )) {
        project.pluginManager.withPlugin(id) {
            throw IllegalArgumentException("Java-only module ${project.path} cannot apply Kotlin plugin '$id'")
        }
    }
    project.gradle.taskGraph.whenReady {
        if (allTasks.any { it.project == project }) requireJavaSources(project)
    }
    project.tasks.withType(JavaCompile::class.java).configureEach {
        doFirst { requireJavaSources(project) }
    }
}

/**
 * Checks the source roots of [project], including tests, external probes and custom source sets.
 * Throws with the offending path even if Gradle's Java file filters would silently ignore it.
 */
private fun requireJavaSources(project: Project) {
    val roots = linkedSetOf(
        project.file("src"), project.file("consumers"), project.file("examples"),
        project.layout.buildDirectory.dir("generated").get().asFile,
    )
    project.extensions.findByType(SourceSetContainer::class.java)?.forEach { set ->
        roots.addAll(set.allSource.srcDirs)
    }
    for (root in roots) {
        if (!root.isDirectory) continue
        val source = project.fileTree(root).firstOrNull { file ->
            file.extension.equals("kt", ignoreCase = true) ||
                (file.extension.equals("kts", ignoreCase = true) && !file.name.endsWith(".gradle.kts"))
        }
        require(source == null) { "Java-only module ${project.path} contains Kotlin source: $source" }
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

    requireJavaSources(project)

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
            if (dep is FileCollectionDependency) {
                require(spec.profile == "gradle-host" && isGradleHostBuiltinFileDependency(project, config.name, dep)) {
                    "File/FileTree/bare-JAR dependency is forbidden in :$artifactId (${config.name}): $dep"
                }
                continue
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

/**
 * Permits Gradle's built-in `gradleApi()` and `gradleTestKit()` file collections on `gradle-host`
 * projects only when every resolved file is a JAR strictly inside Gradle's own installation
 * (`gradleHomeDir`) or generated Gradle API jar directory (`caches/<version>/generated-gradle-jars`),
 * plus `java-gradle-plugin`'s auto-wired `pluginUnderTestMetadata` directory on `testRuntimeOnly`.
 * Rejects empty collections, symlinks escaping those roots, and any user `files(...)` outside them.
 */
internal fun isGradleHostBuiltinFileDependency(
    project: Project,
    configName: String,
    dep: FileCollectionDependency,
): Boolean {
    val files = dep.files.files
    if (files.isEmpty()) return false
    if (configName == "testRuntimeOnly") {
        val metadataDir = project.layout.buildDirectory.dir("pluginUnderTestMetadata").get().asFile
            .toPath().toAbsolutePath().normalize()
        if (files.size == 1 && files.single().toPath().toAbsolutePath().normalize() == metadataDir) {
            return true
        }
    }
    val allowedRoots = buildList {
        project.gradle.gradleHomeDir?.takeIf { it.isDirectory }?.toPath()?.toRealPath()?.let(::add)
        val genJars = project.gradle.gradleUserHomeDir.toPath()
            .resolve("caches/${project.gradle.gradleVersion}/generated-gradle-jars")
        if (Files.isDirectory(genJars)) add(genJars.toRealPath())
    }
    if (allowedRoots.isEmpty()) return false
    return files.all { file ->
        if (!file.isFile || !file.name.endsWith(".jar", ignoreCase = true)) return@all false
        val real = file.toPath().toRealPath()
        allowedRoots.any { root -> real.startsWith(root) }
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
 * - [verificationFile] covers each third-party file, scope and origin exactly once. It may
 *   be omitted only if no third-party files were resolved. Korda files use [allowedKorda].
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
            val (bytes, sha) = streamHashRegularFile(file)
            val ext = artifact.extension ?: "jar"
            val classifier = artifact.classifier.orEmpty()
            val origin = if (mv.group == catalog.group) {
                val (entry, expectedOrigin) = allowedKorda[mv.name]
                    ?: error("Unapproved Korda artifact ${mv.group}:${mv.name}:${mv.version} in ${config.name}")
                val fileName = file.fileName.toString()
                val invFile = entry.files.find { it.path.substringAfterLast('/') == fileName }
                    ?: error("Unexpected Korda file '$fileName' for ${mv.name}:${mv.version} (origin=$expectedOrigin)")
                require(bytes == invFile.bytes && sha == invFile.sha256) {
                    "SHA-256 mismatch for Korda artifact $fileName in :$artifactId (scope=${config.name}, origin=$expectedOrigin): " +
                        "expected=${invFile.bytes}/${invFile.sha256}, actual=$bytes/$sha"
                }
                expectedOrigin
            } else {
                "MavenRepo"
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
    verifyThirdPartyPins(artifactId, tuples.filter { it.group != catalog.group }, verificationFile)
    return tuples.sorted()
}

/**
 * Matches each third-party file in [resolved] to exactly one row of [verificationFile] for
 * [artifactId]. Missing files, stale pins, duplicate observations and altered origins all fail.
 */
internal fun verifyThirdPartyPins(
    artifactId: String,
    resolved: List<ResolvedArtifactTuple>,
    verificationFile: Path?,
) {
    val remaining = if (verificationFile != null && Files.exists(verificationFile, LinkOption.NOFOLLOW_LINKS)) {
        loadDependencyVerificationPins(verificationFile).toMutableMap()
    } else {
        mutableMapOf()
    }
    for (file in resolved) {
        val gav = "${file.group}:${file.artifact}:${file.version}"
        val key = "${file.scope}|$gav|${file.extension}|${file.classifier}"
        val suffix = file.classifier.takeIf { it.isNotEmpty() }?.let { "-$it" }.orEmpty()
        val name = "${file.artifact}-${file.version}$suffix.${file.extension}"
        val label = ":${artifactId} (file=$name, scope=${file.scope}, origin=${file.origin})"
        val pin = requireNotNull(remaining.remove(key)) {
            "Unapproved dependency in $label: $gav lacks a unique entry in dependency-verification.json"
        }
        require(pin["sha256"] == file.sha256 && pin["origin"] == file.origin) {
            "Dependency verification failed for $label: expected sha256=${pin["sha256"]}/origin=${pin["origin"]}, " +
                "actual sha256=${file.sha256}/origin=${file.origin}"
        }
    }
    require(remaining.isEmpty()) {
        "Unresolved dependency-verification.json entries for :$artifactId: ${remaining.keys.sorted()}"
    }
}

/** Returns the third-party pins in [path], rejecting duplicate scope/artifact pairs and malformed digests. */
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
