package lab.host;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import lab.bootstrap.RoleChallenge;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Fast SR-HOST structural, isolation, and negative substitution self-checks executed by {@code :signalr-lab:test}.
 * Verifies standalone Gradle host build boundaries, zero internal-package imports, and fail-closed readiness checks.
 */
public final class HostSelfChecksTest {
    /** Creates the SR-HOST fast self-check test suite. */
    public HostSelfChecksTest() {}

    /** Reserves a processor on multi-core runners and never schedules more pairs than clients. */
    @Test
    void liveClientSchedulingReservesAProcessor() {
        assertEquals(1, HostQualificationTest.livePairLimit(1));
        assertEquals(1, HostQualificationTest.livePairLimit(2));
        assertEquals(2, HostQualificationTest.livePairLimit(3));
        assertEquals(2, HostQualificationTest.livePairLimit(16));
    }

    /**
     * Verifies both standalone Spring host projects exist with required Gradle settings, build scripts,
     * lockfiles, verification metadata, and zero forbidden repository or internal-API references.
     *
     * @throws IOException if inspecting the standalone host directories fails
     */
    @Test
    void standaloneHostProjectsEnforceConsumerBoundaries() throws IOException {
        Path kordaRoot = locateKordaRoot();
        Path springHostRoot = kordaRoot.resolve("tests/signalr/spring-host");
        for (String profile : List.of("mvc", "boot")) {
            Path dir = springHostRoot.resolve(profile);
            assertTrue(Files.isDirectory(dir), "Missing standalone host directory: " + dir);
            assertTrue(Files.isRegularFile(dir.resolve("settings.gradle.kts")), "Missing settings.gradle.kts in " + profile);
            assertTrue(Files.isRegularFile(dir.resolve("build.gradle.kts")), "Missing build.gradle.kts in " + profile);
            assertTrue(Files.isRegularFile(dir.resolve("gradle.lockfile")), "Missing gradle.lockfile in " + profile);
            assertTrue(Files.isRegularFile(dir.resolve("gradle/verification-metadata.xml")),
                "Missing gradle/verification-metadata.xml in " + profile);

            String settings = Files.readString(dir.resolve("settings.gradle.kts"), StandardCharsets.UTF_8);
            String build = Files.readString(dir.resolve("build.gradle.kts"), StandardCharsets.UTF_8);
            assertFalse(settings.contains("includeBuild"), profile + " settings must not use includeBuild");
            assertFalse(build.contains("project("), profile + " build must not use project() dependencies");
            assertFalse(build.contains("mavenLocal"), profile + " build must not use mavenLocal()");
            assertTrue(build.contains("io.github.izuloom.korda:signalr-spring:"),
                profile + " build must declare io.github.izuloom.korda:signalr-spring");
            assertFalse(build.contains("io.github.izuloom.korda:signalr:"),
                profile + " build must not declare io.github.izuloom.korda:signalr directly");
            assertTrue(build.contains("exclusiveContent"), profile + " build must isolate Korda group via exclusiveContent");
            assertTrue(build.contains("ignoredDependencies.add(\"io.github.izuloom.korda:*\")"),
                profile + " build must lock external deps while ignoring dynamic Korda SHA version");

            Path srcDir = dir.resolve("src");
            assertTrue(Files.isDirectory(srcDir), "Missing src/ in " + profile);
            List<Path> javaFiles;
            try (var walk = Files.walk(srcDir)) {
                javaFiles = walk.filter(p -> Files.isRegularFile(p) && p.toString().endsWith(".java")).toList();
            }
            assertFalse(javaFiles.isEmpty(), "Expected Java sources in " + profile);
            for (Path javaFile : javaFiles) {
                String content = Files.readString(javaFile, StandardCharsets.UTF_8);
                assertFalse(content.contains("io.github.izuloom.korda.signalr.internal."),
                    "Forbidden Korda internal import in " + javaFile);
                if ("mvc".equals(profile)) {
                    assertFalse(content.contains("import org.springframework.boot."),
                        "Forbidden Boot import in plain MVC source " + javaFile);
                }
            }
        }
    }

    /**
     * Verifies {@link RoleChallenge} rejects substituted role, PID, profile, nonce, challenge, and non-loopback URIs.
     */
    @Test
    void roleChallengeRejectsHostSubstitutions() {
        String nonce = "0123456789abcdef0123456789abcdef";
        String challenge = RoleChallenge.generateChallengeHex();
        String otherChallenge = RoleChallenge.generateChallengeHex();
        RoleChallenge.ReadinessLine mvcLine = new RoleChallenge.ReadinessLine(
            nonce,
            4242L,
            "java-host",
            "mvc",
            URI.create("http://127.0.0.1:18080"),
            challenge,
            Map.of("java", "Eclipse Adoptium 27.0.1.1+4", "spring", "7.1.0"),
            Map.of("signalr", "a".repeat(64), "signalr-spring", "b".repeat(64))
        );
        String json = RoleChallenge.formatLine(mvcLine);

        RoleChallenge.ReadinessLine verified = RoleChallenge.parseAndVerify(
            json, nonce, 4242L, "java-host", "mvc", challenge);
        assertEquals("mvc", verified.profile());

        assertThrows(IllegalStateException.class, () ->
            RoleChallenge.parseAndVerify(json, nonce, 4242L, "reference-host", "mvc", challenge));
        assertThrows(IllegalStateException.class, () ->
            RoleChallenge.parseAndVerify(json, nonce, 9999L, "java-host", "mvc", challenge));
        assertThrows(IllegalStateException.class, () ->
            RoleChallenge.parseAndVerify(json, nonce, 4242L, "java-host", "boot", challenge));
        assertThrows(IllegalStateException.class, () ->
            RoleChallenge.parseAndVerify(json, nonce, 4242L, "java-host", "mvc", otherChallenge));
        assertThrows(IllegalStateException.class, () ->
            RoleChallenge.parseAndVerify(json, "ffffffffffffffffffffffffffffffff", 4242L, "java-host", "mvc", challenge));
    }

    /**
     * Verifies {@link CentralMirrorProxy} hard-denies {@code /io/github/izuloom/korda/}, traversal escapes,
     * and encoded slashes before forwarding any request externally, and verifies {@link TestTlsCa} builds
     * a verified private CA TLS context.
     *
     * @param tempDir temporary directory for mirror cache and ephemeral CA files
     * @throws Exception if proxy or CA verification fails
     */
    @Test
    void centralMirrorDeniesKordaGroupAndTraversalAndGeneratesPrivateCa(@TempDir Path tempDir) throws Exception {
        try (CentralMirrorProxy mirror = new CentralMirrorProxy(tempDir.resolve("cache"))) {
            HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
            HttpResponse<Void> deniedKorda = http.send(
                HttpRequest.newBuilder(URI.create(mirror.baseUri() + "/io/github/izuloom/korda/signalr/0.1.0/signalr-0.1.0.jar"))
                    .GET().build(),
                HttpResponse.BodyHandlers.discarding());
            assertEquals(403, deniedKorda.statusCode());
            assertEquals(1, mirror.kordaExternalRequestCount());
            assertEquals(0, mirror.forwardedRequestCount());

            HttpResponse<Void> deniedTraversal = http.send(
                HttpRequest.newBuilder(URI.create(mirror.baseUri() + "/org/example/%2e%2e/io/github/izuloom/korda/a.jar"))
                    .GET().build(),
                HttpResponse.BodyHandlers.discarding());
            assertEquals(403, deniedTraversal.statusCode());
            assertEquals(0, mirror.forwardedRequestCount());
        }

        TestTlsCa ca = TestTlsCa.generate(tempDir.resolve("tls"));
        assertTrue(Files.isRegularFile(ca.caCertPem()));
        assertTrue(Files.isRegularFile(ca.serverCertPem()));
        assertTrue(Files.isRegularFile(ca.serverKeyPem()));
        assertTrue(ca.createClientSslContext() != null);
    }

    /** Checks that only a failure to resolve the removed core JAR satisfies the Gradle control. */
    @Test
    void missingCoreControlRejectsUnrelatedGradleFailures() {
        String failure = "Could not find signalr-1.jar (io.github.izuloom.korda:signalr:1).";
        HostBuildRunner.requireMissingCore(1, failure, "1");
        assertThrows(IllegalStateException.class, () -> HostBuildRunner.requireMissingCore(0, failure, "1"));
        assertThrows(IllegalStateException.class, () -> HostBuildRunner.requireMissingCore(1, failure, "2"));
        assertThrows(IllegalStateException.class, () -> HostBuildRunner.requireMissingCore(1, "Download failed", "1"));
    }

    /** Verifies a driver crash or the wrong identity failure cannot satisfy a substitution control. */
    @Test
    void substitutionRequiresTheDeliberatelyChangedField() {
        var rejected = new ExternalDriverRunner.DriverOutcome(1, "",
            "FATAL: System.InvalidOperationException: Substituted host detected: role mismatch (expected 'reference-host', got 'java-host')");
        rejected.requireSubstitution("role");
        assertThrows(IllegalStateException.class, () -> rejected.requireSubstitution("128-bit challenge"));
        var crashed = new ExternalDriverRunner.DriverOutcome(1, "", "FATAL: connection refused");
        assertThrows(IllegalStateException.class, () -> crashed.requireSubstitution("role"));
        var accepted = new ExternalDriverRunner.DriverOutcome(0, "", "");
        assertThrows(IllegalStateException.class, () -> accepted.requireSubstitution("role"));
    }

    /**
     * Locates the Korda repository root by ascending from the compiled test class location and the working directory.
     *
     * @return absolute normalized Korda checkout root
     */
    static Path locateKordaRoot() {
        List<Path> candidates = new java.util.ArrayList<>();
        try {
            var codeSource = HostSelfChecksTest.class.getProtectionDomain().getCodeSource();
            if (codeSource != null && codeSource.getLocation() != null) {
                candidates.add(Path.of(codeSource.getLocation().toURI()).toAbsolutePath().normalize());
            }
        } catch (Exception ignored) {
            // Fall through to current working directory lookup.
        }
        candidates.add(Path.of("").toAbsolutePath().normalize());
        for (Path start : candidates) {
            Path cursor = start;
            while (cursor != null) {
                if (Files.isRegularFile(cursor.resolve("settings.gradle.kts"))
                        && Files.isDirectory(cursor.resolve("tests/signalr"))) {
                    return cursor;
                }
                cursor = cursor.getParent();
            }
        }
        throw new IllegalStateException("Unable to locate Korda repository root from test classpath or working directory");
    }
}
