package korda

import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.Base64
import kotlin.io.path.*

/** Replay an exact SDK request and compute the bytes observed independently through the native ABI. */
internal fun linuxReplay(
    reference: Path, request: Path, row: Map<String, Any?>, work: Path, env: Map<String, String>,
    prefix: List<String> = emptyList(),
): Map<String, Any?> {
    val directory = Files.createTempDirectory(work, "replay-")
    try {
        val input = directory.resolve("stdin")
        val stdout = directory.resolve("stdout")
        val stderr = directory.resolve("stderr")
        val length = (row["inputBytes"] as? Number)?.toInt() ?: 0
        val bytes = (row["inputBase64"] as? String)?.let { Base64.getDecoder().decode(it) }
            ?: ByteArray(length) { it.toByte() }
        input.writeBytes(bytes)
        val resize = row["resize"] as? List<*> ?: listOf(0, 0)
        val kill = row["killAfterOutput"] as? Map<*, *> ?: emptyMap<String, String>()
        val result = LinuxHost.run(prefix + listOf(reference.toString(), "replay", request.toString(), row["transport"]?.toString() ?: "pipes",
            input.toString(), stdout.toString(), stderr.toString(), row["readDelayMillis"]?.toString() ?: "0",
            resize[0].toString(), resize[1].toString(), row["waitPrefix"]?.toString().orEmpty(),
            kill["stdout"]?.toString().orEmpty(), kill["stderr"]?.toString().orEmpty()), directory, env)
            .requireSuccess("C ABI replay")
        result.stdout.lineSequence().singleOrNull { it.startsWith("RUNTIME_STATUS ") }?.let {
            val fields = it.split(' ')
            return mapOf("runtimeStatus" to fields[1].toInt(), "stage" to fields[2])
        }
        val status = result.stdout.lineSequence().single { it.startsWith("NATIVE_STATUS ") }.substringAfterLast(' ').toInt()
        if (status != 0) return mapOf("status" to status, "nativeMessage" to result.stderr.trim())
        val terminal = result.stdout.lineSequence().single { it.startsWith("RESULT ") }.split(' ')
        return mapOf("status" to status, "exitCode" to terminal[1].toInt(), "timedOut" to (terminal[2] == "1"),
            "inputBytes" to terminal[3].toInt(), "stdoutBytes" to stdout.fileSize().toInt(), "stdoutSha256" to linuxSha256(stdout),
            "stderrBytes" to stderr.fileSize().toInt(), "stderrSha256" to linuxSha256(stderr), "stderr" to String(stderr.readBytes(), Charsets.UTF_8))
    } finally {
        linuxDeleteScratch(directory)
    }
}

/** Compare lifecycle refusals and successful process outputs against direct native controls. */
private fun replayCorpus(
    reference: Path, output: Path, report: Map<String, Any?>, env: Map<String, String>, lifecycleOnly: Boolean,
): List<Map<String, Any?>> {
    val refusals = report.linuxObjects("lifecycleRefusals")
    check(refusals.size == 18) { "Expected 18 lifecycle refusal controls" }
    val request = output.resolve("lifecycle.json")
    for (row in refusals) {
        request.writeText(row.getValue("request") as String)
        val observed = LinuxHost.run(listOf(reference.toString(), "lifecycle", request.toString(),
            if (row["dryRun"] == true) "1" else "0"), output, env).requireSuccess("Native lifecycle")
        check("LIFECYCLE ${row.linuxInt("status")}" in observed.stdout.lines()) { "Native and SDK lifecycle refusals differ" }
    }
    if (lifecycleOnly) {
        check(report["status"] == "lifecycle-only" && report.linuxObjects("cases").isEmpty())
        return emptyList()
    }
    val cases = report.linuxObjects("cases").ifEmpty { listOf(mapOf("id" to "baseline", "inputBytes" to 0)) }
    return cases.map { row ->
        val id = row.getValue("id")
        val body = output.resolve("requests/$id.json")
        if (id in setOf("forced-termination", "container-stop")) {
            val reason = if (id == "forced-termination") "TERMINATED" else "CLIENT_CLOSED"
            check(row["killAfterOutput"] == mapOf("stdout" to "termination stdout ready\n", "stderr" to "termination stderr ready\n") &&
                row["reason"] == reason && row["timedOut"] == false && row.linuxInt("exitCode") != 0) {
                "$id must interrupt a real child after both output markers"
            }
        }
        val native = linuxReplay(reference, body, row, output, env)
        if ("exitCode" in row) {
            check(native["status"] == 0) { "Native spawn failed on successful SDK case $id" }
            for (field in listOf("exitCode", "timedOut", "inputBytes", "stdoutBytes", "stdoutSha256", "stderrBytes", "stderrSha256")) {
                check(row[field] == native[field]) { "Same-request parity differs on $id/$field: ${row[field]} vs ${native[field]}" }
            }
        } else if (report["nativeStatus"] != null) {
            check(native["status"] == report["nativeStatus"]) { "SDK and native spawn statuses differ" }
        }
        native + mapOf("id" to id, "requestSha256" to linuxSha256(body))
    }
}

/** Preserve the original JVM and image corpus on each selected backend, plus lifecycle-only controls. */
internal fun linuxParity(
    inputs: LinuxTestInputs, testCompile: List<Path>, testRuntime: List<Path>, header: Path, work: Path,
    backends: LinuxBackends, receipt: Path,
) {
    val original = linuxSha256(inputs.jar)
    val shared = inputs.module.resolve("src/nativeTest")
    val classes = work.resolve("classes")
    val env = backends.env
    val sources = listOf("Observations.java", "PolicyCorpus.java", "ParityMain.java").map { shared.resolve("java/$it") }
    inputs.compile(sources, emptyList(), classes, env)
    val junit = work.resolve("junit")
    inputs.compile(listOf("ParityTest.java", "ParityLauncher.java").map { inputs.module.resolve("src/integrationTest/java/$it") },
        testCompile + listOf(classes), junit, env)
    val aot = inputs.image("acceptance.parity.ParityMain", classes, work.resolve("image"), env)
    val workload = work.resolve("workload")
    LinuxHost.run(listOf(env["CC"] ?: "cc", "-std=c11", "-O2", "-Wall", "-Wextra", "-Werror", "-pthread",
        shared.resolve("c/parity-workload.c").toString(), "-o", workload.toString()), work, env)
        .requireSuccess("Linux workload compilation")
    val reference = inputs.reference(header, work, env)
    val capacity = LinuxHost.run(listOf(reference.toString(), "pipe-capacity"), work, env)
        .requireSuccess("Linux pipe capacity").stdout.trim()
    val netlinkDenied = LinuxHost.run(listOf(reference.toString(), "netlink"), work, env)
        .requireSuccess("Linux route socket probe").stdout.trim() == "NETLINK_ERRNO 1"
    val modes = listOf("jvm", "native-image")
    val lanes = linkedMapOf<String, Map<String, Any?>>()
    for ((profile, reason) in backends.deferred) for (mode in modes) {
        lanes["$profile/$mode"] = mapOf("status" to "deferred", "reason" to reason, "positiveBackendAcceptance" to false)
    }
    for (profile in backends.profiles.ifEmpty { listOf("lifecycle") }) for (mode in modes) {
        val name = "$profile/$mode"
        val output = work.resolve(name).createDirectories()
        try {
            LinuxHost.withFixture(profile, workload, env) { fixture ->
                val java = listOf(inputs.java.toString(), "--enable-native-access=ALL-UNNAMED", "-ea",
                    "-Dmxc.parity.output=$output", "-Dmxc.parity.workload=${fixture.workload}", "-Dmxc.parity.backend=$profile",
                    "-Dmxc.parity.runtime=linux-x86_64", "-cp", inputs.classpath(classes, extra = testRuntime + listOf(junit)),
                    "acceptance.linux.ParityLauncher")
                val command = if (mode == "jvm") java else listOf(aot.toString(), output.toString(), fixture.workload.toString(),
                    profile, "linux-x86_64")
                lanes[name] = parityLane(reference, command, fixture, output, env + ("MXC_TEST_PIPE_CAPACITY" to capacity),
                    profile, mode, netlinkDenied)
            }
        } catch (failure: Exception) {
            lanes[name] = mapOf("status" to "failed", "reason" to failure.toString(), "positiveBackendAcceptance" to false)
            System.err.println("$name: $failure")
        }
    }
    val expected = linuxProfiles.flatMap { profile -> modes.map { mode -> "$profile/$mode" } }.toSet()
    val complete = lanes.keys == expected && lanes.values.all { it["status"] == "passed" && it["positiveBackendAcceptance"] == true }
    check(linuxSha256(inputs.jar) == original) { "Frozen Linux test candidate changed" }
    linuxReceipt(receipt, mapOf("jarSha256" to original, "lanes" to lanes, "completeHostLane" to complete,
        "host" to "linux-x86_64", "selectedBackends" to backends.profiles, "deferredBackends" to backends.deferred,
        "validationProfile" to if (backends.hosted) "hosted-linux-integration" else "local-linux-integration"))
    check(lanes.values.none { it["status"] in setOf("blocked", "failed") }) { "Linux parity did not satisfy all selected checks; see $receipt" }
}

/** Record complete results and independently confirm a known host permission denial. */
private fun parityLane(
    reference: Path, command: List<String>, fixture: LinuxFixture, output: Path, inherited: Map<String, String>,
    profile: String, mode: String, netlinkDenied: Boolean,
): Map<String, Any?> {
    val cacheRoot = Files.createTempDirectory(Path.of(System.getProperty("user.home")), ".korda-parity-")
    try {
        val lifecycleOnly = profile == "lifecycle"
        val env = LinuxHost.isolated(cacheRoot, profile, inherited) + mapOf(
            "MXC_PARITY_SANDBOX" to fixture.sandbox.toString(),
            "MXC_PARITY_LIFECYCLE_ONLY" to if (lifecycleOnly) "1" else "0",
        )
        val result = LinuxHost.run(command, output, env, Duration.ofMinutes(15), log = true)
        val observed = linuxJson(output.resolve("java-observations.json").readText())
        val native = replayCorpus(reference, output, observed, env, lifecycleOnly)
        val cache = Path.of(env.getValue("XDG_CACHE_HOME")).toRealPath()
        val library = Path.of(observed.getValue("libraryPath") as String).toRealPath()
        val families = cache.resolve("izuloom/korda-mxc/v1").listDirectoryEntries()
            .filter { it.isDirectory() }.flatMap { version -> version.listDirectoryEntries().filter { it.isDirectory() } }
            .map { it.fileName.toString() }.toSet()
        check(families == setOf("linux-x86_64") && library.startsWith(cache) &&
            linuxSha256(library) == linuxSha256(reference.resolveSibling("libmxc_ffi.so"))) {
            "SDK extracted unexpected runtime families or loaded a library outside its matching cache cohort"
        }
        check(observed["nativeImage"] == (mode == "native-image")) { "Observed execution mode is incorrect" }
        linuxReceipt(output.resolve("native-observations.json"), mapOf("cases" to native.map { it - "stderr" }))
        if (observed["status"] == "baseline-unavailable" && netlinkDenied &&
            (observed["baselineStderr"] as? String)?.contains("NETLINK_ROUTE socket: Operation not permitted") == true &&
            native.firstOrNull()?.let { it["status"] == 0 && it["exitCode"] != 0 } == true) {
            return mapOf("status" to "blocked", "reason" to "NETLINK_ROUTE refused by the host and both runtimes",
                "samePolicyFailureParity" to true, "positiveBackendAcceptance" to false)
        }
        check(result.status == 0 && observed["status"] == if (lifecycleOnly) "lifecycle-only" else "passed")
        check(lifecycleOnly || native.size == if (profile == "bubblewrap") 20 else 19) {
            "Required Linux parity corpus did not fully execute"
        }
        return mapOf("status" to "passed", "nativeCases" to native.size, "lifecycleRefusalPairs" to 18,
            "positiveBackendAcceptance" to !lifecycleOnly, "selectedRuntime" to "linux-x86_64")
    } finally {
        linuxDeleteScratch(cacheRoot)
    }
}
