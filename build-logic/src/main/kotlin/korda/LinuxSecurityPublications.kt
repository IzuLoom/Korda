package korda

import groovy.json.JsonOutput
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import kotlin.io.path.*

private const val readOnlyFilesystem = 30
private const val volumeBefore = "korda mxc volume before\n"
private const val volumeAfter = "korda mxc volume after\n"
private const val publicMarker = "korda-mxc-public-security-control\n"
private val revisionOne = "revision one\n".repeat(256)
private val revisionTwo = "revision two\n".repeat(256)
private val revisions = listOf(revisionOne, revisionTwo, revisionOne)

/** Compare the SDK and C ABI across ordinary publication, immutable mounts and nested mounts. */
internal fun LinuxControlFixture.publicationBoundaries(source: Path): Map<String, Any?> {
    val executable = workload.parent.resolve("security-publication")
    LinuxHost.run(listOf(env["CC"] ?: "cc", "-std=c11", "-O2", "-Wall", "-Wextra", "-Werror",
        source.toAbsolutePath().toString(), "-o", executable.toString()), workspace, env)
        .requireSuccess("Filesystem publication fixture compilation")
    setPublicationPermissions(executable, "rwxr-xr-x")
    return mapOf(
        "filesystemVolume" to publicationVolume(executable),
        "ordinaryDocument" to ordinaryPublication(executable),
        "readOnlyGenerations" to readOnlyPublication(executable),
        "mountedVersions" to mountedVersions(executable)
    )
}

/** Open a provided directory to the guest without granting the guest ownership of its files. */
private fun setPublicationPermissions(path: Path, permissions: String) {
    Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(permissions))
}

/** Construct a disposable publication grant alongside the other test-owned fixture paths. */
private fun LinuxControlFixture.publicationDirectory(name: String): Path =
    Files.createTempDirectory(sandbox.parent, "$name-").also { setPublicationPermissions(it, "rwxr-xr-x") }

/** Pre-create guest witnesses under the current user's ownership. */
private fun witness(path: Path, text: String = "") {
    path.writeText(text)
    setPublicationPermissions(path, "rw-rw-rw-")
}

/** Append a fixture path without changing the existing mount order. */
private fun grantPublication(mounts: MutableMap<String, Any?>, kind: String, spelling: String) {
    mounts[kind] = (mounts.getValue(kind) as List<*>) + spelling
}

/** Keep the original host filesystem and network restrictions outside the explicit fixtures. */
private fun LinuxControlFixture.publicationRequest(
    command: List<String>, edit: (MutableMap<String, Any?>) -> Unit = {},
): Map<String, Any?> {
    val runtime = setOf("/usr", "/bin", "/lib", "/lib64", "/sbin")
    val data = request(command) { mounts ->
        val toolMount = workload.parent.toString()
        val readonly = (mounts.getValue("readonlyPaths") as List<*>).filter { it in runtime || it == toolMount }
        mounts["readonlyPaths"] = if (toolMount in readonly) readonly else readonly + toolMount
        edit(mounts)
    }
    val process = (data["process"] as Map<*, *>).entries.associate { (key, value) -> key.toString() to value }
    return data + ("process" to (process + ("timeout" to 60000)))
}

/** Exercise normal aliases and equivalent paths against writable and read-only mount grants. */
private fun LinuxControlFixture.publicationVolume(executable: Path): Map<String, Any?> {
    val directory = publicationDirectory("ordinary-volume")
    val file = directory.resolve("document")
    val alias = Files.createSymbolicLink(directory.resolve("same-document"), Path.of("document"))
    val control = sandbox.resolve("volume-witness")
    val dotted = "${directory.parent}/./${directory.name}"
    val cases = linkedMapOf(
        "plain-writable" to (directory.toString() to false),
        "dotted-writable" to (dotted to false),
        "dotted-readonly" to (dotted to true),
        "dotted-restored" to (dotted to false)
    )
    val receipts = cases.mapValues { (name, case) ->
        val (spelling, readonly) = case
        val expected = mapOf("mountpoint" to true, "readonly" to readonly,
            "writeErrno" to if (readonly) readOnlyFilesystem else 0)
        val document = request(listOf(executable.toString(), "volume", directory.toString(), control.toString())) { mounts ->
            grantPublication(mounts, if (readonly) "readonlyPaths" else "readwritePaths", spelling)
        }
        exact("regular-volume-$name", document, 0, JsonOutput.toJson(expected) + "\n",
            reset = {
                witness(file, volumeBefore)
                control.deleteIfExists()
            },
            post = {
                check(file.readText() == if (readonly) volumeBefore else volumeAfter) { "Wrong persisted bytes in $name" }
                check(Files.isSameFile(file, alias) && Files.readSymbolicLink(alias) == Path.of("document") && control.notExists())
            }, checkStderr = true) + ("observation" to expected)
    }
    check(receipts.getValue("dotted-writable")["requestSha256"] == receipts.getValue("dotted-restored")["requestSha256"])
    return receipts
}

/** Wait for a positive witness with a bounded deadline and interruption support. */
private fun awaitPublication(path: Path, expected: String) {
    val deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos()
    while (!path.exists() || path.readText() != expected) {
        check(System.nanoTime() < deadline) { "Guest did not acknowledge publication: $path" }
        Thread.sleep(5)
    }
}

/** Publish a whole revision atomically on the same filesystem. */
private fun publishRevision(staging: Path, published: Path, text: String) {
    staging.writeText(text)
    setPublicationPermissions(staging, "rw-r--r--")
    Files.move(staging, published, ATOMIC_MOVE, REPLACE_EXISTING)
}

/** Compare exact subprocess output, retaining both independent sets of host observations. */
private fun LinuxControlFixture.concurrentPublication(
    label: String, document: Map<String, Any?>, output: String,
    prepare: () -> Unit, publish: () -> Unit, observe: () -> Map<String, Any?>,
): Map<String, Any?> {
    val worker = Executors.newSingleThreadExecutor()
    var publishing: Future<Unit>? = null
    val controls = mutableListOf<Map<String, Any?>>()
    try {
        val parity = exact(label, document, 0, output,
            reset = {
                check(publishing == null)
                prepare()
                publishing = worker.submit(Callable { publish() })
            },
            post = {
                checkNotNull(publishing).get(5, TimeUnit.SECONDS)
                publishing = null
                controls += observe()
            }, checkStderr = true)
        check(controls.size == 2) { "Missing SDK or C publication observation" }
        return parity + ("observations" to mapOf("sdk" to controls.first(), "native" to controls.last()))
    } finally {
        publishing?.cancel(true)
        worker.shutdownNow()
        check(worker.awaitTermination(10, TimeUnit.SECONDS)) { "Fixture publisher did not terminate" }
    }
}

/** Verify complete ordinary reads across host updates within the same granted directory. */
private fun LinuxControlFixture.ordinaryPublication(executable: Path): Map<String, Any?> {
    val directory = sandbox.resolve("ordinary-publication").createDirectory()
    setPublicationPermissions(directory, "rwxr-xr-x")
    val current = directory.resolve("current")
    val stage = directory.resolve("staging")
    val ready = directory.resolve("ready")
    val second = directory.resolve("saw-second")
    val restored = directory.resolve("saw-restored")
    val done = directory.resolve("published")
    val counts = directory.resolve("counts")
    val document = publicationRequest(listOf(executable.toString(), "ordinary", directory.toString()))
    return concurrentPublication("ordinary-publication", document, publicMarker,
        prepare = {
            listOf(ready, second, restored, done, counts).forEach { witness(it) }
            publishRevision(stage, current, revisionOne)
        },
        publish = {
            awaitPublication(ready, "1")
            publishRevision(stage, current, revisionTwo)
            awaitPublication(second, "1")
            publishRevision(stage, current, revisionOne)
            awaitPublication(restored, "1")
            repeat(32) {
                for (value in listOf(revisionTwo, revisionOne)) {
                    publishRevision(stage, current, value)
                    Thread.sleep(2)
                }
            }
            done.writeText("1")
        },
        observe = {
            val observed = counts.readText().trim().split(' ').map(String::toInt)
            check(observed.size == 2 && observed.all { it > 0 } && current.readText() == revisionOne)
            check(listOf(ready, second, restored, done).all { it.readText() == "1" })
            mapOf("atomicPublications" to 66, "completeReadsByRevision" to observed)
        })
}

/** Record the specific inode and digest that an ordinary read must report. */
private fun generation(path: Path, content: String): Map<String, Any?> = mapOf(
    "device" to Files.getAttribute(path, "unix:dev"),
    "inode" to Files.getAttribute(path, "unix:ino"),
    "sha256" to linuxSha256(content.toByteArray()),
    "readonly" to true,
    "writeErrno" to readOnlyFilesystem
)

/** Preserve the three distinct file identities while a read-only guest observes atomic replacement. */
private fun LinuxControlFixture.readOnlyPublication(executable: Path): Map<String, Any?> {
    val owned = publicationDirectory("readonly-publication")
    val writable = sandbox.resolve("publication-witnesses").createDirectory()
    setPublicationPermissions(writable, "rwxr-xr-x")
    val current = owned.resolve("current")
    val staged = listOf(current, owned.resolve("next"), owned.resolve("restored"))
    val versions = revisions.mapIndexed { index, content -> owned.resolve("version-$index").also { witness(it, content) } }
    val expected = versions.zip(revisions).map { (path, value) -> generation(path, value) }
    check(expected.map { it.getValue("inode") }.toSet().size == 3)
    val digests = expected.map { it.getValue("sha256").toString() }
    val acknowledgements = revisions.indices.map { writable.resolve("seen-$it") }
    val command = listOf(executable.toString(), "readonly-publication", current.toString(), writable.toString(),
        digests.first(), digests[1])
    val document = publicationRequest(command) { grantPublication(it, "readonlyPaths", owned.toString()) }
    return concurrentPublication("readonly-publication", document, JsonOutput.toJson(expected) + "\n",
        prepare = {
            staged.zip(versions).forEach { (path, original) ->
                path.deleteIfExists()
                Files.createLink(path, original)
            }
            acknowledgements.forEach { witness(it) }
        },
        publish = {
            for (phase in 0..1) {
                awaitPublication(acknowledgements[phase], digests[phase])
                Files.move(staged[phase + 1], current, ATOMIC_MOVE, REPLACE_EXISTING)
            }
        },
        observe = {
            check(acknowledgements.map { it.readText() } == digests && Files.isSameFile(current, versions.last()))
            check(current.readText() == revisionOne)
            mapOf("atomicPublications" to 2, "generations" to expected)
        })
}

/** Confirm symlink selection follows the ordinary nested mount and never weakens the parent grant. */
private fun LinuxControlFixture.mountedVersions(executable: Path): Map<String, Any?> {
    val catalog = publicationDirectory("mounted-catalog")
    val drafts = catalog.resolve("drafts").createDirectory()
    setPublicationPermissions(drafts, "rwxr-xr-x")
    for ((directory, label) in listOf(catalog to "published", drafts to "draft")) {
        val revision = directory.resolve("revision")
        revision.writeText(label)
        setPublicationPermissions(revision, "rw-r--r--")
    }
    val published = catalog.resolve("write-control")
    val draft = drafts.resolve("write-control")
    val alias = sandbox.resolve("selected-version")
    val stage = sandbox.resolve("next-version")
    val document = publicationRequest(listOf(executable.toString(), "mounted", catalog.toString(), sandbox.toString())) {
        grantPublication(it, "readonlyPaths", catalog.toString())
        grantPublication(it, "readwritePaths", drafts.toString())
    }
    val observation = mapOf(
        "nestedMount" to true, "mountReadOnly" to listOf(true, false),
        "aliasSelections" to listOf(listOf("published", true), listOf("draft", false), listOf("published", true)),
        "directWriteErrnos" to listOf(0, readOnlyFilesystem, 0)
    )
    return exact("mounted-versions", document, 0, JsonOutput.toJson(observation) + "\n",
        reset = {
            witness(published, "initial")
            witness(draft, "initial")
            alias.deleteIfExists()
            stage.deleteIfExists()
        },
        post = {
            check(published.readText() == "initial" && draft.readText() == "restored")
            check(alias.notExists() && stage.notExists())
        }, checkStderr = true) + ("observation" to observation)
}
