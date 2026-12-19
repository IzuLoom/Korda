import io.github.izuloom.korda.signalr.HubAccess
import io.github.izuloom.korda.signalr.HubCall
import io.github.izuloom.korda.signalr.HubCodecs
import io.github.izuloom.korda.signalr.HubEndpoint
import io.github.izuloom.korda.signalr.HubIdentity
import io.github.izuloom.korda.signalr.HubMethod
import io.github.izuloom.korda.signalr.HubValue
import io.github.izuloom.korda.signalr.ServerOptions
import io.github.izuloom.korda.signalr.SignalRServer
import io.github.izuloom.korda.signalr.spi.Exchange
import io.github.izuloom.korda.signalr.spi.Format
import io.github.izuloom.korda.signalr.spi.SocketListener
import io.github.izuloom.korda.signalr.spi.SocketWriter
import io.github.izuloom.korda.signalr.spi.TransportRequest
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.Locale
import java.util.Optional
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipFile

private const val RS = "\u001e"

private data class OutboundMessage(val format: Format, val payload: ByteArray)

private class InMemoryWsBridge(private val req: TransportRequest) : Exchange, SocketWriter {
    private val disconnectedFuture = CompletableFuture<Void>()
    private val outbound = LinkedBlockingQueue<OutboundMessage>()
    private val closed = AtomicBoolean(false)
    @Volatile
    private var listener: SocketListener? = null

    fun upgraded(): Boolean = listener != null

    fun sendText(text: String) {
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        checkNotNull(listener) { "WebSocket not upgraded" }
            .onFragment(Format.TEXT, ByteBuffer.wrap(bytes).asReadOnlyBuffer(), true)
    }

    fun peerClose(code: Int, reason: String) {
        if (closed.compareAndSet(false, true)) {
            listener?.onClose(code, reason)
            disconnectedFuture.complete(null)
        }
    }

    fun awaitTextFrame(): String {
        val msg = outbound.poll(5, TimeUnit.SECONDS)
            ?: error("Timed out waiting for outbound WebSocket message")
        check(msg.format == Format.TEXT) { "Expected TEXT frame, got ${msg.format}" }
        return String(msg.payload, StandardCharsets.UTF_8)
    }

    override fun request(): TransportRequest = req

    override fun readBody(limit: Int): CompletionStage<ByteBuffer> =
        CompletableFuture.failedFuture(IllegalStateException("WebSocket exchange has no HTTP body"))

    override fun cancelRead() {}

    override fun start(status: Int, headers: Map<String, String>): CompletionStage<Void> =
        CompletableFuture.completedFuture(null)

    override fun write(bytes: ByteBuffer, flush: Boolean): CompletionStage<Void> =
        CompletableFuture.completedFuture(null)

    override fun upgrade(listener: SocketListener): CompletionStage<SocketWriter> {
        this.listener = listener
        listener.onOpen(this)
        return CompletableFuture.completedFuture(this)
    }

    override fun disconnected(): CompletionStage<Void> = disconnectedFuture

    override fun abort() {
        closed.set(true)
        disconnectedFuture.complete(null)
    }

    override fun send(format: Format, bytes: ByteBuffer): CompletionStage<Void> {
        if (closed.get()) {
            return CompletableFuture.failedFuture(IOException("Socket closed"))
        }
        val view = bytes.asReadOnlyBuffer()
        val copy = ByteArray(view.remaining())
        view.get(copy)
        outbound.add(OutboundMessage(format, copy))
        return CompletableFuture.completedFuture(null)
    }

    override fun close(code: Int, reason: String): CompletionStage<Void> {
        closed.set(true)
        disconnectedFuture.complete(null)
        return CompletableFuture.completedFuture(null)
    }
}

private fun sha256Hex(path: Path): String {
    val digest = MessageDigest.getInstance("SHA-256")
    digest.update(Files.readAllBytes(path))
    return HexFormat.of().formatHex(digest.digest())
}

private fun verifyJarHasNoKotlinMetadata(jarPath: Path) {
    check(Files.isRegularFile(jarPath)) { "Expected sealed JAR file: $jarPath" }
    var classCount = 0
    ZipFile(jarPath.toFile()).use { zip ->
        val entries = zip.entries()
        while (entries.hasMoreElements()) {
            val name = entries.nextElement().name
            check(!name.startsWith("kotlin/")) { "Unexpected kotlin/ entry in $jarPath: $name" }
            check(!name.endsWith(".kotlin_module")) { "Unexpected .kotlin_module entry in $jarPath: $name" }
            if (name.endsWith(".class")) {
                classCount++
            }
        }
    }
    check(classCount > 0) { "Sealed JAR contained zero class files: $jarPath" }
}

fun main(args: Array<String>) {
    require(args.size == 6) {
        "Expected 6 args: [expectedVersion, expectedCoreSha256, expectedJava, localRepoDir, sealedCoreJarPath, sealedSpringJarPath]"
    }
    val expectedVersion = args[0].trim()
    val expectedCoreSha256 = args[1].trim().lowercase(Locale.ROOT)
    val expectedJava = args[2].trim()
    val localRepoDir = Path.of(args[3]).toRealPath()
    val sealedCoreJarPath = Path.of(args[4]).toRealPath()
    val sealedSpringJarPath = Path.of(args[5]).toRealPath()

    // 1. Verify GA JDK 27 runtime matches expectedJava
    val runtimeVersion = Runtime.version()
    check(runtimeVersion.feature() == 27) { "Expected JDK feature 27, got ${runtimeVersion.feature()}" }
    check(runtimeVersion.pre().isEmpty) { "Expected GA JDK 27 without pre-release tag: $runtimeVersion" }
    if (expectedJava.isNotEmpty()) {
        val actualFull = "${System.getProperty("java.vendor")} $runtimeVersion"
        if (' ' in expectedJava) {
            check(expectedJava == actualFull) { "Expected JDK '$expectedJava', got '$actualFull'" }
        } else {
            check(expectedJava == runtimeVersion.toString()) {
                "Expected JDK '$expectedJava', got '$runtimeVersion'"
            }
        }
    }

    // 2. Verify SignalRServer code source resolves inside localRepoDir with expected version and SHA-256
    val resolvedCoreJar = Path.of(SignalRServer::class.java.protectionDomain.codeSource.location.toURI()).toRealPath()
    check(resolvedCoreJar.startsWith(localRepoDir)) {
        "SignalRServer JAR must resolve inside $localRepoDir, got $resolvedCoreJar"
    }
    check(resolvedCoreJar.fileName.toString() == "signalr-$expectedVersion.jar") {
        "Unexpected core JAR name: ${resolvedCoreJar.fileName}"
    }
    val actualSha256 = sha256Hex(resolvedCoreJar)
    check(actualSha256 == expectedCoreSha256) {
        "Core JAR SHA-256 mismatch: expected $expectedCoreSha256, got $actualSha256"
    }

    // 3. Verify neither sealed JAR bundles kotlin/ or .kotlin_module entries
    verifyJarHasNoKotlinMetadata(sealedCoreJarPath)
    verifyJarHasNoKotlinMetadata(sealedSpringJarPath)

    // 4. Verify HubValue.Text("echo") and sealed interface permitted subclasses count == 8
    val textValue = HubValue.Text("echo")
    check(textValue.value == "echo") { "Unexpected HubValue.Text value: ${textValue.value}" }
    val permitted = HubValue::class.java.permittedSubclasses
    check(permitted != null && permitted.size == 8) {
        "Expected 8 HubValue permitted subclasses, got ${permitted?.size}"
    }

    // 5. Exercise Kotlin SAM conversion for HubMethod<String, String> directly and run chatExample(access) on SignalRServer
    val samMethod: HubMethod<String, String> = HubMethod { _, input ->
        CompletableFuture.completedFuture("sam:$input")
    }
    val access = object : HubAccess {
        override fun allowConnection(path: String, identity: HubIdentity): Boolean = identity.authenticated()
        override fun allowInvocation(call: HubCall, target: String): Boolean =
            call.identity().claims().getOrDefault("scope", listOf()).contains("chat")
    }
    val samEndpoint = HubEndpoint.builder("/sam", access)
        .method("SamEcho", { a -> a.next(HubCodecs.text()) }, HubCodecs.text(), samMethod)
        .build()

    val appExecutor = ThreadPoolExecutor(
        2,
        2,
        0L,
        TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(64),
        { r -> Thread(r, "kotlin-consumer-app").apply { isDaemon = true } }
    )
    val scheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "kotlin-consumer-sched").apply { isDaemon = true }
    }
    val server = SignalRServer.create(
        listOf(chatExample(access), samEndpoint),
        ServerOptions.defaults(),
        appExecutor,
        scheduler
    )
    try {
        val identity = HubIdentity(
            true,
            "https://issuer.example",
            "tenant-a",
            "kotlin-user",
            Optional.of("kotlin-user"),
            mapOf("scope" to listOf("chat")),
            Optional.empty()
        )

        // Drive chatExample(access) over in-memory SPI: JSON handshake + Echo("kotlin-27-ok") + Mirror upload item
        val chatBridge = InMemoryWsBridge(
            TransportRequest("GET", "HTTP/1.1", "/chat", emptyMap(), emptyMap(), true, true, identity)
        )
        server.handle(chatBridge)
        check(chatBridge.upgraded()) { "Expected /chat WebSocket upgrade" }

        chatBridge.sendText("""{"protocol":"json","version":1}$RS""")
        check(chatBridge.awaitTextFrame() == "{}$RS") { "Expected empty JSON handshake acknowledgement" }

        chatBridge.sendText("""{"type":1,"invocationId":"k1","target":"Echo","arguments":["kotlin-27-ok"]}$RS""")
        val echoReply = chatBridge.awaitTextFrame()
        check(echoReply.contains(""""invocationId":"k1"""") && echoReply.contains(""""result":"kotlin-27-ok"""")) {
            "Unexpected Echo reply: $echoReply"
        }

        chatBridge.sendText("""{"type":4,"invocationId":"m1","target":"Mirror","arguments":[],"streamIds":["u1"]}$RS""")
        chatBridge.sendText("""{"type":2,"invocationId":"u1","item":"mirror-kotlin"}$RS""")
        chatBridge.sendText("""{"type":3,"invocationId":"u1"}$RS""")

        val mirrorItem = chatBridge.awaitTextFrame()
        check(mirrorItem.contains(""""type":2""") && mirrorItem.contains(""""item":"mirror-kotlin"""")) {
            "Unexpected Mirror stream item: $mirrorItem"
        }
        val mirrorDone = chatBridge.awaitTextFrame()
        check(mirrorDone.contains(""""type":3""") && mirrorDone.contains(""""invocationId":"m1"""")) {
            "Unexpected Mirror completion: $mirrorDone"
        }
        chatBridge.peerClose(1000, "done")

        // Drive SAM-converted HubMethod<String, String> over /sam
        val samBridge = InMemoryWsBridge(
            TransportRequest("GET", "HTTP/1.1", "/sam", emptyMap(), emptyMap(), true, true, identity)
        )
        server.handle(samBridge)
        check(samBridge.upgraded()) { "Expected /sam WebSocket upgrade" }
        samBridge.sendText("""{"protocol":"json","version":1}$RS""")
        check(samBridge.awaitTextFrame() == "{}$RS")
        samBridge.sendText("""{"type":1,"invocationId":"s1","target":"SamEcho","arguments":["probe"]}$RS""")
        val samReply = samBridge.awaitTextFrame()
        check(samReply.contains(""""invocationId":"s1"""") && samReply.contains(""""result":"sam:probe"""")) {
            "Unexpected SAM Echo reply: $samReply"
        }
        samBridge.peerClose(1000, "done")

        server.shutdown().toCompletableFuture().get(10, TimeUnit.SECONDS)
    } finally {
        server.shutdown().toCompletableFuture().get(10, TimeUnit.SECONDS)
        appExecutor.shutdownNow()
        scheduler.shutdownNow()
    }

    println("KOTLIN_CONSUMER_OK")
}
