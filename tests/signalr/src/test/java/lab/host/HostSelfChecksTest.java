package lab.host;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import lab.bootstrap.RoleChallenge;
import org.junit.jupiter.api.Test;

/**
 * Fast SR-HOST structural, isolation, and negative substitution self-checks executed by {@code :signalr-lab:test}.
 * Verifies standalone Gradle host build boundaries, zero internal-package imports, and fail-closed readiness checks.
 */
public final class HostSelfChecksTest {
    /** Creates the SR-HOST fast self-check test suite. */
    public HostSelfChecksTest() {}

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
     * Locates the Korda repository root by ascending from the current working directory.
     *
     * @return absolute normalized Korda checkout root
     */
    static Path locateKordaRoot() {
        Path cursor = Path.of("").toAbsolutePath().normalize();
        while (cursor != null) {
            if (Files.isRegularFile(cursor.resolve("settings.gradle.kts"))
                    && Files.isDirectory(cursor.resolve("tests/signalr"))) {
                return cursor;
            }
            cursor = cursor.getParent();
        }
        throw new IllegalStateException("Unable to locate Korda repository root from working directory");
    }
}
