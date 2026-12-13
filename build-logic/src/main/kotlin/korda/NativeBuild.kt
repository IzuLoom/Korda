package korda

import org.gradle.api.Project
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import kotlin.io.path.*

/** Associates the compiled library with its production dependency graph and build evidence. */
private data class NativeBuildResult(val library: Path, val graph: NativeJson, val evidence: NativeJson)

private val nativeCompilerOverrides = setOf(
    "RUSTC", "RUSTC_WRAPPER", "RUSTC_WORKSPACE_WRAPPER", "CARGO_BUILD_RUSTC", "CARGO_BUILD_RUSTC_WRAPPER",
    "CARGO_BUILD_RUSTC_WORKSPACE_WRAPPER", "RUSTC_BOOTSTRAP", "RUSTFLAGS", "CARGO_ENCODED_RUSTFLAGS",
    "CARGO_BUILD_RUSTFLAGS", "HOST_CFLAGS", "TARGET_CFLAGS", "HOST_CXXFLAGS", "TARGET_CXXFLAGS",
    "HOST_CC", "TARGET_CC", "HOST_CXX", "TARGET_CXX", "CFLAGS", "CXXFLAGS",
)

/** Quotes a compiler flag for the shell-aware argument parser used by Cargo's C build. */
private fun escapedFlag(value: String): String = "'" + value.replace("'", "'\"'\"'") + "'"

/** Contains the compiler environment and physical paths to remap for reproducible builds. */
private data class NativeCompilerEnvironment(
    val env: Map<String, String>,
    val remap: List<Pair<Path, String>>,
)

/** Rejects ambient compiler overrides and derives reproducible flags and path mappings for Rust and C. */
private fun NativeSettings.nativeCompilerEnvironment(toolchain: NativeToolchain, epoch: Long): NativeCompilerEnvironment {
    for ((name, value) in toolchain.env) {
        require(value.isEmpty() || (name !in nativeCompilerOverrides && !name.startsWith("CARGO_PROFILE_RELEASE_") &&
            !name.startsWith("CFLAGS_") && !name.startsWith("CXXFLAGS_") &&
            !(name.startsWith("CARGO_TARGET_") && name.endsWith("_RUSTFLAGS")) &&
            !((name.startsWith("CC_") || name.startsWith("CXX_")) && '-' in name))) {
            "Unexpected native compiler or release-profile override: $name"
        }
    }
    val locations = listOf(source.toRealPath() to "/mxc/source", cargoHome.toAbsolutePath().normalize() to "/mxc/cargo",
        targetDir.toAbsolutePath().normalize() to "/mxc/target")
    val mappings = locations.flatMap { (physical, logical) ->
        if (runtime == NativeRuntime.WINDOWS) listOf(physical.toString() to logical, physical.nativeSlashes() to logical)
        else listOf(physical.toString() to logical)
    }.distinct()
    val rustFlags = mappings.map { (actual, stable) -> "--remap-path-prefix=$actual=$stable" }.toMutableList()
    val cFlags = if (runtime == NativeRuntime.WINDOWS) {
        rustFlags.add("-Ctarget-feature=+crt-static")
        listOf("/experimental:deterministic") + mappings.map { (actual, stable) -> "/pathmap:$actual=$stable" }
    } else mappings.flatMap { (actual, stable) -> listOf("-ffile-prefix-map=$actual=$stable", "-fdebug-prefix-map=$actual=$stable") }
    val environment = toolchain.env.toMutableMap().apply {
        putNativeEnv("RUSTC", toolchain.rustc.toString())
        for (name in listOf("RUSTC_WRAPPER", "RUSTC_WORKSPACE_WRAPPER", "CARGO_BUILD_RUSTC_WRAPPER",
            "CARGO_BUILD_RUSTC_WORKSPACE_WRAPPER")) putNativeEnv(name, "")
        putNativeEnv("CARGO_HOME", cargoHome.toString())
        putNativeEnv("CARGO_TARGET_DIR", targetDir.toString())
        putNativeEnv("CARGO_INCREMENTAL", "0")
        putNativeEnv("SOURCE_DATE_EPOCH", epoch.toString())
        putNativeEnv("CARGO_ENCODED_RUSTFLAGS", rustFlags.joinToString("\u001f"))
        putNativeEnv("CC_SHELL_ESCAPED_FLAGS", "1")
        putNativeEnv("CFLAGS", cFlags.joinToString(" ", transform = ::escapedFlag))
        putNativeEnv("CXXFLAGS", cFlags.joinToString(" ", transform = ::escapedFlag))
    }
    return NativeCompilerEnvironment(environment, locations)
}

/** Prefetches the locked Cargo dependencies while checking that upstream source remains unchanged. */
private fun NativeSettings.fetchCargo(toolchain: NativeToolchain) {
    if (offline) return
    val before = checkSource()
    cargoHome.createDirectories()
    val command = listOf(toolchain.cargo.toString(), "fetch", "--locked", "--manifest-path",
        source.resolve("src/Cargo.toml").toString()) + if (runtime == NativeRuntime.MACOS) emptyList()
        else listOf("--target", runtime.triple)
    var failure: IllegalStateException? = null
    repeat(3) { index ->
        try {
            nativeRun(command, source, toolchain.env, streamErrors = true)
            check(checkSource() == before) { "Cargo fetch mutated the pinned source" }
            return
        } catch (error: IllegalStateException) {
            failure = error
            if (index < 2) Thread.sleep((index + 1) * 1000L)
        }
    }
    throw IllegalStateException("Could not prefetch the pinned Cargo dependencies", failure)
}

/** Extracts target OpenSSL build evidence from Cargo's build script results. */
private fun NativeSettings.opensslBuild(messages: List<NativeJson>): NativeJson {
    val buildTree = targetDir.resolve("${runtime.triple}/release/build").normalize()
    val result = messages.singleOrNull {
        it["reason"] == "build-script-executed" &&
            nativeText(it["package_id"]).substringAfterLast('#').substringBefore('@') == "openssl-sys" &&
            Path.of(nativeText(it["out_dir"])).normalize().startsWith(buildTree)
    } ?: error("Cargo did not identify a unique target OpenSSL build script")
    val output = Path.of(nativeText(result["out_dir"])).parent.resolve("output")
    val expression = Regex("""cargo:{1,2}(version_number|include)=(.*)""")
    val rows = output.readLines().mapNotNull { expression.matchEntire(it)?.groupValues?.drop(1) }
    val fields = rows.associate { it[0] to it[1] }
    require(rows.size == 2 && fields.keys == setOf("version_number", "include") &&
        fields.getValue("version_number").matches(Regex("[a-fA-F0-9]+")))
    val header = Path.of(fields.getValue("include")).resolve("openssl/opensslv.h")
    val (text) = Regex("""(?m)^\s*#\s*define\s+OPENSSL_VERSION_TEXT\s+"([^"]+)"""")
        .findAll(header.readText()).single().destructured
    return mapOf("packageId" to result["package_id"], "versionNumber" to fields["version_number"],
        "versionText" to text, "includeDirectory" to fields["include"], "headerSha256" to nativeDigest(header),
        "buildOutputSha256" to nativeDigest(output), "linkedLibraries" to result["linked_libs"], "linkedPaths" to result["linked_paths"])
}

/** Compiles and runs the matching-host C probe against the staged library and expected ABI symbols. */
private fun NativeSettings.nativeSmoke(library: Path, toolchain: NativeToolchain, directory: Path): NativeJson {
    directory.createDirectories()
    val probeSource = nativeInputs.resolve("smoke.c")
    val probe = directory.resolve("smoke" + runtime.executableSuffix)
    val arguments = when (runtime) {
        NativeRuntime.WINDOWS -> listOf("/nologo", "/W4", "/wd4191", "/D_CRT_SECURE_NO_WARNINGS", probeSource.toString(),
            "/Fo" + directory.resolve("smoke.obj"), "/Fe" + probe)
        NativeRuntime.LINUX -> listOf("-std=c11", "-Wall", "-Wextra", "-Werror", probeSource.toString(), "-o", probe.toString(), "-ldl")
        NativeRuntime.MACOS -> listOf("-std=c11", "-Wall", "-Wextra", "-Werror", probeSource.toString(), "-o", probe.toString())
    }
    nativeRun(listOf(toolchain.cc.toString()) + arguments, directory, toolchain.env)
    val abi = abiLock().first
    val published = expectedNativeExports(abi, runtime).toSet()
    val symbols = directory.resolve("symbols.txt")
    symbols.writeText(nativeArray(abi["entries"]).map(::nativeObject).filter { it["kind"] == "function" }.joinToString("\n") {
        val name = nativeText(it["id"])
        "${if (name in published) 1 else 0} $name"
    } + "\n")
    val text = nativeRun(listOf(probe.toString(), library.toString(), pins.nativeVersion, symbols.toString()),
        directory, toolchain.env).stdout
    return nativeObject(JsonSlurperSupport.parse(text))
}

/**
 * Builds the pinned runtime with Cargo offline and stages its library with provenance and smoke output.
 */
private fun NativeSettings.buildHostedRuntime(
    toolchain: NativeToolchain, outputRoot: Path, epoch: Long
): NativeBuildResult {
    val host = runtime
    val before = checkSource()
    val compiler = nativeCompilerEnvironment(toolchain, epoch)
    val targetEnv = compiler.env
    val manifest = source.resolve("src/ffi/mxc_ffi/Cargo.toml")
    val args = mutableListOf(toolchain.cargo.toString(), if (host == NativeRuntime.LINUX) "build" else "rustc",
        "--manifest-path", manifest.toString(), "--locked", "--offline", "-p", "mxc_ffi", "--lib", "--release",
        "--target", host.triple, "--message-format=json-render-diagnostics")
    when (host) {
        NativeRuntime.MACOS -> args.addAll(listOf("--", "-Clink-arg=-Wl,-install_name,@rpath/libmxc_ffi.dylib,-S,-reproducible"))
        NativeRuntime.WINDOWS -> args.addAll(listOf("--", "-Clink-arg=/Brepro", "-Clink-arg=/DEBUG:NONE",
            "-Clink-arg=/SUBSYSTEM:WINDOWS,10.00"))
        NativeRuntime.LINUX -> Unit
    }
    val cargo = nativeRun(args, source, targetEnv, check = false, streamErrors = true)
    val rows = cargo.stdout.lineSequence().filter(String::isNotBlank).map {
        nativeObject(JsonSlurperSupport.parse(it))
    }.toList()
    for (row in rows.filter { it["reason"] == "compiler-message" }) {
        (nativeObject(row["message"])["rendered"] as? String)?.let(System.err::print)
    }
    check(cargo.code == 0) { "Pinned Cargo native build failed with exit ${cargo.code}" }
    val graph = productionGraph(host, toolchain, targetEnv)
    check(checkSource() == before) { "Native build mutated upstream source or Cargo.lock" }
    val library = targetDir.resolve("${host.triple}/release/${host.library}")
    val (_, binary) = stageRuntime(library, host, graph, outputRoot)
    val staged = outputRoot.resolve("${host.id}/native/${host.library}")
    val evidence = before + toolchain.linkedTools + mapOf("runtimeId" to host.id, "targetTriple" to host.triple,
        "sourceDateEpoch" to epoch, "productCommit" to nativeGit(root, "rev-parse", "HEAD").trim(),
        "sdkVersion" to version, "nativeFeatures" to pins.features,
        "manifestSha256" to nativeDigest(outputRoot.resolve("${host.id}/runtime.json")),
        "buildCommand" to args, "rustc" to toolchain.rustVersion, "rustcExecutable" to toolchain.rustc.toString(),
        "rustcSha256" to nativeDigest(toolchain.rustc), "cc" to toolchain.cVersion,
        "ccExecutable" to toolchain.cc.toString(), "ccExecutableSha256" to nativeDigest(toolchain.cc),
        "cargo" to nativeRun(listOf(toolchain.cargo.toString(), "--version"), root, toolchain.env).stdout.trim(),
        "matchingCpuExecution" to true, "productionPackages" to nativeArray(graph["packages"]).size,
        "host" to mapOf("system" to when (host) {
            NativeRuntime.LINUX -> "Linux"
            NativeRuntime.MACOS -> "Darwin"
            NativeRuntime.WINDOWS -> "Windows"
        }, "machine" to System.getProperty("os.arch").lowercase(Locale.ROOT), "kernel" to System.getProperty("os.version")),
        nativeEvidenceKey(host) to binary.details,
        "nativeSmoke" to nativeSmoke(staged, toolchain, outputRoot.resolve("probe")),
        "pathRemapping" to compiler.remap.map { (physical, logical) -> mapOf("physical" to physical.toString(), "logical" to logical) })
    val openssl = if (host == NativeRuntime.LINUX) mapOf("opensslBuild" to opensslBuild(rows)) else emptyMap()
    return NativeBuildResult(library, graph, evidence + openssl)
}

private val rustIdentifier = Regex("[A-Za-z_][A-Za-z0-9_]*")

/**
 * Compiles the Rust layout probe and compares sizes, alignment and field offsets with the reviewed ABI.
 */
private fun NativeSettings.layoutProbe(
    library: Path, toolchain: NativeToolchain, destination: Path, abi: NativeJson = abiLock().first,
): NativeJson {
    val structures = nativeArray(abi["entries"]).map(::nativeObject).filter { it["kind"] == "repr_c_struct" }
    val expected = mutableListOf<String>()
    val probe = buildString {
        appendLine("use std::mem::{size_of, align_of, offset_of};")
        appendLine("use mxc_ffi::*;")
        appendLine("fn main() {")
        for (structure in structures) {
            val name = nativeText(structure["id"])
            val layout = nativeObject(structure["lp64_layout"])
            val fields = nativeArray(layout["fields"]).map(::nativeObject)
            val names = fields.map { nativeText(it["name"]) }
            require((names + name).all { it.matches(rustIdentifier) })
            val values = listOf(layout["size"], layout["alignment"]) + fields.map { it["offset"] }
            expected.add(name + " " + values.joinToString(" "))
            val expressions = listOf("size_of::<$name>()", "align_of::<$name>()") + names.map { "offset_of!($name, $it)" }
            appendLine("    println!(\"$name ${values.joinToString(" ") { "{}" }}\", ${expressions.joinToString(", ")});")
        }
        appendLine("}")
    }
    val offsets = expected.sumOf { it.count { c -> c == ' ' } - 2 }
    require(structures.size == 5 && offsets == 20)
    val dependencies = library.parent.resolve("deps")
    val archive = dependencies.resolve("libmxc_ffi.rlib")
    val hostDependencies = targetDir.resolve("release/deps")
    require(archive.isRegularFile() && hostDependencies.isDirectory())
    destination.createDirectories()
    val sourcePath = destination.resolve("native-layout.rs")
    sourcePath.writeText(probe)
    val executable = destination.resolve("native-layout" + runtime.executableSuffix)
    val arguments = mutableListOf(toolchain.rustc.toString(), "--edition=2021", sourcePath.toString(),
        "--extern", "mxc_ffi=$archive", "-L", "dependency=$dependencies", "-L", "dependency=$hostDependencies",
        "-o", executable.toString())
    if (runtime == NativeRuntime.WINDOWS) {
        arguments.add("-Ctarget-feature=+crt-static")
        val prefix = "cargo:rustc-link-search=native="
        val searches = library.parent.resolve("build").listDirectoryEntries("windows_x86_64_msvc-*").map { it.resolve("output") }
            .filter { it.isRegularFile() }.flatMap { it.readLines() }.filter { it.startsWith(prefix) }
            .map { Path.of(it.removePrefix(prefix)) }.distinct().sorted()
        require(searches.isNotEmpty() && searches.all { it.isAbsolute && it.isDirectory() }) {
            "Windows layout probe requires the reviewed Cargo import-library paths"
        }
        for (search in searches) arguments.addAll(listOf("-L", "native=$search"))
    }
    nativeRun(arguments, destination, toolchain.env)
    val actual = nativeRun(listOf(executable.toString()), destination, toolchain.env).stdout.trim().lines()
    check(actual == expected) { "Rust ABI structure layout differs from the reviewed contract" }
    return mapOf("structures" to structures.size, "offsets" to offsets, "observed" to actual,
        "nativeLibrarySha256" to nativeDigest(library), "nativeRlibSha256" to nativeDigest(archive),
        "sourceSha256" to nativeDigest(sourcePath), "probeSha256" to nativeDigest(executable))
}

/** Searches the binary for a nonempty byte sequence. */
private fun ByteArray.containsBytes(needle: ByteArray): Boolean =
    (0..size - needle.size).any { from -> this[from] == needle[0] && needle.indices.all { i -> this[from + i] == needle[i] } }

/** Rebuilds in independent scratch trees and compares their runtime bytes with the staged candidate. */
private fun NativeSettings.reproduceRuntime(toolchain: NativeToolchain, epoch: Long): NativeJson {
    val reference = nativeRoot.resolve(runtime.id)
    verifyRuntime(reference, runtime.id)
    val expected = nativeInventory(reference)
    val scratch = Files.createTempDirectory(nativeRoot, "r-")
    val rounds = mutableListOf<NativeJson>()
    try {
        for (n in 1..2) {
            val fresh = scratch.resolve(n.toString()).createDirectory()
            val snapshot = fresh.resolve("src")
            snapshotSource(snapshot)
            val cache = fresh.resolve("cargo").createDirectory()
            for (name in listOf("registry", "git", "config", "config.toml")) {
                val original = cargoHome.resolve(name)
                if (original.isDirectory()) nativeCopyTree(original, cache.resolve(name))
                else if (original.isRegularFile()) Files.copy(original, cache.resolve(name))
            }
            val settings = copy(source = snapshot, cargoHome = cache, targetDir = fresh.resolve("target"), offline = true)
            val output = fresh.resolve("out")
            val result = settings.buildHostedRuntime(toolchain, output, epoch)
            val observed = nativeInventory(output.resolve(runtime.id))
            check(observed == expected) {
                "Native reproduction changed bytes: ${(observed.keys + expected.keys).filter { observed[it] != expected[it] }}"
            }
            val image = result.library.readBytes()
            for (row in nativeArray(result.evidence["pathRemapping"]).map(::nativeObject)) {
                val actual = Path.of(nativeText(row["physical"]))
                for (spelling in setOf(actual.toString(), actual.nativeSlashes())) {
                    check(!image.containsBytes(spelling.toByteArray(Charsets.UTF_8)) &&
                        !image.containsBytes(spelling.toByteArray(Charsets.UTF_16LE))) {
                        "Native image contains a physical producer path"
                    }
                }
            }
            rounds.add(mapOf("inventory" to observed, "physicalPathsAbsent" to true))
        }
    } finally {
        nativeDeleteTree(scratch)
    }
    return mapOf("status" to "passed", "runtimeId" to runtime.id, "upstreamCommit" to pins.upstreamCommit,
        "sourceDateEpoch" to epoch, "comparedFiles" to expected.size, "referenceInventory" to expected, "rounds" to rounds)
}

/**
 * Produces the host runtime, its CycloneDX SBOM and provenance after provisioning the pinned toolchain.
 */
private fun NativeSettings.buildNative() {
    val toolchain = toolsForHost()
    fetchCargo(toolchain)
    val epoch = sourceEpoch()
    val result = buildHostedRuntime(toolchain, nativeRoot, epoch)
    val evidence = nativeRoot.resolve("evidence/${runtime.id}")
    val bom = nativeBom(result.graph, runtime, epoch)
    validateCycloneDx(bom)
    val bomFile = evidence.resolve("native-${runtime.id}.cdx.json")
    writeNativeJson(bomFile, bom)
    writeNativeJson(evidence.resolve("production-metadata.json"), result.graph)
    writeNativeJson(evidence.resolve("provenance.json"), result.evidence + ("sbomSha256" to nativeDigest(bomFile)))
    println("Built native runtime ${runtime.id}: ${result.evidence["manifestSha256"]}")
}

/** Verifies staged runtime evidence, ABI layouts, byte reproducibility and rejection of invalid inputs. */
private fun NativeSettings.checkNative() {
    val toolchain = toolsForHost()
    val epoch = sourceEpoch()
    val runtimeDir = nativeRoot.resolve(runtime.id)
    val evidence = nativeRoot.resolve("evidence/${runtime.id}")
    val library = targetDir.resolve("${runtime.triple}/release/${runtime.library}")
    val provenance = evidence.resolve("provenance.json")
    val layout = layoutProbe(library, toolchain, nativeRoot.resolve("layout"))
    val negatives = checkNativeRejections(runtimeDir, evidence, toolchain, library)
    val reproduction = reproduceRuntime(toolchain, epoch)
    writeNativeJson(provenance, nativeObject(provenance) + ("nativeLayout" to layout) +
        ("reproducibility" to reproduction) + ("negativeChecks" to negatives))
    val commit = nativeGit(root, "rev-parse", "HEAD").trim()
    verifyEvidence(runtimeDir, evidence, runtime.id, commit)
    println("Native ABI, repeat-build bytes and CycloneDX evidence passed on ${runtime.id}")
}

/** Exercises verification with corrupted binaries and invalid runtime evidence in a temporary tree. */
private fun NativeSettings.checkNativeRejections(
    runtimeDirectory: Path, evidenceDirectory: Path, toolchain: NativeToolchain, library: Path
): List<String> {
    val work = Files.createTempDirectory(nativeRoot, "n-")
    val passed = mutableListOf<String>()
    /** Records a negative case only when a verifier explicitly rejects its input. */
    fun rejected(name: String, run: () -> Unit) {
        val failure = runCatching(run).exceptionOrNull()
        check(failure is IllegalArgumentException || failure is IllegalStateException || failure is IndexOutOfBoundsException) {
            "Native verifier accepted or could not exercise: $name ($failure)"
        }
        passed.add(name)
    }
    try {
        val abi = abiLock().first
        val reference = inspectNativeBinary(library, runtime, abi)
        val bytes = library.readBytes()
        val invalid = work.resolve(runtime.library)
        /**
         * Applies a mutation to a private copy of the library and requires binary validation to reject it.
         */
        fun corruptBinary(name: String, mutation: (ByteArray) -> ByteArray) {
            invalid.writeBytes(mutation(bytes.copyOf()))
            rejected(name) { inspectNativeBinary(invalid, runtime, abi) }
        }
        corruptBinary("truncated header") { it.copyOf(28) }
        corruptBinary("wrong CPU") {
            val offset = when (runtime) {
                NativeRuntime.LINUX -> 18
                NativeRuntime.MACOS -> 4
                NativeRuntime.WINDOWS -> java.nio.ByteBuffer.wrap(it).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt(60) + 4
            }
            it[offset] = 0
            it
        }
        /**
         * Replaces a known value in the binary without changing its length and requires a matching input.
         */
        fun replace(input: ByteArray, target: String, replacement: String): ByteArray {
            val before = target.toByteArray()
            val after = replacement.toByteArray()
            require(before.size == after.size)
            var changed = 0
            for (index in 0..input.size - before.size) {
                if (input[index] == before[0] && before.indices.all { input[index + it] == before[it] }) {
                    after.copyInto(input, index)
                    changed++
                }
            }
            check(changed > 0) { "Unable to locate reviewed binary probe $target" }
            return input
        }
        corruptBinary("missing export") { replace(it, "mxc_version\u0000", "bad_version\u0000") }
        val dependency = nativeArray(reference.details["needed"]).map(::nativeText).first()
        corruptBinary("unexpected dependency") {
            val changed = dependency.dropLast(1) + if (dependency.last() == 'q') 'p' else 'q'
            replace(it, dependency + '\u0000', changed + '\u0000')
        }
        when (runtime) {
            NativeRuntime.MACOS -> {
                corruptBinary("unexpected install name") { replace(it, "@rpath/libmxc_ffi.dylib", "/build/libmxc_ffi.dylib") }
                val listing = nativeRun(listOf("xcrun", "dyld_info", "-exports", library.toString()), work, toolchain.env).stdout
                val observed = Regex("""(?m)^\s*0x[0-9A-Fa-f]+\s+_(\S+)""").findAll(listing)
                    .map { it.groupValues[1] }.sorted().toList()
                check(observed == reference.details["exports"]) { "dyld export trie differs from the reviewed symbol table" }
            }
            NativeRuntime.WINDOWS -> {
                val dumpbin = nativeWhich("dumpbin.exe", toolchain.env) ?: error("MSVC dumpbin is missing")
                val exports = nativeRun(listOf(dumpbin.toString(), "/exports", library.toString()), work, toolchain.env).stdout
                val observed = Regex("""(?m)^\s*\d+\s+[0-9A-F]+\s+[0-9A-F]{8}\s+(\S+)\s*$""")
                    .findAll(exports).map { it.groupValues[1] }.toList()
                check(observed == reference.details["exports"]) { "MSVC exports differ from the reviewed ABI" }
                val listing = nativeRun(listOf(dumpbin.toString(), "/dependents", library.toString()), work, toolchain.env).stdout
                val imports = Regex("""(?m)^\s*([\w-]+\.dll)\s*$""")
                    .findAll(listing.lowercase(Locale.ROOT)).map { it.groupValues[1] }.distinct().sorted().toList()
                check(imports == reference.details["needed"]) { "MSVC imports differ from the reviewed dependencies" }
            }
            NativeRuntime.LINUX -> {
                val probe = work.resolve("rpath.c")
                probe.writeText("#include <stdio.h>\nvoid fixture(void) { puts(\"fixture\"); }\n" +
                    expectedNativeExports(abi, runtime).joinToString("\n") { "void $it(void) {}" })
                nativeRun(listOf(toolchain.cc.toString(), "-shared", "-fPIC", "-Wl,-rpath,/unreviewed-native-path",
                    probe.toString(), "-o", invalid.toString()), work, toolchain.env)
                rejected("unexpected ELF RPATH") { inspectNativeBinary(invalid, runtime, abi) }
            }
        }
        val runtimeCopy = work.resolve("runtime")
        nativeCopyTree(runtimeDirectory, runtimeCopy)
        val manifest = nativeObject(runtimeCopy.resolve("runtime.json"))
        val runtimeDetails = nativeObject(manifest["libc"])
        writeNativeJson(runtimeCopy.resolve("runtime.json"), manifest + ("libc" to (runtimeDetails + ("minimumVersion" to "0.1"))))
        rejected("false runtime floor") { verifyRuntime(runtimeCopy, runtime.id) }
        writeNativeJson(runtimeCopy.resolve("runtime.json"), manifest + ("systemDependencies" to
            nativeArray(manifest["systemDependencies"]).dropLast(1)))
        rejected("missing dependency requirement") { verifyRuntime(runtimeCopy, runtime.id) }
        val entries = nativeArray(abi["entries"]).map(::nativeObject)
        val firstStruct = entries.indexOfFirst { it["kind"] == "repr_c_struct" }
        val falseAbi = abi + ("entries" to entries.mapIndexed { index, entry ->
            if (index != firstStruct) entry else {
                val layout = nativeObject(entry["lp64_layout"])
                entry + ("lp64_layout" to (layout + ("size" to ((layout["size"] as Number).toInt() + 8))))
            }
        })
        rejected("false Rust ABI size") { layoutProbe(library, toolchain, work.resolve("layout"), falseAbi) }
        val sourceCopy = work.resolve("source")
        snapshotSource(sourceCopy)
        sourceCopy.resolve("src/Cargo.toml").appendText("\n# Deliberate hidden mutation\n")
        nativeGit(sourceCopy, "update-index", "--assume-unchanged", "src/Cargo.toml")
        rejected("source mutation hidden from git status") { checkSource(sourceCopy) }
        for (setting in nativeCompilerOverrides + setOf("CARGO_PROFILE_RELEASE_LTO", "CARGO_TARGET_X86_64_UNKNOWN_LINUX_GNU_RUSTFLAGS")) {
            rejected("unexpected $setting") {
                nativeCompilerEnvironment(toolchain.copy(env = toolchain.env + (setting to "unreviewed")), 1)
            }
        }
        val bom = nativeObject(evidenceDirectory.resolve("native-${runtime.id}.cdx.json"))
        val metadata = nativeObject(evidenceDirectory.resolve("production-metadata.json"))
        val expected = nativeBom(metadata, runtime, sourceEpoch())
        check(expected == bom)
        val missingComponent = bom + ("components" to nativeArray(bom["components"]).dropLast(1))
        val dependencies = nativeArray(bom["dependencies"]).map(::nativeObject)
        val nonEmpty = dependencies.indexOfFirst { nativeArray(it["dependsOn"]).isNotEmpty() }
        check(nonEmpty >= 0)
        val lostEdge = bom + ("dependencies" to dependencies.mapIndexed { index, value ->
            if (index != nonEmpty) value else value + ("dependsOn" to nativeArray(value["dependsOn"]).dropLast(1))
        })
        rejected("missing BOM component") { require(missingComponent == expected) }
        rejected("missing BOM dependency edge") { require(lostEdge == expected) }
    } finally {
        nativeDeleteTree(work)
    }
    return passed
}

/** Register the source, producer and extended native checks for the SDK module. */
fun Project.configureNative() {
    val nativeModule = this
    val source = tasks.register("prepareMxcSource") {
        group = "build setup"
        description = "Fetch and verify the locked upstream MXC source"
        notCompatibleWithConfigurationCache("Verifies the materialized native checkout at execution time")
        doLast { nativeModule.nativeSettings().prepareSource() }
    }
    val producer = tasks.register("buildNative") {
        group = "build"
        description = "Build the locked MXC native runtime for the current host"
        dependsOn(source)
        notCompatibleWithConfigurationCache("Selects and validates the installed native toolchain at execution time")
        doLast { nativeModule.nativeSettings().buildNative() }
    }
    tasks.register("checkNative") {
        group = "verification"
        description = "Check native runtime ABI, deterministic builds, notices and SBOM"
        dependsOn(producer)
        notCompatibleWithConfigurationCache("Runs independent native builds in temporary roots")
        doLast { nativeModule.nativeSettings().checkNative() }
    }
}
