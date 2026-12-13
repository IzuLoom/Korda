package consumer

import io.github.izuloom.korda.mxc.*
import io.github.izuloom.korda.mxc.config.*
import io.github.izuloom.korda.mxc.dev.*
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.DigestInputStream
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat
import java.util.Optional
import java.util.concurrent.CompletionStage

/** Representative Kotlin interop checked by compilation alongside the complete API catalog. */
internal object KotlinUsage {
    /** Builds a bounded Bubblewrap request with a replacement environment. */
    fun request(): ContainerRequest = ContainerRequest.builder("/usr/bin/printf mxc")
        .containment(Containment.bubblewrap())
        .environment(Environment.replace(listOf(EnvironmentEntry("LANG", "C"))))
        .filesystem(FilesystemPolicy.builder().readonlyPaths(listOf(Path.of("/usr"))).build())
        .timeout(Duration.ofSeconds(5)).build()

    /** Executes the typed request and returns its captured standard output. */
    fun capture(): ByteArray = Mxc.create().use { client -> client.run(request()).stdout() }

    /** Returns an asynchronous execution observation and checks the separate cleanup stage. */
    fun observe(client: Mxc): CompletionStage<ExecutionResult> {
        val operation: MxcOperation<ExecutionResult> = client.runAsync(request())
        operation.cleanup().thenAccept { report -> check(report.nativeResourcesReleased()) }
        return operation.completion()
    }

    /** Uses a Kotlin consent callback to reject the native prompt. */
    fun consent(client: Mxc): ConsentActionOutcome = client.telemetry().requestConsent(
        ConsentPresenter { _: ConsentPrompt -> ConsentDecision.NO }, Optional.empty())

    /** Borrows the exact request API and executes the typed fixture through it. */
    fun dev(client: Mxc): ExecutionResult = MxcDev.attach(client).run(
        ExactRequest.from(request()), JsonOptions(false), CaptureOptions.defaults())

    /** Starts a PTY, observes an asynchronous resize and reads any cached terminal result. */
    fun pty(client: Mxc) = client.spawnPty(request(), PtySize(80, 24)).use { terminal ->
        terminal.resizeAsync(PtySize(100, 30)).completion()
        terminal.poll()
    }
}

/** Checks the loaded library identity and runtime queries of the isolated Kotlin consumer. */
fun main(arguments: Array<String>) {
    require(arguments.size == 3)
    Mxc.create().use { client ->
        val info = client.runtimeInfo()
        check(info.sdkVersion() == arguments[0] && info.runtimeId() == arguments[1])
        check(info.nativeVersion().matches(Regex("\\d+\\.\\d+\\.\\d+")) && Files.isRegularFile(info.libraryPath()))
        val hash = MessageDigest.getInstance("SHA-256")
        DigestInputStream(Files.newInputStream(info.libraryPath()), hash).use {
            it.transferTo(OutputStream.nullOutputStream())
        }
        check(HexFormat.of().formatHex(hash.digest()) == arguments[2])
        MxcDev.attach(client)
        client.availableBackends()
        client.platformSupport()
        client.telemetry().consentStatus()
        if (info.runtimeId() == "windows-x86_64") {
            check(info.libraryPath().fileName.toString() == "mxc_ffi.dll")
        }
        println("MXC_LOADED_LIBRARY ${info.libraryPath()}")
    }
}
