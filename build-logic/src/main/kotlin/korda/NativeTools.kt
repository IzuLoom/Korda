package korda

import groovy.json.JsonOutput
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.ObjectMapper
import org.gradle.api.Project
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.URI
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.HexFormat
import java.util.Locale
import javax.net.ssl.HttpsURLConnection
import kotlin.concurrent.thread
import kotlin.io.path.*

internal typealias NativeJson = Map<String, Any?>
private val strictNativeJson = ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
private val nativeJsonType = object : TypeReference<Map<String, Any?>>() {}

/** Requires that a decoded JSON value be an object before callers read its fields. */
@Suppress("UNCHECKED_CAST")
internal fun nativeObject(value: Any?): NativeJson =
    value as? Map<String, Any?> ?: error("Expected a JSON object")

/** Reads a JSON object from a file and rejects duplicate keys. */
internal fun nativeObject(path: Path): NativeJson =
    path.inputStream().use { strictNativeJson.readValue(it, nativeJsonType) }

/** Requires an array before traversing native or dependency evidence. */
internal fun nativeArray(value: Any?): List<Any?> = value as? List<*> ?: error("Expected a JSON array")
/** Requires a string before using a decoded evidence field. */
internal fun nativeText(value: Any?): String = value as? String ?: error("Expected a JSON string")

/** Recursively sorts object keys while preserving list order for stable hashing. */
private fun canonicalValue(value: Any?): Any? = when (value) {
    is Map<*, *> -> nativeObject(value).toSortedMap().mapValues { canonicalValue(it.value) }
    is List<*> -> value.map(::canonicalValue)
    else -> value
}

/** Encodes a value as canonical JSON with deterministically ordered object keys. */
internal fun nativeJson(value: Any?): String = JsonOutput.toJson(canonicalValue(value))

/** Writes canonical JSON with a trailing newline to the requested evidence file. */
internal fun writeNativeJson(path: Path, value: Any?) {
    path.parent.createDirectories()
    path.writeText(nativeJson(value) + "\n", Charsets.UTF_8)
}

/** Streams a file into SHA-256 without loading its entire contents into memory. */
internal fun nativeDigest(path: Path): String {
    val digest = MessageDigest.getInstance("SHA-256")
    path.inputStream().use { input ->
        val buffer = ByteArray(65536)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
    }
    return HexFormat.of().formatHex(digest.digest())
}

/** Returns the lowercase SHA-256 digest of in-memory bytes. */
internal fun nativeDigest(bytes: ByteArray): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

/** Renders a native path with forward separators for portable metadata. */
internal fun Path.nativeSlashes(): String = toString().replace(File.separatorChar, '/')

/** Fixed target IDs are also the paths published in the runtime manifest. */
internal enum class NativeRuntime(val id: String, val triple: String, val library: String) {
    LINUX("linux-x86_64", "x86_64-unknown-linux-gnu", "libmxc_ffi.so"),
    MACOS("macos-aarch64", "aarch64-apple-darwin", "libmxc_ffi.dylib"),
    WINDOWS("windows-x86_64", "x86_64-pc-windows-msvc", "mxc_ffi.dll");

    /** Returns the host-specific executable extension for command discovery. */
    val executableSuffix: String get() = if (this == WINDOWS) ".exe" else ""

    companion object {
        /** Resolves a recorded runtime identifier and rejects unknown values. */
        fun fromId(id: String): NativeRuntime = entries.singleOrNull { it.id == id }
            ?: error("Unknown MXC runtime: $id")

        /** Selects the runtime supported by the current JVM's operating system and CPU. */
        fun host(): NativeRuntime {
            val os = System.getProperty("os.name").lowercase(Locale.ROOT)
            val cpu = System.getProperty("os.arch").lowercase(Locale.ROOT)
            return when {
                os.startsWith("linux") && cpu in setOf("amd64", "x86_64") -> LINUX
                (os.startsWith("mac") || os.startsWith("darwin")) && cpu in setOf("aarch64", "arm64") -> MACOS
                os.startsWith("windows") && cpu in setOf("amd64", "x86_64") -> WINDOWS
                else -> error("MXC requires a supported native CPU and operating system: $os $cpu")
            }
        }
    }
}

/** Reads and validates the upstream source, Rust toolchain and supported target pins. */
internal class NativePins(content: NativeJson) {
    val upstreamRepository = nativeText(content["upstreamRepository"])
    val upstreamCommit = nativeText(content["upstreamCommit"])
    val nativeVersion = nativeText(content["nativeVersion"])
    val rustVersion = nativeText(content["rustVersion"])
    val rustDistributionSha256 = nativeText(content["rustDistributionSha256"])
    val lockBlob = nativeText(content["cargoLockGitBlob"])
    val features = nativeArray(content["nativeFeatures"]).map(::nativeText)
    val targetTriples = nativeObject(content["targets"]).mapValues { nativeText(it.value) }
    val sbomVersion = nativeText(nativeObject(content["sbom"])["specVersion"])

    init {
        require(targetTriples == NativeRuntime.entries.associate { it.id to it.triple })
        require(features.isEmpty()) { "The reviewed production Cargo build has no additional features" }
        require(sbomVersion == "1.6") { "Native BOM uses the pinned CycloneDX 1.6 schema" }
    }
}

/** Carries the module paths, selected native inputs and download policy for one build. */
internal data class NativeSettings(
    val root: Path,
    val source: Path,
    val module: Path,
    val nativeRoot: Path,
    val tools: Path,
    val targetDir: Path,
    val cargoHome: Path,
    val version: String,
    val pins: NativePins,
    val offline: Boolean,
    val msvcSetup: Path? = null,
) {
    /** Identifies the native runtime for the current host. */
    val runtime get() = NativeRuntime.host()
    /** Locates the checked-in compiler pins, notices and schemas. */
    val nativeInputs get() = module.resolve("src/native")
    /** Locates the reviewed C ABI description used by the build and the generator. */
    val abiPath get() = module.resolve("src/generator/abi/native-abi.json")
}

/** Obtain the same pinned inputs whether the task is run from IDEA, CLI or CI. */
internal fun Project.nativeSettings(): NativeSettings {
    val nativeModule = this
    val root = rootProject.projectDir.toPath()
    val rootBuild = rootProject.layout.buildDirectory.get().asFile.toPath()
    val module = nativeModule.projectDir.toPath()
    val build = nativeModule.layout.buildDirectory.get().asFile.toPath()
    val tools = providers.environmentVariable("MXC_NATIVE_TOOL_ROOT").orNull?.let { root.resolve(it) }
        ?: rootBuild.resolve("native-tools")
    val pins = NativePins(nativeObject(module.resolve("src/native/pins.json")))
    val source = providers.gradleProperty("mxcSourceDir").orNull
        ?: providers.environmentVariable("MXC_SOURCE_DIR").orNull
    val msvcSetup = providers.gradleProperty("mxcMsvcSetup")
        .orElse(providers.environmentVariable("MXC_MSVC_SETUP"))
        .orElse(providers.fileContents(rootProject.layout.projectDirectory.file("local.properties")).asText.map {
            java.util.Properties().apply { load(it.reader()) }.getProperty("mxcMsvcSetup", "")
        })
    return NativeSettings(
        root, (source?.let(root::resolve) ?: rootBuild.resolve("upstream/mxc")).normalize(), module,
        build.resolve("native"), tools.normalize(),
        providers.environmentVariable("MXC_NATIVE_TARGET_DIR").orNull?.let(root::resolve)
            ?: build.resolve("cargo-target/${NativeRuntime.host().id}"),
        providers.environmentVariable("CARGO_HOME").orNull?.let(root::resolve)
            ?: tools.resolve("cargo-home"),
        nativeModule.version.toString(), pins, gradle.startParameter.isOffline,
        msvcSetup.orNull?.takeIf(String::isNotBlank)?.let(root::resolve)?.normalize(),
    )
}

/** A process result retains stdout independently from tool diagnostics such as Cargo progress. */
internal data class NativeResult(val code: Int, val stdout: String, val stderr: String)

/**
 * Runs a native build command in the supplied directory and environment and collects its result and
 * diagnostics.
 */
internal fun nativeRun(
    arguments: List<String>,
    directory: Path,
    env: Map<String, String> = System.getenv(),
    check: Boolean = true,
    streamErrors: Boolean = false,
): NativeResult {
    val builder = ProcessBuilder(arguments).directory(directory.toFile())
    builder.environment().apply { clear(); putAll(env) }
    val process = builder.start()
    process.outputStream.close()
    val error = ByteArrayOutputStream()
    // A Gradle daemon may have no console draining its inherited stderr pipe.
    val reader = thread(name = "native-command-stderr") {
        process.errorStream.use { input ->
            if (streamErrors) input.bufferedReader().forEachLine(System.err::println)
            else input.copyTo(error)
        }
    }
    val output = process.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
    val status = process.waitFor()
    reader.join()
    val diagnostics = error.toString(Charsets.UTF_8)
    if (check && status != 0) error("Command failed ($status): ${arguments.joinToString(" ")}\n" +
        (output + diagnostics).takeLast(10000))
    return NativeResult(status, output, diagnostics)
}

/** Runs Git with long path support in the selected checkout and returns its standard output. */
internal fun nativeGit(directory: Path, vararg arguments: String): String =
    nativeRun(listOf("git", "-c", "core.longpaths=true") + arguments, directory).stdout

/** Removes a temporary entry, retrying a Windows deletion blocked by the DOS read-only flag. */
private fun nativeDeleteEntry(path: Path) {
    try {
        Files.delete(path)
    } catch (denied: java.nio.file.AccessDeniedException) {
        if (!System.getProperty("os.name").startsWith("Windows", ignoreCase = true) || Files.isSymbolicLink(path)) {
            throw denied
        }
        val attributes = Files.getFileAttributeView(path, java.nio.file.attribute.DosFileAttributeView::class.java,
            LinkOption.NOFOLLOW_LINKS) ?: throw denied
        try {
            // A fresh copy of a Git pack has the same DOS flags as the read-only original.
            if (!attributes.readAttributes().isReadOnly) throw denied
            attributes.setReadOnly(false)
            Files.delete(path)
        } catch (retryFailure: java.io.IOException) {
            if (retryFailure !== denied) denied.addSuppressed(retryFailure)
            throw denied
        }
    }
}

/** Removes a scratch tree from its leaves up without following symbolic links. */
internal fun nativeDeleteTree(directory: Path) {
    if (directory.exists(LinkOption.NOFOLLOW_LINKS)) {
        Files.walk(directory).use { files -> files.sorted(Comparator.reverseOrder()).forEach(::nativeDeleteEntry) }
    }
}

/** Runs cleanup on exit while retaining the task's first failure as the primary error. */
internal inline fun <T> withNativeCleanup(cleanup: () -> Unit, action: () -> T): T {
    var failure: Throwable? = null
    try {
        return action()
    } catch (error: Throwable) {
        failure = error
        throw error
    } finally {
        try {
            cleanup()
        } catch (cleanupFailure: Throwable) {
            val primary = failure ?: throw cleanupFailure
            if (cleanupFailure !== primary) primary.addSuppressed(cleanupFailure)
        }
    }
}

/** Copies a staged tree and its file attributes while skipping the named entries. */
internal fun nativeCopyTree(from: Path, to: Path, ignore: Set<String> = emptySet()) {
    Files.walk(from).use { paths ->
        paths.forEach { path ->
            if (path.fileName.toString() !in ignore) {
                val output = to.resolve(from.relativize(path))
                if (path.isDirectory(LinkOption.NOFOLLOW_LINKS)) output.createDirectories()
                else {
                    output.parent.createDirectories()
                    Files.copy(path, output, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.COPY_ATTRIBUTES, LinkOption.NOFOLLOW_LINKS)
                }
            }
        }
    }
}

/** Looks up an environment variable with Windows case folding when running on Windows. */
private fun Map<String, String>.nativeEnvValue(name: String): String? =
    if (NativeRuntime.host() == NativeRuntime.WINDOWS)
        entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
    else get(name)

/** Updates the environment using the existing key spelling on Windows. */
internal fun MutableMap<String, String>.putNativeEnv(name: String, value: String) {
    val key = if (NativeRuntime.host() == NativeRuntime.WINDOWS)
        keys.firstOrNull { it.equals(name, ignoreCase = true) } ?: name
    else name
    put(key, value)
}

/** Resolves an absolute regular file or searches the supplied PATH for an executable name. */
internal fun nativeWhich(name: String, env: Map<String, String> = System.getenv()): Path? {
    val executable = Path.of(name.removeSurrounding("\""))
    if (executable.isAbsolute) return executable.takeIf { it.isRegularFile() }
    if (executable.nameCount != 1) return null
    return env.nativeEnvValue("PATH").orEmpty().split(File.pathSeparator).asSequence()
        .filter(String::isNotBlank)
        .map { Path.of(it.removeSurrounding("\"")).resolve(executable) }
        .firstOrNull { it.isRegularFile() && Files.isExecutable(it) }?.toAbsolutePath()
}

/**
 * Resolves the x64 MSVC environment from an activated shell, an explicit script or Visual Studio
 * discovery.
 */
private fun windowsEnvironment(directory: Path, base: Map<String, String>, requested: Path?): Map<String, String> {
    if (requested != null && requested.extension.equals("ps1", ignoreCase = true)) {
        require(requested.isRegularFile())
        val shell = nativeWhich("pwsh.exe", base) ?: error("PowerShell 7 is required for the configured MSVC activation script")
        val env = base + ("KORDA_MSVC_ACTIVATION" to requested.toString())
        val command = ". \$env:KORDA_MSVC_ACTIVATION | Out-Null; " +
            "\$result = @{}; Get-ChildItem Env: | ForEach-Object { \$result[\$_.Name] = \$_.Value }; " +
            "\$result | ConvertTo-Json -Compress"
        val result = nativeRun(listOf(shell.toString(), "-NoLogo", "-NoProfile", "-NonInteractive",
            "-Command", command), directory, env).stdout
        return nativeObject(JsonSlurperSupport.parse(result)).mapValues { nativeText(it.value) } - "KORDA_MSVC_ACTIVATION"
    }
    if (requested == null && nativeWhich("cl.exe", base) != null &&
        (base.nativeEnvValue("VSCMD_ARG_TGT_ARCH") == "x64" ||
            (base.nativeEnvValue("INCLUDE") != null && base.nativeEnvValue("LIB") != null))) return base
    if (requested != null) {
        require(requested.isRegularFile() && requested.extension.lowercase(Locale.ROOT) in setOf("bat", "cmd")) {
            "mxcMsvcSetup must be an existing .cmd, .bat or .ps1 activation script"
        }
        return readBatchEnvironment(directory, base, requested)
    }
    val programFiles = base.nativeEnvValue("ProgramFiles(x86)") ?: error("Missing Windows ProgramFiles(x86)")
    val vswhere = Path.of(programFiles, "Microsoft Visual Studio/Installer/vswhere.exe")
    require(vswhere.isRegularFile()) { "Install Visual Studio Build Tools with MSVC x64 and the Windows SDK" }
    val install = nativeRun(listOf(vswhere.toString(), "-latest", "-products", "*", "-requires",
        "Microsoft.VisualStudio.Component.VC.Tools.x86.x64", "-property", "installationPath"),
        directory, base).stdout.trim()
    require(install.isNotEmpty()) { "Visual Studio is missing the MSVC x64 toolchain" }
    val vcvars = Path.of(install, "VC/Auxiliary/Build/vcvars64.bat")
    require(vcvars.isRegularFile()) { "Visual Studio does not contain the x64 developer environment" }
    return readBatchEnvironment(directory, base, vcvars)
}

/** Runs an MSVC activation script and parses the environment of the resulting command shell. */
private fun readBatchEnvironment(directory: Path, base: Map<String, String>, activation: Path): Map<String, String> {
    val setup = Files.createTempFile(directory, "activate-msvc-", ".cmd")
    try {
        require(activation.toString().none { it in "%!\r\n" }) { "Unsupported character in MSVC activation path" }
        setup.writeText("@call \"$activation\" >nul\r\n@if errorlevel 1 exit /b 1\r\n@set\r\n")
        return nativeRun(listOf("cmd.exe", "/d", "/c", setup.toString()), directory, base)
            .stdout.lineSequence().filter { line -> line.indexOf('=') > 0 }
            .associate { line -> line.substringBefore('=') to line.substringAfter('=') }
    } finally {
        setup.deleteIfExists()
    }
}

/** Captures the resolved compiler tools, target environment and identities used for provenance. */
internal data class NativeToolchain(
    val cargo: Path,
    val rustc: Path,
    val cc: Path,
    val env: Map<String, String>,
    val rustVersion: String,
    val cVersion: String,
    val linkedTools: Map<String, String>,
)

/** Discover the host C compiler environment without provisioning Rust. */
internal fun NativeSettings.cEnvironment(): Map<String, String> {
    tools.createDirectories()
    val base = if (runtime == NativeRuntime.WINDOWS) windowsEnvironment(tools, System.getenv(), msvcSetup) else System.getenv()
    return base.toMutableMap().apply {
        putNativeEnv("LC_ALL", "C")
        putNativeEnv("VSLANG", "1033")
    }
}

private object NativeToolInstallLock

/** Select pinned Rust and the matching host C compiler without requiring an IDE launch script. */
internal fun NativeSettings.toolsForHost(): NativeToolchain {
    val host = runtime
    val suffix = host.executableSuffix
    val env = cEnvironment().toMutableMap().apply {
        putNativeEnv("CARGO_HOME", cargoHome.toString())
        putNativeEnv("RUSTUP_TOOLCHAIN", pins.rustVersion)
    }
    val selected = nativeWhich("rustc$suffix", env)?.let { candidate ->
        val version = nativeRun(listOf(candidate.toString(), "--version", "--verbose"), root, env, check = false)
        val expected = version.code == 0 &&
            version.stdout.lineSequence().first().split(" ").getOrNull(1) == pins.rustVersion &&
            "host: ${host.triple}" in version.stdout.lineSequence()
        if (expected) {
            val sysroot = Path.of(nativeRun(listOf(candidate.toString(), "--print", "sysroot"), root, env).stdout.trim())
            require(sysroot.isAbsolute) { "Rust reported a relative sysroot" }
            sysroot
        } else null
    } ?: synchronized(NativeToolInstallLock) {
        FileChannel.open(tools.resolve("rust-install.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use {
            it.lock().use { provisionRust(host, env) }
        }
    }
    val rustc = selected.resolve("bin/rustc$suffix")
    val cargo = selected.resolve("bin/cargo$suffix")
    require(rustc.isRegularFile() && cargo.isRegularFile()) { "Pinned Rust must provide both rustc and Cargo" }
    val rustVersion = nativeRun(listOf(rustc.toString(), "--version", "--verbose"), root, env).stdout.trim()
    require(rustVersion.lineSequence().first().split(" ").getOrNull(1) == pins.rustVersion &&
        "host: ${host.triple}" in rustVersion.lineSequence()) { "Rust toolchain does not match the host and pinned version" }
    require(selected.resolve("lib/rustlib/${host.triple}/lib").listDirectoryEntries("libstd-*.rlib").isNotEmpty()) {
        "Pinned Rust standard library is incomplete"
    }
    val ccSelector = "CC_" + host.triple.replace('-', '_')
    val cc = nativeWhich(env.nativeEnvValue(ccSelector) ?: env.nativeEnvValue("CC")
        ?: if (host == NativeRuntime.WINDOWS) "cl.exe" else "cc", env)
        ?: error("The native C compiler is missing")
    val toolIdentities = mutableMapOf<String, String>()
    val cVersion = if (host == NativeRuntime.WINDOWS) {
        val linker = nativeWhich("link.exe", env)
        val resource = nativeWhich("rc.exe", env)
        require(cc.name.equals("cl.exe", ignoreCase = true) && linker != null && linker.parent == cc.parent && resource != null) {
            "Activate MSVC x64 with its Windows SDK"
        }
        for ((key, value) in mapOf("CARGO_TARGET_X86_64_PC_WINDOWS_MSVC_LINKER" to linker,
            "RC_PATH" to resource)) {
            require(env.nativeEnvValue(key).isNullOrEmpty() || env.nativeEnvValue(key) == value.toString()) {
                "Unexpected MSVC setting: $key"
            }
            env.putNativeEnv(key, value.toString())
        }
        for (key in listOf("CL", "_CL_", "LINK", "_LINK_")) {
            require(env.nativeEnvValue(key).isNullOrEmpty()) { "Unexpected MSVC setting: $key" }
        }
        toolIdentities["linkerExecutable"] = linker.toString()
        toolIdentities["linkerExecutableSha256"] = nativeDigest(linker)
        toolIdentities["resourceCompilerExecutable"] = resource.toString()
        toolIdentities["resourceCompilerExecutableSha256"] = nativeDigest(resource)
        val result = nativeRun(listOf(cc.toString(), "/?"), root, env, check = false)
        (result.stdout + result.stderr).lineSequence().singleOrNull { it.contains("Compiler Version") }
            ?.trim()?.also { require(it.endsWith(" for x64")) { "Expected the MSVC x64 compiler" } }
            ?: error("MSVC did not report an x64 compiler version")
    } else nativeRun(listOf(cc.toString(), "--version"), root, env).stdout.lineSequence().first()
    env.putNativeEnv("PATH", selected.resolve("bin").toString() + File.pathSeparator + env.nativeEnvValue("PATH"))
    env.putNativeEnv(ccSelector, cc.toString())
    return NativeToolchain(cargo, rustc, cc, env, rustVersion, cVersion, toolIdentities)
}

/** Obtains a checksum-pinned HTTPS file, reusing a verified cache entry and honoring offline mode. */
internal fun nativeDownload(url: String, expected: String, destination: Path, offline: Boolean): Path {
    require(url.startsWith("https://") && expected.matches(Regex("[a-f0-9]{64}")))
    if (destination.isRegularFile() && nativeDigest(destination) == expected) return destination
    require(!offline) { "Offline build is missing the pinned file $destination" }
    destination.parent.createDirectories()
    return retryDownload(destination.fileName.toString()) {
        val temporary = Files.createTempFile(destination.parent, "download-", ".partial")
        withNativeCleanup({ temporary.deleteIfExists() }) {
            downloadPinnedFile(url, temporary)
            check(nativeDigest(temporary) == expected) { "Incorrect SHA-256 for $url" }
            Files.move(temporary, destination, StandardCopyOption.REPLACE_EXISTING)
        }
    }
}

/** Reads an HTTPS response into a private scratch file and reports temporary network failures. */
private fun downloadPinnedFile(url: String, temporary: Path) {
    val connection = (URI.create(url).toURL().openConnection() as HttpsURLConnection).apply {
        connectTimeout = 60000
        readTimeout = 120000
    }
    try {
        val status = connection.responseCode
        if (isTransientDownloadStatus(status)) throw TransientDownloadException("HTTP $status downloading $url")
        check(status in 200..299) { "HTTP $status downloading $url" }
        connection.inputStream.use { input -> temporary.outputStream().use { input.copyTo(it) } }
    } catch (failure: IOException) {
        if (isTransientDownloadIoFailure(failure)) {
            throw TransientDownloadException("Connection failed downloading $url", failure)
        }
        throw failure
    } finally {
        connection.disconnect()
    }
}

/** Installs the Rust components named by the pinned release manifest for the matching host. */
private fun NativeSettings.provisionRust(host: NativeRuntime, env: Map<String, String>): Path {
    val manifest = nativeDownload("https://static.rust-lang.org/dist/channel-rust-${pins.rustVersion}.toml",
        pins.rustDistributionSha256, tools.resolve("downloads/channel-rust-${pins.rustVersion}.toml"), offline)
    val prefix = tools.resolve("rust-${pins.rustVersion}-${host.id}")
    for (component in listOf("rustc", "cargo", "rust-std")) {
        val header = "[pkg.$component.target.${host.triple}]"
        val records = manifest.readLines().dropWhile { it.trim() != header }.drop(1)
            .takeWhile { !it.trim().startsWith('[') }
        /** Reads one quoted download or checksum field from the selected Rust component record. */
        fun field(name: String) = records.single { it.trim().startsWith("$name = ") }
            .substringAfter('=').trim().removeSurrounding("\"")
        val checksum = field("xz_hash")
        val marker = prefix.resolve(".verified-$component")
        if (marker.isRegularFile() && marker.readText().trim() == checksum) continue
        val archive = nativeDownload(field("xz_url"), checksum,
            tools.resolve("downloads/$component-${host.triple}-${pins.rustVersion}.tar.xz"), offline)
        val staging = Files.createTempDirectory(tools, "extract-rust-")
        try {
            nativeRun(listOf("tar", "-xf", archive.toString(), "-C", staging.toString()), tools, env)
            val unpacked = staging.listDirectoryEntries().single()
            val name = unpacked.resolve("components").readLines().single()
            require(name in setOf(component, "$component-${host.triple}")) { "Unexpected Rust archive: $name" }
            nativeCopyTree(unpacked.resolve(name), prefix, setOf("manifest.in"))
            marker.writeText(checksum + "\n")
        } finally {
            nativeDeleteTree(staging)
        }
    }
    return prefix
}
