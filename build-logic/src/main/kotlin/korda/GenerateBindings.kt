package korda

import org.gradle.api.Project
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

private const val FFI_PACKAGE = "io.github.izuloom.korda.mxc.internal.ffi.generated"
private val abiCounts = mapOf("function" to 55, "constant" to 23, "repr_c_struct" to 5, "opaque_handle" to 4, "callback" to 1)
private val cTypes = mapOf(
    "c_char" to "char", "c_void" to "void", "i32" to "int32_t", "u32" to "uint32_t", "u16" to "uint16_t",
    "u8" to "uint8_t", "usize" to "size_t", "isize" to "ptrdiff_t", "void" to "void",
)
private val foreignTypes = mapOf("void" to "void", "i32" to "int", "u32" to "int", "u16" to "short", "usize" to "size_t", "isize" to "long long")
private val consentSignature = mapOf(
    "return_rust_type" to "i32",
    "parameters" to listOf(
        mapOf("name" to "prompt_json_utf8", "rust_type" to "*const c_char"),
        mapOf("name" to "context", "rust_type" to "*mut c_void"),
    ),
)

/** Reads the ABI entries from their source-order inventory. */
internal fun abiRows(abi: Map<String, Any?>): List<Map<String, Any?>> =
    generatorArray(abi["entries"]).map(::generatorObject)

/** Selects the shared runtime exports and the two optional Windows API entries. */
internal fun abiRuntimeFunctions(abi: Map<String, Any?>, includeWindows: Boolean): Map<String, Map<String, Any?>> =
    abiRows(abi).filter {
        it["kind"] == "function" && (it["required_in_linux_runtime"] == true || (includeWindows && it["id"] in WINDOWS_EXPORTS))
    }.associateBy { generatorText(it["id"]) }

/** Rejects malformed or changed ABI manifests before generating Java or AOT metadata. */
internal fun checkedAbi(inputs: Path, pins: Path): Map<String, Any?> {
    val abi = generatorJson(inputs.resolve("native-abi.json"))
    require(abi["schema_version"] == 1 && abi["document_type"] == "native_abi_manifest") { "Unexpected ABI manifest format" }
    require(generatorObject(abi["upstream"])["commit"] == generatorJson(pins)["upstreamCommit"]) {
        "ABI source cohort differs from the pinned engine commit"
    }
    require(generatorHash(generatorCanonical(abi).toByteArray(Charsets.UTF_8)) == ABI_HASH) {
        "Complete ABI manifest differs from the reviewed inventory"
    }
    val rows = abiRows(abi)
    val names = rows.map { generatorText(it["id"]) }
    require(names.size == names.toSet().size && names.all { it.matches(Regex("[A-Za-z_]\\w*")) }) { "Invalid or duplicate ABI entry identity" }
    require(rows.groupingBy { generatorText(it["kind"]) }.eachCount() == abiCounts && abi["counts"] == abiCounts) {
        "Native ABI inventory counts differ from the reviewed baseline"
    }
    val functions = rows.filter { it["kind"] == "function" }
    require(functions.all { it["required_in_linux_runtime"] is Boolean } &&
        functions.count { it["required_in_linux_runtime"] == true } == 48 && abi["linux_required_exports"] == 48) {
        "Native ABI Linux export count or dispositions drifted"
    }
    val excluded = functions.filter { it["required_in_linux_runtime"] == false }
    require(excluded.groupingBy { it["linux"] to it["disposition"] }.eachCount() == mapOf(
        ("absent" to "excluded_platform") to 2,
        ("test_feature_only" to "test_support_only_excluded_from_runtime") to 5,
    )) { "Native ABI platform and test-only dispositions drifted" }
    val callback = rows.single { it["kind"] == "callback" }
    require(callback["id"] == "MxcTelemetryConsentPresenter" && callback["linux"] == "declared_not_invoked" &&
        callback["disposition"] == "require_valid_internal_callback_when_native_action_called" &&
        callback["nonnull_required_by_request_consent"] == true && callback["signature"] == consentSignature) {
        "Manifest consent callback differs from the reviewed contract"
    }
    return abi
}

/** Maps a reviewed Rust declaration to its C spelling. */
private fun cType(rust: String): String {
    val type = rust.removePrefix("crate::")
    return when {
        type.startsWith("*const ") -> "const " + cType(type.removePrefix("*const ")) + "*"
        type.startsWith("*mut ") -> cType(type.removePrefix("*mut ")) + "*"
        type.startsWith("Mxc") -> type
        else -> cTypes[type] ?: error("Unknown Rust ABI type: $rust")
    }
}

/** Maps a reviewed Rust declaration to its Native Image linker type. */
private fun foreignType(rust: String): String =
    if (rust.startsWith("*") || rust == "MxcTelemetryConsentPresenter") "void*"
    else foreignTypes[rust] ?: error("Unreviewed foreign metadata type: $rust")

/** Makes a descriptor from the Rust return and parameter inventory. */
private fun foreignDescriptor(entry: Map<String, Any?>): Map<String, Any?> = mapOf(
    "returnType" to foreignType(generatorText(entry["return_rust_type"])),
    "parameterTypes" to generatorArray(entry["parameters"]).map {
        foreignType(generatorText(generatorObject(it)["rust_type"]))
    },
)

/** Builds the finite portable Foreign Function and Memory descriptor set. */
internal fun abiDescriptors(abi: Map<String, Any?>, inputs: Path): Map<String, Any?> {
    val functions = abiRuntimeFunctions(abi, includeWindows = true).mapValues { (_, row) -> foreignDescriptor(row) }
    val unique = functions.values.associateBy(::generatorCanonical).toMutableMap()
    require(functions.size == 50 && unique.size == 15) { "Reviewed 50-function and 15-descriptor native baseline drifted" }
    val posix = generatorJson(inputs.resolve("posix-signatures.json"))
    val windows = generatorJson(inputs.resolve("windows-signatures.json"))
    val all = unique.toMutableMap<String, Any?>()
    for (descriptor in posix.values + windows.values) all[generatorCanonical(descriptor)] = descriptor
    return mapOf("functions" to functions, "posix" to posix, "windows" to windows,
        "consentCallback" to foreignDescriptor(consentSignature),
        "foreign" to mapOf("downcalls" to all.toSortedMap().values.toList()))
}

/** Discards non-semantic C comments before comparing declarations. */
private fun cleanC(text: String): String = Regex("/\\*.*?\\*/|//[^\\n]*", RegexOption.DOT_MATCHES_ALL).replace(text, "")

/** Canonicalizes one C type for ABI comparison. */
private fun typeKey(value: String): String = value.replace("struct ", "").replace(Regex("\\s+"), "")

/** Reads function signatures without relying on their parameter names. */
private fun cFunctions(header: String): Map<String, Pair<String, List<String>>> {
    val declarations = linkedMapOf<String, Pair<String, List<String>>>()
    for (row in Regex("^([A-Za-z_][A-Za-z0-9_ *]*?)\\b(mxc_\\w+)\\s*\\(([^;{}]*)\\)\\s*;",
        RegexOption.MULTILINE).findAll(header)) {
        val (returned, name, raw) = row.destructured
        val args = if (raw.trim() in setOf("", "void")) emptyList() else raw.split(',').map { value ->
            val parameter = Regex("(.+?)[ \\t\\n]+([A-Za-z_]\\w*)").matchEntire(value.trim())
                ?: Regex("(.+\\*)([A-Za-z_]\\w*)").matchEntire(value.trim())
                ?: error("Unrecognized C parameter: $value")
            typeKey(parameter.groupValues[1])
        }
        require(declarations.put(name, typeKey(returned) to args) == null) { "Duplicate C function: $name" }
    }
    return declarations
}

/** Reads the function signature in the reviewed native ABI manifest. */
private fun expectedC(entry: Map<String, Any?>): Pair<String, List<String>> =
    typeKey(cType(generatorText(entry["return_rust_type"]))) to generatorArray(entry["parameters"]).map {
        typeKey(cType(generatorText(generatorObject(it)["rust_type"])))
    }

/** Reconciles generated and preprocessed C against every ABI entry kind. */
private fun reconcileHeader(header: String, preprocessed: String, abi: Map<String, Any?>, windows: Boolean) {
    val entries = abiRows(abi)
    val clean = cleanC(header)
    val runtime = cleanC(preprocessed)
    val functions = entries.filter { it["kind"] == "function" }.associateBy { generatorText(it["id"]) }
    for ((declarations, wanted) in listOf(clean to functions, runtime to abiRuntimeFunctions(abi, windows))) {
        val actual = cFunctions(declarations)
        require(actual.keys == wanted.keys) {
            "C export drift: missing=${wanted.keys - actual.keys}, extra=${actual.keys - wanted.keys}"
        }
        for ((name, row) in wanted) require(actual[name] == expectedC(row)) { "C signature drift for $name" }
    }
    val constants = Regex("^#define\\s+(MXC_\\w+)\\s+(-?\\d+)\\s*$", RegexOption.MULTILINE).findAll(clean)
        .associate { it.groupValues[1] to it.groupValues[2] }
    val expectedConstants = entries.filter { it["kind"] == "constant" }.associate { it["id"] to it["value"].toString() }
    require(constants == expectedConstants) { "C constant names or values differ from the reviewed ABI" }
    val structs = Regex("typedef\\s+struct\\s+(Mxc\\w+)\\s*\\{([^}]+)\\}\\s*\\1\\s*;", RegexOption.DOT_MATCHES_ALL)
        .findAll(clean).associate { it.groupValues[1] to it.groupValues[2] }
    val expectedStructs = entries.filter { it["kind"] == "repr_c_struct" }.associateBy { generatorText(it["id"]) }
    require(structs.keys == expectedStructs.keys) { "Concrete C structure set drifted" }
    for ((name, fields) in structs) {
        val actual = fields.split(';').filter { it.isNotBlank() }.map { raw ->
            val field = Regex("(.+?)([A-Za-z_]\\w*)", RegexOption.DOT_MATCHES_ALL).matchEntire(raw.trim())
                ?: error("Unknown C field shape: $raw")
            field.groupValues[2] to typeKey(field.groupValues[1])
        }
        val expected = generatorArray(generatorObject(expectedStructs.getValue(name)["lp64_layout"])["fields"]).map {
            val field = generatorObject(it)
            generatorText(field["name"]) to typeKey(cType(generatorText(field["rust_type"])))
        }
        require(actual == expected) { "C structure field order or width drift: $name" }
    }
    val opaque = Regex("typedef\\s+struct\\s+(Mxc\\w+)\\s+\\1\\s*;").findAll(runtime).map { it.groupValues[1] }.toSet()
    require(opaque == entries.filter { it["kind"] == "opaque_handle" }.map { it["id"] }.toSet()) {
        "Runtime opaque handle declarations drifted"
    }
    val callback = Regex("typedef\\s+(\\w+)\\s*\\(\\*(Mxc\\w+)\\)\\s*\\(([^;]*)\\)\\s*;").findAll(runtime).toList()
    require(callback.size == 1 && callback.single().groupValues[2] == "MxcTelemetryConsentPresenter") {
        "Unknown or missing callback declaration"
    }
    val (returned, _, parameters) = callback.single().destructured
    val actual = typeKey(returned) to parameters.split(',').map { typeKey(it.replace(Regex("[A-Za-z_]\\w*\\s*$"), "")) }
    require(actual == expectedC(consentSignature)) { "Consent callback signature drifted" }
}

/** Makes host-derived jextract output portable and routes it through the verified SDK loader. */
private fun normalizeBindings(sources: Map<String, String>, expectedClasses: Int): Map<String, String> {
    require(sources.size == expectedClasses) { "Unexpected jextract top-level class count" }
    val output = sources.toMutableMap()
    val abiName = "MxcAbi.java"
    val sharedName = "MxcAbi" + '$' + "shared.java"
    val arena = "    static final Arena LIBRARY_ARENA = Arena.ofAuto();\n\n"
    val lookup = "    static final SymbolLookup SYMBOL_LOOKUP = SymbolLookup.loaderLookup()\n" +
        "            .or(Linker.nativeLinker().defaultLookup());"
    val header = output.getValue(abiName)
    require(header.indexOf(arena) >= 0 && header.indexOf(arena) == header.lastIndexOf(arena) &&
        header.indexOf(lookup) >= 0 && header.indexOf(lookup) == header.lastIndexOf(lookup)) {
        "jextract library arena or lookup shape drifted"
    }
    val callback = output.getValue("MxcTelemetryConsentPresenter.java")
    val declarations = Regex("private static final FunctionDescriptor \\" + '$' +
        "DESC = (FunctionDescriptor\\.of\\([\\s\\S]*?\\));").findAll(callback).map { it.groupValues[1] }.toList()
    val expected = "FunctionDescriptor.of(MxcAbi.C_INT,MxcAbi.C_POINTER,MxcAbi.C_POINTER)"
    require(declarations.size == 1 && declarations.single().replace(Regex("\\s+"), "") == expected) {
        "jextract consent descriptor shape drifted"
    }
    val descriptor = declarations.single().replace("MxcAbi.C_POINTER", "MxcAbi.C_POINTER.withoutTargetLayout()")
    output[abiName] = header.replace(arena, "    static final FunctionDescriptor CONSENT_DESCRIPTOR = $descriptor;\n\n")
        .replace(lookup, "    static final SymbolLookup SYMBOL_LOOKUP = $MXC_MODULE.internal.loading.NativeLibrary.lookup();")
    val tracing = "    static final boolean TRACE_DOWNCALLS = Boolean.getBoolean(\"jextract.trace.downcalls\");"
    var shared = output.getValue(sharedName)
    require(shared.indexOf(tracing) >= 0 && shared.indexOf(tracing) == shared.lastIndexOf(tracing)) { "jextract tracing shape drifted" }
    val cLong = Regex("^    public static final ValueLayout\\.Of(Long|Int) C_LONG = \\(ValueLayout\\.Of\\1\\) " +
        "Linker\\.nativeLinker\\(\\)\\.canonicalLayouts\\(\\)\\.get\\(\"long\"\\);\\n", RegexOption.MULTILINE)
    val longMatch = cLong.find(shared) ?: error("jextract C long layout declaration drifted")
    val portableLong = if (longMatch.groupValues[1] == "Int") "C_INT" else "C_LONG_LONG"
    shared = shared.replace(cLong, "").replace(Regex("^    public static final ValueLayout\\.OfDouble C_LONG_DOUBLE = [^;]+;\\n",
        RegexOption.MULTILINE), "")
    output[sharedName] = shared.replace(tracing, "    static final boolean TRACE_DOWNCALLS = false;")
    return output.mapValues { (name, raw) ->
        val java = raw.replace(Regex("\\bC_LONG\\b"), portableLong)
        require(!Regex("\\bC_LONG_DOUBLE\\b").containsMatchIn(java)) { "Unreviewed long double ABI declaration: $name" }
        val visibility = Regex("^public ((?:final )?class \\S+)", RegexOption.MULTILINE)
        require(visibility.findAll(java).count() == 1) { "jextract top-level visibility shape drifted: $name" }
        java.replace(visibility) { "@SuppressWarnings(\"restricted\")\n" + it.groupValues[1] }
    }
}

/** Downloads or copies the official extractor archive and accepts only its locked digest. */
private fun fetchExtractor(archive: Path, url: String, expected: String, offline: Boolean) {
    require(url.startsWith("https://") && expected.matches(Regex("[a-f0-9]{64}"))) { "Invalid jextract distribution pin" }
    if (Files.isRegularFile(archive) && generatorHash(archive) == expected) return
    val local = System.getenv("JEXTRACT_ARCHIVE")
    if (local != null) {
        require(generatorHash(Path.of(local)) == expected) { "Local jextract archive differs from the pinned digest" }
        Files.copy(Path.of(local), archive, StandardCopyOption.REPLACE_EXISTING)
        require(generatorHash(archive) == expected) { "The pinned jextract archive changed during copying" }
        return
    }
    nativeDownload(url, expected, archive, offline)
}

/** Extracts one Java source group, allowing one isolated retry for the reported Windows libclang reparse crash. */
private fun Project.extractBindings(
    install: Path, work: Path, raw: Path, options: List<String>, header: Path, windows: Boolean,
    toolEnvironment: Map<String, String>,
) {
    val launcher = if (windows) listOf(install.resolve("runtime/bin/java.exe").toString(), "-m",
        "org.openjdk.jextract/org.openjdk.jextract.JextractTool") else listOf(install.resolve("bin/jextract").toString())
    val reported = nativeRun(launcher + "--version", work, toolEnvironment)
    val version = (reported.stdout + reported.stderr).trim()
    require(version.lines() == listOf("jextract 25", "JDK version 25+37-3491", "LibClang version clang version 13.0.0")) {
        "jextract distribution identity differs from the accepted archive"
    }
    for (attempt in 1..2) {
        generatorReset(raw)
        val scratch = Files.createTempDirectory(work, ".jextract-")
        val command = if (windows) launcher.take(1) + "-Djava.io.tmpdir=$scratch" + launcher.drop(1) else launcher
        try {
            val env = toolEnvironment + listOf("TEMP", "TMP", "TMPDIR").associateWith { scratch.toString() }
            generatorCommand(work, env, *(command + listOf("--output", raw.toString()) + options + header.toString()).toTypedArray())
            return
        } catch (error: IllegalStateException) {
            val diagnostic = error.message.orEmpty()
            if (!windows || attempt == 2 || "libclang: crash detected during reparsing" !in diagnostic ||
                "Re-parsing failed: Crashed occurred" !in diagnostic) throw error
            logger.warn("Windows libclang macro reparse crashed. Retrying jextract once in a fresh process.")
        } finally {
            nativeDeleteTree(scratch)
        }
    }
}

/** Builds the checked C header, FFM declarations and native descriptor inventory. */
internal fun Project.generateBindings(inputs: Path, pins: Path, source: Path, output: Path, abiOutput: Path) {
    val abi = checkedAbi(inputs, pins)
    val tools = generatorJson(inputs.resolve("tools.json"))
    val extractor = generatorObject(tools["jextract"])
    val settings = nativeSettings()
    val runtime = settings.runtime.id
    val windows = runtime == "windows-x86_64"
    val provenance = settings.checkSource(source)
    val toolchain = settings.toolsForHost()
    val cbindgenVersion = generatorText(tools["cbindgen"])
    val work = layout.buildDirectory.dir("generator-tools").get().asFile.toPath()
    Files.createDirectories(work)
    val archive = work.resolve("jextract-$runtime.tar.gz")
    val distribution = if (runtime in extractor) generatorObject(extractor[runtime]) else extractor
    fetchExtractor(archive, generatorText(distribution["url"]), generatorText(distribution["sha256"]), settings.offline)
    val installation = work.resolve("jextract")
    generatorReset(installation)
    generatorCommand(work, emptyMap(), "tar", "-xzf", archive.toString(), "--strip-components=1", "-C", installation.toString())
    val installRoot = work.resolve("cbindgen-$cbindgenVersion")
    val local = System.getenv("CBINDGEN")
    val cbindgen = local ?: installRoot.resolve(if (windows) "bin/cbindgen.exe" else "bin/cbindgen").toString()
    if (local == null && !Files.isRegularFile(Path.of(cbindgen))) {
        val install = listOf(toolchain.cargo.toString(), "install", "--locked", "--root", installRoot.toString(),
            "--version", cbindgenVersion, "cbindgen")
        nativeRun(if (settings.offline) install + "--offline" else install, work, toolchain.env)
    }
    require(generatorCommand(work, toolchain.env, cbindgen, "--version").trim() == "cbindgen $cbindgenVersion") {
        "cbindgen version does not match its fixed pin"
    }
    generatorReset(abiOutput)
    val header = abiOutput.resolve("mxc.h")
    val crate = source.resolve("src/ffi/mxc_ffi")
    val metadata = work.resolve("cargo-metadata.json")
    val describe = listOf(toolchain.cargo.toString(), "metadata", "--locked", "--all-features", "--format-version", "1",
        "--filter-platform", settings.runtime.triple, "--manifest-path", crate.resolve("Cargo.toml").toString())
    val lockedMetadata = nativeRun(if (settings.offline) describe + "--offline" else describe, source.resolve("src"), toolchain.env)
    generatorWrite(metadata, lockedMetadata.stdout)
    generatorCommand(source.resolve("src"), toolchain.env, cbindgen, "--config", inputs.resolve("cbindgen.toml").toString(),
        "--crate", "mxc_ffi", "--metadata", metadata.toString(), "--output", header.toString(), crate.toString())
    val msvc = toolchain.cc.fileName.toString().substringBefore('.').lowercase() in setOf("cl", "clang-cl")
    val preprocess = (if (msvc) listOf("/nologo", "/EP", "/TC") else listOf("-E", "-P", "-x", "c")).toMutableList()
    if (windows) preprocess += if (msvc) "/DMXC_WINDOWS=1" else "-DMXC_WINDOWS=1"
    val preprocessed = generatorCommand(work, toolchain.env, *(listOf(toolchain.cc.toString()) + preprocess + header.toString()).toTypedArray())
    reconcileHeader(Files.readString(header).replace("\r\n", "\n"), preprocessed.replace("\r\n", "\n"), abi, windows)
    val options = mutableListOf("--target-package", FFI_PACKAGE, "--header-class-name", "MxcAbi", "--define-macro", "MXC_WINDOWS=1")
    val functions = abiRuntimeFunctions(abi, includeWindows = true)
    val optionsByKind = mapOf("repr_c_struct" to "--include-struct", "constant" to "--include-constant", "callback" to "--include-typedef")
    for (entry in abiRows(abi)) {
        val id = generatorText(entry["id"])
        val flag = if (id in functions) "--include-function" else optionsByKind[entry["kind"]]
        if (flag != null) options.addAll(listOf(flag, id))
    }
    val raw = work.resolve("jextract-raw")
    extractBindings(installation, work, raw, options, header, windows, toolchain.env)
    val packageDirectory = FFI_PACKAGE.replace('.', '/')
    val rawSources = Files.list(raw.resolve(packageDirectory)).use { paths ->
        paths.filter { it.fileName.toString().endsWith(".java") }.toList().associate { path ->
            path.fileName.toString() to Files.readString(path).replace("\r\n", "\n")
        }
    }
    val bindings = normalizeBindings(rawSources, (extractor.getValue("outputClassCount") as Number).toInt())
    generatorReset(output)
    for ((name, code) in bindings) generatorWrite(output.resolve(packageDirectory).resolve(name), code)
    val descriptors = abiDescriptors(abi, inputs) + mapOf(
        "abiManifestSha256" to ABI_HASH,
        "provenance" to provenance,
        "headerSha256" to generatorHash(header),
        "sources" to bindings.mapValues { (_, code) -> generatorHash(code.toByteArray(Charsets.UTF_8)) },
    )
    generatorWriteJson(abiOutput.resolve("descriptors.json"), descriptors)
    generatorWrite(abiOutput.resolve("native-abi.json"), generatorCanonical(abi))
    require(settings.checkSource(source) == provenance) { "Upstream source identity changed during binding generation" }
}
