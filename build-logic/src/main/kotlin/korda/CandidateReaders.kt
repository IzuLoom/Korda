package korda

import org.gradle.api.GradleException
import org.gradle.api.Project
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.zip.ZipFile

/** One entry in a canonical REL-1 CandidateSet manifest. */
internal data class CandidateFileEntry(
    val path: String,
    val gav: String,
    val classifier: String,
    val size: Long,
    val sha256: String,
)

/** Verified immutable REL-1 candidate set with its canonical manifest digest. */
internal data class SealedCandidate(
    val root: Path,
    val repositoryRoot: Path,
    val releaseId: String,
    val commit: String,
    val entries: List<CandidateFileEntry>,
    val digest: String,
)

private val producerTaskNames = setOf(
    "compileJava",
    "processResources",
    "classes",
    "jar",
    "sourcesJar",
    "javadocJar",
    "javadoc",
    "assemble",
    "build",
    "check",
    "checkAll",
    "stageMaven",
    "generateMetadataFileForMavenJavaPublication",
    "generatePomFileForMavenJavaPublication",
    "generateMetadataFileForPlatformPublication",
    "generatePomFileForPlatformPublication",
    "generateMetadataFileForPluginMavenPublication",
    "generatePomFileForPluginMavenPublication",
    "generatePomFileForReleaseVerificationPluginMarkerMavenPublication",
)

/**
 * Reserves an exclusive directory at [path] using OS CREATE_NEW semantics.
 * Refuses pre-existing paths, symlinks, or symlink ancestors so concurrent workers never collide.
 */
internal fun reserveExclusiveDirectory(path: Path): Path {
    require(path.isAbsolute) { "Exclusive output path must be absolute: $path" }
    val normalized = path.normalize()
    val parent = normalized.parent ?: error("Path has no parent directory: $normalized")
    Files.createDirectories(parent)
    requireNoSymlinkAncestors(parent)
    if (Files.exists(normalized, LinkOption.NOFOLLOW_LINKS)) {
        throw FileAlreadyExistsException(normalized.toString(), null, "Target directory already exists or is occupied")
    }
    return Files.createDirectory(normalized)
}

/** Rejects any symbolic link component from root down to [dir]. */
internal fun requireNoSymlinkAncestors(dir: Path) {
    var cursor: Path? = dir.toAbsolutePath().normalize()
    while (cursor != null) {
        if (Files.exists(cursor, LinkOption.NOFOLLOW_LINKS)) {
            require(!Files.isSymbolicLink(cursor)) { "Symbolic link ancestor is forbidden: $cursor" }
        }
        cursor = cursor.parent
    }
}

/** Computes canonical REL-1 CandidateSet JSON bytes (exact declaration field order, sorted entries). */
internal fun canonicalCandidateManifestBytes(
    releaseId: String,
    commit: String,
    entries: List<CandidateFileEntry>,
): ByteArray {
    val sorted = entries.sortedWith { a, b -> compareUnsignedUtf8(a.path, b.path) }
    val payload = linkedMapOf<String, Any?>(
        "releaseId" to releaseId,
        "commit" to commit,
        "entries" to sorted.map { entry ->
            linkedMapOf<String, Any?>(
                "path" to entry.path,
                "gav" to entry.gav,
                "classifier" to entry.classifier,
                "size" to entry.size,
                "sha256" to entry.sha256,
            )
        },
    )
    return encodeCanonicalJson(payload, sortMapKeys = false)
}

/** Computes the exact expected payload paths and classifiers for a Korda artifact profile. */
internal fun expectedCandidatePayloads(
    group: String,
    artifactId: String,
    version: String,
    profile: String,
): List<Triple<String, String, String>> {
    val groupPath = group.replace('.', '/')
    val base = "$groupPath/$artifactId/$version"
    val gav = "$group:$artifactId:$version"
    return when (profile) {
        "platform" -> listOf(
            Triple("$base/$artifactId-$version.pom", gav, ""),
            Triple("$base/$artifactId-$version.module", gav, ""),
        )
        "gradle-host" -> listOf(
            Triple("$base/$artifactId-$version.jar", gav, ""),
            Triple("$base/$artifactId-$version.pom", gav, ""),
            Triple("$base/$artifactId-$version.module", gav, ""),
            Triple("$base/$artifactId-$version-sources.jar", gav, "sources"),
            Triple("$base/$artifactId-$version-javadoc.jar", gav, "javadoc"),
            Triple(
                "io/github/izuloom/korda/release-verification/io.github.izuloom.korda.release-verification.gradle.plugin/$version/" +
                    "io.github.izuloom.korda.release-verification.gradle.plugin-$version.pom",
                "io.github.izuloom.korda.release-verification:io.github.izuloom.korda.release-verification.gradle.plugin:$version",
                "",
            ),
        )
        else -> listOf(
            Triple("$base/$artifactId-$version.jar", gav, ""),
            Triple("$base/$artifactId-$version.pom", gav, ""),
            Triple("$base/$artifactId-$version.module", gav, ""),
            Triple("$base/$artifactId-$version-sources.jar", gav, "sources"),
            Triple("$base/$artifactId-$version-javadoc.jar", gav, "javadoc"),
        )
    }.sortedWith { a, b -> compareUnsignedUtf8(a.first, b.first) }
}

/**
 * Seals a staged Maven payload directory [stagingRepo] into an exclusive [candidateOut] directory.
 *
 * Performs E8 hygiene checks (exact payload set, no extra GAVs, no machine paths, valid root LICENSE,
 * no duplicate ZIP members), streams & hashes every payload in 64 KiB blocks, fsyncs every file,
 * re-enumerates the directory, writes canonical `manifest.json`, and writes `commit.json` last.
 */
internal fun sealCandidate(
    stagingRepo: Path,
    candidateOut: Path,
    group: String,
    artifactId: String,
    version: String,
    profile: String,
    commit: String,
    expectedLicenseBytes: ByteArray,
    forbiddenMachinePaths: List<String> = emptyList(),
    official: Boolean = true,
): SealedCandidate {
    require(semverPattern.matches(version)) {
        "Candidate version must be an immutable MAJOR.MINOR.PATCH release version, saw '$version'"
    }
    require(commitShaPattern.matches(commit)) { "Candidate commit must be a 40-char lowercase SHA, saw '$commit'" }

    val expected = expectedCandidatePayloads(group, artifactId, version, profile)
    val expectedPaths = expected.map { it.first }.toSet()
    val actualPaths = enumerateRegularFiles(stagingRepo)
    require(actualPaths == expectedPaths) {
        "Staged candidate payload mismatch for $artifactId:$version.\n" +
            "Missing: ${(expectedPaths - actualPaths).sorted()}\n" +
            "Unexpected: ${(actualPaths - expectedPaths).sorted()}"
    }

    // E8 hygiene validation before copying into the sealed output directory.
    val machineNeedles = buildList {
        addAll(forbiddenMachinePaths.filter { it.length >= 4 })
        System.getProperty("user.home")?.takeIf { it.length >= 4 }?.let(::add)
    }.distinct()

    for ((relPath, _, classifier) in expected) {
        val file = stagingRepo.resolve(relPath)
        when {
            relPath.endsWith(".jar") -> validateArchiveHygiene(file, classifier, expectedLicenseBytes, machineNeedles)
            relPath.endsWith(".pom") || relPath.endsWith(".module") -> {
                val text = Files.readString(file, StandardCharsets.UTF_8)
                for (needle in machineNeedles) {
                    require(needle !in text) { "Machine path '$needle' leaked into staged metadata $relPath" }
                }
                if (relPath.endsWith(".pom")) {
                    require("<parent>" !in text) { "Staged POM $relPath must not declare a parent POM" }
                }
            }
        }
    }

    val root = reserveExclusiveDirectory(candidateOut)
    val repoTarget = Files.createDirectory(root.resolve("repository"))
    val firstEntries = mutableListOf<CandidateFileEntry>()

    for ((relPath, gav, classifier) in expected) {
        val src = stagingRepo.resolve(relPath)
        val dst = repoTarget.resolve(relPath)
        Files.createDirectories(dst.parent)
        Files.copy(src, dst, StandardCopyOption.COPY_ATTRIBUTES)
        fsyncFile(dst)
        val (size, sha) = streamHashRegularFile(dst)
        firstEntries += CandidateFileEntry(relPath, gav, classifier, size, sha)
    }

    // Second enumeration + verification pass before writing manifest.json (ENG-01).
    val secondEnum = enumerateRegularFiles(repoTarget)
    require(secondEnum == expectedPaths) { "Candidate file set changed during sealing" }
    val verifiedEntries = firstEntries.map { entry ->
        val (size, sha) = streamHashRegularFile(repoTarget.resolve(entry.path))
        require(size == entry.size && sha == entry.sha256) {
            "Candidate bytes changed during sealing for ${entry.path}"
        }
        entry
    }

    val releaseId = "$artifactId-$version"
    val manifestBytes = canonicalCandidateManifestBytes(releaseId, commit, verifiedEntries)
    val digest = librarySha256(manifestBytes)
    val manifestPath = root.resolve("manifest.json")
    writeDurableFile(manifestPath, manifestBytes)

    val commitPayload = linkedMapOf<String, Any?>(
        "schemaVersion" to 1,
        "releaseId" to releaseId,
        "commit" to commit,
        "candidateDigest" to digest,
        "entryCount" to verifiedEntries.size,
        "official" to official,
    )
    writeDurableFile(root.resolve("commit.json"), encodeCanonicalJson(commitPayload, sortMapKeys = false))
    fsyncDirectory(root)

    return SealedCandidate(root, repoTarget, releaseId, commit, verifiedEntries, digest)
}

/**
 * Opens and verifies an immutable sealed candidate directory against [expectedDigest].
 *
 * Refuses incomplete writes (missing `commit.json` or `manifest.json`), symlink escapes,
 * disposable non-official stages when [requireOfficial] is true, extra/missing files, or any
 * single-byte payload mutation (even with unchanged length and modification time).
 */
internal fun openSealedCandidate(
    candidateDir: Path,
    expectedDigest: String,
    requireOfficial: Boolean = true,
    forbiddenDefaultBuildDir: Path? = null,
): SealedCandidate {
    require(candidateDir.isAbsolute) { "candidateIn must be an absolute path: $candidateDir" }
    require(sha256Pattern.matches(expectedDigest)) { "candidateDigest must be a 64-char lowercase SHA-256" }
    requireNoSymlinkAncestors(candidateDir)
    require(Files.isDirectory(candidateDir, LinkOption.NOFOLLOW_LINKS)) {
        "Sealed candidate directory does not exist: $candidateDir"
    }
    val realCandidate = candidateDir.toRealPath()
    if (forbiddenDefaultBuildDir != null && Files.exists(forbiddenDefaultBuildDir)) {
        val realBuild = forbiddenDefaultBuildDir.toRealPath()
        require(!realCandidate.startsWith(realBuild)) {
            "Sealed reader candidateIn ($realCandidate) must not reside inside default build folder ($realBuild)"
        }
    }

    val commitPath = realCandidate.resolve("commit.json")
    val manifestPath = realCandidate.resolve("manifest.json")
    val repoRoot = realCandidate.resolve("repository")
    require(Files.isRegularFile(commitPath, LinkOption.NOFOLLOW_LINKS)) {
        "Incomplete or unsealed candidate: missing commit.json in $realCandidate"
    }
    require(Files.isRegularFile(manifestPath, LinkOption.NOFOLLOW_LINKS)) {
        "Incomplete or unsealed candidate: missing manifest.json in $realCandidate"
    }
    require(Files.isDirectory(repoRoot, LinkOption.NOFOLLOW_LINKS)) {
        "Incomplete or unsealed candidate: missing repository/ in $realCandidate"
    }

    val commitObj = readStrictJsonFile(commitPath)
    require((commitObj["schemaVersion"] as? Long) == 1L) { "Unsupported candidate commit schemaVersion" }
    val official = commitObj["official"] as? Boolean ?: false
    if (requireOfficial) {
        require(official) { "Disposable local stage cannot satisfy an official sealed reader run: $realCandidate" }
    }
    val commitDigest = commitObj["candidateDigest"] as? String ?: error("Missing candidateDigest in commit.json")
    require(commitDigest == expectedDigest) {
        "Candidate commit digest mismatch: expected $expectedDigest, commit.json recorded $commitDigest"
    }

    val manifestBytes = Files.readAllBytes(manifestPath)
    val actualManifestSha = librarySha256(manifestBytes)
    require(actualManifestSha == expectedDigest) {
        "Candidate manifest SHA-256 mismatch: expected $expectedDigest, actual $actualManifestSha"
    }

    val manifestObj = parseStrictJson(manifestBytes) as? Map<*, *> ?: error("Invalid manifest.json")
    val releaseId = manifestObj["releaseId"] as? String ?: error("Missing releaseId in manifest.json")
    val commit = manifestObj["commit"] as? String ?: error("Missing commit in manifest.json")
    require(commitObj["releaseId"] == releaseId && commitObj["commit"] == commit) {
        "commit.json identity disagrees with manifest.json"
    }
    val rawEntries = manifestObj["entries"] as? List<*> ?: error("Missing entries in manifest.json")
    require(rawEntries.size.toLong() == (commitObj["entryCount"] as? Long)) {
        "Candidate entryCount mismatch between commit.json and manifest.json"
    }

    val entries = rawEntries.map { item ->
        val row = item as? Map<*, *> ?: error("Invalid entry in manifest.json")
        CandidateFileEntry(
            path = row["path"] as String,
            gav = row["gav"] as String,
            classifier = row["classifier"] as String,
            size = row["size"] as Long,
            sha256 = row["sha256"] as String,
        )
    }

    val expectedPaths = entries.map { it.path }.toSet()
    require(expectedPaths.size == entries.size) { "Duplicate paths in candidate manifest.json" }
    val actualPaths = enumerateRegularFiles(repoRoot)
    require(actualPaths == expectedPaths) {
        "Sealed candidate repository file set changed.\n" +
            "Missing: ${(expectedPaths - actualPaths).sorted()}\n" +
            "Extra: ${(actualPaths - expectedPaths).sorted()}"
    }

    for (entry in entries) {
        require(isSafeAsciiMavenPath(entry.path)) { "Unsafe path in candidate manifest: ${entry.path}" }
        val file = repoRoot.resolve(entry.path)
        val (actualSize, actualSha) = streamHashRegularFile(file)
        require(actualSize == entry.size && actualSha == entry.sha256) {
            "Sealed candidate payload mutated (${entry.path}): expected=${entry.size}/${entry.sha256}, actual=$actualSize/$actualSha"
        }
    }

    return SealedCandidate(realCandidate, repoRoot, releaseId, commit, entries, actualManifestSha)
}

/**
 * Installs a Gradle task-graph guard that fails BEFORE execution if `-PcandidateIn` is supplied and
 * ANY producer or publication task for [project] appears in the resolved task graph (EB-10).
 */
internal fun installReaderTaskGraphGuard(project: Project) {
    val candidateInProp = project.providers.gradleProperty("candidateIn")
    val candidateDigestProp = project.providers.gradleProperty("candidateDigest")
    val projectPath = project.path
    project.gradle.taskGraph.whenReady {
        val hasIn = candidateInProp.isPresent
        val hasDigest = candidateDigestProp.isPresent
        if (hasIn != hasDigest) {
            throw GradleException("Both -PcandidateIn and -PcandidateDigest must be provided together for $projectPath")
        }
        if (!hasIn) return@whenReady
        val forbidden = allTasks.filter { task ->
            task.project.path == projectPath && (
                task.name in producerTaskNames ||
                    task.name.startsWith("publish") ||
                    task.name.startsWith("generatePom") ||
                    task.name.startsWith("generateMetadata")
                )
        }
        if (forbidden.isNotEmpty()) {
            throw GradleException(
                "Sealed reader invocation for $projectPath must not include producer tasks in its task graph: " +
                    forbidden.joinToString { it.path }
            )
        }
    }
}

/** Validates archive entries for duplicates, unsafe paths, conflicting/missing licenses, and leaked machine paths. */
internal fun validateArchiveHygiene(
    archive: Path,
    classifier: String,
    expectedLicenseBytes: ByteArray,
    machineNeedles: List<String>,
) {
    // Raw ZipInputStream catches duplicate ZIP entries that ZipFile would mask.
    val rawNames = mutableSetOf<String>()
    java.util.zip.ZipInputStream(Files.newInputStream(archive).buffered()).use { zis ->
        while (true) {
            val entry = zis.nextEntry ?: break
            require(isSafeArchiveEntryName(entry.name)) { "Unsafe entry '${entry.name}' in $archive" }
            require(rawNames.add(entry.name)) { "Duplicate ZIP member '${entry.name}' in $archive" }
            zis.closeEntry()
        }
    }
    ZipFile(archive.toFile()).use { zip ->
        if (classifier.isEmpty()) {
            val licenseEntry = zip.getEntry("META-INF/LICENSE")
                ?: throw IllegalArgumentException("Missing META-INF/LICENSE in $archive")
            val licenseBytes = zip.getInputStream(licenseEntry).use { it.readAllBytes() }
            require(licenseBytes.contentEquals(expectedLicenseBytes)) {
                "Conflicting META-INF/LICENSE content in $archive"
            }
            val manifestEntry = zip.getEntry("META-INF/MANIFEST.MF")
            if (manifestEntry != null) {
                val manifestText = zip.getInputStream(manifestEntry).bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
                require(manifestText.lines().none { it.startsWith("Main-Class:", ignoreCase = true) }) {
                    "Library JAR $archive must not declare Main-Class"
                }
                for (needle in machineNeedles) {
                    require(needle !in manifestText) { "Machine path '$needle' leaked into MANIFEST.MF of $archive" }
                }
            }
        } else if (classifier == "javadoc") {
            require(zip.getEntry("index.html") != null) { "Javadoc archive $archive is missing index.html" }
        }
    }
}

/** Lists all regular files under [root] as POSIX relative paths, rejecting symlinks and special files. */
internal fun enumerateRegularFiles(root: Path): Set<String> {
    require(Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) { "Missing directory: $root" }
    val result = linkedSetOf<String>()
    Files.walk(root).use { stream ->
        stream.forEach { path ->
            require(!Files.isSymbolicLink(path)) { "Symbolic link is forbidden inside candidate tree: $path" }
            if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                val rel = root.relativize(path).joinToString("/") { it.toString() }
                result += rel
            } else {
                require(Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) { "Special file forbidden: $path" }
            }
        }
    }
    return result
}

private fun writeDurableFile(target: Path, bytes: ByteArray) {
    FileChannel.open(
        target,
        StandardOpenOption.CREATE_NEW,
        StandardOpenOption.WRITE,
    ).use { channel ->
        val buffer = ByteBuffer.wrap(bytes)
        while (buffer.hasRemaining()) {
            channel.write(buffer)
        }
        channel.force(true)
    }
}

private fun fsyncFile(file: Path) {
    FileChannel.open(file, StandardOpenOption.WRITE).use { it.force(true) }
}

private fun fsyncDirectory(dir: Path) {
    try {
        FileChannel.open(dir, StandardOpenOption.READ).use { it.force(true) }
    } catch (_: IOException) {
        // Windows NTFS does not support FileChannel.open on directories; file fsyncs still ran above.
    }
}
