package lab.packagecheck;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Fast SR-PACKAGE structural, isolation, documentation, and mirror-security self-checks executed
 * by {@code :signalr-lab:test} without requiring {@code -PsrRun} or external network access.
 */
public final class ConsumerLayoutSelfCheckTest {
    /** Pattern matching Gradle's {@code metadataSources { gradleMetadata() }} declaration across whitespace. */
    private static final Pattern GRADLE_METADATA_SOURCE =
        Pattern.compile("metadataSources\\s*\\{\\s*gradleMetadata\\(\\)\\s*\\}");
    /** Pattern matching standalone flat {@code files(...)} dependency calls without matching {@code inputs.files(...)}. */
    private static final Pattern FLAT_FILES_CALL =
        Pattern.compile("(?<![A-Za-z0-9_.])files\\s*\\(");

    /** Creates the fast SR-PACKAGE consumer layout and mirror self-check suite. */
    public ConsumerLayoutSelfCheckTest() {}

    /** Rejects unrelated build failures, including the old unreadable-ZIP result for a checksum control. */
    @Test
    void negativeControlsRequireTheIntendedFailure() {
        var expected = List.of("Dependency verification failed", "One artifact failed verification: signalr-v.jar");
        var wrongCause = new ConsumerTooling.ProcessResult(1, "", "signalr-v.jar: zip END header not found");
        var wrongArtifact = new ConsumerTooling.ProcessResult(1, "", "Dependency verification failed for other.jar");
        var valid = new ConsumerTooling.ProcessResult(1, expected.getFirst(), expected.getLast());
        var success = new ConsumerTooling.ProcessResult(0, valid.stdout(), valid.stderr());
        for (var result : List.of(wrongCause, wrongArtifact, success)) {
            assertThrows(AssertionError.class, () -> PackageQualificationTest.requireFailure("gradle", result, expected));
        }
        PackageQualificationTest.requireFailure("gradle", valid, expected);
    }

    /**
     * Checks what a real JVM observes when started by the consumer runner.
     *
     * @param root private root including directories with spaces
     * @throws IOException if the JVM cannot be launched
     */
    @Test
    void isolatesChildJvmProperties(@TempDir Path root) throws IOException {
        var env = ConsumerTooling.cleanEnv(root.resolve("private home"), root.resolve("private tmp"));
        var probe = ConsumerTooling.runProcess(
            List.of(ConsumerTooling.javaExecutable().toString(), "-XshowSettings:properties", "-version"),
            root, env, root.resolve("logs"), Duration.ofSeconds(20));
        assertEquals(0, probe.exitCode(), probe::stderr);
        var lines = probe.stderr().lines().map(String::trim).toList();
        assertTrue(lines.contains("user.home = " + env.get("HOME")), probe::stderr);
        assertTrue(lines.contains("java.io.tmpdir = " + env.get("TMPDIR")), probe::stderr);
    }

    /**
     * Audits all five standalone consumer projects ({@code core-maven}, {@code adapter-maven},
     * {@code core-gradle}, {@code adapter-gradle}, {@code kotlin}) for directory structure,
     * root-build isolation, zero forbidden shortcuts, strict Gradle Metadata consumption,
     * adapter-only Korda dependency declarations, pinned Maven plugins, and zero internal imports.
     *
     * @throws IOException if reading consumer build scripts or sources fails
     */
    @Test
    void standaloneConsumersEnforceLayoutIsolationAndPins() throws IOException {
        Path kordaRoot = locateKordaRoot();
        String rootSettings = Files.readString(kordaRoot.resolve("settings.gradle.kts"), StandardCharsets.UTF_8);
        assertFalse(rootSettings.contains("consumers"),
            "Root settings.gradle.kts must not include any tests/signalr/consumers project");

        Path consumersRoot = kordaRoot.resolve("tests/signalr/consumers");
        for (String name : List.of("core-maven", "adapter-maven", "core-gradle", "adapter-gradle", "kotlin")) {
            assertTrue(Files.isDirectory(consumersRoot.resolve(name)),
                "Missing required consumer directory: " + name);
        }

        // Audit Maven consumers: core-maven, adapter-maven, kotlin
        for (String mavenConsumer : List.of("core-maven", "adapter-maven", "kotlin")) {
            Path dir = consumersRoot.resolve(mavenConsumer);
            Path pomFile = dir.resolve("pom.xml");
            assertTrue(Files.isRegularFile(pomFile), "Missing pom.xml in " + mavenConsumer);
            String pom = Files.readString(pomFile, StandardCharsets.UTF_8);
            assertNoForbiddenShortcuts(mavenConsumer + "/pom.xml", pom);
            assertTrue(pom.contains("<version>3.11.0</version>"),
                mavenConsumer + "/pom.xml must pin maven-dependency-plugin 3.11.0");
            if (!"kotlin".equals(mavenConsumer)) {
                assertTrue(pom.contains("<maven.compiler.release>27</maven.compiler.release>"),
                    mavenConsumer + "/pom.xml must pin maven.compiler.release=27");
                assertTrue(pom.contains("<version>3.16.0</version>"),
                    mavenConsumer + "/pom.xml must pin maven-compiler-plugin 3.16.0");
                assertTrue(pom.contains("<version>3.7.0</version>"),
                    mavenConsumer + "/pom.xml must pin maven-surefire-plugin 3.7.0");
                assertTrue(pom.contains("<version>6.1.3</version>"),
                    mavenConsumer + "/pom.xml must pin JUnit 6.1.3");
            }
            if ("adapter-maven".equals(mavenConsumer)) {
                assertTrue(pom.contains("<artifactId>signalr-spring</artifactId>"),
                    "adapter-maven must declare io.github.izuloom.korda:signalr-spring");
                assertFalse(pom.contains("<artifactId>signalr</artifactId>"),
                    "adapter-maven must NOT declare io.github.izuloom.korda:signalr directly");
            } else {
                assertTrue(pom.contains("<artifactId>signalr</artifactId>"),
                    mavenConsumer + " must declare io.github.izuloom.korda:signalr");
                assertFalse(pom.contains("<artifactId>signalr-spring</artifactId>"),
                    mavenConsumer + " must NOT declare signalr-spring");
            }
        }

        // Audit Gradle consumers: core-gradle, adapter-gradle
        for (String gradleConsumer : List.of("core-gradle", "adapter-gradle")) {
            Path dir = consumersRoot.resolve(gradleConsumer);
            Path settingsFile = dir.resolve("settings.gradle.kts");
            Path buildFile = dir.resolve("build.gradle.kts");
            assertTrue(Files.isRegularFile(settingsFile), "Missing settings.gradle.kts in " + gradleConsumer);
            assertTrue(Files.isRegularFile(buildFile), "Missing build.gradle.kts in " + gradleConsumer);
            assertTrue(Files.isRegularFile(dir.resolve("gradle.lockfile")),
                "Missing gradle.lockfile in " + gradleConsumer);
            assertTrue(Files.isRegularFile(dir.resolve("gradle/verification-metadata.xml")),
                "Missing gradle/verification-metadata.xml in " + gradleConsumer);

            String settings = Files.readString(settingsFile, StandardCharsets.UTF_8);
            String build = Files.readString(buildFile, StandardCharsets.UTF_8);
            assertNoForbiddenShortcuts(gradleConsumer + "/settings.gradle.kts", settings);
            assertNoForbiddenShortcuts(gradleConsumer + "/build.gradle.kts", build);
            assertTrue(GRADLE_METADATA_SOURCE.matcher(build).find(),
                gradleConsumer + "/build.gradle.kts must configure metadataSources { gradleMetadata() }");
            assertTrue(build.contains("exclusiveContent"),
                gradleConsumer + "/build.gradle.kts must isolate io.github.izuloom.korda via exclusiveContent");

            if ("adapter-gradle".equals(gradleConsumer)) {
                assertTrue(build.contains("io.github.izuloom.korda:signalr-spring:"),
                    "adapter-gradle must declare io.github.izuloom.korda:signalr-spring");
                assertFalse(build.contains("io.github.izuloom.korda:signalr:"),
                    "adapter-gradle must NOT declare io.github.izuloom.korda:signalr directly");
            } else {
                assertTrue(build.contains("io.github.izuloom.korda:signalr:"),
                    "core-gradle must declare io.github.izuloom.korda:signalr");
                assertFalse(build.contains("io.github.izuloom.korda:signalr-spring:"),
                    "core-gradle must NOT declare signalr-spring");
            }
        }

        // Verify zero internal Korda imports across all consumer Java and Kotlin sources
        try (var walk = Files.walk(consumersRoot)) {
            for (Path src : walk.filter(Files::isRegularFile).toList()) {
                String name = src.getFileName().toString();
                if (name.endsWith(".java") || name.endsWith(".kt")) {
                    String content = Files.readString(src, StandardCharsets.UTF_8);
                    assertFalse(content.contains("io.github.izuloom.korda.signalr.internal."),
                        "Forbidden Korda core internal import in consumer source: " + src);
                    assertFalse(content.contains("io.github.izuloom.korda.signalr.spring.internal."),
                        "Forbidden Korda Spring internal import in consumer source: " + src);
                }
            }
        }
    }

    /**
     * Verifies that neither published Java library module ({@code :signalr} nor {@code :signalr-spring})
     * applies any Kotlin Gradle plugin or depends on Kotlin artifacts.
     *
     * @throws IOException if reading module build scripts fails
     */
    @Test
    void publishedLibraryModulesDeclareZeroKotlinPlugins() throws IOException {
        Path kordaRoot = locateKordaRoot();
        for (String module : List.of("modules/signalr/build.gradle.kts", "modules/signalr-spring/build.gradle.kts")) {
            String build = Files.readString(kordaRoot.resolve(module), StandardCharsets.UTF_8);
            assertFalse(build.contains("org.jetbrains.kotlin"),
                "Published Java library module must not reference org.jetbrains.kotlin: " + module);
            assertFalse(build.contains("kotlin(\"jvm\")"),
                "Published Java library module must not apply kotlin(\"jvm\"): " + module);
            assertFalse(build.contains("kotlin-stdlib"),
                "Published Java library module must not depend on kotlin-stdlib: " + module);
        }
    }

    /**
     * Verifies that {@link PackageCentralMirror} hard-denies {@code /io/github/izuloom/korda/...},
     * traversal escapes ({@code %2e%2e}), encoded slashes ({@code %2f}), backslashes ({@code %5c}, {@code \}),
     * and HTTP 3xx redirects without forwarding Korda group requests.
     *
     * @param tempDir temporary directory for mirror cache
     * @throws Exception if HTTP server or client operations fail
     */
    @Test
    void packageCentralMirrorDeniesKordaTraversalEncodingAndRedirects(@TempDir Path tempDir) throws Exception {
        assertNull(PackageCentralMirror.normalizeAndValidatePath("/a\\b/c.jar"));
        assertNull(PackageCentralMirror.normalizeAndValidatePath("/org/%2e%2e/korda.jar"));
        assertNull(PackageCentralMirror.normalizeAndValidatePath("/org/foo%2fbar.jar"));
        assertNull(PackageCentralMirror.normalizeAndValidatePath("/org/foo%5cbar.jar"));
        assertNull(PackageCentralMirror.normalizeAndValidatePath("/org/../korda.jar"));
        assertNull(PackageCentralMirror.normalizeAndValidatePath("/org//foo.jar"));
        assertNull(PackageCentralMirror.normalizeAndValidatePath("/org/%252e%252e/other.jar"));
        assertNull(PackageCentralMirror.normalizeAndValidatePath("/org/name%3fother.jar"));
        assertNull(PackageCentralMirror.normalizeAndValidatePath("/org/name%23other.jar"));

        HttpServer redirectUpstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        redirectUpstream.createContext("/", exchange -> {
            exchange.getResponseHeaders().add("Location", "https://example.invalid/redirected.jar");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        redirectUpstream.start();
        String mockUpstream = "http://127.0.0.1:" + redirectUpstream.getAddress().getPort();

        try (PackageCentralMirror mirror = new PackageCentralMirror(tempDir.resolve("cache"), List.of(mockUpstream))) {
            HttpClient http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();

            HttpResponse<Void> deniedKorda = http.send(
                HttpRequest.newBuilder(URI.create(mirror.baseUri() + "/io/github/izuloom/korda/signalr/0.1.0/signalr-0.1.0.jar"))
                    .GET().build(),
                HttpResponse.BodyHandlers.discarding());
            assertEquals(403, deniedKorda.statusCode());
            assertEquals(1, mirror.kordaExternalRequestCount());
            assertEquals(0, mirror.forwardedRequestCount());

            for (String unsafePath : List.of(
                    "/org/example/%2e%2e/io/github/izuloom/korda/a.jar",
                    "/org/example/a%2fb.jar",
                    "/org/example/a%5cb.jar")) {
                HttpResponse<Void> denied = http.send(
                    HttpRequest.newBuilder(URI.create(mirror.baseUri() + unsafePath)).GET().build(),
                    HttpResponse.BodyHandlers.discarding());
                assertEquals(403, denied.statusCode(), "Expected 403 for unsafe path: " + unsafePath);
            }
            assertEquals(0, mirror.forwardedRequestCount(), "Unsafe paths must never be forwarded");

            HttpResponse<Void> redirected = http.send(
                HttpRequest.newBuilder(URI.create(mirror.baseUri() + "/org/example/test/1.0/test-1.0.jar"))
                    .GET().build(),
                HttpResponse.BodyHandlers.discarding());
            assertEquals(502, redirected.statusCode(), "Upstream 3xx redirect must be rejected with 502");
            assertEquals(1, mirror.forwardedRequestCount());
        } finally {
            redirectUpstream.stop(0);
        }
    }

    /**
     * Runs Korda's {@code DocumentedMethods} audit across every handwritten {@code .java} file
     * under {@code tests/signalr/consumers/} to enforce meaningful English Javadoc on every method and constructor.
     *
     * @throws Exception if executing {@code DocumentedMethods} fails
     */
    @Test
    void allConsumerJavaSourcesPassDocumentedMethodsAudit() throws Exception {
        Path kordaRoot = locateKordaRoot();
        Path consumersRoot = kordaRoot.resolve("tests/signalr/consumers");
        Path auditSource = kordaRoot.resolve("build-logic/src/audit/java/DocumentedMethods.java");
        assertTrue(Files.isRegularFile(auditSource), "Missing DocumentedMethods.java audit tool");

        List<Path> javaFiles;
        try (var walk = Files.walk(consumersRoot)) {
            javaFiles = walk.filter(p -> Files.isRegularFile(p) && p.toString().endsWith(".java")).toList();
        }
        assertFalse(javaFiles.isEmpty(), "Expected handwritten Java sources under tests/signalr/consumers/");

        Process proc = new ProcessBuilder(
            ConsumerTooling.javaExecutable().toString(),
            auditSource.toString(),
            consumersRoot.toString())
            .redirectErrorStream(true)
            .start();
        String output = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int rc = proc.waitFor();
        assertEquals(0, rc, "DocumentedMethods failed on tests/signalr/consumers/:\n" + output);
        assertTrue(output.contains("0 documentation gaps"), "Unexpected DocumentedMethods output:\n" + output);
    }

    /**
     * Asserts that a consumer build script contains none of the forbidden repository or local-project shortcuts.
     *
     * @param label file label for assertion messages
     * @param content build script UTF-8 text
     */
    private static void assertNoForbiddenShortcuts(String label, String content) {
        assertFalse(content.contains("includeBuild"), label + " must not use includeBuild");
        assertFalse(content.contains("project("), label + " must not use project() dependencies");
        assertFalse(FLAT_FILES_CALL.matcher(content).find(), label + " must not use flat files() dependencies");
        assertFalse(content.contains("flatDir"), label + " must not use flatDir repositories");
        assertFalse(content.contains("mavenLocal"), label + " must not use mavenLocal");
    }

    /**
     * Locates the Korda repository root by ascending from the compiled test class location and working directory.
     *
     * @return absolute normalized Korda checkout root
     */
    static Path locateKordaRoot() {
        List<Path> candidates = new ArrayList<>();
        try {
            var codeSource = ConsumerLayoutSelfCheckTest.class.getProtectionDomain().getCodeSource();
            if (codeSource != null && codeSource.getLocation() != null) {
                candidates.add(Path.of(codeSource.getLocation().toURI()).toAbsolutePath().normalize());
            }
        } catch (Exception ignored) {
            // Fall back to current working directory lookup.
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
        throw new IllegalStateException("Unable to locate Korda repository root");
    }
}
