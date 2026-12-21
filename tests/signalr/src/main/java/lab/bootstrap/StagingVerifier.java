package lab.bootstrap;

import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import javax.xml.xpath.XPathExpressionException;
import javax.xml.xpath.XPathFactory;
import javax.xml.xpath.XPathNodes;
import org.w3c.dom.Node;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;

/**
 * Verifies staged Maven POMs, Gradle Module Metadata ({@code .module}) files, and mandatory lab reader receipts.
 */
public final class StagingVerifier {
    /** Exact seven mandatory qualification reader selectors verified by {@code verifyRun} (excludes optional {@code nativeTest}). */
    public static final List<String> REQUIRED_READERS = List.of(
        "verifyVectors",
        "protocolTest",
        "hostTest",
        "interopTest",
        "tsInteropTest",
        "packageTest",
        "stressTest"
    );

    /** Schema-1 reader evidence, including the original manifest digest. */
    private static final Set<String> RECEIPT_KEYS = Set.of(
        "schema", "selector", "runId", "attemptId", "korda", "version",
        "toolsJava", "fixtures", "locks", "manifestSha256", "status"
    );

    /** Prevents instantiation of this utility class. */
    private StagingVerifier() {}

    /**
     * Verifies a staged Gradle {@code .module} descriptor declares {@code org.gradle.jvm.version=27} on both
     * {@code apiElements} and {@code runtimeElements}, with exactly the dependencies expected for each.
     *
     * @param moduleJson UTF-8 contents of the {@code .module} file
     * @param artifactId artifact identifier being verified
     * @param expectedVersion expected exact version string
     * @param requireExternalCoreDep when true, requires an external {@code io.github.izuloom.korda:signalr} dependency at {@code expectedVersion}
     */
    public static void verifyGradleModuleMetadata(
            String moduleJson,
            String artifactId,
            String expectedVersion,
            boolean requireExternalCoreDep) {
        verifiedVariants(moduleJson, artifactId, expectedVersion, requireExternalCoreDep);
    }

    /**
     * Validates component and dependency identities before reading the referenced JARs.
     *
     * @param moduleJson Gradle module descriptor
     * @param artifactId expected module name
     * @param expectedVersion exact version of the module and its core dependency
     * @param requireExternalCoreDep whether this is the adapter
     * @return parsed variants for subsequent file verification
     * @throws IllegalStateException if required variants, coordinates or dependencies differ
     */
    private static List<?> verifiedVariants(String moduleJson, String artifactId, String expectedVersion,
            boolean requireExternalCoreDep) {
        Map<String, Object> root = JsonStrict.parseObject(moduleJson);
        Object compRaw = root.get("component");
        if (!(compRaw instanceof Map<?, ?> compMap)) {
            throw new IllegalStateException(artifactId + ".module missing component block");
        }
        if (!"io.github.izuloom.korda".equals(compMap.get("group"))
                || !artifactId.equals(compMap.get("module"))
                || !expectedVersion.equals(compMap.get("version"))) {
            throw new IllegalStateException(
                artifactId + ".module component mismatch: expected io.github.izuloom.korda:"
                    + artifactId + ":" + expectedVersion + ", got " + compMap);
        }
        Object variantsRaw = root.get("variants");
        if (!(variantsRaw instanceof List<?> variants)) {
            throw new IllegalStateException(artifactId + ".module missing variants array");
        }
        Set<String> remaining = new HashSet<>(List.of("apiElements", "runtimeElements"));
        for (Object item : variants) {
            if (!(item instanceof Map<?, ?> variant)) {
                continue;
            }
            if (!(variant.get("name") instanceof String nameObj)
                    || !("apiElements".equals(nameObj) || "runtimeElements".equals(nameObj))) {
                continue;
            }
            if (!remaining.remove(nameObj)) {
                throw new IllegalStateException("Duplicate variant " + nameObj + " in " + artifactId);
            }
            Object attrsRaw = variant.get("attributes");
            if (!(attrsRaw instanceof Map<?, ?> attrs)) {
                throw new IllegalStateException(artifactId + ".module variant " + nameObj + " missing attributes");
            }
            Object jvmVer = attrs.get("org.gradle.jvm.version");
            if (!(jvmVer instanceof Long l) || l.longValue() != JvmIdentity.REQUIRED_FEATURE) {
                throw new IllegalStateException(
                    artifactId + ".module variant " + nameObj + " requires org.gradle.jvm.version="
                        + JvmIdentity.REQUIRED_FEATURE + ", got " + jvmVer);
            }
            Map<String, String> expected = !requireExternalCoreDep && "apiElements".equals(nameObj)
                ? Map.of() : expectedDependencies(requireExternalCoreDep, expectedVersion);
            Object raw = variant.containsKey("dependencies") ? variant.get("dependencies") : List.of();
            if (!(raw instanceof List<?> deps) || deps.size() != expected.size()) {
                throw new IllegalStateException("Unexpected dependencies on " + artifactId + " " + nameObj);
            }
            Set<String> seen = new HashSet<>();
            for (Object entry : deps) {
                if (!(entry instanceof Map<?, ?> dep)) {
                    throw new IllegalStateException("Malformed dependency in " + artifactId);
                }
                String key = dep.get("group") + ":" + dep.get("module");
                if (!seen.add(key) || !expected.containsKey(key)
                        || !Map.of("requires", expected.get(key)).equals(dep.get("version"))) {
                    throw new IllegalStateException("Unexpected dependency " + key + " on " + artifactId + " " + nameObj);
                }
            }
        }
        if (!remaining.isEmpty()) {
            throw new IllegalStateException(artifactId + ".module missing variants " + remaining);
        }
        return variants;
    }

    /**
     * Checks that both the core publication and Spring MVC are direct compile dependencies.
     *
     * @param pomXml UTF-8 POM XML content
     * @param expectedVersion expected exact version string
     * @throws IllegalStateException if the adapter POM cannot be parsed or has incorrect coordinates or dependencies
     */
    public static void verifyAdapterPom(String pomXml, String expectedVersion) {
        verifyPom(pomXml, "signalr-spring", expectedVersion);
    }

    /**
     * Verifies the generated POM's project coordinates and direct dependencies without resolving external XML.
     * Comments, dependency management and optional references cannot stand in for a transitive dependency.
     *
     * @param pomXml descriptor read from the staging repository
     * @param artifactId expected module name
     * @param version sealed project version
     * @throws IllegalStateException if the XML or any publication identity or scope is invalid
     */
    private static void verifyPom(String pomXml, String artifactId, String version) {
        boolean adapter = "signalr-spring".equals(artifactId);
        Map<String, String> expected = expectedDependencies(adapter, version);
        try {
            var factory = DocumentBuilderFactory.newDefaultInstance();
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            var doc = factory.newDocumentBuilder().parse(new InputSource(new StringReader(pomXml)));
            var xpath = XPathFactory.newDefaultInstance().newXPath();
            if (!"io.github.izuloom.korda".equals(xpath.evaluate("/project/groupId", doc))
                    || !artifactId.equals(xpath.evaluate("/project/artifactId", doc))
                    || !version.equals(xpath.evaluate("/project/version", doc))) {
                throw new IllegalStateException("Incorrect POM coordinates for " + artifactId);
            }
            XPathNodes dependencies = xpath.evaluateExpression("/project/dependencies/dependency", doc, XPathNodes.class);
            if (dependencies.size() != expected.size()) {
                throw new IllegalStateException("Unexpected POM dependencies for " + artifactId);
            }
            Set<String> seen = new HashSet<>();
            for (Node dep : dependencies) {
                String key = xpath.evaluate("groupId", dep) + ":" + xpath.evaluate("artifactId", dep);
                if (!seen.add(key) || !expected.containsKey(key)
                        || !expected.get(key).equals(xpath.evaluate("version", dep))
                        || !(adapter ? "compile" : "runtime").equals(xpath.evaluate("scope", dep))
                        || xpath.evaluateExpression("count(*)", dep, Integer.class) != 4) {
                    throw new IllegalStateException("Unexpected POM dependency " + key + " in " + artifactId);
                }
            }
        } catch (ParserConfigurationException | SAXException | IOException | XPathExpressionException ex) {
            throw new IllegalStateException("Cannot verify staged POM for " + artifactId, ex);
        }
    }

    /**
     * Verifies all staged artifacts and descriptors for both {@code signalr} and {@code signalr-spring} inside {@code <runDir>/repo}.
     *
     * @param runDir run root directory
     * @param version exact release or SHA-qualified version shared by both artifacts
     * @throws IOException if reading staged files fails
     */
    public static void verifyStagedPublications(Path runDir, String version) throws IOException {
        PublicationVersion.current().requireStaged(version);
        for (String artifact : List.of("signalr", "signalr-spring")) {
            Path dir = runDir.resolve("repo/io/github/izuloom/korda").resolve(artifact).resolve(version);
            WorkRoots.rejectSymlinkComponents(dir);
            String stem = artifact + "-" + version;
            for (String suffix : List.of(".jar", "-sources.jar", "-javadoc.jar", ".pom", ".module")) {
                Path required = dir.resolve(stem + suffix);
                if (!Files.isRegularFile(required, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IllegalStateException("Missing required staged publication artifact: " + required);
                }
            }
            JvmIdentity.verifyJarBytecode(dir.resolve(stem + ".jar"), true);
            verifyPom(Files.readString(dir.resolve(stem + ".pom")), artifact, version);
            String metadata = Files.readString(dir.resolve(stem + ".module"));
            List<?> variants = verifiedVariants(metadata, artifact, version, "signalr-spring".equals(artifact));
            verifyVariantFiles(dir, stem, variants);
        }
    }

    /**
     * Matches each Gradle variant to one staged JAR and verifies its relative URL, size and SHA-256.
     *
     * @param dir version directory containing the publication
     * @param stem artifact ID and exact version separated by a dash
     * @param variants parsed Gradle module variants
     * @throws IOException if a staged JAR cannot be read
     * @throws IllegalStateException if a variant or JAR differs from the expected publication
     */
    static void verifyVariantFiles(Path dir, String stem, List<?> variants) throws IOException {
        Map<String, String> suffixes = Map.of("apiElements", ".jar", "runtimeElements", ".jar",
            "sourcesElements", "-sources.jar", "javadocElements", "-javadoc.jar");
        Set<String> remaining = new HashSet<>(suffixes.keySet());
        for (Object item : variants) {
            if (!(item instanceof Map<?, ?> variant) || !(variant.get("name") instanceof String name)
                    || !remaining.remove(name) || !(variant.get("files") instanceof List<?> files)
                    || files.size() != 1 || !(files.getFirst() instanceof Map<?, ?> file)) {
                throw new IllegalStateException("Unexpected Gradle publication variant for " + stem);
            }
            String jar = stem + suffixes.get(name);
            Path staged = dir.resolve(jar);
            if (!jar.equals(file.get("name")) || !jar.equals(file.get("url"))
                    || !Long.valueOf(Files.size(staged)).equals(file.get("size"))
                    || !DigestSets.sha256Hex(staged).equals(file.get("sha256"))) {
                throw new IllegalStateException("Gradle artifact mismatch for " + jar + " in " + name);
            }
        }
        if (!remaining.isEmpty()) {
            throw new IllegalStateException("Missing Gradle publication variants for " + stem + ": " + remaining);
        }
    }

    /**
     * Requires one complete, distinct attempt per mandatory selector. An incomplete retry cannot be
     * hidden by an earlier passing receipt. Optional native results have no effect on this check.
     *
     * @param runDir verified run root containing the sealed manifest
     * @param manifest verified manifest for this run
     * @throws IOException if scanning an attempt or reading its receipt fails
     * @throws IllegalStateException if a selector has missing, duplicated or inconsistent evidence
     */
    public static void verifyAllReaderReceipts(Path runDir, RunManifest manifest) throws IOException {
        Path resultsDir = runDir.resolve("results");
        String digest = DigestSets.sha256Hex(runDir.resolve("run.json"));
        Set<UUID> ids = new HashSet<>();
        for (String selector : REQUIRED_READERS) {
            Path selectorDir = resultsDir.resolve(selector);
            WorkRoots.rejectSymlinkComponents(selectorDir);
            if (!Files.isDirectory(selectorDir, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalStateException("Missing required child reader result directory for '" + selector + "'");
            }
            UUID attempt;
            try (var attempts = Files.list(selectorDir)) {
                List<Path> entries = attempts.limit(2).toList();
                if (entries.size() != 1 || !Files.isDirectory(entries.getFirst(), LinkOption.NOFOLLOW_LINKS)) {
                    throw new IllegalStateException("Expected exactly one attempt for " + selector);
                }
                attempt = WorkRoots.parseId(entries.getFirst().getFileName().toString());
            }
            if (!ids.add(attempt)) {
                throw new IllegalStateException("Repeated reader attempt UUID: " + attempt);
            }
            Path dir = selectorDir.resolve(attempt.toString());
            String verified = verifyReceipt(dir, manifest, selector, attempt, digest);
            Path marker = dir.resolve("receipt.sha256");
            if (!Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalStateException("Missing reader completion for " + selector);
            }
            if (!Files.readString(marker).equals(verified)) {
                throw new IllegalStateException("Reader completion mismatch for " + selector);
            }
        }
    }

    /**
     * Records the digest of the validated receipt once Gradle finishes the complete JUnit suite.
     * The test worker writes only receipt.json. A failed or skipped suite never reaches this step.
     *
     * @param runDir verified run directory
     * @param manifest validated producer manifest
     * @param selector registered reader name
     * @param attempt UUID assigned before starting the reader
     * @param digest original manifest SHA-256
     * @throws IOException if reading evidence fails or a completion marker already exists
     * @throws IllegalStateException if the receipt is missing or inconsistent
     */
    static void finishReader(Path runDir, RunManifest manifest, String selector, UUID attempt, String digest)
            throws IOException {
        Path dir = runDir.resolve("results").resolve(selector).resolve(attempt.toString());
        String verified = verifyReceipt(dir, manifest, selector, attempt, digest);
        Files.writeString(dir.resolve("receipt.sha256"), verified, StandardOpenOption.CREATE_NEW);
    }

    /**
     * Verifies the schema-1 JSON receipt at {@code results/<selector>/<attemptId>/receipt.json}.
     * The fields are {@code schema}, {@code selector}, {@code runId}, {@code attemptId}, {@code korda},
     * {@code version}, {@code toolsJava}, {@code fixtures}, {@code locks}, {@code manifestSha256} and
     * {@code status}. The digest covers the exact UTF-8 bytes of run.json, including its final newline.
     *
     * @param dir directory for this attempt
     * @param manifest validated producer manifest
     * @param selector registered reader name
     * @param attempt UUID assigned before starting the reader
     * @param digest original manifest SHA-256 observed before starting the reader
     * @return lowercase SHA-256 of the exact receipt bytes
     * @throws IOException if the receipt cannot be read
     * @throws IllegalStateException if any field is missing, unexpected or disagrees with the execution
     */
    private static String verifyReceipt(Path dir, RunManifest manifest, String selector, UUID attempt, String digest)
            throws IOException {
        Path path = dir.resolve("receipt.json");
        WorkRoots.rejectSymlinkComponents(path);
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("Missing child reader receipt: " + path);
        }
        String content = Files.readString(path, StandardCharsets.UTF_8);
        Map<String, Object> receipt = JsonStrict.parseObject(content);
        if (!RECEIPT_KEYS.equals(receipt.keySet())
                || !Long.valueOf(1L).equals(receipt.get("schema"))
                || !selector.equals(receipt.get("selector"))
                || !attempt.toString().equals(receipt.get("attemptId"))
                || !digest.equals(receipt.get("manifestSha256"))
                || !manifest.runId().equals(receipt.get("runId"))
                || !manifest.korda().equals(receipt.get("korda"))
                || !manifest.version().equals(receipt.get("version"))
                || !manifest.tools().java().equals(receipt.get("toolsJava"))
                || !manifest.fixtures().equals(receipt.get("fixtures"))
                || !manifest.locks().equals(receipt.get("locks"))) {
            throw new IllegalStateException("Receipt identity mismatch in " + path);
        }
        if (!"PASS".equals(receipt.get("status"))) {
            throw new IllegalStateException("Child reader '" + selector + "' did not pass in " + path);
        }
        return DigestSets.sha256Hex(content.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Supplies the exact SR-ARCH and SR-SPRING dependencies shared by the published metadata formats.
     *
     * @param adapter whether the current publication is the adapter
     * @param version immutable core version for the adapter's API dependency
     * @return group and artifact names mapped to their required versions
     */
    private static Map<String, String> expectedDependencies(boolean adapter, String version) {
        return adapter
            ? Map.of("io.github.izuloom.korda:signalr", version, "org.springframework:spring-webmvc", "7.1.0")
            : Map.of("tools.jackson.core:jackson-core", "3.1.8", "org.msgpack:msgpack-core", "0.9.12");
    }
}
