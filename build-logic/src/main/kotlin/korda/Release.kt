package korda

import org.gradle.api.Project
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.jvm.toolchain.JavaToolchainService
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.createDirectories

/** Configure Gradle tasks that assemble and promote the same independently tested Maven files. */
fun Project.configureRelease() {
    val module = this
    val build = layout.buildDirectory
    val repo = rootProject.projectDir.toPath()
    val releaseRoot = providers.gradleProperty("releaseRoot").map { file(it).toPath().toAbsolutePath() }
    val consumerReceipts = providers.gradleProperty("consumerReceipts").map { file(it).toPath().toAbsolutePath() }
    val nativeRoot = providers.gradleProperty("nativeRoot").map { file(it).toPath().toAbsolutePath() }

    /**
     * Resolves the verified release source commit, using the current commit when no release override is
     * set.
     */
    fun sourceCommit(): String = (System.getenv("RELEASE_SOURCE_SHA")?.takeIf(String::isNotEmpty) ?: releaseHead(repo)).also {
        require(releaseSha.matches(it)) { "Expected the verified release commit SHA" }
    }

    /**
     * Rechecks the staged release bundle against its source, version, receipt directory and optional
     * approved digest.
     */
    fun verifyCandidate(expectedDigest: String? = null): ReleaseArtifacts =
        verifyReleaseCandidate(
            module, stableReleaseVersion(version.toString()), sourceCommit(),
            releaseRoot.getOrElse(build.dir("release-candidate").get().asFile.toPath()),
            consumerReceipts.getOrElse(build.dir("receipts").get().asFile.toPath()), expectedDigest
        )

    configureReleaseTags()
    tasks.register("writeReleaseNotes") {
        group = "publishing"
        description = "Generate release notes for this product from the validated tag and GitHub history."
        doLast {
            val tag = validateLiveReleaseTag(module)
            writeReleaseNotes(repo, tag, build.file("release-notes.md").get().asFile.toPath())
        }
    }
    tasks.register("prepareReleaseCandidate") {
        group = "publishing"
        description = "Freeze the versioned Maven artifacts and verified evidence from the three native producers."
        dependsOn("stageMaven")
        val output = build.dir("release-candidate")
        outputs.dir(output)
        outputs.upToDateWhen { false }
        doLast {
            val target = output.get().asFile.toPath()
            val temporary = Files.createTempDirectory(target.parent.createDirectories(), "release-candidate-")
            try {
                prepareReleaseCandidate(
                    module, stableReleaseVersion(version.toString()), sourceCommit(),
                    nativeRoot.getOrElse(build.dir("native").get().asFile.toPath()), temporary
                )
                if (Files.exists(target)) check(target.toFile().deleteRecursively()) { "Could not replace the prior release output" }
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE)
            } finally {
                temporary.toFile().deleteRecursively()
            }
        }
    }
    tasks.register("verifyRelease") {
        group = "verification"
        description = "Verify the Maven assembly and exact matching-host Java, Kotlin and Native Image receipts."
        doLast {
            val candidate = verifyCandidate()
            val digest = candidate.digest()
            releaseOutput("candidate_digest" to digest)
            logger.lifecycle("Verified three platform receipts for Maven candidate $digest")
        }
    }
    configureReleasePromotion(::verifyCandidate, ::sourceCommit)
    tasks.register("verifyHistoricalRelease") {
        group = "verification"
        description = "Read back and execute the audited immutable bootstrap release."
        doLast {
            require(module.name == "mxc") { "The audited historical release belongs to MXC" }
            val historicalCommit = "26191a0c92f611b55055d427abee7ccc61aa5a7e"
            val remote = releaseGitDownload(repo, "ls-remote", "origin", "refs/tags/mxc/v0.1.0^{}")
            require(remote == "$historicalCommit\trefs/tags/mxc/v0.1.0^{}") { "The historical tag differs from the audited commit" }
            val downloads = Files.createTempDirectory(temporaryDir.toPath(), "bootstrap-readback-")
            val historical = ReleaseArtifacts(downloads, module.group.toString(), module.name, "0.1.0")
            val expected = mapOf(
                "mxc-0.1.0.pom" to "0bd9bd7728c3a757867e0e90100fcf97bd49e79ecbf5cd312d64475a2a9bb212",
                "mxc-0.1.0.jar" to "1c83aa274059d5c5a279c2da51de174a9475794d4a5691c8aae7c2e9cfaafeba",
                "mxc-0.1.0-sources.jar" to "38ecc35e061e8549020cdb88988c8576edfdd9a4a5fa3a2fe4acb59fc057d1ba",
                "mxc-0.1.0-javadoc.jar" to "877273b1082427118a58ffb3cf9a422593e4f7436a141fcd47fd7637f8049e80"
            )
            try {
                require(readPublicRelease(historical, downloads, expected) == PublicReleaseState.PUBLISHED
                    && historical.fingerprints() == expected) { "The historical artifacts differ from the audited bytes" }
                val toolchain = module.extensions.getByType(JavaPluginExtension::class.java).toolchain
                val java = module.extensions.getByType(JavaToolchainService::class.java).launcherFor(toolchain).get().executablePath
                require(releaseCommand(downloads, listOf(java.asFile.path, "-jar", historical.mainJar.toString()))
                    == "Hello, World!") { "The historical artifact failed its audited execution" }
                logger.lifecycle("Verified immutable MXC bootstrap publication.")
            } finally {
                downloads.toFile().deleteRecursively()
            }
        }
    }
}

/** Register main-only preparation and validation of the annotated product tag. */
internal fun Project.configureReleaseTags() {
    val module = this
    tasks.register("prepareReleaseTag") {
        group = "publishing"
        description = "Create or verify an annotated product release tag from the manual main dispatch."
        doLast { validateLiveReleaseTag(module, create = true).writeOutputs() }
    }
    tasks.register("validateReleaseTag") {
        group = "publishing"
        description = "Check the live release annotation, selected source and main ancestry."
        doLast { validateLiveReleaseTag(module).writeOutputs() }
    }
}

/** Rehearse, promote and read back exactly the bytes approved by the product's candidate verifier. */
internal fun Project.configureReleasePromotion(
    verifyCandidate: (String?) -> ReleaseArtifacts,
    sourceCommit: () -> String
) {
    val module = this
    val build = layout.buildDirectory
    val signingWorkRoot = rootProject.layout.buildDirectory.dir("signing")

    /** Reads the digest issued by candidate verification before allowing signing or publication. */
    fun approvedDigest(): String = System.getenv("RELEASE_CANDIDATE_SHA256")?.takeIf(releaseDigest::matches)
        ?: error("Missing verified release candidate digest")

    /** Bind the candidate to the approved source and the current annotation before any Central request. */
    fun approvedTag(candidate: ReleaseArtifacts): ReleaseTag {
        val commit = sourceCommit()
        val tag = validateLiveReleaseTag(module)
        require(tag.version == candidate.version && tag.commit == commit) { "Candidate does not match the live tag" }
        return tag
    }

    tasks.register("rehearseRelease") {
        group = "verification"
        description = "Verify the candidate, sign with a disposable key and extract the signed Maven files for readback."
        doLast {
            val candidate = verifyCandidate(null)
            val digest = candidate.digest()
            val bundle = build.file("rehearsal.zip").get().asFile.toPath()
            signRelease(candidate, digest, bundle, rehearsal = true,
                workRoot = signingWorkRoot.get().asFile.toPath())
            val readback = build.dir("rehearsal-readback").get().asFile.toPath()
            if (Files.exists(readback)) check(readback.toFile().deleteRecursively()) { "Could not remove prior rehearsal readback" }
            extractSignedMaven(bundle, candidate, readback)
            releaseOutput("candidate_digest" to digest)
            logger.lifecycle("Verified signed rehearsal for Maven candidate $digest")
        }
    }
    tasks.register("publishRelease") {
        group = "publishing"
        description = "Promote the verified release bytes to Maven Central with the protected signing credentials."
        doLast {
            val digest = approvedDigest()
            val candidate = verifyCandidate(digest)
            val tag = approvedTag(candidate)
            val temp = Files.createTempDirectory(temporaryDir.toPath(), "central-status-")
            try {
                when (readPublicRelease(candidate, temp)) {
                    PublicReleaseState.PUBLISHED -> {
                        require(candidate.at(temp).digest() == digest) { "The published release differs from the approved digest" }
                        logger.lifecycle("The approved release bytes are already public.")
                    }
                    PublicReleaseState.PARTIAL -> error("Only part of the release is public. Check the existing Central deployment.")
                    PublicReleaseState.MISSING -> {
                        val bundle = build.file("central-release.zip").get().asFile.toPath()
                        try {
                            signRelease(candidate, digest, bundle, rehearsal = false,
                                workRoot = signingWorkRoot.get().asFile.toPath())
                            require(validateLiveReleaseTag(module) == tag) { "The tag changed while signing" }
                            uploadReleaseBundle(bundle, tag.product, tag.version)
                        } finally {
                            Files.deleteIfExists(bundle)
                        }
                    }
                }
            } finally {
                temp.toFile().deleteRecursively()
            }
        }
    }
    tasks.register("verifyPublicRelease") {
        group = "verification"
        description = "Download and compare all public Maven artifacts for an independent consumer run."
        doLast {
            val digest = approvedDigest()
            val candidate = verifyCandidate(digest)
            val tag = approvedTag(candidate)
            val readback = build.dir("public-readback").get().asFile.toPath()
            if (Files.exists(readback)) check(readback.toFile().deleteRecursively()) { "Could not remove prior public readback" }
            var state = PublicReleaseState.MISSING
            repeat(25) { attempt ->
                if (state != PublicReleaseState.PUBLISHED) {
                    if (attempt != 0) Thread.sleep(15_000)
                    state = readPublicRelease(candidate, readback)
                }
            }
            check(state == PublicReleaseState.PUBLISHED) { "Central has not exposed every Maven artifact for ${tag.name}" }
            val public = candidate.at(readback)
            require(public.digest() == digest) { "Public Maven bytes changed during readback" }
            logger.lifecycle("Verified public Maven artifacts for ${tag.name} ($digest)")
        }
    }
}
