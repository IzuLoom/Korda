package korda

import groovy.json.JsonOutput
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.*

/** A policy fixture uses the same selected backend, executable and C ABI as its SDK control. */
internal data class LinuxControlFixture(
    val launcher: List<String>,
    val reference: Path,
    val env: Map<String, String>,
    val workspace: Path,
    val sandbox: Path,
    val workload: Path,
    val profile: String,
) {
    /** Copy the exact accepted request and optionally adjust a single mount policy. */
    @Suppress("UNCHECKED_CAST")
    fun request(command: List<String>, edit: (MutableMap<String, Any?>) -> Unit = {}): Map<String, Any?> {
        val data = linuxJson(workspace.resolve("allow.json").readText()).toMutableMap()
        val process = (data["process"] as Map<String, Any?>).toMutableMap()
        process["commandLine"] = command.joinToString(" ") { "'" + it.replace("'", "'\"'\"'") + "'" }
        data["process"] = process
        val filesystem = (data["filesystem"] as Map<String, Any?>).toMutableMap()
        edit(filesystem)
        data["filesystem"] = filesystem
        return data
    }

    /** Assert matched output and terminal behavior for independently executed requests. */
    fun exact(
        label: String, document: Map<String, Any?>, exit: Int, output: String,
        reset: () -> Unit = {}, post: () -> Unit = {}, checkStderr: Boolean = false,
    ): Map<String, Any?> {
        val spec = workspace.resolve("$label.json")
        val encoded = JsonOutput.toJson(document)
        spec.writeText(encoded)
        val bytes = output.toByteArray()
        val digest = linuxSha256(bytes)
        reset()
        val result = LinuxHost.run(launcher + listOf("exact", spec.toString()), workspace, env).requireSuccess("SDK $label")
        val expected = "EXACT_RESULT $exit ${output.trim()}".trimEnd()
        check(expected in result.stdout.lines().map(String::trimEnd) &&
            "EXACT_STDOUT ${bytes.size} $digest" in result.stdout.lines()) { "Unexpected SDK result in $label: ${result.stdout}" }
        post()
        reset()
        val native = linuxReplay(reference, spec, emptyMap(), workspace, env)
        check(native["status"] == 0 && native["exitCode"] == exit && native["timedOut"] == false &&
            native["stdoutBytes"] == bytes.size && native["stdoutSha256"] == digest && (!checkStderr || native["stderrBytes"] == 0) &&
            spec.readText() == encoded) { "Direct C ABI observation differs in $label: $native" }
        post()
        return mapOf("status" to "passed", "requestSha256" to linuxSha256(spec), "stdoutSha256" to digest, "exitCode" to exit)
    }

    /** Require a matched setup refusal for one exact request. */
    fun refusal(label: String, document: Map<String, Any?>, expectedStatus: Int, reason: (String) -> Boolean): Map<String, Any?> {
        val spec = workspace.resolve("$label.json")
        val encoded = JsonOutput.toJson(document)
        spec.writeText(encoded)
        val sdk = LinuxHost.run(launcher + listOf("exact", spec.toString()), workspace, env)
            .requireSuccess("SDK setup refusal $label").stdout.lines().filter(String::isNotBlank)
        val native = linuxReplay(reference, spec, emptyMap(), workspace, env)
        val diagnostic = native["nativeMessage"] as? String ?: error("No native setup diagnostic for $label")
        check(native["status"] == expectedStatus && reason(diagnostic) && sdk == listOf(
            "EXACT_SETUP $expectedStatus " + diagnostic.replace('\n', ' '),
        ) && spec.readText() == encoded) { "Native and SDK setup refusal disagree on $label: $sdk / $native" }
        return mapOf("status" to "passed", "nativeStatus" to expectedStatus, "reason" to diagnostic,
            "requestSha256" to linuxSha256(spec))
    }
}
/** Change one explicitly mounted directory from read/write to read-only and restore it. */
internal fun LinuxControlFixture.ordinaryWrites(): Map<String, Any?> {
    val file = sandbox.resolve("ordinary-write.txt")
    val initial = "unchanged public fixture\n"
    val updated = "updated by the isolated process\n"
    val command = listOf(workload.toString(), "write", file.toString(), updated)
    return listOf("readwrite", "readonly", "restored").associateWith { name ->
        val readonly = name == "readonly"
        val document = request(command) { mounts -> if (readonly) {
            check((mounts.getValue("readwritePaths") as List<*>).contains(sandbox.toString()))
            mounts["readwritePaths"] = (mounts.getValue("readwritePaths") as List<*>).filter { it != sandbox.toString() }
            mounts["readonlyPaths"] = (mounts.getValue("readonlyPaths") as List<*>) + sandbox.toString()
        } }
        exact("ordinary-$name", document, if (readonly) 17 else 0, "",
            reset = {
                file.writeText(initial)
                Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-rw-rw-"))
            },
            post = { check(file.readText() == if (readonly) initial else updated) { "Host file contents differ in $name" } })
    }
}

/** Verify visibility of one separately mounted public marker with its grant present and absent. */
internal fun LinuxControlFixture.siblingVisibility(): Map<String, Any?> {
    val sibling = sandbox.parent.resolve("public-sibling").createDirectory()
    Files.setPosixFilePermissions(sibling, PosixFilePermissions.fromString("rwxr-xr-x"))
    val file = sibling.resolve("marker")
    val marker = "korda-mxc-public-security-control\n"
    file.writeText(marker)
    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"))
    val command = listOf(workload.toString(), "read", file.toString())
    return listOf("granted", "ungranted", "restored").associateWith { name ->
        val granted = name != "ungranted"
        val document = request(command) { mounts ->
            if (granted) mounts["readonlyPaths"] = (mounts.getValue("readonlyPaths") as List<*>) + sibling.toString()
        }
        exact("sibling-$name", document, if (granted) 0 else 17, if (granted) marker else "")
    }
}

/** Check denied overlays without creating an absent path on the host. */
internal fun LinuxControlFixture.missingReadonlyTarget(): Map<String, Any?> {
    if (profile != "bubblewrap") return mapOf("status" to "not_applicable")
    val bubblewrap = checkNotNull(LinuxHost.executable("bwrap", env))
    val version = LinuxHost.run(listOf(bubblewrap.toString(), "--version"), workspace, env)
        .requireSuccess("Bubblewrap version").stdout.trim()
    val match = checkNotNull(Regex("^bubblewrap (\\d+)\\.(\\d+)\\.(\\d+)(?:[-+].+)?$").matchEntire(version))
    val major = match.groupValues[1].toInt()
    val minor = match.groupValues[2].toInt()
    val mode = Files.getAttribute(bubblewrap, "unix:mode") as Int
    if ((major == 0 && minor < 11) || mode and 0x800 != 0) {
        return mapOf("status" to "blocked", "reason" to "Missing-target overlay requires non-setuid Bubblewrap 0.11.0+", "version" to version)
    }
    val root = sandbox.resolve("read-only-fixtures").createDirectory()
    val marker = root.resolve("sibling")
    marker.writeText("a public fixture\n")
    val absent = root.resolve("absent")
    val command = listOf(workload.toString(), "overlay", marker.toString(), absent.toString())
    return listOf("plain", "deny", "restored").associateWith { name ->
        val deny = name == "deny"
        val data = request(command) { mounts ->
            mounts["readonlyPaths"] = (mounts.getValue("readonlyPaths") as List<*>) + root.toString()
            if (deny) mounts["deniedPaths"] = listOf(absent.toString())
        }
        exact("missing-target-$name", data, 0, if (deny) "MASKED\n" else "ABSENT\n",
            post = { check(absent.notExists()) { "Guest overlay changed the absent host path" } })
    }
}
