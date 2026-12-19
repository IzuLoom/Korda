package lab.host;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import lab.bootstrap.ProcessLauncher;
import lab.bootstrap.RunManifest;

/**
 * Builds standalone {@code mvc} and {@code boot} Spring host projects in disposable directories under the
 * attempt root using private empty Gradle user homes, strict verification metadata, and the loopback Central mirror.
 */
public final class HostBuildRunner {
    /** Prevents instantiation of this utility class. */
    private HostBuildRunner() {}

    /**
     * Resolved classpaths and verified Korda library digests produced by building one standalone host consumer.
     *
     * @param profile host profile ({@code mvc} or {@code boot})
     * @param consumerDir disposable Gradle project copy directory
     * @param gradleHome private Gradle user home populated during the cold build
     * @param unsecuredClasspath classpath with zero Spring Security (and zero Boot for MVC)
     * @param securedClasspath classpath with Spring Security 7.2.0
     * @param noWsClasspath classpath with Jakarta WebSocket omitted
     * @param coreSha256 SHA-256 of resolved {@code signalr} JAR
     * @param springSha256 SHA-256 of resolved {@code signalr-spring} JAR
     */
    public record BuiltHost(
        String profile,
        Path consumerDir,
        Path gradleHome,
        String unsecuredClasspath,
        String securedClasspath,
        String noWsClasspath,
        String coreSha256,
        String springSha256
    ) {}

    /**
     * Copies a standalone host project into {@code attemptDir/consumers/<profile>} with the checked-in Gradle
     * wrapper, injects Korda group trust strictly into the disposable copy's verification metadata, and executes
     * a cold build + test + bytecode check + classpath resolution.
     *
     * @param kordaRoot clean Korda checkout root
     * @param manifest verified run manifest
     * @param runDir parent directory of {@code run.json}
     * @param attemptDir private attempt output directory
     * @param mirror loopback Central mirror URI
     * @param profile host profile ({@code mvc} or {@code boot})
     * @return built host descriptor containing resolved classpaths and Korda JAR hashes
     * @throws IOException if copying or executing Gradle fails
     */
    public static BuiltHost buildCold(
            Path kordaRoot,
            RunManifest manifest,
            Path runDir,
            Path attemptDir,
            URI mirror,
            String profile) throws IOException {
        Path consumerDir = attemptDir.resolve("consumers").resolve(profile);
        Path gradleHome = attemptDir.resolve("consumer-gradle-home").resolve(profile);
        Files.createDirectories(gradleHome);

        prepareDisposableCopy(kordaRoot, profile, consumerDir);
        URI repoUri = runDir.resolve(manifest.repository()).toUri();
        runGradle(consumerDir, gradleHome, repoUri, manifest.version(), mirror, manifest.tools().java(),
            false, List.of("check", "writeLaunchClasspaths"), attemptDir.resolve("logs/" + profile + "-cold"));

        Path cpDir = consumerDir.resolve("build/host-classpath");
        String unsecured = Files.readString(cpDir.resolve(profile + "-unsecured.classpath"), StandardCharsets.UTF_8).trim();
        String secured = Files.readString(cpDir.resolve(profile + "-secured.classpath"), StandardCharsets.UTF_8).trim();
        String noWs = Files.readString(cpDir.resolve(profile + "-no-ws.classpath"), StandardCharsets.UTF_8).trim();
        Properties props = new Properties();
        try (var reader = Files.newBufferedReader(cpDir.resolve("resolved-korda.properties"), StandardCharsets.UTF_8)) {
            props.load(reader);
        }
        return new BuiltHost(
            profile,
            consumerDir,
            gradleHome,
            unsecured,
            secured,
            noWs,
            props.getProperty("signalr.sha256", ""),
            props.getProperty("signalr-spring.sha256", "")
        );
    }

    /**
     * Re-runs {@code check} with {@code --offline} against the already-populated private consumer cache.
     *
     * @param built previously built host descriptor
     * @param manifest verified run manifest
     * @param runDir parent directory of {@code run.json}
     * @param mirror loopback Central mirror URI
     * @param attemptDir private attempt output directory
     * @throws IOException if Gradle execution fails
     */
    public static void replayOffline(
            BuiltHost built,
            RunManifest manifest,
            Path runDir,
            URI mirror,
            Path attemptDir) throws IOException {
        URI repoUri = runDir.resolve(manifest.repository()).toUri();
        runGradle(built.consumerDir(), built.gradleHome(), repoUri, manifest.version(), mirror,
            manifest.tools().java(), true, List.of("check"), attemptDir.resolve("logs/" + built.profile() + "-offline"));
    }

    /**
     * Negative control verifying that removing a Korda JAR from a disposable copy of the sealed repository
     * causes Gradle resolution to fail closed without falling back to the Central mirror.
     *
     * @param kordaRoot Korda checkout root
     * @param manifest verified run manifest
     * @param runDir parent directory of {@code run.json}
     * @param attemptDir private attempt output directory
     * @param mirror loopback Central mirror URI
     * @param profile host profile ({@code mvc} or {@code boot})
     * @throws IOException if preparing disposable directories fails
     */
    public static void verifyMissingKordaJarFails(
            Path kordaRoot,
            RunManifest manifest,
            Path runDir,
            Path attemptDir,
            URI mirror,
            String profile) throws IOException {
        Path negRoot = attemptDir.resolve("neg-missing-korda-" + profile);
        Path repoCopy = negRoot.resolve("repo");
        copyDirectory(runDir.resolve(manifest.repository()), repoCopy);
        Path doomedJar = repoCopy.resolve("io/github/izuloom/korda/signalr")
            .resolve(manifest.version())
            .resolve("signalr-" + manifest.version() + ".jar");
        Files.delete(doomedJar);

        Path consumerCopy = negRoot.resolve("project");
        Path emptyHome = negRoot.resolve("gradle-home");
        Files.createDirectories(emptyHome);
        prepareDisposableCopy(kordaRoot, profile, consumerCopy);

        int rc = executeGradleRaw(consumerCopy, emptyHome, repoCopy.toUri(), manifest.version(), mirror,
            manifest.tools().java(), false, List.of("compileJava"), negRoot.resolve("logs"));
        requireMissingCore(rc, Files.readString(negRoot.resolve("logs/stderr.log")), manifest.version());
    }

    /**
     * Checks the Gradle result after removing the transitive core from a private repository copy.
     *
     * @param exitCode Gradle process status
     * @param diagnostic Gradle standard error
     * @param version sealed version removed by the control
     * @throws IllegalStateException if resolution did not reject the missing core
     */
    static void requireMissingCore(int exitCode, String diagnostic, String version) {
        String expected = "Could not find signalr-" + version + ".jar (io.github.izuloom.korda:signalr:" + version + ").";
        if (exitCode != 1 || !diagnostic.contains(expected)) {
            throw new IllegalStateException("Expected Gradle to report the deleted core JAR, got exit "
                + exitCode + " with " + diagnostic);
        }
    }

    /**
     * Copies a standalone host project plus Korda's Gradle wrapper into {@code destDir} and injects
     * {@code <trusted-artifacts><trust group="io.github.izuloom.korda"/></trusted-artifacts>} ONLY into
     * the disposable copy's {@code gradle/verification-metadata.xml}.
     *
     * @param kordaRoot clean Korda checkout root
     * @param profile host profile ({@code mvc} or {@code boot})
     * @param destDir disposable destination project directory
     * @throws IOException if copying fails
     */
    private static void prepareDisposableCopy(Path kordaRoot, String profile, Path destDir) throws IOException {
        Path srcHost = kordaRoot.resolve("tests/signalr/spring-host").resolve(profile);
        copyDirectory(srcHost, destDir);
        Files.copy(kordaRoot.resolve("gradlew"), destDir.resolve("gradlew"), StandardCopyOption.REPLACE_EXISTING);
        destDir.resolve("gradlew").toFile().setExecutable(true);
        copyDirectory(kordaRoot.resolve("gradle/wrapper"), destDir.resolve("gradle/wrapper"));

        Path verificationXml = destDir.resolve("gradle/verification-metadata.xml");
        String xml = Files.readString(verificationXml, StandardCharsets.UTF_8);
        if (!xml.contains("<trust group=\"io.github.izuloom.korda\"/>")) {
            String trustBlock = "   <trusted-artifacts>\n"
                + "      <trust group=\"io.github.izuloom.korda\"/>\n"
                + "   </trusted-artifacts>\n   </configuration>";
            if (!xml.contains("</configuration>")) {
                throw new IllegalStateException("Malformed verification-metadata.xml in " + verificationXml);
            }
            xml = xml.replace("</configuration>", trustBlock);
            Files.writeString(verificationXml, xml, StandardCharsets.UTF_8);
        }
    }

    /**
     * Runs Gradle in the disposable consumer directory and asserts zero exit code.
     *
     * @param projectDir disposable consumer project root
     * @param gradleHome private Gradle user home
     * @param repoUri sealed Korda repository {@code file://} URI
     * @param version exact sealed Korda version
     * @param mirror loopback Central mirror URI
     * @param expectedJava expected producer JDK identity
     * @param offline whether to pass {@code --offline}
     * @param tasks Gradle task names
     * @param logDir log output directory
     * @throws IOException if launching Gradle fails
     */
    private static void runGradle(
            Path projectDir,
            Path gradleHome,
            URI repoUri,
            String version,
            URI mirror,
            String expectedJava,
            boolean offline,
            List<String> tasks,
            Path logDir) throws IOException {
        int rc = executeGradleRaw(projectDir, gradleHome, repoUri, version, mirror, expectedJava, offline, tasks, logDir);
        if (rc != 0) {
            String out = Files.exists(logDir.resolve("stdout.log"))
                ? Files.readString(logDir.resolve("stdout.log"), StandardCharsets.UTF_8) : "";
            String err = Files.exists(logDir.resolve("stderr.log"))
                ? Files.readString(logDir.resolve("stderr.log"), StandardCharsets.UTF_8) : "";
            throw new IllegalStateException("Standalone Gradle build failed (rc=" + rc + ") in " + projectDir
                + "\nSTDOUT:\n" + out + "\nSTDERR:\n" + err);
        }
    }

    /**
     * Executes Gradle with clean environment, isolated Gradle home, and memory bounds, returning the exit code.
     *
     * @param projectDir disposable consumer project root
     * @param gradleHome private Gradle user home
     * @param repoUri Korda repository URI
     * @param version exact Korda version
     * @param mirror loopback Central mirror URI
     * @param expectedJava expected producer JDK identity
     * @param offline whether to pass {@code --offline}
     * @param tasks Gradle task names
     * @param logDir log output directory
     * @return process exit code
     * @throws IOException if launching fails
     */
    private static int executeGradleRaw(
            Path projectDir,
            Path gradleHome,
            URI repoUri,
            String version,
            URI mirror,
            String expectedJava,
            boolean offline,
            List<String> tasks,
            Path logDir) throws IOException {
        Files.createDirectories(logDir);
        List<String> cmd = new ArrayList<>();
        cmd.add(projectDir.resolve("gradlew").toString());
        cmd.add("-g");
        cmd.add(gradleHome.toString());
        cmd.add("--no-daemon");
        cmd.add("--max-workers=2");
        cmd.add("-Dorg.gradle.jvmargs=-Xmx1536m -XX:MaxMetaspaceSize=512m");
        cmd.add("--no-build-cache");
        cmd.add("--rerun-tasks");
        if (offline) {
            cmd.add("--offline");
        }
        cmd.add("-PsrRepo=" + repoUri);
        cmd.add("-PsrVersion=" + version);
        cmd.add("-PsrCentralMirror=" + mirror);
        cmd.add("-PsrExpectedJava=" + expectedJava);
        cmd.addAll(tasks);

        Map<String, String> env = new HashMap<>();
        String javaHome = System.getProperty("java.home");
        env.put("JAVA_HOME", javaHome);
        env.put("PATH", Path.of(javaHome, "bin") + ":" + System.getenv().getOrDefault("PATH", "/usr/bin:/bin"));
        env.put("HOME", gradleHome.toString());
        env.put("GRADLE_USER_HOME", gradleHome.toString());
        env.put("TMPDIR", logDir.toString());

        ProcessLauncher.LaunchSpec spec = new ProcessLauncher.LaunchSpec(
            cmd, projectDir, env, false, logDir.resolve("stdout.log"), logDir.resolve("stderr.log"));
        try (ProcessLauncher.ManagedProcess proc = ProcessLauncher.launch(spec)) {
            return proc.awaitExitOrKill(Duration.ofMinutes(5));
        }
    }

    /**
     * Recursively copies regular files from {@code src} to {@code dst}, skipping build and hidden Gradle caches.
     *
     * @param src source directory
     * @param dst destination directory
     * @throws IOException if copying fails
     */
    static void copyDirectory(Path src, Path dst) throws IOException {
        try (var stream = Files.walk(src)) {
            for (Path p : stream.toList()) {
                Path rel = src.relativize(p);
                String relStr = rel.toString().replace('\\', '/');
                if (relStr.startsWith(".gradle") || relStr.startsWith("build/") || "build".equals(relStr)) {
                    continue;
                }
                Path target = dst.resolve(rel);
                if (Files.isDirectory(p)) {
                    Files.createDirectories(target);
                } else {
                    Files.createDirectories(target.getParent());
                    Files.copy(p, target, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }
}
