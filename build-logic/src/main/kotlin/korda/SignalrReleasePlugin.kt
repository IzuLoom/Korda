package korda

import org.gradle.api.Plugin
import org.gradle.api.Project
import java.nio.file.Path

/** Promote the qualified SignalR server and Spring adapter as a single Central deployment. */
class SignalrReleasePlugin : Plugin<Project> {
    /** Register release controls only on the core project. No task rebuilds the qualified publications. */
    override fun apply(project: Project) {
        require(project.path == ":signalr") { "Apply korda.signalr-release only to :signalr" }
        with(project) {
            val root = providers.gradleProperty("releaseRoot").map { file(it) }
            val version = providers.gradleProperty("releaseVersion")
            val approval = providers.environmentVariable("RELEASE_CANDIDATE_SHA256")
            val source = providers.environmentVariable("RELEASE_SOURCE_SHA")
            val annotation = providers.environmentVariable("RELEASE_TAG_OID")

            configureReleaseTags()
            configureReleasePromotion(
                verifyCandidate = { expected ->
                    verifySignalrCandidate(root.get().toPath(), version.get(), expected ?: approval.orNull)
                },
                sourceCommit = { signalrReleaseSource(source.orNull, annotation.orNull) }
            )
            for (task in listOf("rehearseRelease", "publishRelease", "verifyPublicRelease")) {
                tasks.named(task) {
                    inputs.dir(root).withPropertyName("qualifiedMavenRepository")
                    inputs.property("releaseVersion", version)
                    inputs.property("approvedDigest", approval).optional(task == "rehearseRelease")
                    if (task != "rehearseRelease") {
                        inputs.property("sourceCommit", source)
                        inputs.property("tagOid", annotation)
                    }
                }
            }
        }
    }
}

/** Require both immutable Git identities before comparing them with the live annotated main tag. */
internal fun signalrReleaseSource(source: String?, annotation: String?): String {
    require(source != null && releaseSha.matches(source) && annotation != null && releaseSha.matches(annotation)) {
        "SignalR publication requires RELEASE_SOURCE_SHA and RELEASE_TAG_OID"
    }
    return source
}

/** Verify all ten files against the digest issued by qualification, if supplied for a local rehearsal. */
internal fun verifySignalrCandidate(root: Path, version: String, expectedDigest: String?): ReleaseArtifacts {
    val candidate = ReleaseArtifacts(
        root, "io.github.izuloom.korda", "signalr", stableReleaseVersion(version, "signalr"),
        companionModules = setOf("signalr-spring"), gradleMetadata = true
    )
    val digest = candidate.digest()
    require(expectedDigest == null || digest == expectedDigest) {
        "The SignalR server and Spring adapter differ from the qualified release candidate"
    }
    return candidate
}
