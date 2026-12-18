package korda

import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/** Verifies EB-01, EB-07, E5 and E6 closure, declaration, lockfile and origin boundary enforcement. */
class LibraryBoundaryTest {
    private val catalog: LibraryCatalog by lazy {
        loadLibraryCatalog(Path.of("../gradle/korda-library-catalog.json").normalize())
    }

    private val publicInventory: ArtifactInventory by lazy {
        loadArtifactInventory(Path.of("../gradle/korda-public-inventory.json").normalize())
    }

    /** Rejects Kotlin sources in every Java module lane under [scratch], preserving Gradle DSL scripts. */
    @Test
    fun rejectsKotlinEvenOutsideStandardJavaSourceSets(@TempDir scratch: Path) {
        val project = ProjectBuilder.builder().withName("workspace").withProjectDir(scratch.toFile()).build()
        enforceJavaOnly(project)
        project.plugins.apply("java-library")
        project.extensions.getByType(org.gradle.api.tasks.SourceSetContainer::class.java)
            .getByName("main").java.srcDir("custom")
        Files.createDirectories(scratch.resolve("consumers/gradle"))
        Files.writeString(scratch.resolve("consumers/gradle/build.gradle.kts"), "plugins { java }")
        validateDeclaredBoundaries(project, catalog, "workspace")
        for (name in listOf(
            "src/main/kotlin/Library.kt", "src/test/java/Test.kt", "src/consumerTest/kotlin/Probe.kt",
            "examples/Example.kt", "consumers/gradle/src/main/kotlin/Probe.kt",
            "build/generated/src/Generated.kt", "custom/Unexpected.kts",
        )) {
            val path = scratch.resolve(name)
            Files.createDirectories(path.parent)
            Files.writeString(path, "// Kotlin source must fail before compilation")
            val error = assertThrows(IllegalArgumentException::class.java) {
                validateDeclaredBoundaries(project, catalog, "workspace")
            }
            assertTrue(error.message.orEmpty().contains(path.fileName.toString()), error.message)
            Files.delete(path)
        }
        validateDeclaredBoundaries(project, catalog, "workspace")
    }

    /** E6 checks exact third-party coverage against independently altered pin manifests in [scratch]. */
    @Test
    fun requiresOneReviewedPinForEveryResolvedThirdPartyFile(@TempDir scratch: Path) {
        val path = scratch.resolve("dependency-verification.json")
        val sha = "a".repeat(64)
        val artifact = ResolvedArtifactTuple(
            "gradle", "runtimeClasspath", "org.example", "library", "1.0.0", "jar", "", sha, "MavenRepo",
        )
        val files = listOf(artifact)
        val row = """{"scope":"runtimeClasspath","gav":"org.example:library:1.0.0","sha256":"$sha","origin":"MavenRepo"}"""
        verifyThirdPartyPins("workspace", emptyList(), path)
        assertThrows(IllegalArgumentException::class.java) { verifyThirdPartyPins("workspace", files, path) }
        for (invalid in listOf("", "$row,$row", row.replace(sha, "b".repeat(64)), row.replace("MavenRepo", "Other"))) {
            Files.writeString(path, """{"schema":1,"dependencies":[$invalid]}""")
            assertThrows(IllegalArgumentException::class.java) { verifyThirdPartyPins("workspace", files, path) }
        }
        Files.writeString(path, """{"schema":1,"dependencies":[$row]}""")
        verifyThirdPartyPins("workspace", files, path)
        assertThrows(IllegalArgumentException::class.java) { verifyThirdPartyPins("workspace", emptyList(), path) }
        assertThrows(IllegalArgumentException::class.java) { verifyThirdPartyPins("workspace", files + files, path) }
        val error = assertThrows(IllegalArgumentException::class.java) {
            verifyThirdPartyPins("workspace", listOf(artifact.copy(scope = "compileClasspath")), path)
        }
        for (part in listOf("library-1.0.0.jar", "compileClasspath", "MavenRepo")) {
            assertTrue(error.message.orEmpty().contains(part), error.message)
        }
    }

    /** Rejects a missing, duplicated or compile-only upstream even if every resolver makes the same mistake. */
    @Test
    fun enforcesRuntimeClosureIndependentlyOfResolverParity() {
        val target = ResolvedArtifactTuple(
            "maven", "runtime", catalog.group, "sandbox", "0.1.0", "jar", "", "a".repeat(64), "Candidate",
        )
        val upstream = target.copy(artifact = "workspace", origin = "LocalUpstream")
        val roots = setOf("workspace")
        requireRuntimeClosure(listOf(target, upstream), catalog.group, target.artifact, roots)
        for (invalid in listOf(listOf(target), listOf(target, upstream, upstream), listOf(target, upstream.copy(scope = "compile")))) {
            assertThrows(IllegalArgumentException::class.java) {
                requireRuntimeClosure(invalid, catalog.group, target.artifact, roots)
            }
        }
    }

    /** EB-01: execution-sandbox compile vs acceptance closures, direct-root rejection, and BLOCKED_PUBLIC on hidden mxc. */
    @Test
    fun eb01ExecutionSandboxClosureAndBlockedPublic(@TempDir scratch: Path) {
        val allExceptMxc = setOf("execution-api", "workspace", "sandbox", "sandbox-mxc")
        val readiness = computeClosures(catalog, "execution-sandbox", allExceptMxc)
        assertEquals(listOf("execution-api", "sandbox", "workspace"), readiness.compileClosure)
        assertEquals(listOf("execution-api", "mxc", "sandbox", "sandbox-mxc", "workspace"), readiness.acceptClosure)
        assertEquals(emptyList<String>(), readiness.compileMissing)
        assertEquals(listOf("mxc"), readiness.acceptMissing)

        // Direct compile-time import of sandbox-mxc or mxc on execution-sandbox must fail pre-compilation.
        for (forbidden in listOf("sandbox-mxc", "mxc")) {
            val project = ProjectBuilder.builder().withName("execution-sandbox").withProjectDir(scratch.resolve("bad-$forbidden").toFile()).build()
            project.plugins.apply("java-library")
            project.dependencies.add("implementation", "io.github.izuloom.korda:$forbidden:0.2.0")
            val ex = assertThrows(IllegalArgumentException::class.java) {
                validateDeclaredBoundaries(project, catalog, "execution-sandbox")
            }
            assertTrue(ex.message.orEmpty().contains(forbidden), ex.message)
        }

        // Hiding mxc:0.2.0 in acceptance lane throws BLOCKED_PUBLIC while producer compile lane stays unaffected.
        val localRepo = Files.createDirectories(scratch.resolve("local-repo"))
        val localArtifacts = linkedMapOf<String, InventoryArtifact>()
        for (id in allExceptMxc.sorted()) {
            val rel = "io/github/izuloom/korda/$id/0.1.0/$id-0.1.0.jar"
            val file = localRepo.resolve(rel)
            Files.createDirectories(file.parent)
            Files.write(file, "fixture-$id".toByteArray(StandardCharsets.UTF_8))
            val (sz, sha) = streamHashRegularFile(file)
            localArtifacts[id] = InventoryArtifact(id, "0.1.0", "", listOf(InventoryFile(rel, sz, sha)))
        }
        val emptyPublic = ArtifactInventory(1, "4f124b9ea4c0015abdfe4a4ec412b696699fccd1", emptyMap())
        val combined = CombinedInventories(emptyPublic, ArtifactInventory(1, "4f124b9ea4c0015abdfe4a4ec412b696699fccd1", localArtifacts), localRepo)

        // Compile lane succeeds with mxc hidden.
        val compileAllowed = verifyClosureAvailability(catalog, "execution-sandbox", combined, includeAcceptanceRoots = false)
        assertEquals(setOf("execution-api", "sandbox", "workspace"), compileAllowed.keys)

        // Acceptance lane fails with BLOCKED_PUBLIC(mxc).
        val blocked = assertThrows(BlockedPublicException::class.java) {
            verifyClosureAvailability(catalog, "execution-sandbox", combined, includeAcceptanceRoots = true)
        }
        assertEquals("mxc", blocked.artifactId)
        assertTrue(blocked.message.orEmpty().contains("BLOCKED_PUBLIC(mxc)"))
    }

    /** EB-07: execution-device phase readiness transitions as sandbox, mxc and workspace enter/leave availability. */
    @Test
    fun eb07ExecutionDeviceReadinessTransitions() {
        val base = linkedSetOf(
            "device-contracts", "workspace", "execution-api", "execution-sandbox",
            "sandbox-mxc", "device-client-jdk", "device-spring-boot-starter",
        )
        val step1 = computeClosures(catalog, "execution-device", base)
        assertEquals(emptyList<String>(), step1.compileMissing)
        assertEquals(listOf("mxc", "sandbox"), step1.acceptMissing)

        val step2 = computeClosures(catalog, "execution-device", base + "sandbox")
        assertEquals(emptyList<String>(), step2.compileMissing)
        assertEquals(listOf("mxc"), step2.acceptMissing)

        val step3 = computeClosures(catalog, "execution-device", base + "sandbox" + "mxc")
        assertEquals(emptyList<String>(), step3.compileMissing)
        assertEquals(emptyList<String>(), step3.acceptMissing)

        val step4 = computeClosures(catalog, "execution-device", (base + "sandbox" + "mxc") - "workspace")
        assertEquals(listOf("workspace"), step4.compileMissing)
        assertEquals(listOf("workspace"), step4.acceptMissing)
    }

    /** E5: every forbidden Gradle dependency, external source root, repo, files dep and dynamic version fails pre-compile. */
    @Test
    fun e5RejectsForbiddenConstructsBeforeCompilation(@TempDir scratch: Path) {
        val root = ProjectBuilder.builder().withName("root").withProjectDir(scratch.resolve("root").toFile()).build()
        val sibling = ProjectBuilder.builder().withName("sandbox").withParent(root)
            .withProjectDir(scratch.resolve("root/modules/sandbox").toFile()).build()

        // 1. Sibling Gradle project(...) dependency
        val p1 = ProjectBuilder.builder().withName("workspace").withParent(root)
            .withProjectDir(scratch.resolve("root/modules/workspace").toFile()).build()
        p1.plugins.apply("java-library")
        p1.dependencies.add("implementation", sibling)
        assertThrows(IllegalArgumentException::class.java) { validateDeclaredBoundaries(p1, catalog, "workspace") }

        // 2. External test fixture / source directory outside module root
        val p2 = ProjectBuilder.builder().withName("workspace").withProjectDir(scratch.resolve("p2").toFile()).build()
        p2.plugins.apply("java-library")
        val externalSrc = Files.createDirectories(scratch.resolve("external-fixtures"))
        p2.extensions.getByType(org.gradle.api.tasks.SourceSetContainer::class.java)
            .getByName("test").java.srcDir(externalSrc.toFile())
        assertThrows(IllegalArgumentException::class.java) { validateDeclaredBoundaries(p2, catalog, "workspace") }

        // 3. Private repository on project
        val p3 = ProjectBuilder.builder().withName("workspace").withProjectDir(scratch.resolve("p3").toFile()).build()
        p3.plugins.apply("java-library")
        p3.repositories.maven { setUrl("https://private.example.invalid/repo") }
        assertThrows(IllegalArgumentException::class.java) { validateDeclaredBoundaries(p3, catalog, "workspace") }

        // 4. Bare files(...) dependency
        val p4 = ProjectBuilder.builder().withName("workspace").withProjectDir(scratch.resolve("p4").toFile()).build()
        p4.plugins.apply("java-library")
        val bareJar = Files.writeString(scratch.resolve("bare.jar"), "fake")
        p4.dependencies.add("implementation", p4.files(bareJar.toFile()))
        assertThrows(IllegalArgumentException::class.java) { validateDeclaredBoundaries(p4, catalog, "workspace") }

        // 5. mavenLocal() override on project
        val p5 = ProjectBuilder.builder().withName("workspace").withProjectDir(scratch.resolve("p5").toFile()).build()
        p5.plugins.apply("java-library")
        p5.repositories.mavenLocal()
        assertThrows(IllegalArgumentException::class.java) { validateDeclaredBoundaries(p5, catalog, "workspace") }

        // 6. Dynamic version range & SNAPSHOT
        for (badVer in listOf("1.+", "[1.0,2.0)", "0.1.0-SNAPSHOT", "latest.release")) {
            val p6 = ProjectBuilder.builder().withName("workspace").withProjectDir(scratch.resolve("p6-${badVer.hashCode()}").toFile()).build()
            p6.plugins.apply("java-library")
            p6.dependencies.add("implementation", "org.jspecify:jspecify:$badVer")
            assertThrows(IllegalArgumentException::class.java) { validateDeclaredBoundaries(p6, catalog, "workspace") }
        }
    }

    /** E6: tampered local upstream JAR (or missing file) fails with exact path and origin before consumer launch. */
    @Test
    fun e6TamperedUpstreamOrWrongOriginFailsWithDiagnostics(@TempDir scratch: Path) {
        val repo = Files.createDirectories(scratch.resolve("upstream"))
        val rel = "io/github/izuloom/korda/workspace/0.1.0/workspace-0.1.0.jar"
        val jar = repo.resolve(rel)
        Files.createDirectories(jar.parent)
        Files.write(jar, "good-bytes".toByteArray(StandardCharsets.UTF_8))
        val (size, sha) = streamHashRegularFile(jar)
        val entry = InventoryArtifact("workspace", "0.1.0", "", listOf(InventoryFile(rel, size, sha)))

        // Valid bytes pass.
        verifyLocalInventoryFiles(repo, entry, "io.github.izuloom.korda")

        // Preseed wrong bytes with same length -> fails with path & LocalUpstream origin.
        Files.write(jar, "evil-bytes".toByteArray(StandardCharsets.UTF_8))
        val ex = assertThrows(IllegalArgumentException::class.java) {
            verifyLocalInventoryFiles(repo, entry, "io.github.izuloom.korda")
        }
        assertTrue(ex.message.orEmpty().contains("workspace-0.1.0.jar"))
        assertTrue(ex.message.orEmpty().contains("LocalUpstream"))

        // Public inventory matches verified mxc:0.2.0 Central SHA-256.
        val mxc = publicInventory.artifacts.getValue("mxc")
        assertEquals("0.2.0", mxc.version)
        assertEquals(
            "f49b639cda41d3bf7cc335a08733bd819bb72e0c8c37274c084b3aec7d34d6e7",
            mxc.files.single { it.path.endsWith("mxc-0.2.0.jar") }.sha256,
        )
    }

    /** Verifies Maven `_remote.repositories` Central mirror matching for Resolver 1.x and 2.x formats. */
    @Test
    fun verifiesCentralMirrorRemoteOriginEntries() {
        val jar = "snakeyaml-engine-2.10.jar"
        val centralUrlSha1 = "8fac3ebd6edbaca3c794783fa38088af0aa128e7"
        assertTrue(isVerifiedCentralRemoteOrigin(jar, listOf("#NOTE", "$jar>korda-central=")))
        assertTrue(isVerifiedCentralRemoteOrigin(jar, listOf("#NOTE", "$jar>korda-central-$centralUrlSha1=")))
        assertFalse(isVerifiedCentralRemoteOrigin(jar, emptyList()))
        assertFalse(isVerifiedCentralRemoteOrigin(jar, listOf("$jar>other-mirror=")))
        assertFalse(isVerifiedCentralRemoteOrigin(jar, listOf("$jar>other-mirror-$centralUrlSha1=")))
        assertFalse(isVerifiedCentralRemoteOrigin(jar, listOf("$jar>korda-central-0000000000000000000000000000000000000000=")))
        assertFalse(isVerifiedCentralRemoteOrigin(jar, listOf("other-2.10.jar>korda-central-$centralUrlSha1=")))
        assertFalse(isVerifiedCentralRemoteOrigin(jar, listOf("$jar>korda-central-$centralUrlSha1=extra")))
    }

    /** Permits built-in gradleApi()/gradleTestKit() only on gradle-host while rejecting user files(...) everywhere. */
    @Test
    fun gradleHostPermitsBuiltinGradleApisAndRejectsUserFiles(@TempDir scratch: Path) {
        val pluginProj = ProjectBuilder.builder()
            .withName("release-gradle-plugin")
            .withProjectDir(scratch.resolve("plugin-ok").toFile())
            .build()
        pluginProj.plugins.apply("java-gradle-plugin")
        pluginProj.dependencies.add("testImplementation", pluginProj.dependencies.gradleTestKit())
        validateDeclaredBoundaries(pluginProj, catalog, "release-gradle-plugin")

        val badJar = Files.writeString(scratch.resolve("user-extra.jar"), "not-gradle")
        pluginProj.dependencies.add("implementation", pluginProj.files(badJar.toFile()))
        assertThrows(IllegalArgumentException::class.java) {
            validateDeclaredBoundaries(pluginProj, catalog, "release-gradle-plugin")
        }

        val regularProj = ProjectBuilder.builder()
            .withName("workspace")
            .withProjectDir(scratch.resolve("regular-bad").toFile())
            .build()
        regularProj.plugins.apply("java-library")
        regularProj.dependencies.add("compileOnly", regularProj.dependencies.gradleApi())
        assertThrows(IllegalArgumentException::class.java) {
            validateDeclaredBoundaries(regularProj, catalog, "workspace")
        }
    }

    /** Permits verified compile-only annotation omission in gradle-module runtime while rejecting real divergences. */
    @Test
    fun resolverParityAllowsVerifiedCompileOnlyAnnotationsAndRejectsOtherRuntimeDiffs() {
        val sha = "a".repeat(64)
        val candCompile = ResolvedArtifactTuple("maven", "compile", catalog.group, "release-verification-junit", "0.1.0", "jar", "", sha, "Candidate")
        val candRuntime = candCompile.copy(scope = "runtime")
        val jspecCompile = ResolvedArtifactTuple("maven", "compile", "org.jspecify", "jspecify", "1.0.0", "jar", "", sha, "MavenRepo")
        val jspecRuntime = jspecCompile.copy(scope = "runtime")
        val realLibRuntime = ResolvedArtifactTuple("maven", "runtime", "org.example", "real-lib", "1.0.0", "jar", "", sha, "MavenRepo")

        val maven = ConsumerResolutionReport("maven", emptyList(), listOf(candCompile, candRuntime, jspecCompile, jspecRuntime))
        val gradlePom = ConsumerResolutionReport("gradle-pom", emptyList(), listOf(candCompile, candRuntime, jspecCompile, jspecRuntime))
        val gradleMod = ConsumerResolutionReport("gradle-module", emptyList(), listOf(candCompile, candRuntime, jspecCompile))
        assertResolverParity(listOf(maven, gradleMod, gradlePom))

        // Maven vs gradle-pom must still agree strictly even on annotation JARs.
        val gradlePomMissing = ConsumerResolutionReport("gradle-pom", emptyList(), listOf(candCompile, candRuntime, jspecCompile))
        assertThrows(IllegalArgumentException::class.java) {
            assertResolverParity(listOf(maven, gradlePomMissing))
        }
        // Any non-annotation runtime difference must still fail against gradle-module.
        val mavenExtra = ConsumerResolutionReport("maven", emptyList(), listOf(candCompile, candRuntime, jspecCompile, jspecRuntime, realLibRuntime))
        assertThrows(IllegalArgumentException::class.java) {
            assertResolverParity(listOf(mavenExtra, gradleMod))
        }
    }
}
