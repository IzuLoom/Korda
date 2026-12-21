package lab.packagecheck;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import lab.bootstrap.DigestSets;
import lab.bootstrap.JvmIdentity;
import lab.bootstrap.ProcessLauncher;
import lab.bootstrap.RunManifest;
import lab.stage.StageManifest;

/**
 * Tooling bootstrapper and disposable consumer runner for SR-G01 package qualification.
 * Fetches and SHA-256-verifies Maven 3.10.2 and Kotlin 2.5.0 strictly through {@link PackageCentralMirror},
 * generates isolated Maven {@code settings.xml}, prepares disposable consumer copies, and runs bounded
 * Maven, Gradle, and Kotlin/JVM commands with clean environments.
 */
public final class ConsumerTooling {
    /** Pinned Apache Maven version required by SR-PACKAGE. */
    static final String MAVEN_VERSION = "3.10.2";
    /** Pinned Kotlin compiler version required by SR-PACKAGE. */
    static final String KOTLIN_VERSION = "2.5.0";
    /** Pattern matching {@code mavenSha256 = "<64-hex>"} in {@code gradle/libs.versions.toml}. */
    private static final Pattern MAVEN_SHA256_PATTERN =
        Pattern.compile("(?m)^\\s*mavenSha256\\s*=\\s*\"([0-9a-f]{64})\"\\s*$");
    /** Exact five Kotlin 2.5.0 compiler/runtime JARs and their pinned SHA-256 digests. */
    static final Map<String, String> KOTLIN_JARS = new LinkedHashMap<>();
    static {
        KOTLIN_JARS.put(
            "org/jetbrains/kotlin/kotlin-compiler/2.5.0/kotlin-compiler-2.5.0.jar",
            "44a42f73196008f43d58e64b66899bf5eec932108d21b7c09f78064991c44348");
        KOTLIN_JARS.put(
            "org/jetbrains/kotlin/kotlin-stdlib/2.5.0/kotlin-stdlib-2.5.0.jar",
            "6163cdd7e635d01bf9f0329f9b4e7f67bb46454497c235e82d129fee470183a7");
        KOTLIN_JARS.put(
            "org/jetbrains/kotlin/kotlin-reflect/2.5.0/kotlin-reflect-2.5.0.jar",
            "ab765c9368e133d98b6de21f90c629248733b1a844147d0631321e4a79d8ca75");
        KOTLIN_JARS.put(
            "org/jetbrains/kotlinx/kotlinx-coroutines-core-jvm/1.8.0/kotlinx-coroutines-core-jvm-1.8.0.jar",
            "9860906a1937490bf5f3b06d2f0e10ef451e65b95b269f22daf68a3d1f5065c5");
        KOTLIN_JARS.put(
            "org/jetbrains/annotations/13.0/annotations-13.0.jar",
            "ace2a10dc8e2d5fd34925ecac03e4988b2c0f851650c94b8cef49ba1bd111478");
    }

    /** Prevents instantiation of this static utility class. */
    private ConsumerTooling() {}

    /**
     * Verified isolated Apache Maven 3.10.2 installation.
     *
     * @param mvnExecutable absolute path to the extracted {@code bin/mvn} launcher
     * @param mavenHome absolute path to the extracted {@code apache-maven-3.10.2} directory
     * @param versionOutput captured output of {@code mvn -v}
     */
    public record MavenInstall(Path mvnExecutable, Path mavenHome, String versionOutput) {}

    /**
     * Verified isolated Kotlin 2.5.0 compiler and standard library JAR set.
     *
     * @param compilerClasspath colon-separated classpath containing all five verified JARs
     * @param stdlibJar absolute path to {@code kotlin-stdlib-2.5.0.jar}
     * @param jarPaths list of all five verified JAR paths in classpath order
     * @param versionOutput captured output of {@code K2JVMCompiler -version}
     */
    public record KotlinInstall(String compilerClasspath, Path stdlibJar, List<Path> jarPaths, String versionOutput) {}

    /**
     * Captured outcome of executing a bounded external tool or consumer process.
     *
     * @param exitCode process exit code
     * @param stdout captured UTF-8 standard output
     * @param stderr captured UTF-8 standard error
     */
    public record ProcessResult(int exitCode, String stdout, String stderr) {}

    /**
     * Parses the pinned {@code mavenSha256} entry from {@code kordaRoot/gradle/libs.versions.toml}.
     *
     * @param kordaRoot Korda repository root
     * @return 64-character lowercase SHA-256 hex digest for Apache Maven 3.10.2
     * @throws IOException if reading {@code libs.versions.toml} fails
     */
    static String readPinnedMavenSha256(Path kordaRoot) throws IOException {
        Path toml = kordaRoot.resolve("gradle/libs.versions.toml");
        String content = Files.readString(toml, StandardCharsets.UTF_8);
        Matcher matcher = MAVEN_SHA256_PATTERN.matcher(content);
        if (!matcher.find()) {
            throw new IllegalStateException("Missing pinned mavenSha256 in " + toml);
        }
        return matcher.group(1);
    }

    /**
     * Downloads Apache Maven 3.10.2 via {@code mirrorBaseUri}, verifies its SHA-256 against
     * {@code gradle/libs.versions.toml}, safely extracts it under {@code toolsRoot/maven},
     * and asserts {@code mvn -v} reports Apache Maven 3.10.2 on the producer GA JDK 27.
     *
     * @param kordaRoot Korda repository root
     * @param mirrorBaseUri loopback {@link PackageCentralMirror} base URI
     * @param toolsRoot private writable directory under the attempt root
     * @param expectedJava expected producer {@code tools.java} string
     * @return verified {@link MavenInstall}
     * @throws IOException if downloading, hashing, extracting, or invoking Maven fails
     */
    public static MavenInstall prepareMaven(
            Path kordaRoot,
            URI mirrorBaseUri,
            Path toolsRoot,
            String expectedJava) throws IOException {
        String expectedSha = readPinnedMavenSha256(kordaRoot);
        Path mavenRoot = toolsRoot.resolve("maven");
        Files.createDirectories(mavenRoot);
        Path zipPath = mavenRoot.resolve("apache-maven-" + MAVEN_VERSION + "-bin.zip");
        downloadAndVerify(
            mirrorBaseUri,
            "org/apache/maven/apache-maven/" + MAVEN_VERSION + "/apache-maven-" + MAVEN_VERSION + "-bin.zip",
            zipPath,
            expectedSha);

        Path extractRoot = mavenRoot.resolve("dist");
        extractZipSafely(zipPath, extractRoot);
        Path mavenHome = extractRoot.resolve("apache-maven-" + MAVEN_VERSION);
        Path mvnBin = mavenHome.resolve("bin/mvn");
        if (!Files.isRegularFile(mvnBin, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("Extracted Maven archive missing bin/mvn: " + mvnBin);
        }
        if (!mvnBin.toFile().setExecutable(true)) {
            throw new IOException("Unable to mark Maven launcher executable: " + mvnBin);
        }

        Path logDir = mavenRoot.resolve("version-probe");
        ProcessResult probe = runProcess(
            List.of(mvnBin.toString(), "-v"),
            mavenHome,
            cleanEnv(mavenRoot.resolve("probe-home"), logDir),
            logDir,
            Duration.ofSeconds(60));
        String combined = probe.stdout() + "\n" + probe.stderr();
        if (probe.exitCode() != 0) {
            throw new IllegalStateException("mvn -v failed (rc=" + probe.exitCode() + "):\n" + combined);
        }
        if (!combined.contains("Apache Maven " + MAVEN_VERSION)) {
            throw new IllegalStateException("mvn -v did not report Apache Maven " + MAVEN_VERSION + ":\n" + combined);
        }
        JvmIdentity producer = JvmIdentity.validateCurrent(expectedJava);
        String expectedLine = "Java version: " + System.getProperty("java.version")
            + ", vendor: " + producer.vendor() + ", runtime: " + Path.of(producer.javaHome()).toRealPath();
        if (combined.lines().noneMatch(expectedLine::equals)) {
            throw new IllegalStateException("mvn -v did not report producer GA JDK 27 (" + expectedJava + "):\n" + combined);
        }
        return new MavenInstall(mvnBin, mavenHome, combined.trim());
    }

    /**
     * Downloads the five pinned Kotlin 2.5.0 JARs via {@code mirrorBaseUri}, verifies exact SHA-256 digests,
     * and asserts {@code K2JVMCompiler -version} reports {@code 2.5.0} on the producer GA JDK 27.
     *
     * @param mirrorBaseUri loopback {@link PackageCentralMirror} base URI
     * @param toolsRoot private writable directory under the attempt root
     * @return verified {@link KotlinInstall}
     * @throws IOException if downloading, hashing, or probing the Kotlin compiler fails
     */
    public static KotlinInstall prepareKotlin(URI mirrorBaseUri, Path toolsRoot) throws IOException {
        Path kotlinDir = toolsRoot.resolve("kotlin");
        Files.createDirectories(kotlinDir);
        List<Path> jars = new ArrayList<>();
        Path stdlibJar = null;
        for (Map.Entry<String, String> entry : KOTLIN_JARS.entrySet()) {
            String repoPath = entry.getKey();
            String fileName = repoPath.substring(repoPath.lastIndexOf('/') + 1);
            Path dest = kotlinDir.resolve(fileName);
            downloadAndVerify(mirrorBaseUri, repoPath, dest, entry.getValue());
            jars.add(dest);
            if (fileName.startsWith("kotlin-stdlib-")) {
                stdlibJar = dest;
            }
        }
        if (stdlibJar == null) {
            throw new IllegalStateException("Kotlin stdlib JAR missing from pinned download set");
        }
        String cp = String.join(":", jars.stream().map(Path::toString).toList());
        Path logDir = kotlinDir.resolve("version-probe");
        ProcessResult probe = runProcess(
            List.of(javaExecutable().toString(), "-cp", cp, "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-version"),
            kotlinDir,
            cleanEnv(kotlinDir.resolve("probe-home"), logDir),
            logDir,
            Duration.ofSeconds(60));
        String combined = (probe.stdout() + "\n" + probe.stderr()).trim();
        String compiler = "kotlinc-jvm " + KOTLIN_VERSION + " (JRE " + JvmIdentity.current().runtimeVersion() + ")";
        if (probe.exitCode() != 0 || !combined.contains(compiler)) {
            throw new IllegalStateException(
                "K2JVMCompiler -version did not report " + KOTLIN_VERSION + " (rc=" + probe.exitCode() + "):\n" + combined);
        }
        return new KotlinInstall(cp, stdlibJar, List.copyOf(jars), combined);
    }

    /**
     * Generates a private Maven {@code settings.xml} routing {@code sealed} strictly to {@code sealedRepoUri}
     * with {@code checksumPolicy=fail} and snapshots disabled, while routing all other repositories through
     * {@code mirrorBaseUri} via {@code <mirrorOf>*,!sealed</mirrorOf>}.
     *
     * @param settingsFile target path for generated {@code settings.xml}
     * @param localRepoDir private local Maven repository directory
     * @param sealedRepoUri {@code file://} URI of the sealed Korda staging repository
     * @param mirrorBaseUri loopback Central mirror base URI
     * @throws IOException if writing {@code settings.xml} fails
     */
    public static void writeMavenSettings(
            Path settingsFile,
            Path localRepoDir,
            URI sealedRepoUri,
            URI mirrorBaseUri) throws IOException {
        Files.createDirectories(settingsFile.getParent());
        Files.createDirectories(localRepoDir);
        String xml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <settings xmlns="http://maven.apache.org/SETTINGS/1.2.0"
                          xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                          xsi:schemaLocation="http://maven.apache.org/SETTINGS/1.2.0 https://maven.apache.org/xsd/settings-1.2.0.xsd">
                  <localRepository>%s</localRepository>
                  <interactiveMode>false</interactiveMode>
                  <mirrors>
                    <mirror>
                      <id>lab-central-mirror</id>
                      <name>Run-Private Central Mirror</name>
                      <url>%s</url>
                      <mirrorOf>*,!sealed</mirrorOf>
                    </mirror>
                  </mirrors>
                  <profiles>
                    <profile>
                      <id>sr-package</id>
                      <repositories>
                        <repository>
                          <id>sealed</id>
                          <name>Sealed Korda Qualification Repository</name>
                          <url>%s</url>
                          <releases>
                            <enabled>true</enabled>
                            <updatePolicy>always</updatePolicy>
                            <checksumPolicy>fail</checksumPolicy>
                          </releases>
                          <snapshots>
                            <enabled>false</enabled>
                          </snapshots>
                        </repository>
                        <repository>
                          <id>central</id>
                          <url>https://repo1.maven.org/maven2</url>
                          <releases>
                            <enabled>true</enabled>
                            <checksumPolicy>fail</checksumPolicy>
                          </releases>
                          <snapshots>
                            <enabled>false</enabled>
                          </snapshots>
                        </repository>
                      </repositories>
                      <pluginRepositories>
                        <pluginRepository>
                          <id>central</id>
                          <url>https://repo1.maven.org/maven2</url>
                          <releases>
                            <enabled>true</enabled>
                            <checksumPolicy>fail</checksumPolicy>
                          </releases>
                          <snapshots>
                            <enabled>false</enabled>
                          </snapshots>
                        </pluginRepository>
                      </pluginRepositories>
                    </profile>
                  </profiles>
                  <activeProfiles>
                    <activeProfile>sr-package</activeProfile>
                  </activeProfiles>
                </settings>
                """.formatted(
            escapeXml(localRepoDir.toAbsolutePath().normalize().toString()),
            escapeXml(mirrorBaseUri.toString()),
            escapeXml(sealedRepoUri.toString()));
        Files.writeString(settingsFile, xml, StandardCharsets.UTF_8);
    }

    /**
     * Copies a standalone Gradle consumer project plus Korda's checked-in Gradle wrapper into {@code destDir}
     * and pins the two publications in the disposable copy's Gradle verification metadata.
     * Only a deliberately rewritten descriptor can have a synthetic digest. Both main JARs
     * must always match the sealed inventory, including during negative controls.
     *
     * @param kordaRoot Korda repository root
     * @param consumerName consumer directory name ({@code core-gradle} or {@code adapter-gradle})
     * @param destDir disposable destination directory under the attempt root
     * @param manifest verified producer inventory
     * @param alteredModule rewritten descriptor for a dependency-removal control, otherwise null
     * @throws IOException if copying or updating verification metadata fails
     */
    public static void prepareGradleConsumerCopy(Path kordaRoot, String consumerName, Path destDir,
            RunManifest manifest, Path alteredModule) throws IOException {
        Path srcConsumer = kordaRoot.resolve("tests/signalr/consumers").resolve(consumerName);
        copyDirectory(srcConsumer, destDir);
        Files.copy(kordaRoot.resolve("gradlew"), destDir.resolve("gradlew"), StandardCopyOption.REPLACE_EXISTING);
        if (!destDir.resolve("gradlew").toFile().setExecutable(true)) {
            throw new IOException("Unable to mark gradlew executable in " + destDir);
        }
        copyDirectory(kordaRoot.resolve("gradle/wrapper"), destDir.resolve("gradle/wrapper"));

        Path verificationXml = destDir.resolve("gradle/verification-metadata.xml");
        if (!Files.isRegularFile(verificationXml, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("Missing gradle/verification-metadata.xml in " + destDir);
        }
        String xml = Files.readString(verificationXml, StandardCharsets.UTF_8);
        if (!xml.contains("<components>") || xml.contains("<trusted-artifacts>")) {
            throw new IOException("Expected strict Gradle verification metadata in " + verificationXml);
        }
        var pins = new StringBuilder();
        for (String module : List.of("signalr", "signalr-spring")) {
            pins.append("<component group=\"io.github.izuloom.korda\" name=\"").append(module)
                .append("\" version=\"").append(manifest.version()).append("\">\n");
            for (String suffix : List.of(".module", ".jar")) {
                var file = StageManifest.lookupArtifact(manifest, module, suffix);
                String name = Path.of(file.path()).getFileName().toString();
                String sha = ".module".equals(suffix) && alteredModule != null && alteredModule.endsWith(file.path())
                    ? DigestSets.sha256Hex(alteredModule) : file.sha256();
                pins.append("<artifact name=\"").append(name).append("\"><sha256 value=\"")
                    .append(sha).append("\"/></artifact>\n");
            }
            pins.append("</component>\n");
        }
        Files.writeString(verificationXml, xml.replace("<components>", "<components>\n" + pins));
    }

    /**
     * Copies a standalone Maven or Kotlin consumer project into a disposable directory under the attempt root.
     *
     * @param kordaRoot Korda repository root
     * @param consumerName consumer directory name ({@code core-maven}, {@code adapter-maven}, or {@code kotlin})
     * @param destDir disposable destination directory
     * @throws IOException if copying fails
     */
    public static void prepareMavenConsumerCopy(Path kordaRoot, String consumerName, Path destDir)
            throws IOException {
        Path srcConsumer = kordaRoot.resolve("tests/signalr/consumers").resolve(consumerName);
        copyDirectory(srcConsumer, destDir);
    }

    /**
     * Executes Apache Maven 3.10.2 with a clean environment, private {@code settings.xml}, private local repository,
     * strict checksum verification ({@code -C}), and optional {@code -o} offline mode.
     *
     * @param maven verified Maven 3.10.2 installation
     * @param projectDir disposable Maven consumer project directory
     * @param settingsFile private {@code settings.xml}
     * @param localRepoDir private local Maven repository directory
     * @param offline whether to pass {@code -o}
     * @param properties system properties ({@code -Dkey=value})
     * @param goals Maven phases/goals to invoke
     * @param logDir directory for stdout/stderr logs
     * @return process execution outcome
     * @throws IOException if process launch fails
     */
    public static ProcessResult runMaven(
            MavenInstall maven,
            Path projectDir,
            Path settingsFile,
            Path localRepoDir,
            boolean offline,
            Map<String, String> properties,
            List<String> goals,
            Path logDir) throws IOException {
        List<String> cmd = new ArrayList<>();
        cmd.add(maven.mvnExecutable().toString());
        cmd.add("-B");
        cmd.add("-e");
        cmd.add("-C");
        cmd.add("-s");
        cmd.add(settingsFile.toAbsolutePath().normalize().toString());
        cmd.add("-Dmaven.repo.local=" + localRepoDir.toAbsolutePath().normalize());
        if (offline) {
            cmd.add("-o");
        }
        for (Map.Entry<String, String> prop : properties.entrySet()) {
            cmd.add("-D" + prop.getKey() + "=" + prop.getValue());
        }
        cmd.addAll(goals);

        Map<String, String> env = cleanEnv(localRepoDir.getParent().resolve("mvn-home"), logDir);
        env.put("MAVEN_OPTS", "-Xmx1024m");
        return runProcess(cmd, projectDir, env, logDir, Duration.ofMinutes(5));
    }

    /**
     * Executes a disposable Gradle consumer with isolated {@code -g} Gradle home, clean environment,
     * no daemon, no build cache, and explicit qualification properties.
     *
     * @param projectDir disposable Gradle consumer project directory
     * @param gradleHome private Gradle user home
     * @param properties Gradle project properties ({@code -Pkey=value})
     * @param offline whether to pass {@code --offline}
     * @param tasks Gradle task names
     * @param logDir directory for stdout/stderr logs
     * @return process execution outcome
     * @throws IOException if process launch fails
     */
    public static ProcessResult runGradle(
            Path projectDir,
            Path gradleHome,
            Map<String, String> properties,
            boolean offline,
            List<String> tasks,
            Path logDir) throws IOException {
        Files.createDirectories(gradleHome);
        List<String> cmd = new ArrayList<>();
        cmd.add(projectDir.resolve("gradlew").toString());
        cmd.add("-g");
        cmd.add(gradleHome.toAbsolutePath().normalize().toString());
        cmd.add("--no-daemon");
        cmd.add("--max-workers=2");
        cmd.add("-Dorg.gradle.jvmargs=-Xmx1536m -XX:MaxMetaspaceSize=512m");
        cmd.add("--no-build-cache");
        cmd.add("--rerun-tasks");
        if (offline) {
            cmd.add("--offline");
        }
        for (Map.Entry<String, String> prop : properties.entrySet()) {
            cmd.add("-P" + prop.getKey() + "=" + prop.getValue());
        }
        cmd.addAll(tasks);

        Map<String, String> env = cleanEnv(gradleHome, logDir);
        env.put("GRADLE_USER_HOME", gradleHome.toAbsolutePath().normalize().toString());
        return runProcess(cmd, projectDir, env, logDir, Duration.ofMinutes(5));
    }

    /**
     * Launches a bounded child process via {@link ProcessLauncher} with isolated environment and separate logs.
     *
     * @param command full argv command
     * @param workDir working directory
     * @param env exact child environment map
     * @param logDir directory storing {@code stdout.log} and {@code stderr.log}
     * @param deadline monotonic execution timeout
     * @return captured exit code, stdout, and stderr
     * @throws IOException if launching or reading logs fails
     */
    public static ProcessResult runProcess(
            List<String> command,
            Path workDir,
            Map<String, String> env,
            Path logDir,
            Duration deadline) throws IOException {
        Files.createDirectories(logDir);
        ProcessLauncher.LaunchSpec spec = new ProcessLauncher.LaunchSpec(
            command,
            workDir,
            env,
            false,
            logDir.resolve("stdout.log"),
            logDir.resolve("stderr.log"));
        try (ProcessLauncher.ManagedProcess proc = ProcessLauncher.launch(spec)) {
            int rc = proc.awaitExitOrKill(deadline);
            return new ProcessResult(rc, proc.readStdout(), proc.readStderr());
        }
    }

    /**
     * Verifies that every compiled {@code .class} file under {@code classesRoot} has exact Java 27 GA
     * bytecode header {@code 71.0} and that at least one class file exists.
     *
     * @param classesRoot root directory containing compiled {@code .class} files
     * @return number of verified class files
     * @throws IOException if walking or reading class files fails
     */
    public static int verifyDirectoryClassesVersion71(Path classesRoot) throws IOException {
        if (!Files.isDirectory(classesRoot)) {
            throw new IllegalStateException("Missing compiled classes directory: " + classesRoot);
        }
        int count = 0;
        try (var walk = Files.walk(classesRoot)) {
            for (Path p : walk.toList()) {
                if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS) && p.toString().endsWith(".class")) {
                    count++;
                    byte[] header;
                    try (InputStream in = Files.newInputStream(p)) {
                        header = in.readNBytes(8);
                    }
                    JvmIdentity.verifyClassfileHeader(header, p.toString());
                }
            }
        }
        if (count == 0) {
            throw new IllegalStateException("Expected compiled .class files under " + classesRoot + ", found 0");
        }
        return count;
    }

    /**
     * Recursively copies regular files from {@code src} to {@code dst}, omitting build and cache directories.
     *
     * @param src source directory
     * @param dst destination directory
     * @throws IOException if traversal or copying fails
     */
    public static void copyDirectory(Path src, Path dst) throws IOException {
        try (var walk = Files.walk(src)) {
            for (Path p : walk.toList()) {
                Path rel = src.relativize(p);
                String relStr = rel.toString().replace('\\', '/');
                if (relStr.startsWith(".gradle")
                        || relStr.startsWith("build/")
                        || "build".equals(relStr)
                        || relStr.startsWith("target/")
                        || "target".equals(relStr)) {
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

    /**
     * Recursively deletes a directory tree if it exists (used for wiping {@code target/} before offline replay).
     *
     * @param dir directory to remove
     * @throws IOException if deletion fails
     */
    public static void deleteRecursively(Path dir) throws IOException {
        if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try (var walk = Files.walk(dir)) {
            List<Path> paths = walk.sorted(java.util.Comparator.reverseOrder()).toList();
            for (Path p : paths) {
                Files.deleteIfExists(p);
            }
        }
    }

    /**
     * Builds a sanitized child environment pinning {@code JAVA_HOME} to the active GA JDK 27,
     * putting its {@code bin/} first on {@code PATH}, dropping caller flags and setting
     * private JVM directories for every descendant, including Surefire and Gradle workers.
     *
     * @param homeDir private {@code HOME} directory
     * @param tmpDir private {@code TMPDIR} directory
     * @return mutable environment map
     * @throws IOException if creating directories fails
     */
    public static Map<String, String> cleanEnv(Path homeDir, Path tmpDir) throws IOException {
        Files.createDirectories(homeDir);
        Files.createDirectories(tmpDir);
        String javaHome = System.getProperty("java.home");
        Map<String, String> env = new HashMap<>();
        env.put("JAVA_HOME", javaHome);
        env.put("PATH", Path.of(javaHome, "bin") + ":" + System.getenv().getOrDefault("PATH", "/usr/bin:/bin"));
        env.put("HOME", homeDir.toAbsolutePath().normalize().toString());
        env.put("TMPDIR", tmpDir.toAbsolutePath().normalize().toString());
        if (env.get("HOME").contains("\"") || env.get("TMPDIR").contains("\"")) {
            throw new IOException("Cannot quote a consumer directory containing a double quote");
        }
        env.put("JAVA_TOOL_OPTIONS", "\"-Duser.home=" + env.get("HOME")
            + "\" \"-Djava.io.tmpdir=" + env.get("TMPDIR") + "\"");
        return env;
    }

    /**
     * Returns the path to the active producer GA JDK 27 {@code java} executable.
     *
     * @return absolute path to {@code java}
     */
    public static Path javaExecutable() {
        return Path.of(System.getProperty("java.home"), "bin", "java").toAbsolutePath().normalize();
    }

    /**
     * Downloads one artifact through {@code mirrorBaseUri} and asserts its SHA-256 matches {@code expectedSha256}.
     *
     * @param mirrorBaseUri loopback mirror base URI
     * @param repoRelativePath slash-separated Maven repository path
     * @param destination target file path
     * @param expectedSha256 expected 64-character lowercase SHA-256 hex digest
     * @throws IOException if HTTP fetch fails, status is not 200, or SHA-256 mismatches
     */
    private static void downloadAndVerify(
            URI mirrorBaseUri,
            String repoRelativePath,
            Path destination,
            String expectedSha256) throws IOException {
        if (Files.isRegularFile(destination, LinkOption.NOFOLLOW_LINKS)
                && expectedSha256.equals(DigestSets.sha256Hex(destination))) {
            return;
        }
        Files.createDirectories(destination.getParent());
        HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
        URI targetUri = URI.create(mirrorBaseUri + "/" + repoRelativePath);
        HttpRequest req = HttpRequest.newBuilder(targetUri)
            .timeout(Duration.ofMinutes(2))
            .GET()
            .build();
        HttpResponse<byte[]> resp;
        try {
            resp = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted downloading " + targetUri, ex);
        }
        if (resp.statusCode() != 200) {
            throw new IOException("Failed to fetch " + targetUri + " via mirror: HTTP " + resp.statusCode());
        }
        byte[] body = resp.body();
        String actualSha = DigestSets.sha256Hex(body);
        if (!expectedSha256.equals(actualSha)) {
            throw new IllegalStateException(
                "SHA-256 mismatch for downloaded tool " + repoRelativePath
                    + ": expected " + expectedSha256 + ", got " + actualSha);
        }
        Path tmp = Files.createTempFile(destination.getParent(), ".tool-", ".tmp");
        try {
            Files.write(tmp, body);
            Files.move(tmp, destination, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /**
     * Extracts a ZIP archive into {@code destRoot}, rejecting any path traversal or absolute entries.
     *
     * @param zipPath archive file to extract
     * @param destRoot destination root directory
     * @throws IOException if reading or writing archive entries fails
     */
    private static void extractZipSafely(Path zipPath, Path destRoot) throws IOException {
        Path normalizedDest = destRoot.toAbsolutePath().normalize();
        Files.createDirectories(normalizedDest);
        try (ZipInputStream zis = new ZipInputStream(Files.newInputStream(zipPath), StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                String name = entry.getName();
                if (name.startsWith("/") || name.contains("\\") || name.contains("..")) {
                    throw new IllegalStateException("Unsafe ZIP entry in tool archive " + zipPath + ": " + name);
                }
                Path target = normalizedDest.resolve(name).normalize();
                if (!target.startsWith(normalizedDest)) {
                    throw new IllegalStateException("ZIP entry escapes destination root: " + name);
                }
                if (entry.isDirectory()) {
                    Files.createDirectories(target);
                } else {
                    Files.createDirectories(target.getParent());
                    Files.copy(zis, target, StandardCopyOption.REPLACE_EXISTING);
                }
                zis.closeEntry();
            }
        }
    }

    /**
     * Escapes XML special characters for safe interpolation in generated Maven {@code settings.xml}.
     *
     * @param raw unescaped string
     * @return XML-escaped text
     */
    private static String escapeXml(String raw) {
        return raw.replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;");
    }
}
