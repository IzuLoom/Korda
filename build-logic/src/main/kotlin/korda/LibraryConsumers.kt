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
    runCatching {
        Files.createSymbolicLink(dstDists, srcDists.toRealPath())
    }.onFailure {
        srcDists.toFile().copyRecursively(dstDists.toFile(), overwrite = false)
    }
}

/** Normalized resolution report returned by each independent external consumer resolver. */
internal data class ConsumerResolutionReport(
    val resolver: String,
    val runtimeClasspath: List<Path>,
    val tuples: List<ResolvedArtifactTuple>,
)

/** Disposable signed bundle + verified readback repository produced by [signAndReadbackCandidate]. */
internal data class SignedReadbackResult(
    val bundleZip: Path,
    val readbackRepo: Path,
    val candidateDigest: String,
    val keyFingerprint: String,
)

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
): ConsumerResolutionReport {
    val mavenHome = workRoot.resolve("maven-dist")
    val javaForBuild = javaHomes[27] ?: javaHomes.values.first()
    val m2Cache = warmReuseM2Cache ?: Files.createDirectories(workRoot.resolve("m2-cache"))
    val localRepoUri = candidate.repositoryRoot.toUri().toString()
    val upstreamRepoUri = inventories.localUpstreamRepo?.toUri()?.toString()

    // Copy candidate (and local upstream) into a clean read-only file repository only for this consumer.
    val mavenProject = Files.createDirectories(workRoot.resolve("maven-consumer"))
    val settingsFile = mavenProject.resolve("settings.xml")
    val reposXml = buildString {
        appendLine("      <repositories>")
        appendLine("        <repository>")
        appendLine("          <id>korda-candidate</id>")
        appendLine("          <url>$localRepoUri</url>")
        appendLine("          <releases><enabled>true</enabled><checksumPolicy>ignore</checksumPolicy></releases>")
        appendLine("          <snapshots><enabled>false</enabled></snapshots>")
        appendLine("        </repository>")
        if (upstreamRepoUri != null) {
            appendLine("        <repository>")
            appendLine("          <id>korda-local-upstream</id>")
            appendLine("          <url>$upstreamRepoUri</url>")
            appendLine("          <releases><enabled>true</enabled><checksumPolicy>ignore</checksumPolicy></releases>")
            appendLine("          <snapshots><enabled>false</enabled></snapshots>")
            appendLine("        </repository>")
        }
        appendLine("        <repository>")
        appendLine("          <id>central</id>")
        appendLine("          <url>https://repo.maven.apache.org/maven2</url>")
        appendLine("          <releases><enabled>true</enabled><checksumPolicy>fail</checksumPolicy></releases>")
        appendLine("          <snapshots><enabled>false</enabled></snapshots>")
        appendLine("        </repository>")
        appendLine("      </repositories>")
    }
    val settingsXml = buildString {
        appendLine("<settings xmlns=\"http://maven.apache.org/SETTINGS/1.0.0\">")
        appendLine("  <localRepository>${m2Cache.toAbsolutePath()}</localRepository>")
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

    val maven = project.consumerMaven(javaForBuild, mavenHome.toFile(), m2Cache.toFile())
    val cpFile = mavenProject.resolve("runtime-classpath.txt")
    executeIsolatedMaven(
        javaForBuild,
        mavenHome.resolve("maven-distribution/apache-maven-${project.consumerToolVersion("maven")}"),
        mavenProject,
        settingsFile,
        m2Cache,
        listOf(
            "compile",
            "org.apache.maven.plugins:maven-dependency-plugin:3.9.0:build-classpath",
            "-DincludeScope=runtime",
            "-Dmdep.outputFile=${cpFile.toAbsolutePath()}",
        ),
    )

    val cpText = if (Files.exists(cpFile)) Files.readString(cpFile, StandardCharsets.UTF_8).trim() else ""
    val cpEntries = if (cpText.isEmpty()) emptyList() else cpText.split(File.pathSeparator).map { Path.of(it) }

    val tuples = verifyMavenResolvedArtifacts(
        lane = "maven",
        m2Cache = m2Cache,
        cpEntries = cpEntries,
        candidate = candidate,
        group = group,
        artifactId = artifactId,
        version = version,
        inventories = inventories,
    )

    if (mainClass != null) {
        val classesDir = mavenProject.resolve("target/classes")
        val fullCp = (listOf(classesDir) + cpEntries).joinToString(File.pathSeparator)
        val runtimes = buildList {
            if (floor != null && javaHomes[floor] != null) add(floor to javaHomes.getValue(floor))
            javaHomes[27]?.let { add(27 to it) }
        }.distinctBy { it.first }
        for ((jdkVer, jdkHome) in runtimes) {
            val out = consumerProcess(
                mavenProject.toFile(),
                listOf(consumerTool(jdkHome, "java"), "-ea", "-cp", fullCp, mainClass),
                timeout = 120,
            )
            check(out.exit == 0) { "Maven consumer failed on JDK $jdkVer" }
        }
    }
    // Keep reference to maven so the helper distribution check stayed active.
    check(maven.toString().isNotEmpty())
    return ConsumerResolutionReport("maven", cpEntries, tuples.sorted())
}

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

private fun verifyMavenResolvedArtifacts(
    lane: String,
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

        // Inspect Maven's _remote.repositories to enforce origin isolation (no fallback to Central for local coords).
        val remoteMeta = realFile.parent.resolve("_remote.repositories")
        val remoteText = if (Files.isRegularFile(remoteMeta)) Files.readString(remoteMeta, StandardCharsets.UTF_8) else ""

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
                require("korda-candidate" in remoteText && ">central=" !in remoteText) {
                    "Candidate $rel fell back to wrong repository origin: $remoteText"
                }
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
                    require("korda-local-upstream" in remoteText && ">central=" !in remoteText) {
                        "Local upstream $rel fell back to Central instead of LocalUpstream: $remoteText"
                    }
                } else {
                    require("central" in remoteText) {
                        "Public Korda artifact $rel did not resolve from Central: $remoteText"
                    }
                }
                expectedOrigin
            }
            else -> "MavenRepo"
        }

        tuples += ResolvedArtifactTuple(
            lane = lane,
            scope = "runtime",
            group = resolvedGroup,
            artifact = resolvedArtifact,
            version = resolvedVersion,
            extension = realFile.fileName.toString().substringAfterLast('.', "jar"),
            classifier = "",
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
): ConsumerResolutionReport {
    val laneName = if (pomOnly) "gradle-pom" else "gradle-module"
    val consumerDir = Files.createDirectories(workRoot.resolve(laneName))
    val gradleUserHome = (warmGradleUserHome ?: Files.createDirectories(workRoot.resolve("$laneName-home"))).also {
        seedGradleWrapperDistribution(project.gradle.gradleUserHomeDir.toPath(), it)
        System.getenv("GRADLE_USER_HOME")?.takeIf(String::isNotBlank)?.let(Path::of)?.let { envHome ->
            seedGradleWrapperDistribution(envHome, it)
        }
        seedGradleWrapperDistribution(Path.of(System.getProperty("user.home"), ".gradle"), it)
    }
    val projectCacheDir = Files.createDirectories(workRoot.resolve("$laneName-cache"))
    val javaForGradle = javaHomes[25] ?: javaHomes[27] ?: javaHomes.values.first()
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
            mavenPom()
        }
        """.trimIndent()
    }

    val localUpstreamRepoBlock = if (inventories.localUpstreamRepo != null && inventories.localUpstreamInventory != null) {
        val includes = inventories.localUpstreamInventory.artifacts.keys.joinToString("\n") { id ->
            "                includeModule(\"$group\", \"$id\")"
        }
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

    Files.writeString(
        consumerDir.resolve("settings.gradle.kts"),
        """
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
                        includeModule("$group", "$artifactId")
                    }
                }
        $localUpstreamRepoBlock
                mavenCentral()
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
        "    implementation(\"$group:$artifactId:$version\")"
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

        tasks.withType<JavaCompile>().configureEach {
            options.encoding = "UTF-8"
            options.release.set($compileRelease)
            options.compilerArgs.addAll(listOf("-Xlint:all", "-Werror"))
        }

        tasks.register("inspectResolution") {
            dependsOn(tasks.classes)
            doLast {
                val out = file("${reportFile.toAbsolutePath().toString().replace("\\", "\\\\")}")
                val lines = configurations.runtimeClasspath.get().resolvedConfiguration.resolvedArtifacts.map { art ->
                    val id = art.moduleVersion.id
                    val sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(art.file.readBytes()))
                    listOf(id.group, id.name, id.version, art.extension ?: "jar", art.classifier ?: "", sha, art.file.absolutePath).joinToString("\t")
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
        environment = mapOf("JAVA_HOME" to javaForGradle.absolutePath),
        timeout = 420,
    )

    // In Gradle module-metadata mode, confirm the staged .module payload was present in candidate.
    if (!pomOnly) {
        val expectedModule = candidate.entries.find { it.path.endsWith("/$artifactId-$version.module") }
        require(expectedModule != null) { "Missing required Gradle .module payload for $artifactId:$version" }
    }

    val resolvedLines = Files.readAllLines(reportFile, StandardCharsets.UTF_8).filter { it.isNotBlank() }
    val cpEntries = mutableListOf<Path>()
    val tuples = mutableListOf<ResolvedArtifactTuple>()
    val candidateByName = candidate.entries.associateBy { it.path.substringAfterLast('/') }

    for (line in resolvedLines) {
        val cols = line.split('\t')
        require(cols.size == 7) { "Malformed Gradle resolution row: $line" }
        val g = cols[0]
        val a = cols[1]
        val v = cols[2]
        val ext = cols[3]
        val cls = cols[4]
        val sha = cols[5]
        val filePath = cols[6]
        cpEntries.add(Path.of(filePath))
        val origin = when {
            g == group && a == artifactId -> {
                require(v == version) { "$laneName resolved wrong candidate version: $v != $version" }
                val expected = candidateByName[Path.of(filePath).fileName.toString()]
                    ?: error("$laneName resolved unlisted candidate file $filePath")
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
                require(sha == expectedFile.sha256) {
                    "$laneName resolved tampered bytes for Korda upstream $a: expected ${expectedFile.sha256}, actual $sha"
                }
                expectedOrigin
            }
            else -> "MavenRepo"
        }
        tuples += ResolvedArtifactTuple(laneName, "runtime", g, a, v, ext, cls, sha, origin)
    }

    if (mainClass != null) {
        val classesDir = consumerDir.resolve("build/classes/java/main")
        val fullCp = (listOf(classesDir) + cpEntries).joinToString(File.pathSeparator)
        val runtimes = buildList {
            if (floor != null && javaHomes[floor] != null) add(floor to javaHomes.getValue(floor))
            javaHomes[27]?.let { add(27 to it) }
        }.distinctBy { it.first }
        for ((jdkVer, jdkHome) in runtimes) {
            val out = consumerProcess(
                consumerDir.toFile(),
                listOf(consumerTool(jdkHome, "java"), "-ea", "-cp", fullCp, mainClass),
                timeout = 120,
            )
            check(out.exit == 0) { "$laneName consumer failed on JDK $jdkVer" }
        }
    }

    return ConsumerResolutionReport(laneName, cpEntries, tuples.sorted())
}

/** Requires identical runtime dependency graphs and SHA-256 bytes across Maven, Gradle-module and Gradle-POM consumers. */
internal fun assertResolverParity(reports: List<ConsumerResolutionReport>) {
    require(reports.size >= 2) { "Expected at least two resolver reports to compare parity" }
    fun normalize(report: ConsumerResolutionReport): List<String> = report.tuples.map {
        "${it.scope}|${it.group}|${it.artifact}|${it.version}|${it.extension}|${it.classifier}|${it.sha256}"
    }.sorted()

    val baseline = normalize(reports.first())
    val baselineName = reports.first().resolver
    for (other in reports.drop(1)) {
        val actual = normalize(other)
        require(actual == baseline) {
            "Resolver parity mismatch between $baselineName and ${other.resolver}.\n" +
                "Only in $baselineName: ${(baseline.toSet() - actual.toSet()).sorted()}\n" +
                "Only in ${other.resolver}: ${(actual.toSet() - baseline.toSet()).sorted()}"
        }
    }
}

/** Compiles and runs a Kotlin 2.5.0 consumer against the resolved runtime classpath with strict JSpecify checking. */
internal fun runIsolatedKotlinConsumer(
    project: Project,
    javaHome: File,
    floor: Int,
    runtimeClasspath: List<Path>,
    kotlinSources: List<File>,
    mainClass: String,
    workRoot: Path,
    runJavaHomes: List<File> = listOf(javaHome),
) {
    val compiler = project.consumerKotlin(javaHome)
    val outClasses = Files.createDirectories(workRoot.resolve("kotlin-classes")).toFile()
    val cp = runtimeClasspath.joinToString(File.pathSeparator) { it.toAbsolutePath().toString() }
    val jvmTarget = if (floor <= 21) floor.toString() else "25"
    consumerProcess(
        workRoot.toFile(),
        listOf(
            consumerTool(javaHome, "java"),
            "-cp",
            project.configurations.detachedConfiguration(
                project.dependencies.create("org.jetbrains.kotlin:kotlin-compiler-embeddable:${project.consumerToolVersion("kotlin")}")
            ).asPath,
            "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
            "-jdk-home",
            javaHome.absolutePath,
            "-jvm-target",
            jvmTarget,
            "-no-stdlib",
            "-no-reflect",
            "-Xjspecify-annotations=strict",
            "-Werror",
            "-classpath",
            consumerClasspath(cp, compiler.stdlib),
            "-d",
            outClasses.absolutePath,
        ) + kotlinSources.map { it.absolutePath },
        timeout = 180,
    )
    for (runHome in runJavaHomes.distinctBy { it.canonicalPath }) {
        consumerProcess(
            workRoot.toFile(),
            listOf(
                consumerTool(runHome, "java"),
                "-ea",
                "-cp",
                consumerClasspath(outClasses, cp, compiler.stdlib),
                mainClass,
            ),
            timeout = 120,
        )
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
): ConsumerProcess {
    val nativeImage = File(consumerTool(graalHome, "native-image"))
    require(nativeImage.isFile) { "GraalVM Native Image executable not found: $nativeImage" }
    val classesDir = Files.createDirectories(workRoot.resolve("native-classes"))
    val cp = compileClasspath.joinToString(File.pathSeparator) { it.toAbsolutePath().toString() }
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
    val fullCp = consumerClasspath(classesDir.toAbsolutePath(), cp)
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
    check(proc.waitFor(120, java.util.concurrent.TimeUnit.SECONDS)) { "Native executable timed out: $executable" }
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
        runCatching {
            releaseCommand(
                scratch,
                listOf("gpgconf", "--homedir", keyring.fileName.toString(), "--kill", "gpg-agent"),
                safeFailure = "Unable to stop temporary GPG agent",
            )
        }
        scratch.toFile().deleteRecursively()
    }
}
