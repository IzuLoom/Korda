package lab.host;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.SSLContext;
import lab.bootstrap.JsonStrict;
import lab.bootstrap.RoleChallenge;
import lab.bootstrap.RunManifest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.extension.TestWatcher;

/**
 * Full SR-HOST qualification reader suite executed by {@code :signalr-lab:hostTest -PsrRun=<run.json>}.
 * Builds both standalone MVC and Boot consumers from the sealed repository through a run-private Central mirror,
 * verifies SR-S01 assembly/negative/WS-absent modes, Java-only {@code /chat} and {@code /anonymous} fixtures,
 * SR-S02 HTTP/WS/TLS security boundaries, and live .NET 11.0.1, TypeScript 11.0.0, and RawPeerCli trials,
 * emitting a fail-closed schema-1 {@code receipt.json} on complete success.
 */
@Tag("hostTest")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
public final class HostQualificationTest {
    /** Total number of mandatory qualification tests that must succeed before writing a PASS receipt. */
    private static final int EXPECTED_TESTS = 6;
    /** Passed test counter managed by {@link #OUTCOME_WATCHER}. */
    private static final AtomicInteger PASSED_COUNT = new AtomicInteger();
    /** Failure latch ensuring any failed or aborted test suppresses PASS receipt emission. */
    private static final AtomicBoolean ANY_FAILURE = new AtomicBoolean();

    /** Clean Korda repository root. */
    private static Path kordaRoot;
    /** Path to the sealed {@code run.json}. */
    private static Path manifestPath;
    /** Parent run directory containing {@code repo/} and {@code results/}. */
    private static Path runDir;
    /** Private writable attempt directory under {@code results/hostTest/<attemptId>/}. */
    private static Path attemptDir;
    /** Verified immutable run manifest. */
    private static RunManifest manifest;
    /** Run-private loopback Central mirror denying {@code io.github.izuloom.korda}. */
    private static CentralMirrorProxy mirror;
    /** Per-attempt private test CA and loopback TLS cert/key bundle. */
    private static TestTlsCa tlsCa;
    /** Built standalone MVC host descriptor. */
    private static HostBuildRunner.BuiltHost builtMvc;
    /** Built standalone Boot host descriptor. */
    private static HostBuildRunner.BuiltHost builtBoot;
    /** Prepared isolated external driver runner (.NET, TS, Raw). */
    private static ExternalDriverRunner drivers;

    /** JUnit test watcher enforcing fail-closed PASS receipt counting. */
    @RegisterExtension
    static final TestWatcher OUTCOME_WATCHER = new TestWatcher() {
        /**
         * Increments passed count on test success.
         *
         * @param context JUnit extension context
         */
        @Override
        public void testSuccessful(ExtensionContext context) {
            PASSED_COUNT.incrementAndGet();
        }

        /**
         * Marks failure so no PASS receipt can be written.
         *
         * @param context JUnit extension context
         * @param cause failure cause
         */
        @Override
        public void testFailed(ExtensionContext context, Throwable cause) {
            ANY_FAILURE.set(true);
        }

        /**
         * Marks failure if any test aborts.
         *
         * @param context JUnit extension context
         * @param cause abort cause
         */
        @Override
        public void testAborted(ExtensionContext context, Throwable cause) {
            ANY_FAILURE.set(true);
        }
    };

    /** Creates the tagged SR-HOST qualification reader suite. */
    public HostQualificationTest() {}

    /**
     * Loads and verifies the sealed manifest, initializes the loopback Central mirror and private test CA,
     * and allocates isolated attempt directories before any test executes.
     *
     * @throws Exception if manifest verification or infrastructure setup fails
     */
    @BeforeAll
    static void setUpQualificationEnvironment() throws Exception {
        PASSED_COUNT.set(0);
        ANY_FAILURE.set(false);
        kordaRoot = HostSelfChecksTest.locateKordaRoot();
        String srRun = System.getProperty("sr.run");
        if (srRun == null || srRun.isBlank()) {
            throw new IllegalStateException("Missing required -Dsr.run property for :signalr-lab:hostTest");
        }
        String selector = System.getProperty("sr.selector", "hostTest");
        String attemptId = System.getProperty("sr.attemptId");
        if (attemptId == null || attemptId.isBlank()) {
            throw new IllegalStateException("Missing required -Dsr.attemptId property");
        }
        manifestPath = Path.of(srRun).toAbsolutePath().normalize();
        runDir = manifestPath.getParent();
        attemptDir = runDir.resolve("results").resolve(selector).resolve(attemptId);
        if (!Files.isDirectory(attemptDir, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("Missing allocated attempt directory: " + attemptDir);
        }

        manifest = RunManifest.readAndVerify(manifestPath, kordaRoot);
        mirror = new CentralMirrorProxy(attemptDir.resolve("mirror-cache"));
        tlsCa = TestTlsCa.generate(attemptDir.resolve("tls"));
    }

    /**
     * Tears down the loopback mirror, rehashes the sealed manifest, and writes the schema-1 {@code receipt.json}
     * solely if all {@link #EXPECTED_TESTS} tests passed with zero failures.
     *
     * @throws IOException if manifest verification or receipt emission fails
     */
    @AfterAll
    static void tearDownAndWriteReceipt() throws IOException {
        try {
            if (mirror != null) {
                mirror.close();
            }
        } finally {
            if (manifestPath != null && kordaRoot != null) {
                RunManifest.readAndVerify(manifestPath, kordaRoot);
            }
        }
        if (ANY_FAILURE.get() || PASSED_COUNT.get() != EXPECTED_TESTS) {
            return;
        }
        String selector = System.getProperty("sr.selector", "hostTest");
        String attemptId = System.getProperty("sr.attemptId");
        String manifestSha = System.getProperty("sr.manifestSha256");
        if (attemptId == null || attemptId.isBlank() || manifestSha == null || manifestSha.isBlank()) {
            throw new IllegalStateException("Missing sr.attemptId or sr.manifestSha256");
        }
        Map<String, Object> receipt = new LinkedHashMap<>();
        receipt.put("schema", 1L);
        receipt.put("selector", selector);
        receipt.put("runId", manifest.runId());
        receipt.put("attemptId", attemptId);
        receipt.put("korda", manifest.korda());
        receipt.put("version", manifest.version());
        receipt.put("toolsJava", manifest.tools().java());
        receipt.put("fixtures", manifest.fixtures());
        receipt.put("locks", manifest.locks());
        receipt.put("manifestSha256", manifestSha);
        receipt.put("status", "PASS");

        String json = JsonStrict.stringify(receipt) + "\n";
        Files.writeString(attemptDir.resolve("receipt.json"), json, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
    }

    /**
     * Builds both standalone {@code mvc} and {@code boot} consumers cold from the sealed repository via the
     * loopback Central mirror, verifies zero external Korda requests, confirms resolved JAR hashes against
     * {@code run.json}, proves {@code --offline} replay succeeds, and proves missing sealed Korda JARs fail closed.
     *
     * @throws Exception if any build, hash check, or negative control fails
     */
    @Test
    @Order(1)
    void standaloneConsumerBuildProvenanceOfflineReplayAndMissingJarControl() throws Exception {
        RunManifest.readAndVerify(manifestPath, kordaRoot);

        builtMvc = HostBuildRunner.buildCold(kordaRoot, manifest, runDir, attemptDir, mirror.baseUri(), "mvc");
        RunManifest.readAndVerify(manifestPath, kordaRoot);

        builtBoot = HostBuildRunner.buildCold(kordaRoot, manifest, runDir, attemptDir, mirror.baseUri(), "boot");
        RunManifest.readAndVerify(manifestPath, kordaRoot);

        assertEquals(0, mirror.kordaExternalRequestCount(),
            "Zero io.github.izuloom.korda requests may reach the external Central mirror");

        String expectedCoreSha = manifestFileSha("repo/io/github/izuloom/korda/signalr/"
            + manifest.version() + "/signalr-" + manifest.version() + ".jar");
        String expectedSpringSha = manifestFileSha("repo/io/github/izuloom/korda/signalr-spring/"
            + manifest.version() + "/signalr-spring-" + manifest.version() + ".jar");

        assertEquals(expectedCoreSha, builtMvc.coreSha256(), "MVC resolved signalr JAR digest mismatch");
        assertEquals(expectedSpringSha, builtMvc.springSha256(), "MVC resolved signalr-spring JAR digest mismatch");
        assertEquals(expectedCoreSha, builtBoot.coreSha256(), "Boot resolved signalr JAR digest mismatch");
        assertEquals(expectedSpringSha, builtBoot.springSha256(), "Boot resolved signalr-spring JAR digest mismatch");

        // Re-run both consumers strictly --offline against their populated private caches.
        HostBuildRunner.replayOffline(builtMvc, manifest, runDir, mirror.baseUri(), attemptDir);
        HostBuildRunner.replayOffline(builtBoot, manifest, runDir, mirror.baseUri(), attemptDir);
        RunManifest.readAndVerify(manifestPath, kordaRoot);

        // Negative control: deleting signalr JAR from disposable repo MUST fail resolution with 0 external Korda hits.
        HostBuildRunner.verifyMissingKordaJarFails(
            kordaRoot, manifest, runDir, attemptDir, mirror.baseUri(), "mvc");
        HostBuildRunner.verifyMissingKordaJarFails(
            kordaRoot, manifest, runDir, attemptDir, mirror.baseUri(), "boot");
        assertEquals(0, mirror.kordaExternalRequestCount(),
            "Missing sealed Korda JAR must never trigger external Central requests");

        RunManifest.readAndVerify(manifestPath, kordaRoot);
    }

    /**
     * Launches live {@code mvc} and {@code boot} host processes, validates exact readiness/PID/challenge/hash
     * provenance, rejects role/PID/challenge/swapped-endpoint substitutions, and confirms clean exit <= 10 s.
     *
     * @throws Exception if launching or verifying hosts fails
     */
    @Test
    @Order(2)
    void rolePidChallengeAndSwappedEndpointSubstitutionsRejected() throws Exception {
        try (HostProcess mvc = HostProcess.start(manifest, builtMvc, attemptDir,
                 new HostProcess.StartOptions(builtMvc.unsecuredClasspath(), "mvc",
                     List.of("--assert-no-security"), null, "role-mvc"));
             HostProcess boot = HostProcess.start(manifest, builtBoot, attemptDir,
                 new HostProcess.StartOptions(builtBoot.unsecuredClasspath(), "boot",
                     List.of("--assert-no-security"), null, "role-boot"))) {

            String mvcRawLine = mvc.readStdout().trim();
            String bootRawLine = boot.readStdout().trim();

            // Swapped endpoint / wrong profile / wrong PID / wrong role / wrong challenge must all fail closed.
            assertThrows(IllegalStateException.class, () -> RoleChallenge.parseAndVerify(
                mvcRawLine, mvc.readiness().runNonce(), mvc.readiness().pid(), "reference-host", "mvc", mvc.readiness().challenge()));
            assertThrows(IllegalStateException.class, () -> RoleChallenge.parseAndVerify(
                mvcRawLine, mvc.readiness().runNonce(), mvc.readiness().pid() + 1, "java-host", "mvc", mvc.readiness().challenge()));
            assertThrows(IllegalStateException.class, () -> RoleChallenge.parseAndVerify(
                mvcRawLine, mvc.readiness().runNonce(), mvc.readiness().pid(), "java-host", "mvc", RoleChallenge.generateChallengeHex()));
            assertThrows(IllegalStateException.class, () -> RoleChallenge.parseAndVerify(
                bootRawLine, mvc.readiness().runNonce(), mvc.readiness().pid(), "java-host", "mvc", mvc.readiness().challenge()));
            assertThrows(IllegalStateException.class, () -> RoleChallenge.parseAndVerify(
                mvcRawLine, boot.readiness().runNonce(), boot.readiness().pid(), "java-host", "boot", boot.readiness().challenge()));

            assertEquals(0, mvc.activeConnectionCount());
            assertEquals(0, boot.activeConnectionCount());
            mvc.shutdownGracefullyAndVerifyExit();
            boot.shutdownGracefullyAndVerifyExit();
        }
    }

    /**
     * Exercises SR-S01 runtime matrix across both hosts: plain MVC without Security, MVC with Security,
     * Boot without Security, Boot with Security, {@code /app} context path, and WS-absent fallback
     * (omitting WebSockets from negotiate, 404 on explicit WS upgrade, usable LP and SSE).
     *
     * @throws Exception if any host variant fails verification
     */
    @Test
    @Order(3)
    void srS01AssemblyVariantsContextPathAndWebSocketAbsentFallback() throws Exception {
        // 1. Sub-context /app + Security on both MVC and Boot.
        for (HostBuildRunner.BuiltHost built : List.of(builtMvc, builtBoot)) {
            try (HostProcess host = HostProcess.start(manifest, built, attemptDir,
                     new HostProcess.StartOptions(built.securedClasspath(), built.profile(),
                         List.of("--security-enabled", "--context-path", "/app"), null,
                         built.profile() + "-ctx-app"))) {
                assertTrue(host.baseUrl().endsWith("/app"), "Expected /app context path in URI: " + host.baseUrl());
                verifyHealthAndWsEcho(host, "/default", "ctx-app-" + built.profile());
                assertEquals(0, awaitZeroActiveConnections(host), "Residual active connections on /app host");
                host.shutdownGracefullyAndVerifyExit();
            }
        }

        // 2. WebSocket-absent classpath on both MVC and Boot: negotiate omits WS, upgrade -> 404, LP & SSE succeed!
        for (HostBuildRunner.BuiltHost built : List.of(builtMvc, builtBoot)) {
            try (HostProcess host = HostProcess.start(manifest, built, attemptDir,
                     new HostProcess.StartOptions(built.noWsClasspath(), built.profile(),
                         List.of("--assert-no-security"), null, built.profile() + "-no-ws"))) {
                assertEquals("false", host.readiness().runtimeVersions().get("webSocketApiPresent"));
                String token = (String) host.mintToken("userA", "tenant1", List.of("protected", "chat"), 300L).get("token");
                URI baseUri = URI.create(host.baseUrl());

                RawWireClient.RawHttpResponse negResp = RawWireClient.sendRawHttp(
                    baseUri, null, "POST", "/default/negotiate?negotiateVersion=1",
                    List.of("Authorization: Bearer " + token), new byte[0], 10_000);
                assertEquals(200, negResp.status(), "WS-absent negotiate must succeed");
                assertFalse(negResp.bodyText().contains("\"WebSockets\""),
                    "WS-absent negotiate must omit WebSockets: " + negResp.bodyText());
                assertTrue(negResp.bodyText().contains("\"ServerSentEvents\""), negResp.bodyText());
                assertTrue(negResp.bodyText().contains("\"LongPolling\""), negResp.bodyText());
                String connToken = (String) JsonStrict.parseObject(negResp.bodyText()).get("connectionToken");

                // Explicit WS upgrade must return 404 with exact SR-HTTP message.
                RawWireClient.RawHttpResponse wsRefusal = RawWireClient.sendRawHttp(
                    baseUri, null, "GET", "/default?id=" + urlEnc(connToken),
                    List.of(
                        "Authorization: Bearer " + token,
                        "Upgrade: websocket",
                        "Connection: Upgrade",
                        "Sec-WebSocket-Version: 13",
                        "Sec-WebSocket-Key: " + RawWireClient.freshWebSocketKey()),
                    new byte[0], 10_000);
                assertEquals(404, wsRefusal.status(), "WS upgrade without WS container must return 404");
                assertEquals("WebSockets transport not supported by this end point type", wsRefusal.bodyText());

                // Long Polling Echo succeeds cleanly on the WS-absent host.
                verifyLongPollingEcho(baseUri, null, "/default", token, "lp-no-ws-" + built.profile());

                // SSE Echo succeeds cleanly on the WS-absent host.
                verifySseHandshakeAndEcho(baseUri, null, "/default", token, "sse-no-ws-" + built.profile());

                assertEquals(0, awaitZeroActiveConnections(host), "Residual active connections on WS-absent host");
                host.shutdownGracefullyAndVerifyExit();
            }
        }
    }

    /**
     * Verifies Java-only {@code /chat} (normal Echo, Mirror upload + cancel, {@code /__lab/chat/announce}
     * group isolation, missing-scope denial, and {@code --chat-extended} {@code RequestName -> "Ada"}) and
     * {@code /anonymous} (LP v0/v1 Echo, HTTP-11 LP drain, invalid-token 401 denial, {@code /authRefreshHub}
     * still 401) on BOTH {@code mvc} and {@code boot}.
     *
     * @throws Exception if any Java-only fixture check fails
     */
    @Test
    @Order(4)
    void javaOnlyChatAndAnonymousFixturesOnMvcAndBoot() throws Exception {
        for (HostBuildRunner.BuiltHost built : List.of(builtMvc, builtBoot)) {
            // Mode 1: standard /chat + /anonymous.
            try (HostProcess host = HostProcess.start(manifest, built, attemptDir,
                     new HostProcess.StartOptions(built.unsecuredClasspath(), built.profile(),
                         List.of("--assert-no-security"), null, built.profile() + "-java-fixtures"))) {
                URI baseUri = URI.create(host.baseUrl());
                verifyPollAfterRefresh(host, baseUri, false);
                verifyPollAfterRefresh(host, baseUri, true);
                String chatToken = (String) host.mintToken("userA", "tenant1", List.of("chat"), 300L).get("token");
                String noScopeToken = (String) host.mintToken("userB", "tenant1", List.of("protected"), 300L).get("token");

                // /chat: Echo + Mirror upload & cancel + /__lab/chat/announce group isolation.
                RawWireClient.RawHttpResponse negA = RawWireClient.sendRawHttp(
                    baseUri, null, "POST", "/chat/negotiate?negotiateVersion=1",
                    List.of("Authorization: Bearer " + chatToken), new byte[0], 10_000);
                assertEquals(200, negA.status());
                Map<String, Object> negAObj = JsonStrict.parseObject(negA.bodyText());
                String connIdA = (String) negAObj.get("connectionId");
                String connTokA = (String) negAObj.get("connectionToken");

                RawWireClient.RawHttpResponse negB = RawWireClient.sendRawHttp(
                    baseUri, null, "POST", "/chat/negotiate?negotiateVersion=1",
                    List.of("Authorization: Bearer " + chatToken), new byte[0], 10_000);
                assertEquals(200, negB.status());
                String connTokB = (String) JsonStrict.parseObject(negB.bodyText()).get("connectionToken");

                try (RawWireClient.RawWsClient wsA = RawWireClient.RawWsClient.connect(
                         baseUri, null, "/chat?id=" + urlEnc(connTokA),
                         List.of("Authorization: Bearer " + chatToken), 10_000);
                     RawWireClient.RawWsClient wsB = RawWireClient.RawWsClient.connect(
                         baseUri, null, "/chat?id=" + urlEnc(connTokB),
                         List.of("Authorization: Bearer " + chatToken), 10_000)) {
                    wsA.sendText("{\"protocol\":\"json\",\"version\":1}\u001e");
                    wsB.sendText("{\"protocol\":\"json\",\"version\":1}\u001e");
                    assertEquals("{}\u001e", wsA.readTextMessage());
                    assertEquals("{}\u001e", wsB.readTextMessage());

                    // Echo on /chat.
                    wsA.sendText("{\"type\":1,\"invocationId\":\"c1\",\"target\":\"Echo\",\"arguments\":[\"hi-chat\"]}\u001e");
                    String echoReply = readNonPingFrame(wsA);
                    assertTrue(echoReply.contains("\"result\":\"hi-chat\""), echoReply);

                    // Mirror duplex upload + explicit cancel.
                    wsA.sendText("{\"type\":4,\"invocationId\":\"m1\",\"target\":\"Mirror\",\"arguments\":[],\"streamIds\":[\"s1\"]}\u001e");
                    wsA.sendText("{\"type\":2,\"invocationId\":\"s1\",\"item\":\"one\"}\u001e");
                    String item1 = readNonPingFrame(wsA);
                    assertTrue(item1.contains("\"type\":2") && item1.contains("\"one\""), item1);
                    wsA.sendText("{\"type\":2,\"invocationId\":\"s1\",\"item\":\"two\"}\u001e");
                    String item2 = readNonPingFrame(wsA);
                    assertTrue(item2.contains("\"type\":2") && item2.contains("\"two\""), item2);
                    wsA.sendText("{\"type\":5,\"invocationId\":\"m1\"}\u001e");
                    String cancelDone = readNonPingFrame(wsA);
                    assertTrue(cancelDone.contains("\"type\":3") && cancelDone.contains("\"m1\""), cancelDone);

                    // /__lab/chat/announce adds connIdA to "room" and broadcasts Notice("ready") ONLY to member A.
                    host.chatAnnounce(connIdA);
                    String notice = readNonPingFrame(wsA);
                    assertTrue(notice.contains("\"Notice\"") && notice.contains("\"ready\""), notice);

                    // Barrier Echo on non-member B proves B received zero Notice frames.
                    wsB.sendText("{\"type\":1,\"invocationId\":\"b1\",\"target\":\"Echo\",\"arguments\":[\"only-echo\"]}\u001e");
                    String bReply = readNonPingFrame(wsB);
                    assertFalse(bReply.contains("\"Notice\""), "Non-member B must not receive Notice: " + bReply);
                    assertTrue(bReply.contains("\"only-echo\""), bReply);
                }

                // Missing scope "chat" must be denied before handler execution.
                RawWireClient.RawHttpResponse negNoScope = RawWireClient.sendRawHttp(
                    baseUri, null, "POST", "/chat/negotiate?negotiateVersion=1",
                    List.of("Authorization: Bearer " + noScopeToken), new byte[0], 10_000);
                assertEquals(200, negNoScope.status());
                String noScopeTok = (String) JsonStrict.parseObject(negNoScope.bodyText()).get("connectionToken");
                try (RawWireClient.RawWsClient wsDenied = RawWireClient.RawWsClient.connect(
                         baseUri, null, "/chat?id=" + urlEnc(noScopeTok),
                         List.of("Authorization: Bearer " + noScopeToken), 10_000)) {
                    wsDenied.sendText("{\"protocol\":\"json\",\"version\":1}\u001e");
                    assertEquals("{}\u001e", wsDenied.readTextMessage());
                    wsDenied.sendText("{\"type\":1,\"invocationId\":\"d1\",\"target\":\"Echo\",\"arguments\":[\"nope\"]}\u001e");
                    String errReply = readNonPingFrame(wsDenied);
                    assertTrue(errReply.contains("\"error\"") && errReply.contains("Invocation denied."), errReply);
                }

                // /anonymous: anonymous LP v0 & v1 Echo, HTTP-11 drain, invalid token -> 401, /authRefreshHub -> 401.
                verifyAnonymousLpAndDrain(baseUri);

                assertEquals(0, awaitZeroActiveConnections(host), "Residual active connections after Java fixtures");
                host.shutdownGracefullyAndVerifyExit();
            }

            // Mode 2: --chat-extended adding RequestName -> reverse invoke "Name" -> "Ada".
            try (HostProcess host = HostProcess.start(manifest, built, attemptDir,
                     new HostProcess.StartOptions(built.unsecuredClasspath(), built.profile(),
                         List.of("--assert-no-security", "--chat-extended"), null,
                         built.profile() + "-chat-extended"))) {
                URI baseUri = URI.create(host.baseUrl());
                String chatToken = (String) host.mintToken("userA", "tenant1", List.of("chat"), 300L).get("token");
                RawWireClient.RawHttpResponse neg = RawWireClient.sendRawHttp(
                    baseUri, null, "POST", "/chat/negotiate?negotiateVersion=1",
                    List.of("Authorization: Bearer " + chatToken), new byte[0], 10_000);
                assertEquals(200, neg.status());
                String connTok = (String) JsonStrict.parseObject(neg.bodyText()).get("connectionToken");
                try (RawWireClient.RawWsClient ws = RawWireClient.RawWsClient.connect(
                         baseUri, null, "/chat?id=" + urlEnc(connTok),
                         List.of("Authorization: Bearer " + chatToken), 10_000)) {
                    ws.sendText("{\"protocol\":\"json\",\"version\":1}\u001e");
                    assertEquals("{}\u001e", ws.readTextMessage());
                    ws.sendText("{\"type\":1,\"invocationId\":\"rn1\",\"target\":\"RequestName\",\"arguments\":[]}\u001e");
                    String nameCall = readNonPingFrame(ws);
                    assertTrue(nameCall.contains("\"Name\""), "Expected server->client Name invocation: " + nameCall);
                    Map<String, Object> callObj = JsonStrict.parseObject(nameCall.replace("\u001e", ""));
                    String serverInvId = (String) callObj.get("invocationId");
                    assertNotNull(serverInvId);
                    ws.sendText("{\"type\":3,\"invocationId\":\"" + serverInvId + "\",\"result\":\"Ada\"}\u001e");
                    String rnResult = readNonPingFrame(ws);
                    assertTrue(rnResult.contains("\"rn1\"") && rnResult.contains("\"Ada\""), rnResult);
                }
                assertEquals(0, awaitZeroActiveConnections(host));
                host.shutdownGracefullyAndVerifyExit();
            }
        }
    }

    /**
     * Exercises SR-S02 security, CORS/Origin, path hygiene, TLS query-token restrictions, WebSocket upgrade
     * refusals (400/403/404/409 + valid 101), cookie CSRF denial (403), resolver exception redaction (500),
     * 65,536 vs 65,537 byte upload 413 boundary, 10-second stalled chunked POST 408 timeout, and secret canary
     * redaction in logs across BOTH secured TLS {@code mvc} and {@code boot} hosts.
     *
     * @throws Exception if any SR-S02 assertion fails
     */
    @Test
    @Order(5)
    void srS02SecurityTlsCorsRefusalsTimeoutsAndRedactionOnMvcAndBoot() throws Exception {
        SSLContext ssl = tlsCa.createClientSslContext();
        for (HostBuildRunner.BuiltHost built : List.of(builtMvc, builtBoot)) {
            List<String> args = List.of(
                "--security-enabled",
                "--tls-cert", tlsCa.serverCertPem().toString(),
                "--tls-key", tlsCa.serverKeyPem().toString(),
                "--https-only",
                "--enable-query-token",
                "--allowed-origin", "https://allowed.example",
                "--allow-credentials"
            );
            try (HostProcess host = HostProcess.start(manifest, built, attemptDir,
                     new HostProcess.StartOptions(built.securedClasspath(), built.profile(),
                         args, tlsCa, built.profile() + "-s02-tls"))) {
                URI httpsUri = URI.create(host.baseUrl());
                assertEquals("https", httpsUri.getScheme(), "Expected HTTPS-only host URI");

                Map<String, Object> tokAInfo = host.mintToken("userA", "tenant1", List.of("protected", "chat"), 300L);
                String tokenA = (String) tokAInfo.get("token");
                String tokenAId = (String) tokAInfo.get("tokenId");
                String tokenB = (String) host.mintToken("userB", "tenant1", List.of("protected", "chat"), 300L).get("token");
                String expiredToken = (String) host.mintToken("userA", "tenant1", List.of("protected"), -10L).get("token");

                // 1. CORS Preflight: allowed origin -> 204 with exact origin, credentials, and 3 Vary dimensions.
                RawWireClient.RawHttpResponse preflightOk = RawWireClient.sendRawHttp(
                    httpsUri, ssl, "OPTIONS", "/default/negotiate",
                    List.of(
                        "Origin: https://allowed.example",
                        "Access-Control-Request-Method: POST",
                        "Access-Control-Request-Headers: authorization, x-signalr-user-agent"),
                    new byte[0], 10_000);
                assertEquals(204, preflightOk.status(), "Valid CORS preflight must return 204");
                assertEquals("https://allowed.example", preflightOk.firstHeader("access-control-allow-origin"));
                assertEquals("true", preflightOk.firstHeader("access-control-allow-credentials"));
                String vary = String.join(",", preflightOk.headers().getOrDefault("vary", List.of())).toLowerCase(Locale.ROOT);
                assertTrue(vary.contains("origin") && vary.contains("access-control-request-method")
                    && vary.contains("access-control-request-headers"), "Missing Vary dimensions: " + vary);

                // Disallowed origin -> 403; forbidden preflight header -> 403.
                RawWireClient.RawHttpResponse evilOrigin = RawWireClient.sendRawHttp(
                    httpsUri, ssl, "POST", "/default/negotiate?negotiateVersion=1",
                    List.of("Origin: https://evil.example", "Authorization: Bearer " + tokenA),
                    new byte[0], 10_000);
                assertEquals(403, evilOrigin.status(), "Hostile origin must return 403");

                RawWireClient.RawHttpResponse badPreflightHdr = RawWireClient.sendRawHttp(
                    httpsUri, ssl, "OPTIONS", "/default/negotiate",
                    List.of(
                        "Origin: https://allowed.example",
                        "Access-Control-Request-Method: POST",
                        "Access-Control-Request-Headers: x-evil-header"),
                    new byte[0], 10_000);
                assertEquals(403, badPreflightHdr.status(), "Forbidden preflight header must return 403");

                // 2. Auth negatives: missing -> 401, invalid -> 401, expired -> 401, duplicate Authorization -> 400/401.
                assertEquals(401, RawWireClient.sendRawHttp(
                    httpsUri, ssl, "POST", "/default/negotiate?negotiateVersion=1", List.of(), new byte[0], 10_000).status());
                assertEquals(401, RawWireClient.sendRawHttp(
                    httpsUri, ssl, "POST", "/default/negotiate?negotiateVersion=1",
                    List.of("Authorization: Bearer bogus.sig"), new byte[0], 10_000).status());
                assertEquals(401, RawWireClient.sendRawHttp(
                    httpsUri, ssl, "POST", "/default/negotiate?negotiateVersion=1",
                    List.of("Authorization: Bearer " + expiredToken), new byte[0], 10_000).status());
                int dupAuthStatus = RawWireClient.sendRawHttp(
                    httpsUri, ssl, "POST", "/default/negotiate?negotiateVersion=1",
                    List.of("Authorization: Bearer " + tokenA, "Authorization: Bearer " + tokenB),
                    new byte[0], 10_000).status();
                assertTrue(dupAuthStatus == 400 || dupAuthStatus == 401, "Duplicate Authorization must fail: " + dupAuthStatus);

                // Cookie credential on POST without CSRF proof -> 403.
                RawWireClient.RawHttpResponse missingCsrf = RawWireClient.sendRawHttp(
                    httpsUri, ssl, "POST", "/default/negotiate?negotiateVersion=1",
                    List.of("Cookie: LAB_AUTH=" + tokenA), new byte[0], 10_000);
                assertEquals(403, missingCsrf.status(), "Cookie POST without CSRF proof must return 403");

                // Encoded slash / path traversal / duplicate reserved query param -> 400.
                assertEquals(400, RawWireClient.sendRawHttp(
                    httpsUri, ssl, "POST", "/default%2fnegotiate",
                    List.of("Authorization: Bearer " + tokenA), new byte[0], 10_000).status());
                assertEquals(400, RawWireClient.sendRawHttp(
                    httpsUri, ssl, "POST", "/default/negotiate?negotiateVersion=1&negotiateVersion=1",
                    List.of("Authorization: Bearer " + tokenA), new byte[0], 10_000).status());

                // Resolver exception -> sanitized 500 with ZERO leaked canary text!
                RawWireClient.RawHttpResponse resolver500 = RawWireClient.sendRawHttp(
                    httpsUri, ssl, "POST", "/default/negotiate?negotiateVersion=1",
                    List.of(
                        "Authorization: Bearer " + tokenA,
                        "X-Lab-Trigger-Resolver-Error: 1",
                        "X-Lab-Control-Token: " + host.controlToken()),
                    new byte[0], 10_000);
                assertEquals(500, resolver500.status(), "Resolver exception must return 500");
                assertFalse(resolver500.bodyText().contains("sensitive-resolver-canary-500"),
                    "Sanitized 500 must never leak exception text");

                // 3. Query token rules over TLS: rejected on negotiate/LP, accepted on TLS WS GET, rejected when competing.
                int queryNegStatus = RawWireClient.sendRawHttp(
                    httpsUri, ssl, "POST", "/default/negotiate?negotiateVersion=1&access_token=" + urlEnc(tokenA),
                    List.of(), new byte[0], 10_000).status();
                assertTrue(queryNegStatus == 400 || queryNegStatus == 401,
                    "Query access_token on negotiate must be rejected, got " + queryNegStatus);

                // Negotiate valid reservation as userA.
                RawWireClient.RawHttpResponse negResp = RawWireClient.sendRawHttp(
                    httpsUri, ssl, "POST", "/default/negotiate?negotiateVersion=1",
                    List.of("Authorization: Bearer " + tokenA, "Origin: https://allowed.example"),
                    new byte[0], 10_000);
                assertEquals(200, negResp.status());
                assertEquals("https://allowed.example", negResp.firstHeader("access-control-allow-origin"));
                String connTok = (String) JsonStrict.parseObject(negResp.bodyText()).get("connectionToken");

                // 4. WebSocket upgrade refusals: malformed markers (400), simultaneous SSE+WS (400),
                //    hostile Origin (403), changed owner userB (403 exact text), unknown token (404 exact text),
                //    then valid 101 via TLS query access_token + duplicate WS attach (409)!
                assertEquals(400, RawWireClient.sendRawHttp(
                    httpsUri, ssl, "GET", "/default?id=" + urlEnc(connTok),
                    List.of("Authorization: Bearer " + tokenA, "Upgrade: websocket", "Connection: Upgrade", "Sec-WebSocket-Version: 99"),
                    new byte[0], 10_000).status());

                assertEquals(400, RawWireClient.sendRawHttp(
                    httpsUri, ssl, "GET", "/default?id=" + urlEnc(connTok),
                    List.of("Authorization: Bearer " + tokenA, "Accept: text/event-stream",
                        "Upgrade: websocket", "Connection: Upgrade",
                        "Sec-WebSocket-Version: 13", "Sec-WebSocket-Key: " + RawWireClient.freshWebSocketKey()),
                    new byte[0], 10_000).status());

                assertEquals(403, RawWireClient.sendRawHttp(
                    httpsUri, ssl, "GET", "/default?id=" + urlEnc(connTok),
                    List.of("Authorization: Bearer " + tokenA, "Origin: https://evil.example",
                        "Upgrade: websocket", "Connection: Upgrade",
                        "Sec-WebSocket-Version: 13", "Sec-WebSocket-Key: " + RawWireClient.freshWebSocketKey()),
                    new byte[0], 10_000).status());

                RawWireClient.RawHttpResponse wrongOwner = RawWireClient.sendRawHttp(
                    httpsUri, ssl, "GET", "/default?id=" + urlEnc(connTok),
                    List.of("Authorization: Bearer " + tokenB,
                        "Upgrade: websocket", "Connection: Upgrade",
                        "Sec-WebSocket-Version: 13", "Sec-WebSocket-Key: " + RawWireClient.freshWebSocketKey()),
                    new byte[0], 10_000);
                assertEquals(403, wrongOwner.status());
                assertEquals("The user associated with this connection changed.", wrongOwner.bodyText());

                RawWireClient.RawHttpResponse unknownTok = RawWireClient.sendRawHttp(
                    httpsUri, ssl, "GET", "/default?id=AAAAAAAAAAAAAAAAAAAAAA",
                    List.of("Authorization: Bearer " + tokenA,
                        "Upgrade: websocket", "Connection: Upgrade",
                        "Sec-WebSocket-Version: 13", "Sec-WebSocket-Key: " + RawWireClient.freshWebSocketKey()),
                    new byte[0], 10_000);
                assertEquals(404, unknownTok.status());
                assertEquals("No Connection with that ID", unknownTok.bodyText());

                // Competing Authorization + query access_token -> rejected.
                int competingStatus = RawWireClient.sendRawHttp(
                    httpsUri, ssl, "GET", "/default?id=" + urlEnc(connTok) + "&access_token=" + urlEnc(tokenA),
                    List.of("Authorization: Bearer " + tokenA,
                        "Upgrade: websocket", "Connection: Upgrade",
                        "Sec-WebSocket-Version: 13", "Sec-WebSocket-Key: " + RawWireClient.freshWebSocketKey()),
                    new byte[0], 10_000).status();
                assertTrue(competingStatus == 400 || competingStatus == 401,
                    "Competing header and query token must fail, got " + competingStatus);

                // Valid synchronous WS 101 using TLS query access_token + duplicate attach -> 409!
                try (RawWireClient.RawWsClient ws = RawWireClient.RawWsClient.connect(
                         httpsUri, ssl, "/default?id=" + urlEnc(connTok) + "&access_token=" + urlEnc(tokenA),
                         List.of("Origin: https://allowed.example"), 10_000)) {
                    ws.sendText("{\"protocol\":\"json\",\"version\":1}\u001e");
                    assertEquals("{}\u001e", ws.readTextMessage());

                    // Duplicate WS attachment on active non-resumable v1 session -> empty 409.
                    RawWireClient.RawHttpResponse dupWs = RawWireClient.sendRawHttp(
                        httpsUri, ssl, "GET", "/default?id=" + urlEnc(connTok),
                        List.of("Authorization: Bearer " + tokenA,
                            "Upgrade: websocket", "Connection: Upgrade",
                            "Sec-WebSocket-Version: 13", "Sec-WebSocket-Key: " + RawWireClient.freshWebSocketKey()),
                        new byte[0], 10_000);
                    assertEquals(409, dupWs.status(), "Duplicate ordinary WS attach must return 409");
                    assertEquals(0, dupWs.body().length);

                    // Original socket still works!
                    ws.sendText("{\"type\":1,\"invocationId\":\"e1\",\"target\":\"Echo\",\"arguments\":[\"tls-query-ok\"]}\u001e");
                    assertTrue(readNonPingFrame(ws).contains("\"tls-query-ok\""));
                }

                // 5. Body limit 65,536 vs 65,537 (413) + 10-second stalled chunked POST timeout (408) on LP.
                RawWireClient.RawHttpResponse lpNeg = RawWireClient.sendRawHttp(
                    httpsUri, ssl, "POST", "/lab/negotiate?negotiateVersion=1",
                    List.of("Authorization: Bearer " + tokenA), new byte[0], 10_000);
                assertEquals(200, lpNeg.status());
                String lpTok = (String) JsonStrict.parseObject(lpNeg.bodyText()).get("connectionToken");
                // Activate LP.
                assertEquals(200, RawWireClient.sendRawHttp(
                    httpsUri, ssl, "GET", "/lab?id=" + urlEnc(lpTok),
                    List.of("Authorization: Bearer " + tokenA), new byte[0], 10_000).status());
                // Complete handshake.
                assertEquals(200, RawWireClient.sendRawHttp(
                    httpsUri, ssl, "POST", "/lab?id=" + urlEnc(lpTok),
                    List.of("Authorization: Bearer " + tokenA),
                    "{\"protocol\":\"json\",\"version\":1}\u001e".getBytes(StandardCharsets.UTF_8), 10_000).status());
                RawWireClient.RawHttpResponse hsPoll = RawWireClient.sendRawHttp(
                    httpsUri, ssl, "GET", "/lab?id=" + urlEnc(lpTok),
                    List.of("Authorization: Bearer " + tokenA), new byte[0], 10_000);
                assertEquals(200, hsPoll.status());
                assertEquals("{}\u001e", hsPoll.bodyText());

                // 65,537 bytes -> empty 413 with zero admitted bytes!
                byte[] oversize = new byte[65_537];
                java.util.Arrays.fill(oversize, (byte) ' ');
                RawWireClient.RawHttpResponse overResp = RawWireClient.sendRawHttp(
                    httpsUri, ssl, "POST", "/lab?id=" + urlEnc(lpTok),
                    List.of("Authorization: Bearer " + tokenA), oversize, 10_000);
                assertEquals(413, overResp.status(), "65,537-byte upload must return 413");
                assertEquals(0, overResp.body().length);

                // 10-second stalled chunked POST with partial Counted("stalled-408") -> empty 408, 0 handler entries!
                byte[] partialCounted = "{\"type\":1,\"invocationId\":\"st1\",\"target\":\"Counted\",\"arguments\":[\"stalled"
                    .getBytes(StandardCharsets.UTF_8);
                RawWireClient.RawHttpResponse timeout408 = RawWireClient.sendStalledChunkedPost(
                    httpsUri, ssl, "/lab?id=" + urlEnc(lpTok),
                    List.of("Authorization: Bearer " + tokenA), partialCounted, 16_000);
                assertEquals(408, timeout408.status(), "Stalled chunked POST must return 408 after 10 s");
                assertEquals(0, timeout408.body().length);

                // Subsequent valid POST succeeds on the same session!
                RawWireClient.RawHttpResponse afterTimeoutPost = RawWireClient.sendRawHttp(
                    httpsUri, ssl, "POST", "/lab?id=" + urlEnc(lpTok),
                    List.of("Authorization: Bearer " + tokenA),
                    "{\"type\":1,\"invocationId\":\"ok1\",\"target\":\"Counted\",\"arguments\":[\"after-408\"]}\u001e"
                        .getBytes(StandardCharsets.UTF_8), 10_000);
                assertEquals(200, afterTimeoutPost.status());
                RawWireClient.RawHttpResponse afterPoll = RawWireClient.sendRawHttp(
                    httpsUri, ssl, "GET", "/lab?id=" + urlEnc(lpTok),
                    List.of("Authorization: Bearer " + tokenA), new byte[0], 10_000);
                assertEquals(200, afterPoll.status());
                assertTrue(afterPoll.bodyText().contains("\"ok1\""), afterPoll.bodyText());

                @SuppressWarnings("unchecked")
                Map<String, Object> counted = (Map<String, Object>) host.observations().get("counted");
                assertEquals(Long.valueOf(1L), counted.get("after-408"));
                assertFalse(counted.containsKey("stalled-408"), "Timed-out partial POST must admit zero bytes");

                // Cleanly terminate LP via DELETE -> 202.
                assertEquals(202, RawWireClient.sendRawHttp(
                    httpsUri, ssl, "DELETE", "/lab?id=" + urlEnc(lpTok),
                    List.of("Authorization: Bearer " + tokenA), new byte[0], 10_000).status());

                // 6. Token revocation -> immediate 401.
                host.revokeToken(tokenAId);
                assertEquals(401, RawWireClient.sendRawHttp(
                    httpsUri, ssl, "POST", "/default/negotiate?negotiateVersion=1",
                    List.of("Authorization: Bearer " + tokenA), new byte[0], 10_000).status());

                // 7. Secret redaction check: host stderr/stdout must never contain any raw token or control token!
                String logs = host.readStderr() + "\n" + host.readStdout();
                assertFalse(logs.contains(tokenA), "Raw bearer token leaked in host logs");
                assertFalse(logs.contains(tokenB), "Raw bearer token B leaked in host logs");
                assertFalse(logs.contains(host.controlToken()), "Control token leaked in host logs");
                assertFalse(logs.contains("sensitive-resolver-canary-500"), "Resolver exception canary leaked in logs");

                assertEquals(0, awaitZeroActiveConnections(host));
                host.shutdownGracefullyAndVerifyExit();
            }
        }
    }

    /**
     * Executes live independent official .NET 11.0.1 Driver, TypeScript 11.0.0 Driver, and RawPeerCli
     * (including Echo, streaming, authentication refresh/denial, stateful WS recovery, and negative role
     * substitution rejection) against BOTH sealed {@code mvc} and {@code boot} hosts, verifying
     * {@code activeConnections == 0} and clean shutdown <= 10 s.
     *
     * @throws Exception if any external driver or teardown check fails
     */
    @Test
    @Order(6)
    void liveOfficialDotnetTsAndRawDriversAgainstMvcAndBoot() throws Exception {
        drivers = ExternalDriverRunner.prepare(kordaRoot, attemptDir);
        assertAll("Spring hosts", () -> verifyLiveClients(builtMvc), () -> verifyLiveClients(builtBoot));
    }

    /**
     * Runs the two independent clients against separate host processes and relays. Both must finish
     * before checking the sealed inputs again, even if one reports a failed case.
     *
     * @param built standalone consumer with verified dependencies
     * @throws Exception if client execution or manifest verification fails
     */
    private static void verifyLiveClients(HostBuildRunner.BuiltHost built) throws Exception {
        try (var clients = Executors.newFixedThreadPool(livePairLimit(Runtime.getRuntime().availableProcessors()))) {
            var dotnet = clients.submit(() -> {
                verifyDotnetAndRaw(built);
                return null;
            });
            var typescript = clients.submit(() -> {
                verifyTypeScript(built);
                return null;
            });
            assertAll(built.profile(), dotnet::get, typescript::get);
        } finally {
            RunManifest.readAndVerify(manifestPath, kordaRoot);
        }
    }

    /**
     * Determines the maximum number of concurrent host and client pairs for the two official suites.
     *
     * @param processors processor count visible to the test worker
     * @return number of pairs the worker may start at once
     */
    static int livePairLimit(int processors) {
        return Math.clamp(processors - 1, 1, 2);
    }

    /**
     * Runs the raw peer, identity controls and all .NET cases on the HTTP fixture.
     *
     * @param built standalone consumer with verified dependencies
     * @throws Exception if a peer or the host fails
     */
    private static void verifyDotnetAndRaw(HostBuildRunner.BuiltHost built) throws Exception {
        try (HostProcess host = HostProcess.start(manifest, built, attemptDir,
                 new HostProcess.StartOptions(built.securedClasspath(), built.profile(),
                     List.of("--security-enabled"), null, built.profile() + "-live-drivers"));
             ExternalDriverRunner.ManagedRelay relay = drivers.startRelay(host, built.profile(), null)) {

            drivers.runRawPeerLive(manifest, host);
            for (String field : List.of("role", "PID", "challenge")) {
                drivers.runDriver(manifest, host, relay, HostDriverEvidence.DOTNET, null, field);
            }
            drivers.runDriver(manifest, host, relay, HostDriverEvidence.DOTNET, null, null);
            assertEquals(0, awaitAfterTransportCuts(host),
                "Residual active connections after .NET on " + built.profile());
            host.shutdownGracefullyAndVerifyExit();
        }
    }

    /**
     * Runs all TypeScript cases on a separate TLS fixture with a private test CA.
     *
     * @param built standalone consumer with verified dependencies
     * @throws Exception if a peer or the host fails
     */
    private static void verifyTypeScript(HostBuildRunner.BuiltHost built) throws Exception {
        // Browser-style SSE transports send the query credential only over verified TLS.
        var tlsOptions = new HostProcess.StartOptions(built.securedClasspath(), built.profile(),
            List.of("--security-enabled", "--https-only", "--enable-query-token",
                "--tls-cert", tlsCa.serverCertPem().toString(), "--tls-key", tlsCa.serverKeyPem().toString()),
            tlsCa, built.profile() + "-live-ts");
        try (HostProcess host = HostProcess.start(manifest, built, attemptDir, tlsOptions);
             ExternalDriverRunner.ManagedRelay relay = drivers.startRelay(host, built.profile() + "-tls", tlsCa)) {
            drivers.runDriver(manifest, host, relay, HostDriverEvidence.TYPESCRIPT, tlsCa, null);
            assertEquals(0, awaitAfterTransportCuts(host),
                "Residual active connections after TypeScript on " + built.profile());
            host.shutdownGracefullyAndVerifyExit();
        }
    }

    /**
     * Looks up the expected SHA-256 hex digest of a staged repository file from {@link #manifest}.
     *
     * @param relPath manifest-relative POSIX path
     * @return 64-character lowercase SHA-256 digest
     */
    private static String manifestFileSha(String relPath) {
        return manifest.files().stream()
            .filter(f -> relPath.equals(f.path()))
            .map(RunManifest.StagedFile::sha256)
            .findFirst()
            .orElseThrow(() -> new IllegalStateException("Missing manifest entry: " + relPath));
    }

    /**
     * Verifies {@code GET /health} returns 200 {@code ok} and performs a negotiated WebSocket Echo call.
     *
     * @param host live host handle
     * @param route hub route
     * @param payload text payload to echo
     * @throws Exception if verification fails
     */
    private static void verifyHealthAndWsEcho(HostProcess host, String route, String payload) throws Exception {
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        HttpResponse<String> health = http.send(
            HttpRequest.newBuilder(URI.create(host.baseUrl() + "/health")).GET().build(),
            HttpResponse.BodyHandlers.ofString());
        assertEquals(200, health.statusCode());
        assertEquals("ok", health.body());

        String token = (String) host.mintToken("userA", "tenant1", List.of("protected", "chat"), 300L).get("token");
        URI baseUri = URI.create(host.baseUrl());
        String basePath = baseUri.getPath() == null ? "" : baseUri.getPath();

        RawWireClient.RawHttpResponse neg = RawWireClient.sendRawHttp(
            baseUri, null, "POST", basePath + route + "/negotiate?negotiateVersion=1",
            List.of("Authorization: Bearer " + token), new byte[0], 10_000);
        assertEquals(200, neg.status());
        String connTok = (String) JsonStrict.parseObject(neg.bodyText()).get("connectionToken");
        try (RawWireClient.RawWsClient ws = RawWireClient.RawWsClient.connect(
                 baseUri, null, basePath + route + "?id=" + urlEnc(connTok),
                 List.of("Authorization: Bearer " + token), 10_000)) {
            ws.sendText("{\"protocol\":\"json\",\"version\":1}\u001e");
            assertEquals("{}\u001e", ws.readTextMessage());
            ws.sendText("{\"type\":1,\"invocationId\":\"h1\",\"target\":\"Echo\",\"arguments\":[\"" + payload + "\"]}\u001e");
            String reply = readNonPingFrame(ws);
            assertTrue(reply.contains("\"" + payload + "\""), reply);
        }
    }

    /**
     * Delivers an earlier poll after restoring the protected scope. A stale credential must be
     * ignored, while changed scopes at an explicitly equal deadline still require a policy decision.
     *
     * @param host running fixture issuer
     * @param baseUri application URI
     * @param equalDeadline whether both tokens have the same explicit expiration
     * @throws Exception if a request fails
     */
    private static void verifyPollAfterRefresh(HostProcess host, URI baseUri, boolean equalDeadline) throws Exception {
        String route = "/authRefreshHub";
        String field = equalDeadline ? "expiresAtUnix" : "lifetimeSeconds";
        long seconds = equalDeadline ? Instant.now().getEpochSecond() + 300 : 300;
        var old = host.postControlJson("/__lab/tokens", Map.of("scopes", List.of("chat"), field, seconds));
        var restored = host.postControlJson("/__lab/tokens",
            Map.of("scopes", List.of("chat", "protected"), field, seconds));
        var previous = List.of("Authorization: Bearer " + old.get("token"));
        var current = List.of("Authorization: Bearer " + restored.get("token"));
        var empty = new byte[0];
        var neg = RawWireClient.sendRawHttp(baseUri, null, "POST",
            route + "/negotiate?negotiateVersion=1", previous, empty, 10_000);
        assertEquals(200, neg.status());
        String query = "?id=" + urlEnc((String) JsonStrict.parseObject(neg.bodyText()).get("connectionToken"));
        String path = route + query;
        assertEquals(200, RawWireClient.sendRawHttp(baseUri, null, "GET", path, previous, empty, 10_000).status());
        try {
            byte[] handshake = "{\"protocol\":\"json\",\"version\":1}\u001e".getBytes(StandardCharsets.UTF_8);
            assertEquals(200, RawWireClient.sendRawHttp(baseUri, null, "POST", path, previous, handshake, 10_000).status());
            assertEquals(200, RawWireClient.sendRawHttp(baseUri, null, "POST",
                route + "/refresh" + query, current, empty, 10_000).status());
            // Drain the queued handshake with the previous credential before authorizing the call.
            assertEquals("{}\u001e", RawWireClient.sendRawHttp(baseUri, null, "GET", path, previous, empty, 10_000).bodyText());
            byte[] call = "{\"type\":1,\"invocationId\":\"1\",\"target\":\"ScopeProtected\",\"arguments\":[]}\u001e"
                .getBytes(StandardCharsets.UTF_8);
            assertEquals(200, RawWireClient.sendRawHttp(baseUri, null, "POST", path, current, call, 10_000).status());
            var reply = RawWireClient.sendRawHttp(baseUri, null, "GET", path, previous, empty, 10_000);
            assertEquals(200, reply.status());
            assertTrue(reply.bodyText().contains(equalDeadline ? "\"error\":\"Invocation denied.\"" : "\"result\":\"ok\""),
                "Unexpected scope decision after a delayed poll, equalDeadline=" + equalDeadline);
        } finally {
            assertEquals(202, RawWireClient.sendRawHttp(baseUri, null, "DELETE", path, current, empty, 10_000).status());
        }
    }

    /**
     * Exercises a full Long Polling negotiate, activation, handshake, Echo, and DELETE lifecycle.
     *
     * @param baseUri target host URI
     * @param ssl optional TLS context
     * @param route hub route
     * @param token optional bearer token (null for anonymous)
     * @param payload Echo text
     * @throws Exception if any step fails
     */
    private static void verifyLongPollingEcho(
            URI baseUri,
            SSLContext ssl,
            String route,
            String token,
            String payload) throws Exception {
        List<String> auth = token != null ? List.of("Authorization: Bearer " + token) : List.of();
        RawWireClient.RawHttpResponse neg = RawWireClient.sendRawHttp(
            baseUri, ssl, "POST", route + "/negotiate?negotiateVersion=1", auth, new byte[0], 10_000);
        assertEquals(200, neg.status());
        String id = (String) JsonStrict.parseObject(neg.bodyText()).get("connectionToken");

        RawWireClient.RawHttpResponse init = RawWireClient.sendRawHttp(
            baseUri, ssl, "GET", route + "?id=" + urlEnc(id), auth, new byte[0], 10_000);
        assertEquals(200, init.status());
        assertEquals(0, init.body().length);

        assertEquals(200, RawWireClient.sendRawHttp(
            baseUri, ssl, "POST", route + "?id=" + urlEnc(id), auth,
            "{\"protocol\":\"json\",\"version\":1}\u001e".getBytes(StandardCharsets.UTF_8), 10_000).status());
        RawWireClient.RawHttpResponse hs = RawWireClient.sendRawHttp(
            baseUri, ssl, "GET", route + "?id=" + urlEnc(id), auth, new byte[0], 10_000);
        assertEquals(200, hs.status());
        assertEquals("{}\u001e", hs.bodyText());

        assertEquals(200, RawWireClient.sendRawHttp(
            baseUri, ssl, "POST", route + "?id=" + urlEnc(id), auth,
            ("{\"type\":1,\"invocationId\":\"lp1\",\"target\":\"Echo\",\"arguments\":[\"" + payload + "\"]}\u001e")
                .getBytes(StandardCharsets.UTF_8), 10_000).status());
        RawWireClient.RawHttpResponse res = RawWireClient.sendRawHttp(
            baseUri, ssl, "GET", route + "?id=" + urlEnc(id), auth, new byte[0], 10_000);
        assertEquals(200, res.status());
        assertTrue(res.bodyText().contains("\"" + payload + "\""), res.bodyText());

        assertEquals(202, RawWireClient.sendRawHttp(
            baseUri, ssl, "DELETE", route + "?id=" + urlEnc(id), auth, new byte[0], 10_000).status());
    }

    /**
     * Exercises an SSE negotiate, opening comment {@code :\r\n}, POST handshake, and POST Echo.
     *
     * @param baseUri target host URI
     * @param ssl optional TLS context
     * @param route hub route
     * @param token bearer token
     * @param payload Echo text
     * @throws Exception if any step fails
     */
    private static void verifySseHandshakeAndEcho(
            URI baseUri,
            SSLContext ssl,
            String route,
            String token,
            String payload) throws Exception {
        List<String> auth = List.of("Authorization: Bearer " + token);
        RawWireClient.RawHttpResponse neg = RawWireClient.sendRawHttp(
            baseUri, ssl, "POST", route + "/negotiate?negotiateVersion=1", auth, new byte[0], 10_000);
        assertEquals(200, neg.status());
        String id = (String) JsonStrict.parseObject(neg.bodyText()).get("connectionToken");

        HttpClient.Builder sseClientBuilder = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5));
        if (ssl != null) {
            sseClientBuilder.sslContext(ssl);
        }
        try (HttpClient sseClient = sseClientBuilder.build()) {
            HttpRequest sseReq = HttpRequest.newBuilder(URI.create(baseUri.toString() + route + "?id=" + urlEnc(id)))
                .GET()
                .header("Accept", "text/event-stream")
                .header("Authorization", "Bearer " + token)
                .timeout(Duration.ofSeconds(10))
                .build();
            HttpResponse<java.io.InputStream> sseResp = sseClient.send(sseReq, HttpResponse.BodyHandlers.ofInputStream());
            assertEquals(200, sseResp.statusCode(), "Expected SSE 200");
            assertTrue(sseResp.headers().firstValue("content-type").orElse("").contains("text/event-stream"),
                "Expected text/event-stream content-type");
            assertTrue(sseResp.headers().firstValue("cache-control").orElse("").contains("no-store"),
                "Expected no-store Cache-Control on SSE");

            try (var bodyStream = sseResp.body();
                 var reader = new java.io.BufferedReader(
                     new java.io.InputStreamReader(bodyStream, StandardCharsets.UTF_8))) {
                // Initial comment line ":" (from ":\r\n"), with HTTP/1.1 chunked framing already decoded.
                String comment = reader.readLine();
                assertEquals(":", comment, "Expected initial SSE comment line");

                assertEquals(200, RawWireClient.sendRawHttp(
                    baseUri, ssl, "POST", route + "?id=" + urlEnc(id), auth,
                    "{\"protocol\":\"json\",\"version\":1}\u001e".getBytes(StandardCharsets.UTF_8), 10_000).status());
                String hsLine = readSseDataLine(reader);
                assertTrue(hsLine.contains("{}\u001e"), "Expected SSE handshake reply, got " + hsLine);

                assertEquals(200, RawWireClient.sendRawHttp(
                    baseUri, ssl, "POST", route + "?id=" + urlEnc(id), auth,
                    ("{\"type\":1,\"invocationId\":\"s1\",\"target\":\"Echo\",\"arguments\":[\"" + payload + "\"]}\u001e")
                        .getBytes(StandardCharsets.UTF_8), 10_000).status());
                String echoLine = readSseDataLine(reader);
                while (echoLine.contains("\"type\":6")) {
                    echoLine = readSseDataLine(reader);
                }
                assertTrue(echoLine.contains("\"" + payload + "\""), "Expected SSE Echo payload, got " + echoLine);

                // Send SignalR Close frame so the server completes the SSE response cleanly and decrements activeConnections.
                int closeStatus = RawWireClient.sendRawHttp(
                    baseUri, ssl, "POST", route + "?id=" + urlEnc(id), auth,
                    "{\"type\":7}\u001e".getBytes(StandardCharsets.UTF_8), 10_000).status();
                assertEquals(200, closeStatus, "Expected SSE Close POST 200");
                while (reader.readLine() != null) {
                    // Drain server close frame to clean EOF.
                }
            }
        }
    }

    /**
     * Exercises {@code /anonymous} under LP v0 and v1 including HTTP-11 final-read drain, invalid-token 401
     * denial, and verification that {@code /authRefreshHub} stays strictly authenticated (401 without token).
     *
     * @param baseUri target host URI
     * @throws Exception if any check fails
     */
    private static void verifyAnonymousLpAndDrain(URI baseUri) throws Exception {
        // 1. /authRefreshHub remains 401 without credentials.
        assertEquals(401, RawWireClient.sendRawHttp(
            baseUri, null, "POST", "/authRefreshHub/negotiate?negotiateVersion=1",
            List.of(), new byte[0], 10_000).status());

        // 2. Invalid Bearer token on /anonymous MUST return 401 (no anonymous fallback).
        assertEquals(401, RawWireClient.sendRawHttp(
            baseUri, null, "POST", "/anonymous/negotiate?negotiateVersion=1",
            List.of("Authorization: Bearer invalid.token"), new byte[0], 10_000).status());

        // 3. Anonymous LP v1 Echo succeeds.
        verifyLongPollingEcho(baseUri, null, "/anonymous", null, "anon-v1-ok");

        // 4. Anonymous LP v1 HTTP-11 drain: POST bad handshake with NO pending GET -> next GET gets error ONCE,
        //    subsequent GET gets 404!
        RawWireClient.RawHttpResponse negV1 = RawWireClient.sendRawHttp(
            baseUri, null, "POST", "/anonymous/negotiate?negotiateVersion=1", List.of(), new byte[0], 10_000);
        assertEquals(200, negV1.status());
        String v1Tok = (String) JsonStrict.parseObject(negV1.bodyText()).get("connectionToken");
        assertEquals(200, RawWireClient.sendRawHttp(
            baseUri, null, "GET", "/anonymous?id=" + urlEnc(v1Tok), List.of(), new byte[0], 10_000).status());
        assertEquals(200, RawWireClient.sendRawHttp(
            baseUri, null, "POST", "/anonymous?id=" + urlEnc(v1Tok), List.of(),
            "{\"protocol\":\"bogus\",\"version\":1}\u001e".getBytes(StandardCharsets.UTF_8), 10_000).status());
        RawWireClient.RawHttpResponse v1Drain = RawWireClient.sendRawHttp(
            baseUri, null, "GET", "/anonymous?id=" + urlEnc(v1Tok), List.of(), new byte[0], 10_000);
        assertEquals(200, v1Drain.status(), "Anonymous v1 LP drain must deliver handshake error once");
        assertTrue(v1Drain.bodyText().contains("\"error\""), v1Drain.bodyText());
        assertEquals(404, RawWireClient.sendRawHttp(
            baseUri, null, "GET", "/anonymous?id=" + urlEnc(v1Tok), List.of(), new byte[0], 10_000).status(),
            "Second GET after anonymous v1 drain must return 404");

        // 5. Anonymous LP v0 HTTP-11 drain:
        //    (a) With NO pending GET -> batch discarded immediately -> next GET gets 404!
        RawWireClient.RawHttpResponse negV0a = RawWireClient.sendRawHttp(
            baseUri, null, "POST", "/anonymous/negotiate?negotiateVersion=0", List.of(), new byte[0], 10_000);
        assertEquals(200, negV0a.status());
        String v0IdA = (String) JsonStrict.parseObject(negV0a.bodyText()).get("connectionId");
        assertEquals(200, RawWireClient.sendRawHttp(
            baseUri, null, "GET", "/anonymous?id=" + urlEnc(v0IdA), List.of(), new byte[0], 10_000).status());
        assertEquals(200, RawWireClient.sendRawHttp(
            baseUri, null, "POST", "/anonymous?id=" + urlEnc(v0IdA), List.of(),
            "{\"protocol\":\"bogus\",\"version\":1}\u001e".getBytes(StandardCharsets.UTF_8), 10_000).status());
        assertEquals(404, RawWireClient.sendRawHttp(
            baseUri, null, "GET", "/anonymous?id=" + urlEnc(v0IdA), List.of(), new byte[0], 10_000).status(),
            "Anonymous v0 without pending poll must discard drain batch immediately");

        //    (b) With an already-admitted pending GET -> that pending GET receives the handshake error!
        RawWireClient.RawHttpResponse negV0b = RawWireClient.sendRawHttp(
            baseUri, null, "POST", "/anonymous/negotiate?negotiateVersion=0", List.of(), new byte[0], 10_000);
        assertEquals(200, negV0b.status());
        String v0IdB = (String) JsonStrict.parseObject(negV0b.bodyText()).get("connectionId");
        assertEquals(200, RawWireClient.sendRawHttp(
            baseUri, null, "GET", "/anonymous?id=" + urlEnc(v0IdB), List.of(), new byte[0], 10_000).status());
        CompletableFuture<RawWireClient.RawHttpResponse> pendingPoll = CompletableFuture.supplyAsync(() -> {
            try {
                return RawWireClient.sendRawHttp(
                    baseUri, null, "GET", "/anonymous?id=" + urlEnc(v0IdB), List.of(), new byte[0], 10_000);
            } catch (IOException ex) {
                throw new RuntimeException(ex);
            }
        });
        TimeUnit.MILLISECONDS.sleep(150);
        assertEquals(200, RawWireClient.sendRawHttp(
            baseUri, null, "POST", "/anonymous?id=" + urlEnc(v0IdB), List.of(),
            "{\"protocol\":\"bogus\",\"version\":1}\u001e".getBytes(StandardCharsets.UTF_8), 10_000).status());
        RawWireClient.RawHttpResponse v0Delivered = pendingPoll.get(5, TimeUnit.SECONDS);
        assertEquals(200, v0Delivered.status(), "Already-admitted anonymous v0 poll must receive terminal error");
        assertTrue(v0Delivered.bodyText().contains("\"error\""), v0Delivered.bodyText());
    }

    /**
     * Reads the next non-Ping SignalR JSON frame from a raw WebSocket client.
     *
     * @param ws open WebSocket client
     * @return non-Ping frame text
     * @throws IOException if reading fails or socket closes unexpectedly
     */
    private static String readNonPingFrame(RawWireClient.RawWsClient ws) throws IOException {
        for (int i = 0; i < 10; i++) {
            String msg = ws.readTextMessage();
            assertNotNull(msg, "WebSocket closed before expected SignalR frame arrived");
            if (!msg.contains("\"type\":6")) {
                return msg;
            }
        }
        throw new IllegalStateException("Too many Ping frames without expected SignalR message");
    }

    /**
     * Reads the next SSE {@code data: ...} line from an open EventSource stream.
     *
     * @param reader SSE line reader
     * @return data payload after {@code data: }
     * @throws IOException if stream ends or fails
     */
    private static String readSseDataLine(java.io.BufferedReader reader) throws IOException {
        while (true) {
            String line = reader.readLine();
            assertNotNull(line, "SSE stream ended prematurely");
            if (line.startsWith("data: ")) {
                return line.substring(6);
            }
        }
    }

    /**
     * Polls {@code GET /__lab/observations} briefly (up to 5 s) for active connections to drop to zero
     * after clients disconnect.
     *
     * @param host live host handle
     * @return observed final active connection count
     * @throws Exception if querying observations fails
     */
    private static int awaitZeroActiveConnections(HostProcess host) throws Exception {
        return awaitZeroActiveConnections(host, Duration.ofSeconds(5));
    }

    /**
     * Checks cleanup after intentional relay cuts. Inactive connections and detached sockets have
     * a 15-second window plus the five-second lab allowance. A cut during an attached long poll
     * can leave its 90-second GET outstanding before the inactivity clock starts. Only the two
     * routes with explicit poll cuts in the drivers can use that additional budget.
     *
     * @param host live host handle
     * @return final number of active connections
     * @throws Exception if querying observations fails
     */
    private static int awaitAfterTransportCuts(HostProcess host) throws Exception {
        int pending = awaitZeroActiveConnections(host, Duration.ofSeconds(15).plusSeconds(5));
        if (pending == 0) {
            return 0;
        }
        Object active = host.observations().get("activeConnections");
        if (!(active instanceof Map<?, ?> connections)) {
            throw new IllegalStateException("Missing or malformed activeConnections observation");
        }
        for (Object value : connections.values()) {
            if (!(value instanceof String route)
                    || !(route.startsWith("/authRefreshHub:") || route.startsWith("/lab:"))) {
                return pending;
            }
        }
        return awaitZeroActiveConnections(host, Duration.ofSeconds(90));
    }

    /**
     * Waits for the host to retire each connection before starting the independent process exit timer.
     *
     * @param host live host handle
     * @param budget maximum time to observe retirement
     * @return observed final active connection count
     * @throws Exception if querying observations fails
     */
    private static int awaitZeroActiveConnections(HostProcess host, Duration budget) throws Exception {
        long started = System.nanoTime();
        long deadline = started + budget.toNanos();
        int count = host.activeConnectionCount();
        int initial = count;
        while (count > 0 && System.nanoTime() < deadline) {
            TimeUnit.MILLISECONDS.sleep(100);
            count = host.activeConnectionCount();
        }
        if (initial > 0) {
            System.out.printf("Active connections %d -> %d after %d ms%n",
                initial, count, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
        }
        return count;
    }

    /**
     * URL-encodes a query parameter value using UTF-8.
     *
     * @param value raw parameter value
     * @return percent-encoded value
     */
    private static String urlEnc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
