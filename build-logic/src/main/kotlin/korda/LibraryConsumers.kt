package korda

import org.gradle.api.Project
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Seeds only the verified Gradle wrapper distribution (`wrapper/dists`) into a fresh isolated
 * Gradle user home while keeping `caches/` completely empty (cold dependency cache).
 */
internal fun seedGradleWrapperDistribution(parentGradleUserHome: Path?, targetGradleUserHome: Path) {
    if (parentGradleUserHome == null) return
    val srcDists = parentGradleUserHome.resolve("wrapper/dists")
    if (!Files.isDirectory(srcDists)) return
    val dstWrapper = Files.createDirectories(targetGradleUserHome.resolve("wrapper"))
    val dstDists = dstWrapper.resolve("dists")
    if (Files.exists(dstDists)) return
    // The wrapper takes a writable distribution lock even when its archive is already installed.
    // Give every reader its own lock and installation while leaving dependency caches empty.
    srcDists.toFile().copyRecursively(dstDists.toFile(), overwrite = false)
}

/** Normalized resolution report returned by each independent external consumer resolver. */
internal data class ConsumerResolutionReport(
    val resolver: String,
    val runtimeClasspath: List<Path>,
    val tuples: List<ResolvedArtifactTuple>,
    val compileClasspath: List<Path> = runtimeClasspath,
)

/** Disposable signed bundle + verified readback repository produced by [signAndReadbackCandidate]. */
internal data class SignedReadbackResult(
    val bundleZip: Path,
    val readbackRepo: Path,
    val candidateDigest: String,
    val keyFingerprint: String,
)

private const val centralMirrorId = "korda-central"
private const val centralMirrorUrl = "https://repo.maven.apache.org/maven2"

private val libraryChecksums = mapOf(
    "md5" to "MD5",
    "sha1" to "SHA-1",
    "sha256" to "SHA-256",
    "sha512" to "SHA-512",
)

/**
 * Resolves, compiles, and runs an external Maven 3.10.2 consumer project against [candidate] and
 * optional [inventories] in a clean isolated cache outside the repository.
 */
internal fun runIsolatedMavenConsumer(
    project: Project,
    candidate: SealedCandidate,
    group: String,
    artifactId: String,
    version: String,
    floor: Int?,
    javaHomes: Map<Int, File>,
    consumerJavaSources: List<File>,
    mainClass: String?,
    workRoot: Path,
    inventories: CombinedInventories,
    isPlatform: Boolean = false,
    platformTestCoords: List<Pair<String, String>> = emptyList(),
    warmReuseM2Cache: Path? = null,
    verifiedMavenSdk: Path? = null,
    extraRuntimeDeps: List<String> = emptyList(),
): ConsumerResolutionReport {
    val mavenHome = workRoot.resolve("maven-dist")
    val javaForBuild = javaHomes.getValue(27)
    val m2Cache = Files.createDirectories(warmReuseM2Cache ?: workRoot.resolve("m2-cache"))
    verifyMavenInputs(candidate, inventories, group, m2Cache, seed = true)
    val mavenProject = Files.createDirectories(workRoot.resolve("maven-consumer"))
    val settingsFile = mavenProject.resolve("settings.xml")
    val reposXml = buildString {
        appendLine("      <repositories>")
        appendLine("        <repository>")
        appendLine("          <id>central</id>")
        appendLine("          <url>$centralMirrorUrl</url>")
        appendLine("          <releases><enabled>true</enabled><checksumPolicy>fail</checksumPolicy></releases>")
        appendLine("          <snapshots><enabled>false</enabled></snapshots>")
        appendLine("        </repository>")
        appendLine("      </repositories>")
    }
    val settingsXml = buildString {
        appendLine("<settings xmlns=\"http://maven.apache.org/SETTINGS/1.0.0\">")
        appendLine("  <mirrors><mirror><id>$centralMirrorId</id><mirrorOf>*</mirrorOf>")
        appendLine("    <url>$centralMirrorUrl</url></mirror></mirrors>")
        appendLine("  <interactiveMode>false</interactiveMode>")
        appendLine("  <profiles>")
        appendLine("    <profile>")
        appendLine("      <id>korda-isolated</id>")
        append(reposXml)
        appendLine("    </profile>")
        appendLine("  </profiles>")
        appendLine("  <activeProfiles>")
        appendLine("    <activeProfile>korda-isolated</activeProfile>")
        appendLine("  </activeProfiles>")
        appendLine("</settings>")
    }
    Files.writeString(settingsFile, settingsXml, StandardCharsets.UTF_8)

    val dependencyManagementXml = if (isPlatform) {
        buildString {
            appendLine("  <dependencyManagement>")
            appendLine("    <dependencies>")
            appendLine("      <dependency>")
            appendLine("        <groupId>$group</groupId>")
            appendLine("        <artifactId>$artifactId</artifactId>")
            appendLine("        <version>$version</version>")
            appendLine("        <type>pom</type>")
            appendLine("        <scope>import</scope>")
            appendLine("      </dependency>")
            appendLine("    </dependencies>")
            appendLine("  </dependencyManagement>")
        }
    } else {
        ""
    }
    val dependenciesXml = if (isPlatform) {
        buildString {
            for ((g, a) in platformTestCoords) {
                appendLine("    <dependency>")
                appendLine("      <groupId>$g</groupId>")
                appendLine("      <artifactId>$a</artifactId>")
                appendLine("    </dependency>")
            }
        }
    } else {
        buildString {
            appendLine("    <dependency>")
            appendLine("      <groupId>$group</groupId>")
            appendLine("      <artifactId>$artifactId</artifactId>")
            appendLine("      <version>$version</version>")
            appendLine("    </dependency>")
            for (coord in extraRuntimeDeps) {
                val parts = coord.split(':')
                require(parts.size == 3) { "Invalid extraRuntimeDeps coordinate: $coord" }
                appendLine("    <dependency>")
                appendLine("      <groupId>${parts[0]}</groupId>")
                appendLine("      <artifactId>${parts[1]}</artifactId>")
                appendLine("      <version>${parts[2]}</version>")
                appendLine("      <scope>runtime</scope>")
                appendLine("    </dependency>")
            }
        }
    }

    val compileRelease = floor ?: 25
    val pomXml = buildString {
        appendLine("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
        appendLine("<project xmlns=\"http://maven.apache.org/POM/4.0.0\">")
        appendLine("  <modelVersion>4.0.0</modelVersion>")
        appendLine("  <groupId>example.korda</groupId>")
        appendLine("  <artifactId>maven-isolated-consumer</artifactId>")
        appendLine("  <version>1.0.0</version>")
        appendLine("  <properties>")
        appendLine("    <maven.compiler.release>$compileRelease</maven.compiler.release>")
        appendLine("    <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>")
        appendLine("  </properties>")
        append(dependencyManagementXml)
        appendLine("  <dependencies>")
        append(dependenciesXml)
        appendLine("  </dependencies>")
        appendLine("  <build>")
        appendLine("    <plugins>")
        appendLine("      <plugin>")
        appendLine("        <groupId>org.apache.maven.plugins</groupId>")
        appendLine("        <artifactId>maven-compiler-plugin</artifactId>")
        appendLine("        <version>3.16.0</version>")
        appendLine("        <configuration>")
        appendLine("          <compilerArgs><arg>-Xlint:all</arg><arg>-Werror</arg></compilerArgs>")
        appendLine("        </configuration>")
        appendLine("      </plugin>")
        appendLine("      <plugin>")
        appendLine("        <groupId>org.apache.maven.plugins</groupId>")
        appendLine("        <artifactId>maven-resources-plugin</artifactId>")
        appendLine("        <version>3.5.0</version>")
        appendLine("      </plugin>")
        appendLine("      <plugin>")
        appendLine("        <groupId>org.apache.maven.plugins</groupId>")
        appendLine("        <artifactId>maven-dependency-plugin</artifactId>")
        appendLine("        <version>3.9.0</version>")
        appendLine("        <executions>")
        for (scope in listOf("compile", "runtime")) {
            appendLine("          <execution><id>$scope-cp</id><configuration>")
            appendLine("            <includeScope>$scope</includeScope>")
            appendLine("            <outputFile>\${project.basedir}/$scope-classpath.txt</outputFile>")
            appendLine("          </configuration></execution>")
        }
        appendLine("        </executions>")
        appendLine("      </plugin>")
        appendLine("    </plugins>")
        appendLine("  </build>")
        appendLine("</project>")
    }
    Files.writeString(mavenProject.resolve("pom.xml"), pomXml, StandardCharsets.UTF_8)

    val srcDir = Files.createDirectories(mavenProject.resolve("src/main/java"))
    for (src in consumerJavaSources) {
        val pkg = Files.readString(src.toPath(), StandardCharsets.UTF_8)
            .lineSequence()
            .firstOrNull { it.trim().startsWith("package ") }
            ?.trim()?.removePrefix("package ")?.removeSuffix(";")?.trim()
            ?.replace('.', '/')
            ?: ""
        val dest = if (pkg.isEmpty()) srcDir.resolve(src.name) else Files.createDirectories(srcDir.resolve(pkg)).resolve(src.name)
        Files.copy(src.toPath(), dest, StandardCopyOption.REPLACE_EXISTING)
    }

    val sdk = verifiedMavenSdk ?: run {
        project.consumerMaven(javaForBuild, mavenHome.toFile(), m2Cache.toFile())
        mavenHome.resolve("maven-distribution/apache-maven-${project.consumerToolVersion("maven")}")
    }
    val scopes = listOf("compile", "runtime")
    executeIsolatedMaven(
        javaForBuild, sdk, mavenProject, settingsFile, m2Cache,
        listOf("compile") + scopes.map { "org.apache.maven.plugins:maven-dependency-plugin:3.9.0:build-classpath@$it-cp" },
    )
    verifyMavenInputs(candidate, inventories, group, m2Cache, seed = false)
    val paths = scopes.associateWith { scope ->
        val report = mavenProject.resolve("$scope-classpath.txt")
        val cp = if (isPlatform && !Files.exists(report)) "" else Files.readString(report, StandardCharsets.UTF_8).trim()
        if (cp.isEmpty()) emptyList() else cp.split(File.pathSeparator).map { Path.of(it) }
    }
    val tuples = scopes.flatMap { scope ->
        verifyMavenResolvedArtifacts(
            scope, m2Cache, paths.getValue(scope), candidate, group, artifactId, version, inventories,
        )
    }
    val runtime = paths.getValue("runtime")
    val compile = paths.getValue("compile")
    if (!isPlatform) {
        requireCandidateClasspath(tuples, group, artifactId, version)
        requireRuntimeClosure(tuples, group, artifactId, inventories.availableIds())
        runJavaProbe(mavenProject, mavenProject.resolve("target/classes"), runtime, javaHomes, floor, mainClass)
    }
    return ConsumerResolutionReport("maven", runtime, tuples.sorted(), compile)
}

/**
 * Seeds only authenticated local files into [cache] before Maven starts. A warm cache must
 * already agree on every existing byte. Reopening the cache after resolution also rejects
 * attempts to fetch a local coordinate remotely, including its POM and alternate versions.
 */
private fun verifyMavenInputs(
    candidate: SealedCandidate,
    inventories: CombinedInventories,
    group: String,
    cache: Path,
    seed: Boolean,
) {
    val files = linkedMapOf<String, Pair<Path, Pair<Long, String>>>()
    for (entry in candidate.entries) {
        files[entry.path] = candidate.repositoryRoot.resolve(entry.path) to (entry.size to entry.sha256)
    }
    for (artifact in inventories.localUpstreamInventory?.artifacts?.values.orEmpty()) {
        val repo = requireNotNull(inventories.localUpstreamRepo)
        verifyLocalInventoryFiles(repo, artifact, group)
        for (file in artifact.files) {
            require(file.path !in files) { "Duplicate local coordinate ${file.path}" }
            files[file.path] = repo.resolve(file.path) to (file.bytes to file.sha256)
        }
    }
    val moduleRoots = files.keys.map { cache.resolve(it).parent.parent }.toSet()
    for (root in moduleRoots) {
        requireNoSymlinkAncestors(root)
        if (!Files.exists(root)) continue
        for (relative in enumerateRegularFiles(root)) {
            val key = cache.relativize(root.resolve(relative)).joinToString("/")
            require(key in files) { "Tampered Maven cache: unexpected local file or remote origin $key" }
        }
    }
    for ((relative, input) in files) {
        val (source, expected) = input
        val target = cache.resolve(relative)
        require(streamHashRegularFile(source) == expected) { "Changed Maven input $relative" }
        if (seed && !Files.exists(target)) {
            Files.createDirectories(target.parent)
            Files.copy(source, target)
        }
        require(streamHashRegularFile(target) == expected) { "Tampered Maven cache: $relative" }
        if (!relative.endsWith(".pom")) continue
        val pom = pomRoot(target)
        require(pom.elements("repositories").isEmpty() && pom.elements("pluginRepositories").isEmpty()) {
            "Additional Maven repository in $relative"
        }
        for (dependency in pom.elements("dependencies").flatMap { it.elements("dependency") }) {
            if (dependency.value("groupId") != group) continue
            val artifact = requireNotNull(dependency.value("artifactId"))
            val version = requireNotNull(dependency.value("version"))
            val path = "${group.replace('.', '/')}/$artifact/$version/$artifact-$version.pom"
            require(path in files || inventories.publicInventory.artifacts[artifact]?.version == version) {
                "Unknown Maven dependency $group:$artifact:$version in $relative"
            }
        }
    }
}

/** Rejects resolver success without the exact subject on both classpaths. */
private fun requireCandidateClasspath(tuples: List<ResolvedArtifactTuple>, group: String, id: String, version: String) {
    for (scope in listOf("compile", "runtime")) {
        require(tuples.count {
            it.scope == scope && it.group == group && it.artifact == id && it.version == version &&
                it.extension == "jar" && it.classifier.isEmpty()
        } == 1) { "Missing or duplicated $scope candidate $group:$id:$version" }
    }
}

/** Launches a compiled consumer application on its required floor and JDK 27, failing missing inputs. */
private fun runJavaProbe(
    project: Path,
    classes: Path,
    runtime: List<Path>,
    homes: Map<Int, File>,
    floor: Int?,
    mainClass: String?,
    systemProperties: Map<String, String> = emptyMap(),
    jvmVersions: Set<Int>? = null,
) {
    require(!mainClass.isNullOrBlank() && Files.isRegularFile(classes.resolve(mainClass.replace('.', '/') + ".class"))) {
        "Missing compiled consumer entry point $mainClass"
    }
    val classpath = (listOf(classes) + runtime).joinToString(File.pathSeparator)
    val sysPropArgs = systemProperties.entries.sortedBy { it.key }.map { (k, v) -> "-D$k=$v" }
    val versions = jvmVersions ?: setOf(requireNotNull(floor), 27)
    for (version in versions) {
        consumerProcess(
            project.toFile(),
            listOf(consumerTool(homes.getValue(version), "java"), "-ea") + sysPropArgs + listOf("-cp", classpath, mainClass),
            timeout = 600,
        )
    }
}

/** Executes [goals] with a single sanitized settings file, bounded retries and an isolated Maven cache. */
private fun executeIsolatedMaven(
    javaHome: File,
    mavenSdk: Path,
    projectDir: Path,
    settingsFile: Path,
    m2Cache: Path,
    goals: List<String>,
): String {
    val boot = mavenSdk.resolve("boot").toFile().listFiles().orEmpty()
        .single { it.name.startsWith("plexus-classworlds") && it.extension == "jar" }
    val command = listOf(
        consumerTool(javaHome, "java"),
        "-Dmaven.home=${mavenSdk.toAbsolutePath()}",
        "-Dclassworlds.conf=${mavenSdk.resolve("bin/m2.conf").toAbsolutePath()}",
        "-Dmaven.multiModuleProjectDirectory=${projectDir.toAbsolutePath()}",
        "-cp",
        boot.absolutePath,
        "org.codehaus.plexus.classworlds.launcher.Launcher",
        "-B",
        "-ntp",
        "-gs",
        settingsFile.toAbsolutePath().toString(),
        "-s",
        settingsFile.toAbsolutePath().toString(),
        "-Dmaven.repo.local=${m2Cache.toAbsolutePath()}",
    ) + goals
    return retryDownload("isolated Maven consumer") { attempt ->
        val extra = if (attempt > 1) listOf("-U") else emptyList()
        val result = consumerProcess(projectDir.toFile(), command + extra, timeout = 300, expected = null)
        if (result.exit != 0) {
            val msg = "Isolated Maven ${goals.joinToString(" ")} failed (${result.exit})\n${result.output.takeLast(24000)}"
            if (isTransientMavenDownloadFailure(result.output)) throw TransientDownloadException(msg)
            error(msg)
        }
        result.output
    }
}

/** Checks byte identity and per-file repository provenance for one Maven [scope]. */
/**
 * Verifies that [fileName] was recorded in Maven's `_remote.repositories` [remoteLines] as
 * fetched from [centralMirrorId] at [centralMirrorUrl] (supporting both Maven Resolver 1.x
 * `>korda-central=` and Maven 3.10 / Resolver 2.x `>korda-central-<sha1(url)>=`).
 */
internal fun isVerifiedCentralRemoteOrigin(fileName: String, remoteLines: List<String>): Boolean {
    val urlSha1 = java.util.HexFormat.of().formatHex(
        java.security.MessageDigest.getInstance("SHA-1")
            .digest(centralMirrorUrl.toByteArray(StandardCharsets.UTF_8)),
    )
    return "$fileName>$centralMirrorId=" in remoteLines ||
        "$fileName>$centralMirrorId-$urlSha1=" in remoteLines
}

private fun verifyMavenResolvedArtifacts(
    scope: String,
    m2Cache: Path,
    cpEntries: List<Path>,
    candidate: SealedCandidate,
    group: String,
    artifactId: String,
    version: String,
    inventories: CombinedInventories,
): List<ResolvedArtifactTuple> {
    val realCache = m2Cache.toRealPath()
    val candidateByPath = candidate.entries.associateBy { it.path }
    val tuples = mutableListOf<ResolvedArtifactTuple>()

    for (entry in cpEntries) {
        val realFile = entry.toRealPath()
        require(realFile.startsWith(realCache)) {
            "Maven consumer resolved JAR outside isolated cache ($realCache): $realFile"
        }
        val rel = realCache.relativize(realFile).joinToString("/") { it.toString() }
        val parts = rel.split('/')
        require(parts.size >= 4) { "Unexpected Maven repository path: $rel" }
        val resolvedVersion = parts[parts.size - 2]
        val resolvedArtifact = parts[parts.size - 3]
        val resolvedGroup = parts.subList(0, parts.size - 3).joinToString(".")
        val (_, sha) = streamHashRegularFile(realFile)

        val remoteMeta = realFile.parent.resolve("_remote.repositories")
        val remoteLines = if (Files.isRegularFile(remoteMeta)) Files.readAllLines(remoteMeta) else emptyList()
        val isCentral = isVerifiedCentralRemoteOrigin(realFile.fileName.toString(), remoteLines)
        val origin: String = when {
            resolvedGroup == group && resolvedArtifact == artifactId -> {
                require(resolvedVersion == version) {
                    "Maven resolved wrong version for candidate $artifactId: expected $version, saw $resolvedVersion"
                }
                val expected = candidateByPath[rel]
                    ?: error("Maven resolved unexpected candidate file $rel")
                require(sha == expected.sha256) {
                    "Maven resolved altered candidate bytes for $rel: expected ${expected.sha256}, actual $sha"
                }
                require(!Files.exists(remoteMeta)) { "Remote origin for local Maven candidate $rel" }
                "Candidate"
            }
            resolvedGroup == group -> {
                val found = inventories.lookup(resolvedArtifact)
                    ?: error("Maven resolved unapproved Korda transitive artifact $resolvedGroup:$resolvedArtifact:$resolvedVersion")
                val (invEntry, expectedOrigin) = found
                require(resolvedVersion == invEntry.version) {
                    "Maven resolved wrong version for Korda upstream $resolvedArtifact: expected ${invEntry.version}, saw $resolvedVersion"
                }
                val expectedFile = invEntry.files.find { it.path == rel }
                    ?: error("Maven resolved unlisted file $rel for Korda upstream $resolvedArtifact")
                require(sha == expectedFile.sha256) {
                    "Maven resolved tampered bytes for Korda upstream $rel: expected ${expectedFile.sha256}, actual $sha"
                }
                if (expectedOrigin == "LocalUpstream") {
                    require(!Files.exists(remoteMeta)) { "Remote origin for local Maven upstream $rel" }
                } else {
                    require(isCentral) { "Public Korda file $rel did not resolve from Central" }
                    val pom = invEntry.files.single { it.path.endsWith("/$resolvedArtifact-$resolvedVersion.pom") }
                    val cached = realCache.resolve(pom.path)
                    require(isVerifiedCentralRemoteOrigin(cached.fileName.toString(), remoteLines) &&
                        streamHashRegularFile(cached) == (pom.bytes to pom.sha256)) { "Unverified upstream POM: ${pom.path}" }
                }
                expectedOrigin
            }
            else -> {
                require(isCentral) { "Unapproved repository for Maven file $rel" }
                "MavenRepo"
            }
        }

        tuples += ResolvedArtifactTuple(
            lane = "maven",
            scope = scope,
            group = resolvedGroup,
            artifact = resolvedArtifact,
            version = resolvedVersion,
            extension = realFile.fileName.toString().substringAfterLast('.', "jar"),
            classifier = realFile.fileName.toString().substringBeforeLast('.').removePrefix("$resolvedArtifact-$resolvedVersion").removePrefix("-"),
            sha256 = sha,
            origin = origin,
        )
    }
    return tuples
}

/**
 * Runs an external isolated Gradle consumer outside the repository in either Gradle module-metadata
 * mode ([pomOnly] = false) or Gradle POM-only mode ([pomOnly] = true) with empty caches.
 */
internal fun runIsolatedGradleConsumer(
    project: Project,
    candidate: SealedCandidate,
    group: String,
    artifactId: String,
    version: String,
    floor: Int?,
    javaHomes: Map<Int, File>,
    consumerJavaSources: List<File>,
    mainClass: String?,
    workRoot: Path,
    inventories: CombinedInventories,
    pomOnly: Boolean,
    isPlatform: Boolean = false,
    platformTestCoords: List<Pair<String, String>> = emptyList(),
    warmGradleUserHome: Path? = null,
    acceptanceRoots: Map<String, String> = emptyMap(),
    extraRuntimeDeps: List<String> = emptyList(),
    probeSystemProperties: Map<String, String> = emptyMap(),
    probeJvmVersions: Set<Int>? = null,
): ConsumerResolutionReport {
    val laneName = if (pomOnly) "gradle-pom" else "gradle-module"
    val consumerDir = Files.createDirectories(workRoot.resolve(laneName))
    val gradleUserHome = (warmGradleUserHome ?: Files.createDirectories(workRoot.resolve("$laneName-home"))).also {
        seedGradleWrapperDistribution(project.gradle.gradleUserHomeDir.toPath(), it)
        System.getenv("GRADLE_USER_HOME")?.takeIf(String::isNotBlank)?.let(Path::of)?.let { envHome ->
            seedGradleWrapperDistribution(envHome, it)
        }
    }
    verifyGradleLocalCache(gradleUserHome, candidate, inventories, group)
    val projectCacheDir = Files.createDirectories(workRoot.resolve("$laneName-cache"))
    val javaForGradle = javaHomes.getValue(27)
    for (input in inventories.localUpstreamInventory?.artifacts?.values.orEmpty()) {
        verifyLocalInventoryFiles(requireNotNull(inventories.localUpstreamRepo), input, group)
    }
    val jdkPaths = javaHomes.values.map { it.absolutePath }.distinct().joinToString(",")

    // Copy wrapper jar & properties verbatim so the isolated consumer uses the exact pinned Gradle 9.8.1.
    val wrapperDir = Files.createDirectories(consumerDir.resolve("gradle/wrapper"))
    Files.copy(
        project.rootProject.file("gradle/wrapper/gradle-wrapper.jar").toPath(),
        wrapperDir.resolve("gradle-wrapper.jar"),
        StandardCopyOption.REPLACE_EXISTING,
    )
    Files.copy(
        project.rootProject.file("gradle/wrapper/gradle-wrapper.properties").toPath(),
        wrapperDir.resolve("gradle-wrapper.properties"),
        StandardCopyOption.REPLACE_EXISTING,
    )

    val metadataSourcesBlock = if (pomOnly) {
        """
        metadataSources {
            mavenPom()
            ignoreGradleMetadataRedirection()
        }
        """.trimIndent()
    } else {
        """
        metadataSources {
            gradleMetadata()
        }
        """.trimIndent()
    }

    val pluginMarkerGroup = "io.github.izuloom.korda.release-verification"
    val pluginMarkerModule = "io.github.izuloom.korda.release-verification.gradle.plugin"
    val candidateMarkerInclude = if (artifactId == "release-gradle-plugin") {
        "\n                        includeModule(\"$pluginMarkerGroup\", \"$pluginMarkerModule\")"
    } else {
        ""
    }
    val localUpstreamRepoBlock = if (inventories.localUpstreamRepo != null && inventories.localUpstreamInventory != null &&
        inventories.localUpstreamInventory.artifacts.isNotEmpty()) {
        val includes = inventories.localUpstreamInventory.artifacts.keys.flatMap { id ->
            buildList {
                add("                includeModule(\"$group\", \"$id\")")
                if (id == "release-gradle-plugin") {
                    add("                includeModule(\"$pluginMarkerGroup\", \"$pluginMarkerModule\")")
                }
            }
        }.joinToString("\n")
        """
        exclusiveContent {
            forRepository {
                maven {
                    name = "LocalUpstream"
                    url = uri("${inventories.localUpstreamRepo.toUri()}")
                    $metadataSourcesBlock
                }
            }
            filter {
$includes
            }
        }
        """.trimIndent()
    } else {
        ""
    }

    val pluginManagementBlock = if (artifactId == "release-gradle-plugin") {
        """
        pluginManagement {
            repositories {
                exclusiveContent {
                    forRepository {
                        maven {
                            name = "Candidate"
                            url = uri("${candidate.repositoryRoot.toUri()}")
                            $metadataSourcesBlock
                        }
                    }
                    filter {
                        includeModule("$group", "$artifactId")
                        includeModule("$pluginMarkerGroup", "$pluginMarkerModule")
                    }
                }
        $localUpstreamRepoBlock
                mavenCentral {
                    ${if (pomOnly) metadataSourcesBlock else ""}
                }
            }
        }
        """.trimIndent() + "\n"
    } else {
        ""
    }

    Files.writeString(
        consumerDir.resolve("settings.gradle.kts"),
        pluginManagementBlock + """
        dependencyResolutionManagement {
            repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
            repositories {
                exclusiveContent {
                    forRepository {
                        maven {
                            name = "Candidate"
                            url = uri("${candidate.repositoryRoot.toUri()}")
                            $metadataSourcesBlock
                        }
                    }
                    filter {
                        includeModule("$group", "$artifactId")$candidateMarkerInclude
                    }
                }
        $localUpstreamRepoBlock
                mavenCentral {
                    ${if (pomOnly) metadataSourcesBlock else ""}
                }
            }
        }
        rootProject.name = "isolated-$laneName-consumer"
        """.trimIndent() + "\n",
        StandardCharsets.UTF_8,
    )

    val depsBlock = if (isPlatform) {
        buildString {
            appendLine("    implementation(platform(\"$group:$artifactId:$version\"))")
            for ((g, a) in platformTestCoords) {
                appendLine("    implementation(\"$g:$a\")")
            }
        }
    } else {
        buildString {
            appendLine("    implementation(\"$group:$artifactId:$version\")")
            for ((id, pin) in acceptanceRoots) appendLine("    implementation(\"$group:$id:$pin\")")
            for (coord in extraRuntimeDeps) appendLine("    runtimeOnly(\"$coord\")")
        }
    }

    val compileRelease = floor ?: 25
    val reportFile = consumerDir.resolve("resolved-tuples.tsv")
    Files.writeString(
        consumerDir.resolve("build.gradle.kts"),
        """
        import java.io.File
        import java.security.MessageDigest
        import java.util.HexFormat

        plugins { java }

        dependencies {
        $depsBlock
        }

        configurations.configureEach {
            resolutionStrategy.useGlobalDependencySubstitutionRules.set(false)
            resolutionStrategy.failOnVersionConflict()
            resolutionStrategy.failOnNonReproducibleResolution()
        }

        tasks.withType<JavaCompile>().configureEach {
            options.encoding = "UTF-8"
            options.release.set($compileRelease)
            options.compilerArgs.addAll(listOf("-Xlint:all", "-Werror"))
        }

        tasks.register("inspectResolution") {
            dependsOn(tasks.classes)
            doLast {
                val out = file("${reportFile.toAbsolutePath().toString().replace("\\", "\\\\")}")
                val lines = listOf("compile", "runtime").flatMap { scope ->
                    val config = configurations.getByName(scope + "Classpath")
                    config.resolvedConfiguration.resolvedArtifacts.map { art ->
                        val id = art.moduleVersion.id
                        val sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(art.file.readBytes()))
                        listOf(id.group, id.name, id.version, art.extension ?: "jar", art.classifier ?: "", sha,
                            art.file.absolutePath, scope).joinToString("\t")
                    }
                }.sorted()
                out.writeText(lines.joinToString("\n", postfix = if (lines.isEmpty()) "" else "\n"))
            }
        }
        """.trimIndent() + "\n",
        StandardCharsets.UTF_8,
    )

    val srcDir = Files.createDirectories(consumerDir.resolve("src/main/java"))
    for (src in consumerJavaSources) {
        val pkg = Files.readString(src.toPath(), StandardCharsets.UTF_8)
            .lineSequence()
            .firstOrNull { it.trim().startsWith("package ") }
            ?.trim()?.removePrefix("package ")?.removeSuffix(";")?.trim()
            ?.replace('.', '/')
            ?: ""
        val dest = if (pkg.isEmpty()) srcDir.resolve(src.name) else Files.createDirectories(srcDir.resolve(pkg)).resolve(src.name)
        Files.copy(src.toPath(), dest, StandardCopyOption.REPLACE_EXISTING)
    }

    val command = listOf(
        consumerTool(javaForGradle, "java"),
        "-cp",
        wrapperDir.resolve("gradle-wrapper.jar").toAbsolutePath().toString(),
        "org.gradle.wrapper.GradleWrapperMain",
        "--no-daemon",
        "--no-build-cache",
        "--console=plain",
        "--gradle-user-home",
        gradleUserHome.toAbsolutePath().toString(),
        "--project-cache-dir",
        projectCacheDir.toAbsolutePath().toString(),
        "-Dorg.gradle.java.installations.paths=$jdkPaths",
        "-Dorg.gradle.java.installations.auto-download=false",
        "-p",
        consumerDir.toAbsolutePath().toString(),
        "inspectResolution",
    )
    consumerProcess(
        consumerDir.toFile(),
        command,
        environment = mapOf(
            "JAVA_HOME" to javaForGradle.absolutePath,
            "GRADLE_USER_HOME" to gradleUserHome.toAbsolutePath().toString(),
            "TMPDIR" to Files.createDirectories(workRoot.resolve("tmp")).toString(),
        ),
        timeout = 420,
    )

    verifyGradleLocalCache(gradleUserHome, candidate, inventories, group)

    // In Gradle module-metadata mode, confirm the staged .module payload was present in candidate.
    if (!pomOnly) {
        val expectedModule = candidate.entries.find { it.path.endsWith("/$artifactId-$version.module") }
        require(expectedModule != null) { "Missing required Gradle .module payload for $artifactId:$version" }
    }

    val resolvedLines = Files.readAllLines(reportFile, StandardCharsets.UTF_8).filter { it.isNotBlank() }
    val compileCpEntries = mutableListOf<Path>()
    val cpEntries = mutableListOf<Path>()
    val tuples = mutableListOf<ResolvedArtifactTuple>()
    val candidateByName = candidate.entries.associateBy { it.path.substringAfterLast('/') }

    for (line in resolvedLines) {
        val cols = line.split('\t')
        require(cols.size == 8) { "Malformed Gradle resolution row: $line" }
        val g = cols[0]
        val a = cols[1]
        val v = cols[2]
        val ext = cols[3]
        val cls = cols[4]
        val sha = cols[5]
        val filePath = cols[6]
        val scope = cols[7]
        if (scope == "compile") compileCpEntries.add(Path.of(filePath))
        if (scope == "runtime") cpEntries.add(Path.of(filePath))
        val origin = when {
            g == group && a == artifactId -> {
                require(v == version) { "$laneName resolved wrong candidate version: $v != $version" }
                val expected = candidateByName[Path.of(filePath).fileName.toString()]
                    ?: error("$laneName resolved unlisted candidate file $filePath")
                require(Files.isSameFile(Path.of(filePath), candidate.repositoryRoot.resolve(expected.path))) {
                    "$laneName resolved candidate outside the isolated repository: $filePath"
                }
                require(sha == expected.sha256) {
                    "$laneName resolved altered candidate bytes for $filePath: expected ${expected.sha256}, actual $sha"
                }
                "Candidate"
            }
            g == group -> {
                val (invEntry, expectedOrigin) = inventories.lookup(a)
                    ?: error("$laneName resolved unapproved Korda transitive artifact $g:$a:$v")
                require(v == invEntry.version) {
                    "$laneName resolved wrong upstream version for $a: expected ${invEntry.version}, actual $v"
                }
                val expectedFile = invEntry.files.find { it.path.substringAfterLast('/') == Path.of(filePath).fileName.toString() }
                    ?: error("$laneName resolved unlisted file $filePath for Korda upstream $a")
                if (expectedOrigin == "LocalUpstream") {
                    require(Files.isSameFile(Path.of(filePath), requireNotNull(inventories.localUpstreamRepo).resolve(expectedFile.path))) {
                        "$laneName resolved upstream outside the isolated repository: $filePath"
                    }
                }
                require(sha == expectedFile.sha256) {
                    "$laneName resolved tampered bytes for Korda upstream $a: expected ${expectedFile.sha256}, actual $sha"
                }
                expectedOrigin
            }
            else -> "MavenRepo"
        }
        tuples += ResolvedArtifactTuple(laneName, scope, g, a, v, ext, cls, sha, origin)
    }

    if (!isPlatform) {
        requireCandidateClasspath(tuples, group, artifactId, version)
        for ((id, pin) in acceptanceRoots) requireCandidateClasspath(tuples, group, id, pin)
        requireRuntimeClosure(tuples, group, artifactId, inventories.availableIds())
        runJavaProbe(
            consumerDir, consumerDir.resolve("build/classes/java/main"), cpEntries, javaHomes, floor, mainClass,
            systemProperties = probeSystemProperties,
            jvmVersions = probeJvmVersions,
        )
    }

    return ConsumerResolutionReport(laneName, cpEntries, tuples.sorted(), compileCpEntries)
}

/**
 * Rejects stale, unlisted or altered local coordinates in Gradle's files cache, even when
 * Gradle would bypass the cache and read the original local file directly. Public modules
 * remain independently checked on resolution. Only [home] belonging to this reader is examined.
 */
private fun verifyGradleLocalCache(
    home: Path,
    candidate: SealedCandidate,
    inventories: CombinedInventories,
    group: String,
) {
    val cache = home.resolve("caches/modules-2/files-2.1")
    val files = candidate.entries.map { InventoryFile(it.path, it.size, it.sha256) } +
        inventories.localUpstreamInventory?.artifacts?.values.orEmpty().flatMap { it.files }
    for ((module, expected) in files.groupBy { it.path.substringBeforeLast('/').substringBeforeLast('/') }) {
        val moduleId = module.substringAfterLast('/')
        val groupId = module.substringBeforeLast('/').replace('/', '.')
        require(groupId == group || groupId.startsWith("$group.")) { "Unexpected group in local inventory: $groupId" }
        val root = cache.resolve(groupId).resolve(moduleId)
        if (!Files.exists(root)) continue
        requireNoSymlinkAncestors(root)
        for (relative in enumerateRegularFiles(root)) {
            val parts = relative.split('/')
            val pin = expected.singleOrNull { it.path == "$module/${parts.first()}/${parts.last()}" }
            require(parts.size == 3 && pin != null &&
                streamHashRegularFile(root.resolve(relative)) == (pin.bytes to pin.sha256)) {
                "Tampered Gradle cache: $groupId:$moduleId/$relative"
            }
        }
    }
}

/**
 * Checks the runtime Korda JARs against the selected catalog closure before starting a Java probe.
 * An upstream omitted by both metadata formats must still fail, even when the application never loads it.
 */
internal fun requireRuntimeClosure(
    tuples: List<ResolvedArtifactTuple>,
    group: String,
    target: String,
    upstream: Set<String>,
) {
    val expected = upstream + target
    val actual = tuples.filter { it.scope == "runtime" && it.group == group && it.extension == "jar" && it.classifier.isEmpty() }
        .map { it.artifact }
    require(actual.size == expected.size && actual.toSet() == expected) {
        "Unexpected Korda runtime closure for $target: expected=${expected.sorted()}, resolved=${actual.sorted()}"
    }
}

private val compileOnlyApiAnnotations = setOf(
    "org.apiguardian:apiguardian-api",
    "org.jspecify:jspecify",
    "com.google.errorprone:error_prone_annotations",
    "org.jetbrains:annotations",
)

/** Requires identical compile and runtime graphs, origins and byte hashes across independent resolvers. */
internal fun assertResolverParity(reports: List<ConsumerResolutionReport>) {
    require(reports.size >= 2) { "Expected at least two resolver reports to compare parity" }
    /** Normalizes one tuple without discarding scope or origin. */
    fun format(it: ResolvedArtifactTuple): String =
        "${it.scope}|${it.group}|${it.artifact}|${it.version}|${it.extension}|${it.classifier}|${it.sha256}|${it.origin}"

    /** Normalizes results across resolver implementations, allowing verified compile-only annotation omission in gradle-module runtime. */
    fun normalize(report: ConsumerResolutionReport, omitCompileOnlyRuntimeAnnotations: Boolean): List<String> {
        val compileKeys = report.tuples
            .filter { it.scope == "compile" && it.origin == "MavenRepo" }
            .map { "${it.group}:${it.artifact}:${it.version}:${it.sha256}" }
            .toSet()
        return report.tuples
            .filterNot { tuple ->
                omitCompileOnlyRuntimeAnnotations &&
                    tuple.scope == "runtime" &&
                    tuple.origin == "MavenRepo" &&
                    "${tuple.group}:${tuple.artifact}" in compileOnlyApiAnnotations &&
                    "${tuple.group}:${tuple.artifact}:${tuple.version}:${tuple.sha256}" in compileKeys
            }
            .map(::format)
            .sorted()
    }

    val baselineReport = reports.first()
    val baselineName = baselineReport.resolver
    for (other in reports.drop(1)) {
        val allowCompileOnlyOmission = baselineName == "gradle-module" || other.resolver == "gradle-module"
        val baseline = normalize(baselineReport, allowCompileOnlyOmission)
        val actual = normalize(other, allowCompileOnlyOmission)
        require(actual == baseline) {
            "Resolver parity mismatch between $baselineName and ${other.resolver}.\n" +
                "Only in $baselineName: ${(baseline.toSet() - actual.toSet()).sorted()}\n" +
                "Only in ${other.resolver}: ${(actual.toSet() - baseline.toSet()).sorted()}"
        }
    }
}

/**
 * Compiles and executes an external GraalVM 25.6.5.1 Native Image consumer with `--no-fallback` and
 * `--exact-reachability-metadata`, executing outside the checkout without an ambient JDK (E9).
 */
internal fun runIsolatedNativeImageConsumer(
    graalHome: File,
    compileClasspath: List<Path>,
    javaSources: List<File>,
    mainClass: String,
    floor: Int,
    workRoot: Path,
    runArgs: List<String> = emptyList(),
    extraEnv: Map<String, String> = emptyMap(),
    expectRunFailure: Boolean = false,
    extraBuildArgs: List<String> = emptyList(),
    extraResourceDirs: List<Path> = emptyList(),
    runtimeClasspath: List<Path> = compileClasspath,
): ConsumerProcess {
    val nativeImage = File(consumerTool(graalHome, "native-image"))
    require(nativeImage.isFile) { "GraalVM Native Image executable not found: $nativeImage" }
    val classesDir = Files.createDirectories(workRoot.resolve("native-classes"))
    val cp = compileClasspath.joinToString(File.pathSeparator) { it.toAbsolutePath().toString() }
    val runCp = runtimeClasspath.joinToString(File.pathSeparator) { it.toAbsolutePath().toString() }
    consumerProcess(
        workRoot.toFile(),
        listOf(
            consumerTool(graalHome, "javac"),
            "--release",
            floor.toString(),
            "-Xlint:all",
            "-Werror",
            "-cp",
            cp,
            "-d",
            classesDir.toAbsolutePath().toString(),
        ) + javaSources.map { it.absolutePath },
        timeout = 120,
    )
    copyResourceTrees(extraResourceDirs, classesDir)
    val fullCp = consumerClasspath(classesDir.toAbsolutePath(), runCp)
    val outBase = workRoot.resolve("probe")
    consumerProcess(
        workRoot.toFile(),
        listOf(
            nativeImage.absolutePath,
            "--no-fallback",
            "--exact-reachability-metadata",
            "-O1",
            "-march=compatibility",
            "-J-Xmx3g",
        ) + extraBuildArgs + listOf(
            "-cp",
            fullCp,
            "-o",
            outBase.toAbsolutePath().toString(),
            mainClass,
        ),
        timeout = 600,
    )
    val executable = Path.of(outBase.toAbsolutePath().toString() + if (consumerWindows) ".exe" else "")
    require(Files.isRegularFile(executable)) { "Native Image binary missing: $executable" }

    // Execute without ambient JAVA_HOME or JDK PATH entries.
    val cleanRunDir = Files.createDirectories(workRoot.resolve("run-isolated"))
    return executeWithoutAmbientJdk(executable, cleanRunDir, runArgs, extraEnv, expectRunFailure)
}

/**
 * Compiles a Spring Boot 4.2 AOT consumer, runs `SpringApplicationAotProcessor` against the exact
 * resolved classpath, compiles the generated AOT sources, builds a standalone GraalVM Native Image
 * with `-Dspring.aot.enabled=true`, and executes it without an ambient JDK (DEV-NATIVE).
 */
internal fun runIsolatedSpringAotNativeImageConsumer(
    graalHome: File,
    compileClasspath: List<Path>,
    javaSources: List<File>,
    mainClass: String,
    floor: Int,
    groupId: String,
    artifactId: String,
    workRoot: Path,
    aotArgs: List<String> = emptyList(),
    runArgs: List<String> = emptyList(),
    extraEnv: Map<String, String> = emptyMap(),
    expectRunFailure: Boolean = false,
    extraBuildArgs: List<String> = emptyList(),
    extraResourceDirs: List<Path> = emptyList(),
    runtimeClasspath: List<Path> = compileClasspath,
): ConsumerProcess {
    val nativeImage = File(consumerTool(graalHome, "native-image"))
    require(nativeImage.isFile) { "GraalVM Native Image executable not found: $nativeImage" }
    val appClasses = Files.createDirectories(workRoot.resolve("app-classes"))
    val aotSources = Files.createDirectories(workRoot.resolve("aot-sources"))
    val aotResources = Files.createDirectories(workRoot.resolve("aot-resources"))
    val aotClasses = Files.createDirectories(workRoot.resolve("aot-classes"))
    val cp = compileClasspath.joinToString(File.pathSeparator) { it.toAbsolutePath().toString() }
    val runCp = runtimeClasspath.joinToString(File.pathSeparator) { it.toAbsolutePath().toString() }
    consumerProcess(
        workRoot.toFile(),
        listOf(
            consumerTool(graalHome, "javac"),
            "--release",
            floor.toString(),
            "-parameters",
            "-Xlint:all",
            "-Werror",
            "-cp",
            cp,
            "-d",
            appClasses.toAbsolutePath().toString(),
        ) + javaSources.map { it.absolutePath },
        timeout = 120,
    )
    copyResourceTrees(extraResourceDirs, appClasses)
    val aotCp = consumerClasspath(appClasses.toAbsolutePath(), runCp)
    consumerProcess(
        workRoot.toFile(),
        listOf(
            consumerTool(graalHome, "java"),
            "-cp",
            aotCp,
            "org.springframework.boot.SpringApplicationAotProcessor",
            mainClass,
            aotSources.toAbsolutePath().toString(),
            aotResources.toAbsolutePath().toString(),
            aotClasses.toAbsolutePath().toString(),
            groupId,
            artifactId,
        ) + aotArgs,
        timeout = 180,
    )
    val generatedJava = aotSources.toFile().walkTopDown().filter { it.isFile && it.extension == "java" }.sorted().toList()
    if (generatedJava.isNotEmpty()) {
        val genCp = listOf(aotClasses.toAbsolutePath().toString(), appClasses.toAbsolutePath().toString(), cp, runCp)
            .joinToString(File.pathSeparator)
        consumerProcess(
            workRoot.toFile(),
            listOf(
                consumerTool(graalHome, "javac"),
                "--release",
                floor.toString(),
                "-parameters",
                "-cp",
                genCp,
                "-d",
                aotClasses.toAbsolutePath().toString(),
            ) + generatedJava.map { it.absolutePath },
            timeout = 180,
        )
    }
    val fullCp = listOf(
        aotClasses.toAbsolutePath().toString(),
        aotResources.toAbsolutePath().toString(),
        appClasses.toAbsolutePath().toString(),
        runCp,
    ).joinToString(File.pathSeparator)
    val outBase = workRoot.resolve("probe")
    consumerProcess(
        workRoot.toFile(),
        listOf(
            nativeImage.absolutePath,
            "--no-fallback",
            "--exact-reachability-metadata",
            "-O1",
            "-march=compatibility",
            "-J-Xmx3g",
            "-Dspring.aot.enabled=true",
        ) + extraBuildArgs + listOf(
            "-cp",
            fullCp,
            "-o",
            outBase.toAbsolutePath().toString(),
            mainClass,
        ),
        timeout = 600,
    )
    val executable = Path.of(outBase.toAbsolutePath().toString() + if (consumerWindows) ".exe" else "")
    require(Files.isRegularFile(executable)) { "Spring AOT Native Image binary missing: $executable" }
    val cleanRunDir = Files.createDirectories(workRoot.resolve("run-isolated"))
    return executeWithoutAmbientJdk(executable, cleanRunDir, listOf("-Dspring.aot.enabled=true") + runArgs, extraEnv, expectRunFailure)
}

/** Copies non-symbolic resource files from each directory in [sourceDirs] into [targetDir]. */
private fun copyResourceTrees(sourceDirs: List<Path>, targetDir: Path) {
    for (dir in sourceDirs) {
        if (!Files.isDirectory(dir)) continue
        requireNoSymlinkAncestors(dir)
        Files.walk(dir).use { stream ->
            stream.filter { Files.isRegularFile(it) }.forEach { file ->
                require(!Files.isSymbolicLink(file)) { "Symbolic link resource is forbidden: $file" }
                val dest = targetDir.resolve(dir.relativize(file))
                Files.createDirectories(dest.parent)
                Files.copy(file, dest, StandardCopyOption.REPLACE_EXISTING)
            }
        }
    }
}

/** Runs a compiled Native Image binary outside the build tree with JAVA_HOME/GRAALVM_HOME removed from env. */
internal fun executeWithoutAmbientJdk(
    executable: Path,
    runDir: Path,
    args: List<String> = emptyList(),
    extraEnv: Map<String, String> = emptyMap(),
    expectFailure: Boolean = false,
): ConsumerProcess {
    Files.createDirectories(runDir)
    val log = Files.createTempFile(runDir, "native-run-", ".log").toFile()
    val cmd = listOf(executable.toAbsolutePath().toString(), "-XX:MissingRegistrationReportingMode=Exit") + args
    val pb = ProcessBuilder(cmd).directory(runDir.toFile()).redirectErrorStream(true).redirectOutput(log)
    pb.environment().remove("JAVA_HOME")
    pb.environment().remove("GRAALVM_HOME")
    pb.environment()["PATH"] = "/usr/bin:/bin"
    pb.environment().putAll(extraEnv)
    val proc = pb.start()
    if (!proc.waitFor(120, java.util.concurrent.TimeUnit.SECONDS)) {
        proc.descendants().forEach { it.destroyForcibly() }
        proc.destroyForcibly()
        check(proc.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)) { "Unable to stop native executable $executable" }
        error("Native executable timed out: $executable")
    }
    val result = ConsumerProcess(proc.exitValue(), log.readText())
    if (expectFailure) {
        check(result.exit != 0) { "Expected native executable failure but exited 0:\n${result.output}" }
    } else {
        check(result.exit == 0) { "Native executable failed (${result.exit}):\n${result.output}" }
    }
    return result
}

/**
 * Signs every payload of [candidate] with a disposable `rsa3072` GPG key in an isolated keyring,
 * bundles `.asc` + `.md5`/`.sha1`/`.sha256`/`.sha512` sidecars, verifies every signature and hash,
 * extracts into a brand-new isolated Maven readback repository, and verifies unchanged digests.
 */
internal fun signAndReadbackCandidate(
    candidate: SealedCandidate,
    workRoot: Path,
): SignedReadbackResult {
    // Re-verify candidate before signing (E8).
    val verified = openSealedCandidate(candidate.root, candidate.digest, requireOfficial = false)
    val scratch = Files.createTempDirectory(Files.createDirectories(workRoot), "lib-sign-")
    val keyring = Files.createDirectories(scratch.resolve("keyring"))
    runCatching { Files.setPosixFilePermissions(keyring, PosixFilePermissions.fromString("rwx------")) }

    /** Runs GPG only against the disposable keyring, reporting the failed operation. */
    fun gpg(action: String, vararg args: String, input: ByteArray = byteArrayOf()): String =
        releaseCommand(
            scratch,
            listOf("gpg", "--no-options", "--homedir", keyring.fileName.toString(), "--no-tty", "--batch", *args),
            input,
            "GPG failed to $action",
        )

    try {
        val passphrase = "\n".toByteArray(StandardCharsets.US_ASCII)
        gpg(
            "generate disposable signing key",
            "--pinentry-mode", "loopback",
            "--passphrase-fd", "0",
            "--quick-generate-key",
            "Korda Library Rehearsal <library-rehearsal@example.invalid>",
            "rsa3072", "sign", "1d",
            input = passphrase,
        )
        val fingerprint = gpg("list secret key", "--with-colons", "--list-secret-keys")
            .lines().zipWithNext()
            .filter { (prev, next) -> prev.startsWith("sec:") && next.startsWith("fpr:") }
            .map { (_, next) -> next.split(':')[9] }
            .singleOrNull()
            ?.takeIf { it.matches(Regex("[0-9A-F]{40}|[0-9A-F]{64}")) }
            ?: error("Expected exactly one disposable GPG primary signing key")

        // Copy candidate payloads to an isolated snapshot before signing.
        val snapRepo = Files.createDirectories(scratch.resolve("snapshot"))
        for (entry in verified.entries) {
            val dst = snapRepo.resolve(entry.path)
            Files.createDirectories(dst.parent)
            Files.copy(verified.repositoryRoot.resolve(entry.path), dst)
            require(streamHashRegularFile(dst) == (entry.size to entry.sha256)) { "Changed input before signing: ${entry.path}" }
        }

        val sigDir = Files.createDirectories(scratch.resolve("signatures"))
        val bundlePath = workRoot.resolve("${verified.releaseId}-signed-bundle.zip")
        val pendingZip = scratch.resolve("bundle.zip")
        ZipOutputStream(Files.newOutputStream(pendingZip)).use { zip ->
            for (entry in verified.entries) {
                val file = snapRepo.resolve(entry.path)
                val sigFile = sigDir.resolve(file.fileName.toString() + ".asc")
                gpg(
                    "sign ${entry.path}",
                    "--pinentry-mode", "loopback",
                    "--passphrase-fd", "0",
                    "--local-user", fingerprint,
                    "--digest-algo", "SHA256",
                    "--armor",
                    "--detach-sign",
                    "--output", "signatures/${sigFile.fileName}",
                    "snapshot/${entry.path}",
                    input = passphrase,
                )
                zip.putNextEntry(ZipEntry(entry.path))
                Files.copy(file, zip)
                zip.closeEntry()

                zip.putNextEntry(ZipEntry("${entry.path}.asc"))
                Files.copy(sigFile, zip)
                zip.closeEntry()

                for ((ext, alg) in libraryChecksums) {
                    zip.putNextEntry(ZipEntry("${entry.path}.$ext"))
                    zip.write(releaseHash(file, alg).toByteArray(StandardCharsets.US_ASCII))
                    zip.closeEntry()
                }
            }
        }

        // Verify exact bundle contents, signatures and checksums, then unpack to fresh readback repo.
        val readbackRepo = reserveExclusiveDirectory(workRoot.resolve("readback-${verified.releaseId}-${System.nanoTime()}"))
        ZipFile(pendingZip.toFile()).use { zip ->
            val expectedZipEntries = verified.entries.flatMap { e ->
                listOf(e.path, "${e.path}.asc") + libraryChecksums.keys.map { "${e.path}.$it" }
            }.toSet()
            require(releaseZipFiles(zip) == expectedZipEntries) { "Signed library bundle contains unexpected files" }
            for (entry in verified.entries) {
                val out = readbackRepo.resolve(entry.path)
                Files.createDirectories(out.parent)
                zip.getInputStream(zip.getEntry(entry.path)).use { Files.copy(it, out) }
                val (size, sha) = streamHashRegularFile(out)
                require(size == entry.size && sha == entry.sha256) {
                    "Signed readback altered payload ${entry.path}: expected ${entry.size}/${entry.sha256}, actual $size/$sha"
                }
                for ((ext, alg) in libraryChecksums) {
                    val recorded = zip.getInputStream(zip.getEntry("${entry.path}.$ext")).bufferedReader().use { it.readText() }
                    require(recorded == releaseHash(out, alg)) { "Checksum $ext mismatch for ${entry.path}" }
                }
                val sigBytes = zip.getInputStream(zip.getEntry("${entry.path}.asc")).use { it.readAllBytes() }
                val status = gpg(
                    "verify ${entry.path}",
                    "--no-auto-key-retrieve",
                    "--status-fd", "1",
                    "--verify", "-",
                    out.toAbsolutePath().toString(),
                    input = sigBytes,
                ).lineSequence().filter { it.startsWith("[GNUPG:] ") }.toList()
                require(
                    status.none { line -> listOf("EXPKEYSIG", "EXPSIG", "REVKEYSIG").any { line.startsWith("[GNUPG:] $it ") } } &&
                        status.filter { it.startsWith("[GNUPG:] VALIDSIG ") }.singleOrNull()?.substringAfterLast(' ') == fingerprint
                ) {
                    "Detached GPG signature failed verification for ${entry.path}"
                }
            }
        }
        // Recheck original candidate unchanged.
        openSealedCandidate(candidate.root, candidate.digest, requireOfficial = false)
        Files.move(pendingZip, bundlePath, StandardCopyOption.REPLACE_EXISTING)
        return SignedReadbackResult(bundlePath, readbackRepo, verified.digest, fingerprint)
    } finally {
        try {
            releaseCommand(
                scratch,
                listOf("gpgconf", "--homedir", keyring.fileName.toString(), "--kill", "gpg-agent"),
                safeFailure = "Unable to stop temporary GPG agent",
            )
        } finally {
            check(scratch.toFile().deleteRecursively()) { "Unable to remove the disposable signing directory" }
        }
    }
}
