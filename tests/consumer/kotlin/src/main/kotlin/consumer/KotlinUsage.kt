package consumer

import io.github.izuloom.korda.mxc.*
import io.github.izuloom.korda.mxc.config.*
import io.github.izuloom.korda.mxc.dev.*
import java.nio.file.Path
import java.time.Duration
import java.util.Optional
import java.util.concurrent.CompletionStage

// Representative compile-only Kotlin interop in addition to every catalog member.
internal object KotlinUsage {
    fun request(): ContainerRequest = ContainerRequest.builder("/usr/bin/printf mxc")
        .containment(Containment.bubblewrap())
        .environment(Environment.replace(listOf(EnvironmentEntry("LANG", "C"))))
        .filesystem(FilesystemPolicy.builder().readonlyPaths(listOf(Path.of("/usr"))).build())
        .timeout(Duration.ofSeconds(5)).build()

    fun capture(): ByteArray = Mxc.create().use { client -> client.run(request()).stdout() }

    fun observe(client: Mxc): CompletionStage<ExecutionResult> {
        val operation: MxcOperation<ExecutionResult> = client.runAsync(request())
        operation.cleanup().thenAccept { report -> check(report.nativeResourcesReleased()) }
        return operation.completion()
    }

    fun consent(client: Mxc): ConsentActionOutcome = client.telemetry().requestConsent(
        ConsentPresenter { _: ConsentPrompt -> ConsentDecision.NO }, Optional.empty())

    fun dev(client: Mxc): ExecutionResult = MxcDev.attach(client).run(
        ExactRequest.from(request()), JsonOptions(false), CaptureOptions.defaults())

    fun pty(client: Mxc) = client.spawnPty(request(), PtySize(80, 24)).use { terminal ->
        terminal.resizeAsync(PtySize(100, 30)).completion()
        terminal.poll()
    }
}

// Invoked only by the independent consumer's matching-host runtime check.
fun main(arguments: Array<String>) {
    require(arguments.size == 2)
    Mxc.create().use { client ->
        val info = client.runtimeInfo()
        check(info.sdkVersion() == arguments[0] && info.runtimeId() == arguments[1])
        check(info.nativeVersion() == "1.1.0" && java.nio.file.Files.isRegularFile(info.libraryPath()))
        MxcDev.attach(client)
        client.availableBackends()
        client.platformSupport()
    }
}
