package io.github.izuloom.korda.mcp.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.mcp.Block;
import io.github.izuloom.korda.mcp.CancelStatus;
import io.github.izuloom.korda.mcp.Decision;
import io.github.izuloom.korda.mcp.Identity;
import io.github.izuloom.korda.mcp.Invocation;
import io.github.izuloom.korda.mcp.McpFailure;
import io.github.izuloom.korda.mcp.Outcome;
import io.github.izuloom.korda.mcp.Profile;
import io.github.izuloom.korda.mcp.Progress;
import io.github.izuloom.korda.mcp.ToolCall;
import io.github.izuloom.korda.mcp.ToolDef;
import io.github.izuloom.korda.mcp.ToolKey;
import io.github.izuloom.korda.mcp.ToolPolicy;
import io.github.izuloom.korda.mcp.ToolResult;
import java.io.File;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.apache.catalina.Context;
import org.apache.catalina.connector.Connector;
import org.apache.catalina.startup.Tomcat;
import org.apache.tomcat.util.net.SSLHostConfig;
import org.apache.tomcat.util.net.SSLHostConfigCertificate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests MS04 and MS09 real Jakarta Servlet 6.1 mounting via {@link ServletMount#mount} on embedded
 * Tomcat 11 over real TLS HTTPS: valid authenticated POST, 401 discovery challenge, disallowed
 * Origin (403), duplicate case-variant Mcp-Method and mismatched Mcp-Name (400/-32020), oversized
 * >1 MiB body (413), legacy cross-subject session refusal (403) and stale session (404), duplicate
 * route rejection, and post-drain 503 with container surviving.
 */
class HttpBoundaryTest {
    private static final String ECHO_SCHEMA =
            "{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\",\"maxLength\":4}},"
                    + "\"required\":[\"text\"],\"additionalProperties\":false}";
    private static final String ECHO_VERSION =
            "5bf0ba72773bd5e1403e1a2d68e233b249ee2c26191605f1477727621f2c3115";

    private final ExecutorService executor = Executors.newFixedThreadPool(4);

    /** Shuts down the test executor cleanly after each test. */
    @AfterEach
    void tearDown() throws InterruptedException {
        executor.shutdownNow();
        executor.awaitTermination(5, TimeUnit.SECONDS);
    }

    /** Verifies MS04 & MS09 over real TLS HTTPS on embedded Tomcat 11 for both modern and legacy Servlet mounts. */
    @Test
    void httpsServletMountEnforcesAuthHeadersOriginSizeAndLegacySessionBinding(@TempDir Path tempDir)
            throws Exception {
        TlsMaterial tls = generateLoopbackTls(tempDir);
        Clock clock = Clock.systemUTC();
        Identity userA = new Identity("d1", "userA", Set.of("call"), 1L, clock.instant().plusSeconds(300));
        Identity userB = new Identity("d1", "userB", Set.of("call"), 1L, clock.instant().plusSeconds(300));
        Identity expired = new Identity("d1", "expired", Set.of("call"), 1L, clock.instant().minusSeconds(5));

        AtomicInteger modernCalls = new AtomicInteger();
        AtomicInteger legacyCalls = new AtomicInteger();
        ToolDef echo = new ToolDef(
                new ToolKey("server", "echo", ECHO_VERSION), "Echo", ECHO_SCHEMA, Optional.empty(), true);

        McpServerBuilder modernBuilder = new McpServerBuilder(allowAll(), executor, clock);
        modernBuilder.tool(echo, inv -> {
            modernCalls.incrementAndGet();
            return completedEcho();
        });

        McpServerBuilder legacyBuilder = new McpServerBuilder(allowAll(), executor, clock);
        legacyBuilder.tool(echo, inv -> {
            legacyCalls.incrementAndGet();
            return completedEcho();
        });

        // Legacy shared HTTP mount must refuse resources/prompts before startup.
        McpServerBuilder badLegacy = new McpServerBuilder(allowAll(), executor, clock);
        badLegacy.resource(new ResourceDef(URI.create("korda:sample"), "sample", "text/plain"),
                (id, uri) -> CompletableFuture.completedFuture("sample"));

        Tomcat tomcat = new Tomcat();
        tomcat.setBaseDir(tempDir.resolve("tomcat-base").toString());
        Connector https = createHttpsConnector(tls.keystorePath(), tls.password());
        tomcat.getService().addConnector(https);
        tomcat.setConnector(https);

        File docBase = Files.createDirectories(tempDir.resolve("docbase")).toFile();
        Context ctx = tomcat.addContext("", docBase.getAbsolutePath());

        java.util.function.Function<jakarta.servlet.http.HttpServletRequest, Identity> auth = req -> {
            String h = req.getHeader("Authorization");
            if ("Bearer tokA".equals(h)) {
                return userA;
            }
            if ("Bearer tokB".equals(h)) {
                return userB;
            }
            if ("Bearer tokExp".equals(h)) {
                return expired;
            }
            return null;
        };

        java.util.concurrent.atomic.AtomicReference<RunningServer> modernRef = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicReference<RunningServer> legacyRef = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicReference<Throwable> initErr = new java.util.concurrent.atomic.AtomicReference<>();
        ctx.addServletContainerInitializer((classes, servletContext) -> {
            try {
                assertThrows(McpFailure.class,
                        () -> ServletMount.mount(badLegacy, Profile.LEGACY_20251125, "/mcp/bad", servletContext, auth));
                assertThrows(IllegalArgumentException.class,
                        () -> ServletMount.mount(
                                new McpServerBuilder(allowAll(), executor, clock),
                                Profile.MODERN_20260728,
                                "/mcp/*",
                                servletContext,
                                auth));

                modernRef.set(ServletMount.mount(
                        modernBuilder, Profile.MODERN_20260728, "/mcp/2026", servletContext, auth));
                legacyRef.set(ServletMount.mount(
                        legacyBuilder, Profile.LEGACY_20251125, "/mcp/2025", servletContext, auth));

                // Duplicate route fails with IllegalStateException.
                assertThrows(IllegalStateException.class, () -> ServletMount.mount(
                        new McpServerBuilder(allowAll(), executor, clock),
                        Profile.MODERN_20260728,
                        "/mcp/2026",
                        servletContext,
                        auth));
                // Reused builder fails with IllegalStateException.
                assertThrows(IllegalStateException.class, () -> ServletMount.mount(
                        modernBuilder, Profile.MODERN_20260728, "/mcp/other", servletContext, auth));
            } catch (Throwable t) {
                initErr.set(t);
            }
        }, null);

        tomcat.start();
        if (initErr.get() != null) {
            if (initErr.get() instanceof Error e) {
                throw e;
            }
            if (initErr.get() instanceof Exception e) {
                throw e;
            }
            throw new AssertionError(initErr.get());
        }
        RunningServer modernServer = modernRef.get();
        RunningServer legacyServer = legacyRef.get();
        try {
            int port = https.getLocalPort();
            URI modernUri = URI.create("https://127.0.0.1:" + port + "/mcp/2026");
            URI legacyUri = URI.create("https://127.0.0.1:" + port + "/mcp/2025");

            HttpClient client = HttpClient.newBuilder()
                    .sslContext(tls.sslContext())
                    .connectTimeout(Duration.ofSeconds(5))
                    .build();

            String validModernBody = "{\"jsonrpc\":\"2.0\",\"id\":\"7\",\"method\":\"tools/call\","
                    + "\"params\":{\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\","
                    + "\"io.modelcontextprotocol/clientCapabilities\":{}},\"name\":\"echo\",\"arguments\":{\"text\":\"ok\"}}}";

            // 1. Valid authenticated modern HTTPS POST -> 200 and 1 dispatch.
            HttpResponse<String> okResp = client.send(HttpRequest.newBuilder(modernUri)
                    .header("Authorization", "Bearer tokA")
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json, text/event-stream")
                    .header("Mcp-Method", "tools/call")
                    .header("Mcp-Name", "echo")
                    .header("MCP-Protocol-Version", "2026-07-28")
                    .POST(HttpRequest.BodyPublishers.ofString(validModernBody))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, okResp.statusCode(), okResp.body());
            assertTrue(okResp.body().contains("\"text\":\"ok\""));
            assertEquals(1, modernCalls.get());

            // 2. Absent credentials and expired token -> 401 with WWW-Authenticate Bearer challenge.
            HttpResponse<String> noAuth = client.send(HttpRequest.newBuilder(modernUri)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(validModernBody))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(401, noAuth.statusCode());
            assertTrue(noAuth.headers().firstValue("WWW-Authenticate").orElse("").contains("Bearer"));

            HttpResponse<String> expAuth = client.send(HttpRequest.newBuilder(modernUri)
                    .header("Authorization", "Bearer tokExp")
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(validModernBody))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(401, expAuth.statusCode());

            // 3. Disallowed Origin -> 403.
            HttpResponse<String> badOrigin = client.send(HttpRequest.newBuilder(modernUri)
                    .header("Authorization", "Bearer tokA")
                    .header("Origin", "https://evil.invalid")
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(validModernBody))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(403, badOrigin.statusCode());

            // 4. Duplicate case-variant Mcp-Method header -> 400 and -32020.
            HttpResponse<String> dupMethod = client.send(HttpRequest.newBuilder(modernUri)
                    .header("Authorization", "Bearer tokA")
                    .header("Content-Type", "application/json")
                    .header("Mcp-Method", "tools/call")
                    .header("mcp-method", "tools/call")
                    .POST(HttpRequest.BodyPublishers.ofString(validModernBody))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(400, dupMethod.statusCode());
            assertTrue(dupMethod.body().contains("-32020"));

            // 5. Mismatched Mcp-Name header -> 400 and -32020.
            HttpResponse<String> badName = client.send(HttpRequest.newBuilder(modernUri)
                    .header("Authorization", "Bearer tokA")
                    .header("Content-Type", "application/json")
                    .header("Mcp-Name", "wrong_tool")
                    .POST(HttpRequest.BodyPublishers.ofString(validModernBody))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(400, badName.statusCode());
            assertTrue(badName.body().contains("-32020"));

            // 6. Oversized >1 MiB body -> 413 without echoing secret token.
            String bigBody = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"x\":\""
                    + "a".repeat(1_049_000) + "\"}}";
            HttpResponse<String> tooBig = client.send(HttpRequest.newBuilder(modernUri)
                    .header("Authorization", "Bearer tokA")
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(bigBody))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(413, tooBig.statusCode());
            assertFalse(tooBig.body().contains("tokA"));
            assertEquals(1, modernCalls.get(), "Rejected requests must never reach handler");

            // 7. Legacy HTTP: initialize as A, verify session ID, reject reuse by B (403) and unknown session (404).
            String legInit = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\","
                    + "\"params\":{\"protocolVersion\":\"2025-11-25\",\"capabilities\":{},"
                    + "\"clientInfo\":{\"name\":\"peer\",\"version\":\"1\"}}}";
            HttpResponse<String> legInitResp = client.send(HttpRequest.newBuilder(legacyUri)
                    .header("Authorization", "Bearer tokA")
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json, text/event-stream")
                    .POST(HttpRequest.BodyPublishers.ofString(legInit))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, legInitResp.statusCode(), legInitResp.body());
            String sessionId = legInitResp.headers().firstValue("Mcp-Session-Id").orElse(null);
            assertNotNull(sessionId, "Legacy HTTP initialize must issue Mcp-Session-Id");

            String legCall = "{\"jsonrpc\":\"2.0\",\"id\":\"7\",\"method\":\"tools/call\","
                    + "\"params\":{\"name\":\"echo\",\"arguments\":{\"text\":\"ok\"}}}";
            HttpResponse<String> crossSession = client.send(HttpRequest.newBuilder(legacyUri)
                    .header("Authorization", "Bearer tokB")
                    .header("Mcp-Session-Id", sessionId)
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json, text/event-stream")
                    .POST(HttpRequest.BodyPublishers.ofString(legCall))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(403, crossSession.statusCode());
            assertEquals(0, legacyCalls.get());

            HttpResponse<String> staleSession = client.send(HttpRequest.newBuilder(legacyUri)
                    .header("Authorization", "Bearer tokA")
                    .header("Mcp-Session-Id", "nonexistent-session-id")
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(legCall))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(404, staleSession.statusCode());

            // 8. Drain modern server -> subsequent POST returns 503 with zero handler calls while Tomcat stays up!
            modernServer.drain(clock.instant().plusSeconds(5)).toCompletableFuture().get(10, TimeUnit.SECONDS);
            HttpResponse<String> afterDrain = client.send(HttpRequest.newBuilder(modernUri)
                    .header("Authorization", "Bearer tokA")
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(validModernBody))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(503, afterDrain.statusCode());
            assertEquals(1, modernCalls.get());

            legacyServer.drain(clock.instant().plusSeconds(5)).toCompletableFuture().get(10, TimeUnit.SECONDS);
        } finally {
            tomcat.stop();
            tomcat.destroy();
        }
    }

    /** Generates a disposable PKCS12 loopback TLS certificate via keytool for real HTTPS testing. */
    private static TlsMaterial generateLoopbackTls(Path dir) throws Exception {
        Path ksPath = dir.resolve("loopback.p12");
        String password = "testpassword";
        String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        Process proc = new ProcessBuilder(
                keytool,
                "-genkeypair",
                "-alias", "loopback",
                "-keyalg", "RSA",
                "-keysize", "2048",
                "-validity", "1",
                "-storetype", "PKCS12",
                "-keystore", ksPath.toString(),
                "-storepass", password,
                "-dname", "CN=127.0.0.1",
                "-ext", "SAN=IP:127.0.0.1,DNS:localhost")
                .redirectErrorStream(true)
                .start();
        String output = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, proc.waitFor(), "keytool failed: " + output);

        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (var in = Files.newInputStream(ksPath)) {
            ks.load(in, password.toCharArray());
        }
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(ks);
        SSLContext ssl = SSLContext.getInstance("TLS");
        ssl.init(null, tmf.getTrustManagers(), null);
        return new TlsMaterial(ksPath, password, ssl);
    }

    /** Configures an embedded Tomcat 11 HTTPS connector bound to loopback port 0. */
    private static Connector createHttpsConnector(Path keystorePath, String password) {
        Connector connector = new Connector("org.apache.coyote.http11.Http11NioProtocol");
        connector.setScheme("https");
        connector.setSecure(true);
        connector.setPort(0);
        connector.setProperty("address", "127.0.0.1");
        connector.setProperty("SSLEnabled", "true");
        SSLHostConfig sslHost = new SSLHostConfig();
        SSLHostConfigCertificate cert = new SSLHostConfigCertificate(
                sslHost, SSLHostConfigCertificate.Type.RSA);
        cert.setCertificateKeystoreFile(keystorePath.toAbsolutePath().toString());
        cert.setCertificateKeystorePassword(password);
        cert.setCertificateKeystoreType("PKCS12");
        sslHost.addCertificate(cert);
        connector.addSslHostConfig(sslHost);
        return connector;
    }

    /** Disposable loopback TLS keystore and client SSLContext bundle. */
    private record TlsMaterial(Path keystorePath, String password, SSLContext sslContext) {}

    /** Returns a completed echo ToolCall. */
    private static ToolCall completedEcho() {
        ToolResult res = new ToolResult(
                Outcome.SUCCESS, List.of(new Block("text", "{\"type\":\"text\",\"text\":\"ok\"}")),
                Optional.empty(), Optional.empty());
        return new ToolCall() {
            /** Returns result stage. */
            @Override
            public CompletionStage<ToolResult> result() {
                return CompletableFuture.completedFuture(res).minimalCompletionStage();
            }

            /** Returns empty progress publisher. */
            @Override
            public Flow.Publisher<Progress> progress() {
                return subscriber -> subscriber.onSubscribe(new Flow.Subscription() {
                    /** Completes on positive demand. */
                    @Override
                    public void request(long n) {
                        if (n <= 0) {
                            subscriber.onError(new IllegalArgumentException());
                        } else {
                            subscriber.onComplete();
                        }
                    }

                    /** Ignores cancel. */
                    @Override
                    public void cancel() {}
                });
            }

            /** Reports ALREADY_TERMINAL. */
            @Override
            public CompletionStage<CancelStatus> cancel() {
                return CompletableFuture.completedFuture(CancelStatus.ALREADY_TERMINAL);
            }
        };
    }

    /** Returns an allow-all ToolPolicy. */
    private static ToolPolicy allowAll() {
        return new ToolPolicy() {
            /** Marks all keys visible. */
            @Override
            public boolean visible(Identity identity, ToolKey key) {
                return true;
            }

            /** Allows all invocations. */
            @Override
            public CompletionStage<Decision> authorize(Invocation invocation) {
                return CompletableFuture.completedFuture(Decision.ALLOW);
            }
        };
    }
}
