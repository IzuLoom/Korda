package korda

import org.gradle.api.Project
import java.io.File
import java.nio.file.Path
import kotlin.io.path.absolutePathString

/** Verifies the generated C and FFM declarations against the produced same-host library. */
internal fun Project.configurePlatformAbi() {
    val report = layout.buildDirectory.dir("reports/abi")
    val abi = layout.buildDirectory.dir("generated/abi")
    val sources = layout.buildDirectory.dir("generated/sources/ffi")
    val native = layout.buildDirectory.dir("native")
    tasks.register("checkAbi") {
        group = "verification"
        description = "Compare native exports, C layouts and FFM carriers against the pinned ABI."
        dependsOn("buildNative", "generateBindings")
        inputs.dir(abi)
        inputs.dir(sources)
        inputs.dir("src/nativeTest/java/abi")
        inputs.dir(native.map { it.dir(NativeRuntime.host().id) })
        doLast {
            val settings = nativeSettings()
            val runtime = settings.runtime
            val work = report.get().asFile.apply { mkdirs() }
            val gen = abi.get().asFile.toPath()
            val produced = settings.nativeRoot.resolve(runtime.id).resolve("native").resolve(runtime.library)
            val manifest = nativeObject(gen.resolve("native-abi.json"))
            val expected = abiRuntimeFunctions(manifest, runtime == NativeRuntime.WINDOWS).keys
            val structures = abiRows(manifest).filter { it["kind"] == "repr_c_struct" }
            val entries = abiRows(manifest)
            val environment = settings.cEnvironment()
            checkNativeSymbols(work, produced, environment, runtime, expected)
            checkCLayout(work, gen.resolve("mxc.h"), environment, runtime, structures, entries.filter { it["kind"] == "constant" })
            checkGeneratedJava(work, sources.get().asFile, produced, manifest, runtime, settings.pins.nativeVersion)
            logger.lifecycle("Verified {} native exports, {} C/Java layouts and the generated FFM gateway",
                expected.size, structures.size)
        }
    }
}

/** Compares the complete published MXC symbol set with the producer's pinned ABI. */
private fun checkNativeSymbols(
    work: File, library: Path, environment: Map<String, String>, runtime: NativeRuntime, expected: Set<String>,
) {
    val arguments = when (runtime) {
        NativeRuntime.WINDOWS -> listOf("dumpbin.exe", "/nologo", "/exports")
        NativeRuntime.MACOS -> listOf("nm", "-gUj")
        NativeRuntime.LINUX -> listOf("nm", "-D", "--defined-only")
    }
    val executable = nativeWhich(arguments.first(), environment) ?: error("Missing " + arguments.first())
    val output = consumerProcess(work, listOf(executable.toString()) + arguments.drop(1) + library.toString(),
        environment = environment, timeout = 30).output
    val target = Regex("""(?:^|\s)_?(mxc_[A-Za-z0-9_]+)(?:\s|$)""")
    val names = output.lineSequence().mapNotNull { target.find(it)?.groupValues?.get(1) }.toList()
    check(names.toSet() == expected && names.size == expected.size) {
        "Native ABI export drift. Missing: " + (expected - names.toSet()) + ", unexpected: " + (names.toSet() - expected)
    }
    work.resolve("exports.txt").writeText(names.sorted().joinToString("\n", postfix = "\n"))
}

/** Compiles C layout and numeric constant assertions using the actual generated header. */
private fun checkCLayout(
    work: File, header: Path, environment: Map<String, String>, runtime: NativeRuntime,
    structures: List<NativeJson>, constants: List<NativeJson>,
) {
    val source = work.resolve("layout.c")
    source.writeText(buildString {
        appendLine("#include <stddef.h>")
        appendLine("#include \"mxc.h\"")
        appendLine("_Static_assert(sizeof(void *) == 8, \"Expected a 64-bit pointer\");")
        appendLine("_Static_assert(sizeof(size_t) == 8 && sizeof(ptrdiff_t) == 8, \"Expected 64-bit size and offset\");")
        if (runtime == NativeRuntime.WINDOWS) {
            appendLine("_Static_assert(sizeof(long) == 4, \"Expected Windows LLP64\");")
        }
        for (structure in structures) {
            val name = nativeText(structure["id"])
            val layout = nativeObject(structure["lp64_layout"])
            appendLine("_Static_assert(sizeof($name) == " + layout["size"] + ", \"Size of $name\");")
            appendLine("_Static_assert(_Alignof($name) == " + layout["alignment"] + ", \"Alignment of $name\");")
            for (entry in nativeArray(layout["fields"])) {
                val field = nativeObject(entry)
                val member = nativeText(field["name"])
                appendLine("_Static_assert(offsetof($name, $member) == " + field["offset"] + ", \"Offset of $name.$member\");")
            }
        }
        for (constant in constants) {
            val name = nativeText(constant["id"])
            appendLine("_Static_assert($name == " + constant["value"] + ", \"Value of $name\");")
        }
        appendLine("/* Linking and executing this probe also verifies that the C toolchain produces a host executable. */")
        appendLine("int main(void) { return 0; }")
    })
    val windows = runtime == NativeRuntime.WINDOWS
    val compiler = nativeWhich(if (windows) "cl.exe" else "cc", environment) ?: error("Host C compiler is required")
    val binary = work.resolve("layout" + runtime.executableSuffix).absolutePath
    val arguments = if (windows) listOf("/nologo", "/std:c11", "/W4", "/WX", "/DMXC_WINDOWS=1",
        "/I" + header.parent.absolutePathString(), source.absolutePath, "/Fe:$binary")
    else listOf("-std=c11", "-Wall", "-Wextra", "-Werror", "-I", header.parent.absolutePathString(),
        source.absolutePath, "-o", binary)
    consumerProcess(work, listOf(compiler.toString()) + arguments, environment = environment, timeout = 45)
    consumerProcess(work, listOf(binary), environment = environment, timeout = 30)
}

/** Checks actual FFM handles, layouts, constants and owned errors without the SDK resource loader. */
private fun Project.checkGeneratedJava(
    work: File, generated: File, library: Path, manifest: NativeJson, runtime: NativeRuntime, version: String,
) {
    val java = platformJdk()
    val classes = work.resolve("classes").apply { mkdirs() }
    val input = work.resolve("abi-expected.tsv")
    input.writeText(buildString {
        for ((name, function) in abiRuntimeFunctions(manifest, runtime == NativeRuntime.WINDOWS)) {
            val signature = listOf(function["return_rust_type"]) + nativeArray(function["parameters"]).map {
                nativeObject(it)["rust_type"]
            }
            appendLine((listOf("function", name) + signature).joinToString("\t"))
        }
        for (entry in abiRows(manifest)) {
            val name = nativeText(entry["id"])
            if (entry["kind"] == "constant") appendLine("constant\t$name\t" + entry["value"])
            if (entry["kind"] == "repr_c_struct") {
                val layout = nativeObject(entry["lp64_layout"])
                appendLine("struct\t$name\t" + layout["size"] + "\t" + layout["alignment"])
                for (field in nativeArray(layout["fields"]).map(::nativeObject)) {
                    appendLine("field\t$name\t" + field["name"] + "\t" + field["offset"])
                }
            }
        }
    })
    val targetPackage = "io.github.izuloom.korda.mxc.internal.ffi.generated"
    val testSources = file("src/nativeTest/java/abi")
    val sourceFiles = generated.walkTopDown().filter { it.extension == "java" }.sortedBy { it.path }.toList() +
        listOf(testSources.resolve("NativeLibrary.java"), testSources.resolve("AbiNativeProbe.java"),
            file("src/main/java/" + targetPackage.replace('.', '/') + "/NativeGateway.java"))
    val arguments = work.resolve("sources.txt")
    arguments.writeText(sourceFiles.joinToString("\n", postfix = "\n") {
        "\"" + it.absolutePath.replace('\\', '/') + "\""
    })
    consumerProcess(work, listOf(platformTool(java, "javac"), "--release", "25", "-encoding", "UTF-8",
        "-Xlint:all", "-Werror", "-d", classes.absolutePath, "@" + arguments.absolutePath))
    val result = consumerProcess(work, listOf(platformTool(java, "java"), "--enable-native-access=ALL-UNNAMED",
        "-Dkorda.abi.fixture.library=$library", "-cp", classes.absolutePath, "$targetPackage.AbiNativeProbe",
        input.absolutePath, version, (runtime == NativeRuntime.WINDOWS).toString()), timeout = 60)
    logger.lifecycle(result.output.trim())
}
