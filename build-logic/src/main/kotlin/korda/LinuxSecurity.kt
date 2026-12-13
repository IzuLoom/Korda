package korda

import groovy.json.JsonOutput
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.COPY_ATTRIBUTES
import java.nio.file.attribute.PosixFilePermissions
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream
import kotlin.io.path.*

private const val securityMain = "acceptance.security.SecurityProbe"
private const val securityMarker = "korda-mxc-public-security-control"
private const val securityRuntime = "META-INF/korda-mxc/linux-x86_64/"

/** Run Linux runtime integrity and isolation controls with the same artifact in both modes. */
internal fun linuxSecurity(inputs: LinuxTestInputs, header: Path, work: Path, backends: LinuxBackends, receipt: Path) {
    val digest = linuxSha256(inputs.jar)
    val classes = work.resolve("classes")
    val env = backends.env
    val local = inputs.module.resolve("src/integrationTest")
    inputs.compile(listOf(local.resolve("java/SecurityProbe.java"), local.resolve("java/DescriptorControl.java"),
        inputs.module.resolve("src/nativeTest/java/PolicyCorpus.java")), emptyList(), classes, env)
    val reference = inputs.reference(header, work, env)
    val workload = work.resolve("security-workload")
    LinuxHost.run(listOf(env["CC"] ?: "cc", "-std=c11", "-O2", "-Wall", "-Wextra", "-Werror",
        local.resolve("c/security-workload.c").toString(), "-o", workload.toString()), work, env)
        .requireSuccess("Security fixture compilation")
    val image = inputs.image(securityMain, classes, work.resolve("image"), env)
    val modes = mapOf("jvm" to securityJvm(inputs, classes), "native-image" to listOf(image.toString()))
    val lanes = linkedMapOf<String, Map<String, Any?>>()
    for ((profile, reason) in backends.deferred) {
        for (mode in modes.keys) lanes["$profile/$mode"] = mapOf("status" to "deferred", "reason" to reason)
    }
    val malformed = work.resolve("invalid.json")
    malformed.writeText("{")
    val error = linuxReplay(reference, malformed, emptyMap(), work, env)
    check(error["status"] == 1 && (error["nativeMessage"] as? String)?.isNotBlank() == true)
    for ((mode, launcher) in modes) {
        val root = work.resolve(mode).createDirectories()
        lanes["runtime/$mode"] = observeSecurity {
            val pristine = LinuxHost.isolated(root.resolve("pristine"), "host-independent", env)
            securityProbe(launcher, listOf("pristine", mode), pristine, root, "PRISTINE_RUNTIME_VERIFIED")
            securityProbe(launcher, listOf("classifier", "1", error.getValue("nativeMessage").toString()), pristine, root,
                "REFUSAL_CLASSIFIER_VERIFIED")
            externalControls(launcher, pristine, root)
            damagedControls(inputs, classes, env, root, mode)
            if (backends.profiles.isEmpty()) securityUi(launcher, reference, pristine, root, null)
            mapOf("pristine" to "passed", "external" to "passed", "damaged" to "passed",
                "refusalClassifier" to "passed", "nativeImage" to (mode == "native-image"))
        }
        for (profile in backends.profiles) {
            lanes["$profile/$mode"] = observeSecurity {
                LinuxHost.withFixture(profile, workload, env) { fixture ->
                    securityBackend(launcher, reference, env, fixture, root.resolve(profile).createDirectories(), profile, mode,
                        local.resolve("c/security-publication.c"))
                }
            }
        }
    }
    check(linuxSha256(inputs.jar) == digest) { "Frozen candidate changed during security checks" }
    val deferred = lanes.flatMap { (name, value) -> blockedControls(name, value) }
    val complete = deferred.isEmpty() && lanes.values.none { it["status"] == "failed" } &&
        backends.profiles.toSet() == linuxProfiles.toSet()
    linuxReceipt(receipt, mapOf("jarSha256" to digest, "lanes" to lanes, "deferredBackends" to backends.deferred,
        "completeHostLane" to complete, "blockedControls" to deferred,
        "selectedBackends" to backends.profiles, "validationProfile" to if (backends.hosted) "hosted-linux-integration" else "local-linux-integration"))
    check(lanes.values.none { it["status"] == "failed" }) { "Linux security checks failed; see $receipt" }
}

/** Surface every blocked child control without disguising it as a positive platform observation. */
private fun blockedControls(name: String, result: Map<*, *>): List<Map<String, Any?>> {
    val own = if (result["status"] in setOf("blocked", "deferred")) listOf(
        mapOf("control" to name, "status" to result["status"], "reason" to result["reason"]),
    ) else emptyList()
    return own + result.flatMap { (key, value) -> if (value is Map<*, *>) blockedControls("$name/$key", value) else emptyList() }
}

/** Capture a failure without preventing isolated checks from recording their own results. */
private fun observeSecurity(checks: () -> Map<String, Any?>): Map<String, Any?> = try {
    checks() + ("status" to "passed")
} catch (failure: Exception) {
    System.err.println(failure)
    mapOf("status" to "failed", "reason" to failure.toString())
}

/** JVM launch command for the chosen candidate. */
private fun securityJvm(inputs: LinuxTestInputs, classes: Path, jar: Path = inputs.jar): List<String> =
    listOf(inputs.java.toString(), "--enable-native-access=ALL-UNNAMED", "-cp", inputs.classpath(classes, jar), securityMain)

/** A real executable and a verified output marker are required for each control. */
private fun securityProbe(
    launcher: List<String>, arguments: List<String>, env: Map<String, String>, work: Path, marker: String,
): List<String> {
    val lines = LinuxHost.run(launcher + arguments, work, env).requireSuccess("Security probe ${arguments.first()}").stdout.lines()
    check(marker in lines) { "Missing security observation: $marker" }
    return lines
}

/** Check an owned external copy under trusted home ancestors, then reject it when made writable by others. */
private fun externalControls(launcher: List<String>, env: Map<String, String>, work: Path) {
    val cache = Path.of(env.getValue("XDG_CACHE_HOME")).resolve("izuloom/korda-mxc/v1")
    val library = Files.walk(cache).use { candidates ->
        candidates.filter { it.fileName.toString() == "libmxc_ffi.so" }.toList().single()
    }
    val extracted = library.parent.parent
    val home = Path.of(System.getProperty("user.home")).toRealPath()
    val scratch = Files.createTempDirectory(home, ".korda-security-")
    try {
        val external = scratch.resolve("runtime")
        // The cache may live under a sticky directory allowed only for embedded extraction.
        Files.walk(extracted).use { paths ->
            paths.forEach { path ->
                Files.copy(path, external.resolve(extracted.relativize(path)), COPY_ATTRIBUTES, NOFOLLOW_LINKS)
            }
        }
        securityProbe(launcher, listOf("external", external.toString()), env, work, "EXTERNAL_VERIFIED external")
        val permissions = Files.getPosixFilePermissions(external)
        try {
            Files.setPosixFilePermissions(external, PosixFilePermissions.fromString("rwx-w--w-"))
            securityProbe(launcher, listOf("external-writable", external.toString()), env, work, "EXTERNAL_VERIFIED external-writable")
        } finally {
            Files.setPosixFilePermissions(external, permissions)
        }
    } finally {
        linuxDeleteScratch(scratch)
    }
}

/** Corrupt exactly one test-only resource and verify failure before loading native code. */
private fun damagedControls(inputs: LinuxTestInputs, classes: Path, env: Map<String, String>, work: Path, mode: String) {
    val entries = if (mode == "jvm") listOf("native/libmxc_ffi.so", "runtime.json") else listOf("native/libmxc_ffi.so")
    for ((index, resource) in entries.withIndex()) {
        val path = securityRuntime + resource
        val fixture = work.resolve("damaged-$index.jar")
        JarFile(inputs.jar.toFile()).use { source ->
            check(source.getJarEntry(path) != null) { "Missing runtime fixture resource $path" }
            JarOutputStream(Files.newOutputStream(fixture)).use { out ->
                for (entry in source.entries()) {
                    out.putNextEntry(JarEntry(entry.name))
                    if (entry.name != path) source.getInputStream(entry).use { it.copyTo(out) }
                    else if (resource.endsWith(".so")) out.write("corrupted test resource".toByteArray())
                    else {
                        source.getInputStream(entry).use { it.copyTo(out) }
                        out.write(' '.code)
                    }
                    out.closeEntry()
                }
            }
        }
        val command = if (mode == "jvm") securityJvm(inputs, classes, fixture)
            else listOf(inputs.image(securityMain, classes, work.resolve("damaged-image"), env, fixture).toString())
        securityProbe(command, listOf("damaged"), LinuxHost.isolated(work.resolve("cache-$index"), "host-independent", env),
            work, "DAMAGED_RUNTIME_REJECTED")
    }
}

/** Exercise environment, descriptor, filesystem and absence of fallback on one backend. */
private fun securityBackend(
    launcher: List<String>, reference: Path, inherited: Map<String, String>, fixture: LinuxFixture,
    work: Path, profile: String, mode: String, publications: Path,
): Map<String, Any?> {
    val marker = fixture.sandbox.resolve("marker.txt")
    marker.writeText("$securityMarker\n")
    Files.setPosixFilePermissions(marker, PosixFilePermissions.fromString("rw-r--r--"))
    val env = LinuxHost.isolated(work.resolve("private"), profile, inherited) + ("MXC_SECURITY_PUBLIC_PARENT" to securityMarker)
    val args = listOf(fixture.sandbox.toString(), fixture.workload.toString(), profile, work.toString(), mode)
    securityProbe(launcher, listOf("prepare") + args, env, work, "CORPUS_PREPARED")
    securityProbe(launcher, listOf("environment") + args, env, work, "ENVIRONMENT_VERIFIED")
    val descriptor = listOf("/bin/sh", "-c", "exec 9< \"\$1\"; shift; exec \"\$@\"", "descriptor", marker.toString())
    val outputs = securityProbe(descriptor + launcher, listOf("descriptor") + args + "9", env, work, "DESCRIPTOR_VERIFIED")
    check(outputs.count { it.startsWith("CALLER_DESCRIPTOR ") } == 2) { "Missing close-on-exec control" }
    for (closeOnExec in listOf(false, true)) {
        val observed = outputs.single { it.startsWith("CALLER_DESCRIPTOR $closeOnExec ") }.substringAfterLast(' ').toInt()
        val inherit = if (closeOnExec) "close-on-exec" else "inherit"
        val native = linuxReplay(reference, work.resolve("descriptor.json"), emptyMap(), work,
            env + ("KORDA_CONTROL_DESCRIPTOR" to inherit), prefix = descriptor)
        check(native["status"] == 0 && native["exitCode"] == observed && native["timedOut"] == false && native["stderrBytes"] == 0) {
            "C and Java disagree on the $inherit descriptor disposition"
        }
    }
    securityDenial(launcher, args, env, work, reference)
    securityProbe(launcher, listOf("sentinel-control") + args, env, work, "ALLOWED_SENTINEL_VERIFIED")
    val refusal = unsupportedBackend(launcher, args, work, env, profile)
    check(fixture.sandbox.resolve("touched-by-workload").notExists()) { "Unavailable backend still ran the sentinel workload" }
    val original = linuxJson(work.resolve("allow.json").readText())
    securityUi(launcher, reference, env, work, original)
    val probe = LinuxControlFixture(launcher, reference, env, work, fixture.sandbox, fixture.workload, profile)
    return mapOf("positiveBackendAcceptance" to true, "ambientEnvironmentControlled" to true,
        "descriptorModes" to outputs.filter { it.startsWith("CALLER_DESCRIPTOR ") }, "noFallback" to refusal,
        "versionedUiControls" to 30, "ordinaryWrites" to probe.ordinaryWrites(), "siblingVisibility" to probe.siblingVisibility(),
        "missingReadonlyTarget" to probe.missingReadonlyTarget(), "publications" to probe.publicationBoundaries(publications),
        "unixEndpoint" to probe.unixEndpoint(), "network" to probe.networkPolicy())
}

/** Compare allow/deny/allow with the same direct native requests. */
@Suppress("UNCHECKED_CAST")
private fun securityDenial(
    launcher: List<String>, args: List<String>, env: Map<String, String>, work: Path, reference: Path,
) {
    val result = LinuxHost.run(launcher + listOf("policy") + args, work, env).requireSuccess("Filesystem allow/deny/allow")
    val code = result.stdout.lines().single { it.startsWith("ALLOW_DENY_ALLOW ") }.substringAfterLast(' ').toInt()
    check(code in setOf(1, 2)) { "Unexpected file denial" }
    val allow = work.resolve("allow.json")
    val deny = work.resolve("deny.json")
    val positive = linuxJson(allow.readText())
    val negative = linuxJson(deny.readText())
    val filesystem = (negative["filesystem"] as Map<String, Any?>).toMutableMap()
    check(filesystem.remove("deniedPaths") == listOf(Path.of(args[0], "marker.txt").toString()) &&
        positive == negative + ("filesystem" to filesystem)) { "Expected one changed policy field" }
    val marker = "$securityMarker\n".toByteArray()
    for ((request, expected) in listOf(allow to 0, deny to code, allow to 0)) {
        val capture = linuxReplay(reference, request, emptyMap(), work, env)
        val output = if (expected == 0) marker else byteArrayOf()
        check(capture["status"] == 0 && capture["exitCode"] == expected && capture["timedOut"] == false &&
            capture["stdoutBytes"] == output.size && capture["stdoutSha256"] == linuxSha256(output)) {
            "Filesystem disposition differs between the C ABI and SDK"
        }
    }
}

/** Observe backend refusal with a disposable restriction on the local fixture. */
private fun unsupportedBackend(
    launcher: List<String>, args: List<String>, work: Path, env: Map<String, String>, profile: String,
): String {
    val lxc = profile.startsWith("lxc-")
    val command = if (lxc) launcher else {
        val candidates = buildList {
            if (LinuxHost.executable("systemd-run", env) != null) add(listOf(
                "systemd-run", "--user", "--wait", "--pipe", "--collect", "--quiet",
                "--property=RestrictNamespaces=yes", "--setenv=XDG_CACHE_HOME=${env.getValue("XDG_CACHE_HOME")}",
                "--setenv=TMPDIR=${env.getValue("TMPDIR")}", "--",
            ))
            if (LinuxHost.executable("bwrap", env) != null) add(listOf("bwrap", "--unshare-user", "--disable-userns",
                "--assert-userns-disabled", "--ro-bind", "/", "/", "--dev", "/dev", "--proc", "/proc",
                "--bind", work.toString(), work.toString(), "--bind", args[0], args[0], "--"))
        }
        val wrapper = candidates.firstOrNull {
            val ordinary = LinuxHost.run(it + "/usr/bin/true", work, env)
            val denied = LinuxHost.run(it + listOf("/usr/bin/unshare", "--user", "--", "/usr/bin/true"), work, env + ("LC_ALL" to "C"))
            ordinary.status == 0 && denied.status != 0 && "Operation not permitted" in denied.stderr
        } ?: error("No disposable scope can run the control and deny user namespace creation")
        wrapper + launcher
    }
    val isolated = if (lxc) env + ("PATH" to work.resolve("empty-path").createDirectory().toString()) else env
    val result = LinuxHost.run(command + listOf("unavailable") + args, work, isolated).requireSuccess("Expected backend refusal")
    return result.stdout.lines().single { it.startsWith("NATIVE_BACKEND_REFUSED ") }
}

/** Preserve the stable and experimental UI dispositions across the reviewed versions. */
private fun securityUi(
    launcher: List<String>, reference: Path, env: Map<String, String>, work: Path, original: Map<String, Any?>?,
) {
    val variants = linkedMapOf<String, Map<String, Any?>?>(
        "present" to emptyMap(), "disable-true" to mapOf("disable" to true), "disable-false" to mapOf("disable" to false),
        "injection-true" to mapOf("injection" to true), "injection-false" to mapOf("injection" to false),
    )
    for (mode in listOf("none", "read", "write", "all")) variants["clipboard-$mode"] = mapOf("clipboard" to mode)
    if (original != null) variants["control"] = null
    val base = original ?: mapOf("process" to mapOf("commandLine" to "/usr/bin/true"), "containment" to "bubblewrap")
    for (version in listOf("0.9.0-alpha", "1.0.0", "1.1.0-alpha")) for ((name, settings) in variants) {
        val spec = work.resolve("$version-$name.json")
        val data = (base + ("version" to version)).toMutableMap()
        if (settings != null) data["ui"] = settings
        spec.writeText(JsonOutput.toJson(data))
        securityProbe(launcher, listOf("schema", spec.toString()), env, work, "SCHEMA_VERIFIED ${spec.name}")
        if (original != null) {
            val capture = linuxReplay(reference, spec, emptyMap(), work, env)
            check(capture["status"] == 0 && capture["exitCode"] == 0 && capture["timedOut"] == false &&
                capture["stdoutSha256"] == linuxSha256("$securityMarker\n".toByteArray())) { "C ABI UI result differs on ${spec.name}" }
        }
    }
}
