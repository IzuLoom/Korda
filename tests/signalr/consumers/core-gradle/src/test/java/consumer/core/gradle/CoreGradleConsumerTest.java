package consumer.core.gradle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.signalr.CancellationSource;
import io.github.izuloom.korda.signalr.CancellationToken;
import io.github.izuloom.korda.signalr.HubAccess;
import io.github.izuloom.korda.signalr.HubAudience;
import io.github.izuloom.korda.signalr.HubCall;
import io.github.izuloom.korda.signalr.HubCodec;
import io.github.izuloom.korda.signalr.HubCodecs;
import io.github.izuloom.korda.signalr.HubEndpoint;
import io.github.izuloom.korda.signalr.HubFailure;
import io.github.izuloom.korda.signalr.HubIdentity;
import io.github.izuloom.korda.signalr.ServerOptions;
import io.github.izuloom.korda.signalr.SignalRServer;
import io.github.izuloom.korda.signalr.spi.Exchange;
import io.github.izuloom.korda.signalr.spi.Format;
import io.github.izuloom.korda.signalr.spi.SocketListener;
import io.github.izuloom.korda.signalr.spi.SocketWriter;
import io.github.izuloom.korda.signalr.spi.TransportRequest;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;

/**
 * Standalone Gradle consumer verification suite for {@code io.github.izuloom.korda:signalr} covering
 * JDK 27 identity, sealed JAR provenance, absence of framework classes, compile-time generic checking,
 * runtime negative controls, cancellation semantics, and end-to-end JSON and MessagePack execution.
 */
public final class CoreGradleConsumerTest {
    /** Pattern extracting {@code connectionId} from a SignalR negotiate JSON payload. */
    private static final Pattern CONNECTION_ID_PATTERN = Pattern.compile("\"connectionId\":\"([^\"]+)\"");
    /** Pattern extracting {@code connectionToken} from a SignalR negotiate JSON payload. */
    private static final Pattern CONNECTION_TOKEN_PATTERN = Pattern.compile("\"connectionToken\":\"([^\"]+)\"");
    /** ASCII record separator byte terminating SignalR JSON handshake and hub frames. */
    private static final byte RECORD_SEPARATOR = 0x1E;

    /** Creates the standalone core Gradle consumer test instance. */
    public CoreGradleConsumerTest() {}

    /**
     * Verifies the runtime JVM is GA JDK 27 without preview flags, that {@link SignalRServer} loaded from
     * the expected sealed JAR inside the configured Gradle user home with matching SHA-256, and that
     * Spring, Servlet, WebSocket, Kotlin, and {@code signalr-spring} classes are absent from the classpath.
     *
     * @throws Exception if JAR inspection fails
     */
    @Test
    void verifiesGaJdk27SealedCoreOriginAndFrameworkAbsence() throws Exception {
        Runtime.Version version = Runtime.version();
        assertEquals(27, version.feature(), "Consumer tests must run on JDK 27");
        assertTrue(version.pre().isEmpty(), "Early-access JDK builds are forbidden: " + version);
        String runtimeVer = System.getProperty("java.runtime.version", version.toString());
        String lower = runtimeVer.toLowerCase(Locale.ROOT);
        assertFalse(lower.contains("-ea") || lower.contains("+ea") || lower.endsWith("ea"),
            "Rejected EA runtime version: " + runtimeVer);
        for (String arg : ManagementFactory.getRuntimeMXBean().getInputArguments()) {
            assertFalse(arg.contains("--enable-preview"), "--enable-preview is forbidden");
        }
        String expectedJava = System.getProperty("sr.expectedJava");
        if (expectedJava != null && !expectedJava.isBlank()) {
            String actualJava = System.getProperty("java.vendor", "") + " " + runtimeVer;
            assertEquals(expectedJava, actualJava, "Runtime JDK identity must match sealed manifest");
        }

        Path coreJar = resolveSealedCoreJar();
        String expectedVersion = System.getProperty("sr.version");
        if (expectedVersion != null && !expectedVersion.isBlank()) {
            assertEquals("signalr-" + expectedVersion + ".jar", coreJar.getFileName().toString());
        }
        String repoProp = System.getProperty("sr.repo");
        Path repoReal = (repoProp != null && !repoProp.isBlank()) ? Path.of(repoProp).toRealPath() : null;
        String gradleHome = System.getProperty("sr.gradleHome");
        Path homeReal = (gradleHome != null && !gradleHome.isBlank()) ? Path.of(gradleHome).toRealPath() : null;
        if (repoReal != null || homeReal != null) {
            boolean inSealedRepo = repoReal != null && coreJar.startsWith(repoReal);
            boolean inGradleHome = homeReal != null && coreJar.startsWith(homeReal);
            assertTrue(inSealedRepo || inGradleHome,
                "Expected SignalRServer JAR under sealed repo (" + repoReal + ") or Gradle home ("
                    + homeReal + "), got " + coreJar);
        }
        if (homeReal != null) {
            Class<?> jacksonVersion = Class.forName(
                "tools.jackson.core.json.PackageVersion", false, CoreGradleConsumerTest.class.getClassLoader());
            Path jacksonJar = resolveJarOf(jacksonVersion, "jackson-core");
            assertTrue(jacksonJar.startsWith(homeReal),
                "Expected transitive jackson-core JAR under Gradle home " + homeReal + ", got " + jacksonJar);
        }
        String actualSha256 = sha256Hex(coreJar);
        String expectedSha256 = System.getProperty("sr.expectedCoreSha256");
        if (expectedSha256 != null && !expectedSha256.isBlank()) {
            assertEquals(expectedSha256, actualSha256, "Sealed signalr JAR SHA-256 mismatch");
        }

        ClassLoader cl = CoreGradleConsumerTest.class.getClassLoader();
        for (String forbidden : List.of(
                "org.springframework.web.servlet.DispatcherServlet",
                "org.springframework.boot.SpringApplication",
                "jakarta.servlet.Servlet",
                "jakarta.websocket.server.ServerContainer",
                "kotlin.Unit",
                "io.github.izuloom.korda.signalr.spring.SignalRAutoConfiguration",
                "io.github.izuloom.korda.signalr.spring.SignalRMvcConfiguration")) {
            assertThrows(ClassNotFoundException.class, () -> Class.forName(forbidden, false, cl),
                "Core consumer classpath must exclude " + forbidden);
        }
    }

    /**
     * Compiles positive and negative Java snippets in-memory with {@code --release 27} against the
     * resolved {@code signalr} JAR, proving that pairing {@link HubCodecs#text()} with a handler returning
     * {@code CompletableFuture<Integer>} is rejected by the compiler.
     *
     * @throws Exception if locating the core JAR or invoking {@code javac} fails
     */
    @Test
    void rejectsGenericHandlerMismatchAtCompileTime() throws Exception {
        Path coreJar = resolveSealedCoreJar();
        Path outputDir = Files.createTempDirectory("core-gradle-javac-check");
        try {
            String validSource = """
                package probe;
                import io.github.izuloom.korda.signalr.*;
                import java.util.concurrent.CompletableFuture;
                public final class ValidRegistration {
                    public static HubEndpoint build(HubAccess access) {
                        return HubEndpoint.builder("/ok", access)
                            .method("Echo", a -> a.next(HubCodecs.text()), HubCodecs.text(),
                                (call, s) -> CompletableFuture.completedFuture(s))
                            .build();
                    }
                }
                """;
            CompileOutcome validOutcome = compileInMemory(
                coreJar, outputDir, "probe.ValidRegistration", validSource);
            assertTrue(validOutcome.succeeded(),
                "Positive control snippet should compile cleanly: " + validOutcome.errors());

            String mismatchSource = """
                package probe;
                import io.github.izuloom.korda.signalr.*;
                import java.util.concurrent.CompletableFuture;
                public final class InvalidRegistration {
                    public static HubEndpoint build(HubAccess access) {
                        return HubEndpoint.builder("/bad", access)
                            .method("Echo", a -> a.next(HubCodecs.text()), HubCodecs.text(),
                                (call, s) -> CompletableFuture.completedFuture(42))
                            .build();
                    }
                }
                """;
            CompileOutcome mismatchOutcome = compileInMemory(
                coreJar, outputDir, "probe.InvalidRegistration", mismatchSource);
            assertFalse(mismatchOutcome.succeeded(),
                "Generic handler mismatch (HubCodecs.text() vs CompletableFuture<Integer>) must fail compilation");
            assertFalse(mismatchOutcome.errors().isEmpty(), "Expected compiler diagnostic error for mismatch");
        } finally {
            deleteRecursively(outputDir);
        }
    }

    /**
     * Exercises synchronous runtime negative controls on the public core API: null arguments,
     * duplicate method registrations (including ASCII case folding), invalid paths, and invalid audiences.
     */
    @Test
    void enforcesRuntimeNegativeControls() {
        HubAccess allowAll = allowAllAccess();
        HubCodec<String> text = HubCodecs.text();

        assertThrows(NullPointerException.class, () -> HubEndpoint.builder(null, allowAll));
        assertThrows(NullPointerException.class, () -> HubEndpoint.builder("/chat", null));
        assertThrows(NullPointerException.class, () -> text.decode(null));
        assertThrows(NullPointerException.class, () -> text.encode(null));
        assertThrows(NullPointerException.class, () -> new HubAudience(null, Set.of(), Set.of()));
        assertThrows(NullPointerException.class,
            () -> new HubIdentity(true, null, "", "sub", Optional.empty(), Map.of(), Optional.empty()));

        ExecutorService appExec = Executors.newSingleThreadExecutor();
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            assertThrows(NullPointerException.class,
                () -> SignalRServer.create(null, ServerOptions.defaults(), appExec, scheduler));
            assertThrows(IllegalArgumentException.class,
                () -> SignalRServer.create(List.of(), ServerOptions.defaults(), appExec, scheduler));

            HubEndpoint.Builder dupBuilder = HubEndpoint.builder("/dup", allowAll)
                .method("Echo", a -> a.next(text), text, (call, s) -> CompletableFuture.completedFuture(s));
            assertThrows(IllegalArgumentException.class, () -> dupBuilder.method(
                "Echo", a -> a.next(text), text, (call, s) -> CompletableFuture.completedFuture(s)));
            assertThrows(IllegalArgumentException.class, () -> dupBuilder.action(
                "echo", a -> a.next(text), (call, s) -> CompletableFuture.completedFuture(null)));

            assertThrows(IllegalArgumentException.class, () -> HubEndpoint.builder("", allowAll));
            assertThrows(IllegalArgumentException.class, () -> HubEndpoint.builder("chat", allowAll));
            assertThrows(IllegalArgumentException.class, () -> HubEndpoint.builder("/chat/", allowAll));
            assertThrows(IllegalArgumentException.class, () -> HubEndpoint.builder("/bad path", allowAll));

            HubEndpoint base = HubEndpoint.builder("/chat", allowAll).build();
            HubEndpoint reserved = HubEndpoint.builder("/chat/negotiate", allowAll).build();
            assertThrows(IllegalArgumentException.class,
                () -> SignalRServer.create(List.of(base, reserved), ServerOptions.defaults(), appExec, scheduler));

            assertThrows(IllegalArgumentException.class,
                () -> new HubAudience(HubAudience.Kind.ALL, Set.of("id-1"), Set.of()));
            assertThrows(IllegalArgumentException.class,
                () -> new HubAudience(HubAudience.Kind.GROUPS, Set.of(), Set.of()));
            assertThrows(IllegalArgumentException.class,
                () -> new HubAudience(HubAudience.Kind.CONNECTIONS, Set.of(), Set.of()));
        } finally {
            appExec.shutdownNow();
            scheduler.shutdownNow();
        }
    }

    /**
     * Verifies {@link CancellationSource} and {@link CancellationToken} callback registration,
     * pre-cancel disposal, idempotency, immediate post-cancel notification, and live stream cancellation
     * triggered by a SignalR {@code CancelInvocation} frame.
     *
     * @throws Exception if the server stream exchange times out
     */
    @Test
    void exercisesCancellationSourceDisposalAndStreamCancellation() throws Exception {
        AtomicInteger firedA = new AtomicInteger();
        AtomicInteger firedB = new AtomicInteger();
        AtomicInteger firedC = new AtomicInteger();

        try (CancellationSource source = new CancellationSource()) {
            CancellationToken token = source.token();
            assertFalse(token.isCancelled());
            CancellationToken.Registration regA = token.onCancel(firedA::incrementAndGet);
            CancellationToken.Registration regB = token.onCancel(firedB::incrementAndGet);
            regB.close();
            regB.close();

            assertTrue(source.cancel());
            assertFalse(source.cancel());
            assertTrue(token.isCancelled());
            assertEquals(1, firedA.get());
            assertEquals(0, firedB.get());
            regA.close();

            CancellationToken.Registration regC = token.onCancel(firedC::incrementAndGet);
            assertEquals(1, firedC.get());
            regC.close();
        }

        ExecutorService appExec = Executors.newFixedThreadPool(2);
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        CountDownLatch streamStarted = new CountDownLatch(1);
        CountDownLatch callCancelled = new CountDownLatch(1);
        CountDownLatch subscriptionCancelled = new CountDownLatch(1);

        HubEndpoint streamEndpoint = HubEndpoint.builder("/stream", allowAllAccess())
            .stream("Hold", args -> Boolean.TRUE, HubCodecs.text(), (call, ignored) -> subscriber -> {
                call.cancellation().onCancel(callCancelled::countDown);
                subscriber.onSubscribe(new Flow.Subscription() {
                    private final AtomicBoolean sentFirst = new AtomicBoolean();

                    /**
                     * Emits one item upon initial demand and then awaits client cancellation.
                     *
                     * @param n requested item count
                     */
                    @Override
                    public void request(long n) {
                        if (n > 0 && sentFirst.compareAndSet(false, true)) {
                            subscriber.onNext("first-item");
                            streamStarted.countDown();
                        }
                    }

                    /**
                     * Signals that the server cancelled the downstream stream subscription.
                     */
                    @Override
                    public void cancel() {
                        subscriptionCancelled.countDown();
                    }
                });
            })
            .build();

        SignalRServer server = SignalRServer.create(
            List.of(streamEndpoint), ServerOptions.defaults(), appExec, scheduler);
        try {
            HubIdentity user = authenticatedChatIdentity();
            NegotiateResult neg = negotiate(server, "/stream", user);
            assertEquals(200, neg.status());

            ScriptedWs ws = openWebSocket(server, "/stream", neg.connectionToken(), user, "json");
            ws.sendText("{\"type\":4,\"invocationId\":\"s-1\",\"target\":\"Hold\",\"arguments\":[]}\u001E");
            String firstFrame = ws.awaitJsonFrame(5000);
            assertTrue(firstFrame.contains("\"type\":2") && firstFrame.contains("\"first-item\""),
                "Expected initial StreamItem frame, got: " + firstFrame);
            assertTrue(streamStarted.await(5, TimeUnit.SECONDS));

            ws.sendText("{\"type\":5,\"invocationId\":\"s-1\"}\u001E");
            assertTrue(callCancelled.await(5, TimeUnit.SECONDS), "Call cancellation token must fire");
            assertTrue(subscriptionCancelled.await(5, TimeUnit.SECONDS), "Stream subscription must cancel");
            String completionFrame = ws.awaitJsonFrame(5000);
            assertTrue(completionFrame.contains("\"type\":3") && completionFrame.contains("\"s-1\""),
                "Expected terminal Completion frame after CancelInvocation, got: " + completionFrame);

            ws.sendText("{\"type\":7}\u001E");
            ws.closeFromPeer(1000, "done");
            ws.exchangeStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        } finally {
            server.shutdown().toCompletableFuture().get(5, TimeUnit.SECONDS);
            appExec.shutdownNow();
            scheduler.shutdownNow();
        }
    }

    /**
     * Executes real JSON and MessagePack sessions against {@link CoreGradleExamples#chat()}, verifying
     * {@code Echo}, {@code Mirror}, {@link CoreGradleExamples#announce}, close frame settlement,
     * and {@link SignalRServer#shutdown()} rejecting subsequent exchanges with
     * {@link HubFailure.Code#DISCONNECTED}.
     *
     * @throws Exception if any protocol exchange or shutdown assertion fails
     */
    @Test
    void executesJsonAndMessagePackEchoMirrorCloseAndShutdown() throws Exception {
        verifyJsonSessionAndShutdown();
        verifyMessagePackSessionAndShutdown();
    }

    /**
     * Exercises JSON protocol {@code Echo}, {@code Mirror}, {@code announce}, close frame, and post-shutdown
     * rejection on a real {@link SignalRServer}.
     *
     * @throws Exception if any step fails
     */
    private static void verifyJsonSessionAndShutdown() throws Exception {
        ExecutorService appExec = Executors.newFixedThreadPool(2);
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        SignalRServer server = SignalRServer.create(
            List.of(CoreGradleExamples.chat()), ServerOptions.defaults(), appExec, scheduler);
        try {
            HubIdentity user = authenticatedChatIdentity();
            NegotiateResult neg = negotiate(server, "/chat", user);
            assertEquals(200, neg.status());
            assertNotNull(neg.connectionId());
            assertNotNull(neg.connectionToken());

            ScriptedWs ws = openWebSocket(server, "/chat", neg.connectionToken(), user, "json");

            // Echo
            ws.sendText("{\"type\":1,\"invocationId\":\"j-1\",\"target\":\"Echo\",\"arguments\":[\"hello-json\"]}\u001E");
            String echoReply = ws.awaitJsonFrame(5000);
            assertTrue(echoReply.contains("\"type\":3")
                && echoReply.contains("\"invocationId\":\"j-1\"")
                && echoReply.contains("\"result\":\"hello-json\""),
                "Unexpected JSON Echo reply: " + echoReply);

            // Mirror upload-to-stream
            ws.sendText("{\"type\":4,\"invocationId\":\"j-2\",\"target\":\"Mirror\",\"arguments\":[],\"streamIds\":[\"up-j1\"]}\u001E");
            ws.sendText("{\"type\":2,\"invocationId\":\"up-j1\",\"item\":\"alpha\"}\u001E");
            ws.sendText("{\"type\":2,\"invocationId\":\"up-j1\",\"item\":\"beta\"}\u001E");
            ws.sendText("{\"type\":3,\"invocationId\":\"up-j1\"}\u001E");

            String item1 = ws.awaitJsonFrame(5000);
            String item2 = ws.awaitJsonFrame(5000);
            String done = ws.awaitJsonFrame(5000);
            assertTrue(item1.contains("\"type\":2") && item1.contains("\"alpha\""), "Expected alpha: " + item1);
            assertTrue(item2.contains("\"type\":2") && item2.contains("\"beta\""), "Expected beta: " + item2);
            assertTrue(done.contains("\"type\":3") && done.contains("\"j-2\"") && !done.contains("\"error\""),
                "Expected clean Mirror completion: " + done);

            // Group announce example
            CoreGradleExamples.announce(server, neg.connectionId()).toCompletableFuture().get(5, TimeUnit.SECONDS);
            String notice = ws.awaitJsonFrame(5000);
            assertTrue(notice.contains("\"type\":1")
                && notice.contains("\"Notice\"")
                && notice.contains("\"ready\""),
                "Expected Notice invocation frame: " + notice);

            // Clean close frame
            ws.sendText("{\"type\":7}\u001E");
            ws.closeFromPeer(1000, "normal");
            ws.exchangeStage().toCompletableFuture().get(5, TimeUnit.SECONDS);

            // Shutdown and verify subsequent exchanges fail with DISCONNECTED
            server.shutdown().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertPostShutdownRejected(server, user);
        } finally {
            server.shutdown().toCompletableFuture().get(5, TimeUnit.SECONDS);
            appExec.shutdownNow();
            scheduler.shutdownNow();
        }
    }

    /**
     * Exercises MessagePack protocol {@code Echo}, {@code Mirror}, close frame, and post-shutdown
     * rejection on a real {@link SignalRServer}, proving transitive {@code msgpack-core:0.9.12} resolution.
     *
     * @throws Exception if any step fails
     */
    private static void verifyMessagePackSessionAndShutdown() throws Exception {
        ExecutorService appExec = Executors.newFixedThreadPool(2);
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        SignalRServer server = SignalRServer.create(
            List.of(CoreGradleExamples.chat()), ServerOptions.defaults(), appExec, scheduler);
        try {
            HubIdentity user = authenticatedChatIdentity();
            NegotiateResult neg = negotiate(server, "/chat", user);
            assertEquals(200, neg.status());

            ScriptedWs ws = openWebSocket(server, "/chat", neg.connectionToken(), user, "messagepack");

            // Echo via MessagePack: [1, {}, "mp-1", "Echo", ["hello-pack"]]
            ws.sendBinary(MsgPackCodec.frame(MsgPackCodec.invocation("mp-1", "Echo", List.of("hello-pack"))));
            List<Object> echoComp = ws.awaitMsgPackFrame(5000);
            assertEquals(3, echoComp.get(0));
            assertEquals("mp-1", echoComp.get(2));
            assertEquals(3, echoComp.get(3));
            assertEquals("hello-pack", echoComp.get(4));

            // Mirror via MessagePack: [4, {}, "mp-2", "Mirror", [], ["up-m1"]]
            ws.sendBinary(MsgPackCodec.frame(
                MsgPackCodec.streamInvocation("mp-2", "Mirror", List.of("up-m1"))));
            ws.sendBinary(MsgPackCodec.frame(MsgPackCodec.streamItem("up-m1", "one")));
            ws.sendBinary(MsgPackCodec.frame(MsgPackCodec.streamItem("up-m1", "two")));
            ws.sendBinary(MsgPackCodec.frame(MsgPackCodec.voidCompletion("up-m1")));

            List<Object> m1 = ws.awaitMsgPackFrame(5000);
            List<Object> m2 = ws.awaitMsgPackFrame(5000);
            List<Object> mEnd = ws.awaitMsgPackFrame(5000);
            assertEquals(List.of(2, Map.of(), "mp-2", "one"), m1);
            assertEquals(List.of(2, Map.of(), "mp-2", "two"), m2);
            assertEquals(3, mEnd.get(0));
            assertEquals("mp-2", mEnd.get(2));
            assertEquals(2, mEnd.get(3));

            // MessagePack Close frame: [7, null]
            ws.sendBinary(MsgPackCodec.frame(MsgPackCodec.closeFrame()));
            ws.closeFromPeer(1000, "normal");
            ws.exchangeStage().toCompletableFuture().get(5, TimeUnit.SECONDS);

            // Shutdown and verify subsequent exchanges fail with DISCONNECTED
            server.shutdown().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertPostShutdownRejected(server, user);
        } finally {
            server.shutdown().toCompletableFuture().get(5, TimeUnit.SECONDS);
            appExec.shutdownNow();
            scheduler.shutdownNow();
        }
    }

    /**
     * Asserts that dispatching a new exchange after {@link SignalRServer#shutdown()} fails with
     * {@link HubFailure} having {@link HubFailure.Code#DISCONNECTED}.
     *
     * @param server shut-down server
     * @param identity caller identity
     */
    private static void assertPostShutdownRejected(SignalRServer server, HubIdentity identity) {
        SimpleHttpExchange postShutdown = new SimpleHttpExchange(new TransportRequest(
            "POST", "HTTP/1.1", "/chat/negotiate",
            Map.of("negotiateversion", List.of("1")), Map.of(), true, false, identity));
        CompletionStage<Void> stage = server.handle(postShutdown);
        ExecutionException ex = assertThrows(ExecutionException.class,
            () -> stage.toCompletableFuture().get(5, TimeUnit.SECONDS));
        Throwable cause = ex.getCause();
        if (cause instanceof CompletionException ce && ce.getCause() != null) {
            cause = ce.getCause();
        }
        HubFailure failure = assertInstanceOf(HubFailure.class, cause);
        assertEquals(HubFailure.Code.DISCONNECTED, failure.code());
    }

    /**
     * Resolves the real JAR path backing {@link SignalRServer} via its {@link CodeSource}.
     *
     * @return canonical path to the loaded {@code signalr} JAR
     * @throws Exception if the code source is missing or not a file JAR
     */
    private static Path resolveSealedCoreJar() throws Exception {
        return resolveJarOf(SignalRServer.class, "SignalRServer");
    }

    /**
     * Resolves the real JAR path backing {@code type} via its {@link CodeSource}.
     *
     * @param type loaded class to inspect
     * @param label diagnostic label
     * @return canonical path to the backing JAR
     * @throws Exception if the code source is missing or not a file JAR
     */
    private static Path resolveJarOf(Class<?> type, String label) throws Exception {
        CodeSource cs = type.getProtectionDomain().getCodeSource();
        assertNotNull(cs, "Missing ProtectionDomain CodeSource for " + label);
        assertNotNull(cs.getLocation(), "Missing CodeSource location for " + label);
        URI uri = cs.getLocation().toURI();
        assertEquals("file", uri.getScheme(), "Expected file:// JAR origin for " + label);
        Path path = Path.of(uri).toRealPath();
        assertTrue(Files.isRegularFile(path) && path.getFileName().toString().endsWith(".jar"),
            "Expected " + label + " to load from a JAR file, got: " + path);
        return path;
    }

    /**
     * Computes lowercase SHA-256 hex digest of a regular file.
     *
     * @param file target file path
     * @return 64-character lowercase SHA-256 hex string
     * @throws Exception if reading or hashing fails
     */
    private static String sha256Hex(Path file) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] buf = new byte[8192];
        try (InputStream in = Files.newInputStream(file)) {
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (n > 0) {
                    md.update(buf, 0, n);
                }
            }
        }
        return HexFormat.of().formatHex(md.digest());
    }

    /**
     * Compiles a single Java source unit in memory with {@code --release 27} against {@code coreJar}.
     *
     * @param coreJar sealed core library JAR path
     * @param outputDir scratch directory for compiled output
     * @param binaryName fully qualified Java class name
     * @param source Java source text
     * @return compilation outcome with collected error diagnostics
     * @throws IOException if the file manager cannot be closed
     */
    private static CompileOutcome compileInMemory(
            Path coreJar, Path outputDir, String binaryName, String source) throws IOException {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler, "System JavaCompiler must be present on JDK 27");
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        try (StandardJavaFileManager fm = compiler.getStandardFileManager(
                diagnostics, Locale.ROOT, StandardCharsets.UTF_8)) {
            JavaFileObject unit = new InMemoryJavaSource(binaryName, source);
            List<String> options = List.of(
                "--release", "27",
                "-proc:none",
                "-classpath", coreJar.toString(),
                "-d", outputDir.toString()
            );
            Boolean ok = compiler.getTask(null, fm, diagnostics, options, null, List.of(unit)).call();
            List<String> errors = new ArrayList<>();
            for (Diagnostic<? extends JavaFileObject> d : diagnostics.getDiagnostics()) {
                if (d.getKind() == Diagnostic.Kind.ERROR) {
                    errors.add(d.getMessage(Locale.ROOT));
                }
            }
            return new CompileOutcome(Boolean.TRUE.equals(ok), List.copyOf(errors));
        }
    }

    /**
     * Recursively deletes a temporary scratch directory tree.
     *
     * @param root directory to remove
     * @throws IOException if deletion fails
     */
    private static void deleteRecursively(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (var stream = Files.walk(root)) {
            List<Path> paths = stream.sorted((a, b) -> b.compareTo(a)).toList();
            for (Path p : paths) {
                Files.deleteIfExists(p);
            }
        }
    }

    /**
     * Creates a permissive {@link HubAccess} policy for isolated control and cancellation tests.
     *
     * @return access policy permitting all connections and invocations
     */
    private static HubAccess allowAllAccess() {
        return new HubAccess() {
            /**
             * Permits every connection.
             *
             * @param path hub path
             * @param identity caller identity
             * @return {@code true}
             */
            @Override
            public boolean allowConnection(String path, HubIdentity identity) {
                return true;
            }

            /**
             * Permits every invocation.
             *
             * @param call active call context
             * @param target canonical target name
             * @return {@code true}
             */
            @Override
            public boolean allowInvocation(HubCall call, String target) {
                return true;
            }
        };
    }

    /**
     * Builds an authenticated {@link HubIdentity} holding the {@code chat} scope claim.
     *
     * @return verified authenticated identity with {@code scope: ["chat"]}
     */
    private static HubIdentity authenticatedChatIdentity() {
        return new HubIdentity(
            true,
            "https://issuer.consumer.test",
            "tenant-core",
            "subject-alice",
            Optional.of("user-alice"),
            Map.of("scope", List.of("chat")),
            Optional.of(Instant.now().plusSeconds(3600))
        );
    }

    /**
     * Executes an HTTP POST SignalR negotiate version 1 request against {@code server}.
     *
     * @param server target server
     * @param path hub path
     * @param identity caller identity
     * @return parsed negotiate response
     * @throws Exception if the exchange fails or times out
     */
    private static NegotiateResult negotiate(SignalRServer server, String path, HubIdentity identity)
            throws Exception {
        SimpleHttpExchange exchange = new SimpleHttpExchange(new TransportRequest(
            "POST", "HTTP/1.1", path + "/negotiate",
            Map.of("negotiateversion", List.of("1")), Map.of(), true, false, identity));
        server.handle(exchange).toCompletableFuture().get(5, TimeUnit.SECONDS);
        String body = exchange.bodyUtf8();
        Matcher idMatcher = CONNECTION_ID_PATTERN.matcher(body);
        Matcher tokenMatcher = CONNECTION_TOKEN_PATTERN.matcher(body);
        return new NegotiateResult(
            exchange.status(),
            idMatcher.find() ? idMatcher.group(1) : null,
            tokenMatcher.find() ? tokenMatcher.group(1) : null,
            body
        );
    }

    /**
     * Opens a scripted WebSocket connection on {@code server} and completes the SignalR protocol handshake.
     *
     * @param server target server
     * @param path hub path
     * @param token negotiated connection token
     * @param identity caller identity
     * @param protocol negotiated hub protocol ({@code json} or {@code messagepack})
     * @return connected scripted WebSocket client
     * @throws Exception if upgrade or handshake fails
     */
    private static ScriptedWs openWebSocket(
            SignalRServer server, String path, String token, HubIdentity identity, String protocol)
            throws Exception {
        ScriptedWs ws = new ScriptedWs();
        TransportRequest req = new TransportRequest(
            "GET", "HTTP/1.1", path, Map.of("id", List.of(token)), Map.of(), true, true, identity);
        ws.attachStage(server.handle(ws.exchange(req)));
        ws.awaitOpen(5000);
        ws.sendText("{\"protocol\":\"" + protocol + "\",\"version\":1}\u001E");
        String reply = ws.awaitHandshakeReply(5000);
        assertEquals("{}\u001E", reply, "Expected empty JSON handshake reply");
        return ws;
    }

    /**
     * Result of an in-memory {@code javac} compilation check.
     *
     * @param succeeded whether compilation succeeded
     * @param errors collected compiler error messages
     */
    private record CompileOutcome(boolean succeeded, List<String> errors) {}

    /**
     * Parsed outcome of an HTTP SignalR negotiate request.
     *
     * @param status HTTP status code
     * @param connectionId negotiated connection identifier
     * @param connectionToken negotiated connection token
     * @param body raw UTF-8 response body
     */
    private record NegotiateResult(int status, String connectionId, String connectionToken, String body) {}

    /** In-memory Java compilation source unit for negative generic verification. */
    private static final class InMemoryJavaSource extends SimpleJavaFileObject {
        /** Java source text. */
        private final String source;

        /**
         * Creates an in-memory source object for the given class name and code.
         *
         * @param binaryName fully qualified Java class name
         * @param source Java source text
         */
        private InMemoryJavaSource(String binaryName, String source) {
            super(URI.create("string:///" + binaryName.replace('.', '/') + Kind.SOURCE.extension), Kind.SOURCE);
            this.source = source;
        }

        /**
         * Returns the source code characters.
         *
         * @param ignoreEncodingErrors unused flag
         * @return source text
         */
        @Override
        public CharSequence getCharContent(boolean ignoreEncodingErrors) {
            return source;
        }
    }

    /** Minimal HTTP-only {@link Exchange} capturing response status and body bytes. */
    private static final class SimpleHttpExchange implements Exchange {
        /** Immutable transport request snapshot. */
        private final TransportRequest request;
        /** Captured response status code. */
        private final AtomicInteger status = new AtomicInteger(-1);
        /** Captured response body buffer. */
        private final ByteArrayOutputStream body = new ByteArrayOutputStream();
        /** Disconnect notification stage. */
        private final CompletableFuture<Void> disconnected = new CompletableFuture<>();

        /**
         * Creates an HTTP capture exchange for {@code request}.
         *
         * @param request immutable transport request snapshot
         */
        private SimpleHttpExchange(TransportRequest request) {
            this.request = request;
        }

        /**
         * Returns the captured HTTP status code.
         *
         * @return HTTP status code or {@code -1} if unset
         */
        private int status() {
            return status.get();
        }

        /**
         * Returns the accumulated response body decoded as UTF-8.
         *
         * @return UTF-8 response text
         */
        private String bodyUtf8() {
            synchronized (body) {
                return body.toString(StandardCharsets.UTF_8);
            }
        }

        /**
         * Returns the request snapshot.
         *
         * @return transport request
         */
        @Override
        public TransportRequest request() {
            return request;
        }

        /**
         * Returns an empty read-only body buffer.
         *
         * @param limit maximum allowed bytes
         * @return completed empty byte buffer stage
         */
        @Override
        public CompletionStage<ByteBuffer> readBody(int limit) {
            return CompletableFuture.completedStage(ByteBuffer.allocate(0).asReadOnlyBuffer());
        }

        /** Cancels input reading (no-op for empty request bodies). */
        @Override
        public void cancelRead() {}

        /**
         * Records response status and headers.
         *
         * @param code HTTP status code
         * @param headers response headers
         * @return completed stage
         */
        @Override
        public CompletionStage<Void> start(int code, Map<String, String> headers) {
            status.set(code);
            return CompletableFuture.completedStage(null);
        }

        /**
         * Appends response bytes to the captured body buffer.
         *
         * @param bytes outbound response bytes
         * @param flush whether a flush was requested
         * @return completed stage
         */
        @Override
        public CompletionStage<Void> write(ByteBuffer bytes, boolean flush) {
            ByteBuffer view = bytes.duplicate();
            byte[] copy = new byte[view.remaining()];
            view.get(copy);
            synchronized (body) {
                body.writeBytes(copy);
            }
            return CompletableFuture.completedStage(null);
        }

        /**
         * Rejects WebSocket upgrades on this HTTP-only exchange.
         *
         * @param listener unused socket listener
         * @return failed stage
         */
        @Override
        public CompletionStage<SocketWriter> upgrade(SocketListener listener) {
            return CompletableFuture.failedStage(new UnsupportedOperationException("HTTP-only exchange"));
        }

        /**
         * Returns the disconnect completion stage.
         *
         * @return disconnect stage
         */
        @Override
        public CompletionStage<Void> disconnected() {
            return disconnected;
        }

        /** Aborts the exchange by completing {@link #disconnected}. */
        @Override
        public void abort() {
            disconnected.complete(null);
        }
    }

    /** Public-SPI WebSocket client harness collecting server JSON and MessagePack frames. */
    private static final class ScriptedWs {
        /** Latch opened when the server calls {@link Exchange#upgrade}. */
        private final CompletableFuture<Void> opened = new CompletableFuture<>();
        /** Handshake reply accumulator completed on first {@code 0x1E}. */
        private final CompletableFuture<String> handshakeReply = new CompletableFuture<>();
        /** Decoded JSON text frames received after handshake (excluding pings). */
        private final BlockingQueue<String> jsonFrames = new LinkedBlockingQueue<>();
        /** Decoded MessagePack frames received after handshake (excluding pings). */
        private final BlockingQueue<List<Object>> msgPackFrames = new LinkedBlockingQueue<>();
        /** Partial buffer for text/handshake accumulation. */
        private final ByteArrayOutputStream textAcc = new ByteArrayOutputStream();
        /** Partial buffer for binary MessagePack frame accumulation. */
        private final ByteArrayOutputStream binAcc = new ByteArrayOutputStream();
        /** Server-supplied socket listener registered on upgrade. */
        private volatile SocketListener listener;
        /** Exchange lifecycle stage returned by {@link SignalRServer#handle}. */
        private volatile CompletionStage<Void> exchangeStage;
        /** Whether the opening JSON handshake response has been consumed. */
        private volatile boolean handshakeDone;

        /** Creates an unconnected scripted WebSocket harness. */
        private ScriptedWs() {}

        /**
         * Records the exchange completion stage returned by {@link SignalRServer#handle}.
         *
         * @param stage exchange stage
         */
        private void attachStage(CompletionStage<Void> stage) {
            this.exchangeStage = stage;
        }

        /**
         * Returns the exchange lifecycle stage.
         *
         * @return exchange stage
         */
        private CompletionStage<Void> exchangeStage() {
            return exchangeStage;
        }

        /**
         * Creates an {@link Exchange} bound to this scripted WebSocket.
         *
         * @param req WebSocket upgrade request snapshot
         * @return upgrade-capable exchange
         */
        private Exchange exchange(TransportRequest req) {
            SocketWriter writer = new SocketWriter() {
                /**
                 * Receives outbound server frames and splits them into handshake, JSON, or MessagePack frames.
                 *
                 * @param format WebSocket frame format
                 * @param bytes outbound payload bytes
                 * @return completed stage
                 */
                @Override
                public CompletionStage<Void> send(Format format, ByteBuffer bytes) {
                    ByteBuffer copyView = bytes.duplicate();
                    byte[] data = new byte[copyView.remaining()];
                    copyView.get(data);
                    onServerBytes(format, data);
                    return CompletableFuture.completedStage(null);
                }

                /**
                 * Handles server-initiated socket closure.
                 *
                 * @param code WebSocket close code
                 * @param reason close reason text
                 * @return completed stage
                 */
                @Override
                public CompletionStage<Void> close(int code, String reason) {
                    return CompletableFuture.completedStage(null);
                }
            };

            return new Exchange() {
                /**
                 * Returns the WebSocket upgrade request snapshot.
                 *
                 * @return transport request
                 */
                @Override
                public TransportRequest request() {
                    return req;
                }

                /**
                 * Returns an empty body buffer.
                 *
                 * @param limit byte limit
                 * @return empty buffer stage
                 */
                @Override
                public CompletionStage<ByteBuffer> readBody(int limit) {
                    return CompletableFuture.completedStage(ByteBuffer.allocate(0).asReadOnlyBuffer());
                }

                /** No-op input cancellation. */
                @Override
                public void cancelRead() {}

                /**
                 * Fails if the server unexpectedly rejects the WebSocket upgrade.
                 *
                 * @param status HTTP error status
                 * @param headers response headers
                 * @return completed stage
                 */
                @Override
                public CompletionStage<Void> start(int status, Map<String, String> headers) {
                    opened.completeExceptionally(new AssertionError("Unexpected pre-upgrade status " + status));
                    return CompletableFuture.completedStage(null);
                }

                /**
                 * Ignores HTTP response writes on a WebSocket exchange.
                 *
                 * @param bytes payload bytes
                 * @param flush flush flag
                 * @return completed stage
                 */
                @Override
                public CompletionStage<Void> write(ByteBuffer bytes, boolean flush) {
                    return CompletableFuture.completedStage(null);
                }

                /**
                 * Accepts the WebSocket upgrade synchronously and delivers {@link SocketListener#onOpen}.
                 *
                 * @param l server socket listener
                 * @return completed writer stage
                 */
                @Override
                public CompletionStage<SocketWriter> upgrade(SocketListener l) {
                    listener = l;
                    l.onOpen(writer);
                    opened.complete(null);
                    return CompletableFuture.completedStage(writer);
                }

                /**
                 * Returns an uncompleted disconnect stage.
                 *
                 * @return pending stage
                 */
                @Override
                public CompletionStage<Void> disconnected() {
                    return new CompletableFuture<>();
                }

                /** No-op abort handler. */
                @Override
                public void abort() {}
            };
        }

        /**
         * Processes raw bytes emitted by the server on the WebSocket writer.
         *
         * @param format frame format
         * @param data frame bytes
         */
        private synchronized void onServerBytes(Format format, byte[] data) {
            int offset = 0;
            if (!handshakeDone) {
                for (int i = 0; i < data.length; i++) {
                    textAcc.write(data[i]);
                    if (data[i] == RECORD_SEPARATOR) {
                        handshakeDone = true;
                        handshakeReply.complete(textAcc.toString(StandardCharsets.UTF_8));
                        textAcc.reset();
                        offset = i + 1;
                        break;
                    }
                }
                if (!handshakeDone || offset >= data.length) {
                    return;
                }
            }
            if (format == Format.TEXT) {
                for (int i = offset; i < data.length; i++) {
                    if (data[i] == RECORD_SEPARATOR) {
                        String frame = textAcc.toString(StandardCharsets.UTF_8);
                        textAcc.reset();
                        if (!frame.equals("{\"type\":6}")) {
                            jsonFrames.add(frame);
                        }
                    } else {
                        textAcc.write(data[i]);
                    }
                }
            } else {
                binAcc.write(data, offset, data.length - offset);
                drainMsgPackFrames();
            }
        }

        /** Decodes any complete length-prefixed MessagePack frames currently buffered in {@link #binAcc}. */
        private void drainMsgPackFrames() {
            byte[] buf = binAcc.toByteArray();
            int pos = 0;
            while (pos < buf.length) {
                int[] varInt = MsgPackCodec.tryReadVarInt(buf, pos);
                if (varInt == null) {
                    break;
                }
                int frameLen = varInt[0];
                int bodyStart = varInt[1];
                if (bodyStart + frameLen > buf.length) {
                    break;
                }
                List<Object> decoded = MsgPackCodec.decodeArray(buf, bodyStart, frameLen);
                pos = bodyStart + frameLen;
                if (!(decoded.size() == 1 && Integer.valueOf(6).equals(decoded.get(0)))) {
                    msgPackFrames.add(decoded);
                }
            }
            if (pos > 0) {
                binAcc.reset();
                binAcc.write(buf, pos, buf.length - pos);
            }
        }

        /**
         * Awaits WebSocket open completion.
         *
         * @param timeoutMs timeout in milliseconds
         * @throws Exception if open fails or times out
         */
        private void awaitOpen(long timeoutMs) throws Exception {
            opened.get(timeoutMs, TimeUnit.MILLISECONDS);
        }

        /**
         * Awaits the SignalR handshake response frame.
         *
         * @param timeoutMs timeout in milliseconds
         * @return handshake reply text including trailing {@code 0x1E}
         * @throws Exception if waiting fails or times out
         */
        private String awaitHandshakeReply(long timeoutMs) throws Exception {
            return handshakeReply.get(timeoutMs, TimeUnit.MILLISECONDS);
        }

        /**
         * Sends a complete UTF-8 text WebSocket message to the server.
         *
         * @param text UTF-8 text frame
         */
        private void sendText(String text) {
            listener.onFragment(Format.TEXT, ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8)), true);
        }

        /**
         * Sends a complete binary WebSocket message to the server.
         *
         * @param bytes binary frame bytes
         */
        private void sendBinary(byte[] bytes) {
            listener.onFragment(Format.BINARY, ByteBuffer.wrap(bytes), true);
        }

        /**
         * Delivers a peer WebSocket close callback to the server.
         *
         * @param code WebSocket close code
         * @param reason close reason text
         */
        private void closeFromPeer(int code, String reason) {
            listener.onClose(code, reason);
        }

        /**
         * Awaits the next non-Ping JSON hub message from the server.
         *
         * @param timeoutMs timeout in milliseconds
         * @return decoded JSON text frame without trailing {@code 0x1E}
         * @throws InterruptedException if interrupted while waiting
         */
        private String awaitJsonFrame(long timeoutMs) throws InterruptedException {
            String frame = jsonFrames.poll(timeoutMs, TimeUnit.MILLISECONDS);
            assertNotNull(frame, "Timed out waiting for server JSON frame");
            return frame;
        }

        /**
         * Awaits the next non-Ping MessagePack hub message from the server.
         *
         * @param timeoutMs timeout in milliseconds
         * @return decoded MessagePack array elements
         * @throws InterruptedException if interrupted while waiting
         */
        private List<Object> awaitMsgPackFrame(long timeoutMs) throws InterruptedException {
            List<Object> frame = msgPackFrames.poll(timeoutMs, TimeUnit.MILLISECONDS);
            assertNotNull(frame, "Timed out waiting for server MessagePack frame");
            return frame;
        }
    }

    /**
     * Minimal self-contained SignalR MessagePack wire encoder/decoder using only JDK types so the
     * consumer never compiles against {@code org.msgpack} or Korda internal classes.
     */
    private static final class MsgPackCodec {
        /** Prevents instantiation of this codec helper. */
        private MsgPackCodec() {}

        /**
         * Prepends a SignalR unsigned LEB128 VarInt length prefix to a MessagePack body.
         *
         * @param body unframed MessagePack body bytes
         * @return length-prefixed SignalR MessagePack frame
         */
        private static byte[] frame(byte[] body) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(body.length + 5);
            int len = body.length;
            do {
                int b = len & 0x7F;
                len >>>= 7;
                if (len != 0) {
                    b |= 0x80;
                }
                out.write(b);
            } while (len != 0);
            out.writeBytes(body);
            return out.toByteArray();
        }

        /**
         * Encodes a type 1 MessagePack Invocation array {@code [1, {}, invocationId, target, args]}.
         *
         * @param invocationId non-null invocation identifier
         * @param target hub target name
         * @param stringArgs string arguments
         * @return unframed MessagePack bytes
         */
        private static byte[] invocation(String invocationId, String target, List<String> stringArgs) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            out.write(0x95); // fixarray(5)
            out.write(0x01); // type = 1
            out.write(0x80); // empty headers map
            writeString(out, invocationId);
            writeString(out, target);
            out.write(0x90 | stringArgs.size());
            for (String arg : stringArgs) {
                writeString(out, arg);
            }
            return out.toByteArray();
        }

        /**
         * Encodes a type 4 MessagePack StreamInvocation array {@code [4, {}, invocationId, target, [], streamIds]}.
         *
         * @param invocationId non-null invocation identifier
         * @param target hub target name
         * @param streamIds client upload stream identifiers
         * @return unframed MessagePack bytes
         */
        private static byte[] streamInvocation(String invocationId, String target, List<String> streamIds) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            out.write(0x96); // fixarray(6)
            out.write(0x04); // type = 4
            out.write(0x80); // empty headers map
            writeString(out, invocationId);
            writeString(out, target);
            out.write(0x90); // empty args array
            out.write(0x90 | streamIds.size());
            for (String streamId : streamIds) {
                writeString(out, streamId);
            }
            return out.toByteArray();
        }

        /**
         * Encodes a type 2 MessagePack StreamItem array {@code [2, {}, invocationId, item]}.
         *
         * @param invocationId stream identifier
         * @param item string stream item
         * @return unframed MessagePack bytes
         */
        private static byte[] streamItem(String invocationId, String item) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            out.write(0x94); // fixarray(4)
            out.write(0x02); // type = 2
            out.write(0x80); // empty headers map
            writeString(out, invocationId);
            writeString(out, item);
            return out.toByteArray();
        }

        /**
         * Encodes a type 3 void Completion array {@code [3, {}, invocationId, 2]}.
         *
         * @param invocationId stream or invocation identifier
         * @return unframed MessagePack bytes
         */
        private static byte[] voidCompletion(String invocationId) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            out.write(0x94); // fixarray(4)
            out.write(0x03); // type = 3
            out.write(0x80); // empty headers map
            writeString(out, invocationId);
            out.write(0x02); // void resultKind = 2
            return out.toByteArray();
        }

        /**
         * Encodes a type 7 MessagePack Close array {@code [7, null]}.
         *
         * @return unframed MessagePack bytes
         */
        private static byte[] closeFrame() {
            return new byte[] {(byte) 0x92, 0x07, (byte) 0xC0};
        }

        /**
         * Writes a UTF-8 MessagePack string using fixstr or str8 encoding.
         *
         * @param out output buffer
         * @param value string to encode
         */
        private static void writeString(ByteArrayOutputStream out, String value) {
            byte[] utf8 = value.getBytes(StandardCharsets.UTF_8);
            if (utf8.length <= 31) {
                out.write(0xA0 | utf8.length);
            } else if (utf8.length <= 255) {
                out.write(0xD9);
                out.write(utf8.length);
            } else {
                throw new IllegalArgumentException("String too large for minimal test encoder: " + utf8.length);
            }
            out.writeBytes(utf8);
        }

        /**
         * Attempts to parse an unsigned LEB128 VarInt starting at {@code pos}.
         *
         * @param buf byte array
         * @param pos start offset
         * @return {@code [length, nextOffset]} or {@code null} if more bytes are needed
         */
        private static int[] tryReadVarInt(byte[] buf, int pos) {
            int value = 0;
            int shift = 0;
            int cursor = pos;
            while (cursor < buf.length) {
                int b = buf[cursor++] & 0xFF;
                value |= (b & 0x7F) << shift;
                if ((b & 0x80) == 0) {
                    return new int[] {value, cursor};
                }
                shift += 7;
                if (shift > 28) {
                    throw new IllegalStateException("Malformed MessagePack frame length VarInt");
                }
            }
            return null;
        }

        /**
         * Decodes a root MessagePack array from {@code buf[offset .. offset + len)}.
         *
         * @param buf source byte buffer
         * @param offset start offset
         * @param len body byte length
         * @return decoded element list
         */
        private static List<Object> decodeArray(byte[] buf, int offset, int len) {
            Cursor cursor = new Cursor(buf, offset, offset + len);
            Object root = readValue(cursor);
            if (!(root instanceof List<?> list)) {
                throw new IllegalStateException("Expected root MessagePack array, got: " + root);
            }
            return new ArrayList<>(list);
        }

        /**
         * Reads a single MessagePack value from {@code cursor}.
         *
         * @param cursor mutable buffer cursor
         * @return decoded Java value (Integer, String, Boolean, List, Map, or {@code null})
         */
        private static Object readValue(Cursor cursor) {
            int b = cursor.nextByte();
            if ((b & 0x80) == 0) {
                return b;
            }
            if ((b & 0xE0) == 0xA0) {
                return cursor.readString(b & 0x1F);
            }
            if ((b & 0xF0) == 0x90) {
                return readArrayElements(cursor, b & 0x0F);
            }
            if ((b & 0xF0) == 0x80) {
                return readMapEntries(cursor, b & 0x0F);
            }
            return switch (b) {
                case 0xC0 -> null;
                case 0xC2 -> Boolean.FALSE;
                case 0xC3 -> Boolean.TRUE;
                case 0xCC -> cursor.nextByte();
                case 0xD9 -> cursor.readString(cursor.nextByte());
                case 0xDA -> cursor.readString((cursor.nextByte() << 8) | cursor.nextByte());
                case 0xDC -> readArrayElements(cursor, (cursor.nextByte() << 8) | cursor.nextByte());
                case 0xDE -> readMapEntries(cursor, (cursor.nextByte() << 8) | cursor.nextByte());
                default -> throw new IllegalStateException("Unsupported MessagePack marker: 0x" + Integer.toHexString(b));
            };
        }

        /**
         * Reads {@code count} MessagePack array elements.
         *
         * @param cursor mutable cursor
         * @param count number of elements
         * @return list of decoded elements
         */
        private static List<Object> readArrayElements(Cursor cursor, int count) {
            List<Object> list = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                list.add(readValue(cursor));
            }
            return list;
        }

        /**
         * Reads {@code count} MessagePack map entries.
         *
         * @param cursor mutable cursor
         * @param count number of key-value pairs
         * @return map of decoded entries
         */
        private static Map<Object, Object> readMapEntries(Cursor cursor, int count) {
            Map<Object, Object> map = new LinkedHashMap<>(count);
            for (int i = 0; i < count; i++) {
                Object key = readValue(cursor);
                Object val = readValue(cursor);
                map.put(key, val);
            }
            return map;
        }

        /** Simple bounds-checked cursor over a byte array slice. */
        private static final class Cursor {
            /** Backing byte array. */
            private final byte[] data;
            /** Exclusive end index. */
            private final int end;
            /** Current read offset. */
            private int pos;

            /**
             * Creates a cursor over {@code data[start .. end)}.
             *
             * @param data backing byte array
             * @param start start index
             * @param end exclusive end index
             */
            private Cursor(byte[] data, int start, int end) {
                this.data = data;
                this.pos = start;
                this.end = end;
            }

            /**
             * Reads one unsigned byte.
             *
             * @return unsigned byte value in {@code 0..255}
             */
            private int nextByte() {
                if (pos >= end) {
                    throw new IllegalStateException("Unexpected end of MessagePack frame");
                }
                return data[pos++] & 0xFF;
            }

            /**
             * Reads a UTF-8 string of {@code len} bytes.
             *
             * @param len byte count
             * @return decoded UTF-8 string
             */
            private String readString(int len) {
                if (pos + len > end) {
                    throw new IllegalStateException("Truncated MessagePack string");
                }
                String s = new String(data, pos, len, StandardCharsets.UTF_8);
                pos += len;
                return s;
            }
        }
    }
}
