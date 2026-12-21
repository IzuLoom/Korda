package lab.stage;

import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.lang.classfile.Annotation;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.MethodModel;
import java.lang.classfile.attribute.PermittedSubclassesAttribute;
import java.lang.classfile.attribute.RecordAttribute;
import java.lang.classfile.attribute.RuntimeInvisibleAnnotationsAttribute;
import java.lang.classfile.attribute.RuntimeVisibleAnnotationsAttribute;
import java.lang.classfile.constantpool.ClassEntry;
import java.lang.classfile.constantpool.PoolEntry;
import java.lang.classfile.constantpool.Utf8Entry;
import java.lang.reflect.AccessFlag;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import javax.xml.xpath.XPathException;
import javax.xml.xpath.XPathExpressionException;
import javax.xml.xpath.XPathFactory;
import javax.xml.xpath.XPathNodes;
import lab.bootstrap.JsonStrict;
import lab.bootstrap.JvmIdentity;
import lab.bootstrap.WorkRoots;
import org.w3c.dom.Document;
import org.w3c.dom.Node;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;

/**
 * Deep SR-B01, SR-B02, and SR-G01 verifier for staged SignalR qualification publications.
 * Validates exact two-family layout, checksum sidecars, POM and Gradle module descriptors,
 * ZIP hygiene, class-file version 71.0, public generic ABI, sources parity, Javadoc hygiene,
 * Spring Boot auto-configuration imports, and absence of forbidden assets.
 */
public final class PublicationStageVerifier {
    /** Lowercase hexadecimal encoder for MD5, SHA-1, SHA-256, and SHA-512 comparisons. */
    private static final HexFormat LOWER_HEX = HexFormat.of();
    /** Strict immutable qualification version format ({@code 0.1.0-sr.<40-hex>}). */
    private static final Pattern VERSION_PATTERN = Pattern.compile("^0\\.1\\.0-sr\\.[0-9a-f]{40}$");
    /** Exact two publication artifact IDs permitted in the staged repository. */
    private static final List<String> FAMILIES = List.of("signalr", "signalr-spring");
    /** Exact five primary artifact/descriptor suffixes required per version directory. */
    private static final List<String> PRIMARY_SUFFIXES = List.of(
        ".jar", "-sources.jar", "-javadoc.jar", ".pom", ".module"
    );
    /** Exact four checksum sidecar algorithms required for every primary file and metadata file. */
    private static final Map<String, String> CHECKSUM_ALGORITHMS = new LinkedHashMap<>();
    static {
        CHECKSUM_ALGORITHMS.put(".md5", "MD5");
        CHECKSUM_ALGORITHMS.put(".sha1", "SHA-1");
        CHECKSUM_ALGORITHMS.put(".sha256", "SHA-256");
        CHECKSUM_ALGORITHMS.put(".sha512", "SHA-512");
    }
    /** Forbidden native binary extensions inside any staged archive. */
    private static final List<String> FORBIDDEN_NATIVE_EXTENSIONS = List.of(
        ".so", ".dylib", ".dll", ".jnilib", ".a", ".lib", ".exe"
    );
    /** Forbidden credential/key material extensions inside any staged archive. */
    private static final List<String> FORBIDDEN_CREDENTIAL_EXTENSIONS = List.of(
        ".pem", ".key", ".p12", ".pfx", ".jks"
    );
    /** Forbidden shaded, host, test, or Kotlin package prefixes in main JARs. */
    private static final List<String> FORBIDDEN_MAIN_PREFIXES = List.of(
        "lab/", "host/", "org/junit/", "tools/jackson/", "org/msgpack/",
        "org/springframework/", "jakarta/", "org/apache/", "kotlin/", "META-INF/kotlin/"
    );
    /** Path of the Spring Boot 4 auto-configuration registration resource. */
    private static final String AUTO_CONFIG_IMPORTS =
        "META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports";
    /** Expected trimmed content of {@link #AUTO_CONFIG_IMPORTS} inside {@code signalr-spring.jar}. */
    private static final String EXPECTED_AUTO_CONFIG_CLASS =
        "io.github.izuloom.korda.signalr.spring.SignalRAutoConfiguration";
    /** Exact 40 public classes mandated by SR-API for {@code signalr.jar}. */
    private static final Set<String> EXPECTED_CORE_PUBLIC_CLASSES = Set.of(
        "io/github/izuloom/korda/signalr/HubValue",
        "io/github/izuloom/korda/signalr/HubValue$Null",
        "io/github/izuloom/korda/signalr/HubValue$Bool",
        "io/github/izuloom/korda/signalr/HubValue$Text",
        "io/github/izuloom/korda/signalr/HubValue$Int",
        "io/github/izuloom/korda/signalr/HubValue$Decimal",
        "io/github/izuloom/korda/signalr/HubValue$Binary",
        "io/github/izuloom/korda/signalr/HubValue$Sequence",
        "io/github/izuloom/korda/signalr/HubValue$ObjectValue",
        "io/github/izuloom/korda/signalr/HubCodec",
        "io/github/izuloom/korda/signalr/HubCodecs",
        "io/github/izuloom/korda/signalr/ServerOptions",
        "io/github/izuloom/korda/signalr/SignalRServer",
        "io/github/izuloom/korda/signalr/HubEndpoint",
        "io/github/izuloom/korda/signalr/HubEndpoint$Builder",
        "io/github/izuloom/korda/signalr/HubIdentity",
        "io/github/izuloom/korda/signalr/HubAccess",
        "io/github/izuloom/korda/signalr/HubLifecycle",
        "io/github/izuloom/korda/signalr/HubConnection",
        "io/github/izuloom/korda/signalr/HubCall",
        "io/github/izuloom/korda/signalr/Arguments",
        "io/github/izuloom/korda/signalr/HubArguments",
        "io/github/izuloom/korda/signalr/HubMethod",
        "io/github/izuloom/korda/signalr/HubStream",
        "io/github/izuloom/korda/signalr/CancellationToken",
        "io/github/izuloom/korda/signalr/CancellationToken$Registration",
        "io/github/izuloom/korda/signalr/CancellationSource",
        "io/github/izuloom/korda/signalr/HubAudience",
        "io/github/izuloom/korda/signalr/HubAudience$Kind",
        "io/github/izuloom/korda/signalr/HubClients",
        "io/github/izuloom/korda/signalr/HubGroups",
        "io/github/izuloom/korda/signalr/HubException",
        "io/github/izuloom/korda/signalr/HubFailure",
        "io/github/izuloom/korda/signalr/HubFailure$Code",
        "io/github/izuloom/korda/signalr/spi/TransportRequest",
        "io/github/izuloom/korda/signalr/spi/Exchange",
        "io/github/izuloom/korda/signalr/spi/Format",
        "io/github/izuloom/korda/signalr/spi/SocketListener",
        "io/github/izuloom/korda/signalr/spi/SocketWriter",
        "io/github/izuloom/korda/signalr/spi/BodyTooLargeException"
    );
    /** Exact 8 sealed permitted subclasses of {@code HubValue}. */
    private static final Set<String> EXPECTED_HUB_VALUE_PERMITTED = Set.of(
        "io/github/izuloom/korda/signalr/HubValue$Null",
        "io/github/izuloom/korda/signalr/HubValue$Bool",
        "io/github/izuloom/korda/signalr/HubValue$Text",
        "io/github/izuloom/korda/signalr/HubValue$Int",
        "io/github/izuloom/korda/signalr/HubValue$Decimal",
        "io/github/izuloom/korda/signalr/HubValue$Binary",
        "io/github/izuloom/korda/signalr/HubValue$Sequence",
        "io/github/izuloom/korda/signalr/HubValue$ObjectValue"
    );
    /** Generic interfaces whose class-level {@code SignatureAttribute} must be retained. */
    private static final Set<String> EXPECTED_CLASS_SIGNATURE_TYPES = Set.of(
        "io/github/izuloom/korda/signalr/HubCodec",
        "io/github/izuloom/korda/signalr/HubMethod",
        "io/github/izuloom/korda/signalr/HubStream"
    );
    /** Public API types whose generic method {@code SignatureAttribute} entries must be retained. */
    private static final Set<String> EXPECTED_MEMBER_SIGNATURE_TYPES = Set.of(
        "io/github/izuloom/korda/signalr/HubEndpoint$Builder",
        "io/github/izuloom/korda/signalr/HubClients"
    );
    /** Core record classes that must carry a {@code RecordAttribute}. */
    private static final Set<String> EXPECTED_CORE_RECORD_TYPES = Set.of(
        "io/github/izuloom/korda/signalr/HubValue$Text",
        "io/github/izuloom/korda/signalr/HubIdentity",
        "io/github/izuloom/korda/signalr/HubAudience",
        "io/github/izuloom/korda/signalr/ServerOptions",
        "io/github/izuloom/korda/signalr/spi/TransportRequest"
    );
    /** Exact 28 public top-level HTML pages expected in {@code signalr-javadoc.jar}. */
    private static final Set<String> EXPECTED_CORE_JAVADOC_PAGES = Set.of(
        "io/github/izuloom/korda/signalr/Arguments.html",
        "io/github/izuloom/korda/signalr/CancellationSource.html",
        "io/github/izuloom/korda/signalr/CancellationToken.html",
        "io/github/izuloom/korda/signalr/HubAccess.html",
        "io/github/izuloom/korda/signalr/HubArguments.html",
        "io/github/izuloom/korda/signalr/HubAudience.html",
        "io/github/izuloom/korda/signalr/HubCall.html",
        "io/github/izuloom/korda/signalr/HubClients.html",
        "io/github/izuloom/korda/signalr/HubCodec.html",
        "io/github/izuloom/korda/signalr/HubCodecs.html",
        "io/github/izuloom/korda/signalr/HubConnection.html",
        "io/github/izuloom/korda/signalr/HubEndpoint.html",
        "io/github/izuloom/korda/signalr/HubException.html",
        "io/github/izuloom/korda/signalr/HubFailure.html",
        "io/github/izuloom/korda/signalr/HubGroups.html",
        "io/github/izuloom/korda/signalr/HubIdentity.html",
        "io/github/izuloom/korda/signalr/HubLifecycle.html",
        "io/github/izuloom/korda/signalr/HubMethod.html",
        "io/github/izuloom/korda/signalr/HubStream.html",
        "io/github/izuloom/korda/signalr/HubValue.html",
        "io/github/izuloom/korda/signalr/ServerOptions.html",
        "io/github/izuloom/korda/signalr/SignalRServer.html",
        "io/github/izuloom/korda/signalr/spi/BodyTooLargeException.html",
        "io/github/izuloom/korda/signalr/spi/Exchange.html",
        "io/github/izuloom/korda/signalr/spi/Format.html",
        "io/github/izuloom/korda/signalr/spi/SocketListener.html",
        "io/github/izuloom/korda/signalr/spi/SocketWriter.html",
        "io/github/izuloom/korda/signalr/spi/TransportRequest.html"
    );
    /** Exact 4 public classes mandated by SR-SPRING for {@code signalr-spring.jar}. */
    private static final Set<String> EXPECTED_SPRING_PUBLIC_CLASSES = Set.of(
        "io/github/izuloom/korda/signalr/spring/SignalRMvcConfiguration",
        "io/github/izuloom/korda/signalr/spring/SignalRAutoConfiguration",
        "io/github/izuloom/korda/signalr/spring/SignalRSecurity",
        "io/github/izuloom/korda/signalr/spring/SignalRIdentityResolver"
    );
    /** Exact 4 public top-level HTML pages expected in {@code signalr-spring-javadoc.jar}. */
    private static final Set<String> EXPECTED_SPRING_JAVADOC_PAGES = Set.of(
        "io/github/izuloom/korda/signalr/spring/SignalRMvcConfiguration.html",
        "io/github/izuloom/korda/signalr/spring/SignalRAutoConfiguration.html",
        "io/github/izuloom/korda/signalr/spring/SignalRSecurity.html",
        "io/github/izuloom/korda/signalr/spring/SignalRIdentityResolver.html"
    );

    /** Prevents instantiation of this stateless verifier class. */
    private PublicationStageVerifier() {}

    /**
     * Runs the complete publication verification suite over {@code <runDir>/repo} for {@code expectedVersion}.
     * When {@code kordaRoot} is non-null, also enforces byte-for-byte parity between staged {@code -sources.jar}
     * entries and committed module sources and rejects any leaked local checkout paths.
     *
     * @param runDir exclusive run directory containing {@code repo/}
     * @param expectedVersion immutable version string ({@code 0.1.0-sr.<40-hex>})
     * @param kordaRoot optional clean Korda repository root for source-freshness checks, or {@code null}
     * @return verified publication summary with class counts and file totals
     * @throws IOException if reading staged files or archives fails
     */
    public static VerificationReport verify(Path runDir, String expectedVersion, Path kordaRoot) throws IOException {
        if (runDir == null) {
            throw new IllegalArgumentException("runDir must not be null");
        }
        if (expectedVersion == null || !VERSION_PATTERN.matcher(expectedVersion).matches()) {
            throw new IllegalArgumentException(
                "expectedVersion must match 0.1.0-sr.<40-hex>, got: " + expectedVersion);
        }
        Path normalizedRunDir = runDir.toAbsolutePath().normalize();
        Path repoDir = normalizedRunDir.resolve("repo");
        WorkRoots.rejectSymlinkComponents(repoDir);
        if (!Files.isDirectory(repoDir, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("Missing staged repository directory: " + repoDir);
        }

        int totalFiles = verifyStrictTwoFamilyLayout(repoDir, expectedVersion);

        int coreClassCount = 0;
        int springClassCount = 0;
        Path normalizedKorda = kordaRoot == null ? null : kordaRoot.toAbsolutePath().normalize();

        for (String artifactId : FAMILIES) {
            Path artifactDir = repoDir.resolve("io/github/izuloom/korda").resolve(artifactId);
            Path metadataFile = artifactDir.resolve("maven-metadata.xml");
            verifyChecksums(metadataFile);
            verifyMavenMetadata(metadataFile, artifactId, expectedVersion);

            Path versionDir = artifactDir.resolve(expectedVersion);
            String stem = artifactId + "-" + expectedVersion;
            for (String suffix : PRIMARY_SUFFIXES) {
                verifyChecksums(versionDir.resolve(stem + suffix));
            }

            verifyPom(versionDir.resolve(stem + ".pom"), artifactId, expectedVersion);
            verifyGradleModule(versionDir.resolve(stem + ".module"), versionDir, artifactId, expectedVersion);

            int classCount = auditMainJar(versionDir.resolve(stem + ".jar"), artifactId);
            if ("signalr".equals(artifactId)) {
                coreClassCount = classCount;
            } else {
                springClassCount = classCount;
            }
            auditSourcesJar(versionDir.resolve(stem + "-sources.jar"), artifactId, normalizedKorda, normalizedRunDir);
            auditJavadocJar(versionDir.resolve(stem + "-javadoc.jar"), artifactId, normalizedKorda, normalizedRunDir);
        }

        return new VerificationReport(expectedVersion, coreClassCount, springClassCount, totalFiles);
    }

    /**
     * Walks {@code repoDir} rejecting symlinks and enforcing strictly the two permitted artifact families,
     * one expected version directory per family, and exact primary + checksum sidecar file sets.
     *
     * @param repoDir staged {@code repo/} directory
     * @param expectedVersion immutable publication version
     * @return exact number of regular files verified under {@code repoDir}
     * @throws IOException if walking {@code repoDir} fails
     */
    private static int verifyStrictTwoFamilyLayout(Path repoDir, String expectedVersion) throws IOException {
        Set<String> expectedDirs = new TreeSet<>();
        expectedDirs.add("");
        expectedDirs.add("io");
        expectedDirs.add("io/github");
        expectedDirs.add("io/github/izuloom");
        expectedDirs.add("io/github/izuloom/korda");

        Set<String> expectedFiles = new TreeSet<>();
        for (String artifactId : FAMILIES) {
            String base = "io/github/izuloom/korda/" + artifactId;
            String verBase = base + "/" + expectedVersion;
            expectedDirs.add(base);
            expectedDirs.add(verBase);

            addWithSidecars(expectedFiles, base + "/maven-metadata.xml");
            String stem = verBase + "/" + artifactId + "-" + expectedVersion;
            for (String suffix : PRIMARY_SUFFIXES) {
                addWithSidecars(expectedFiles, stem + suffix);
            }
        }

        Set<String> actualDirs = new TreeSet<>();
        Set<String> actualFiles = new TreeSet<>();
        try (var walk = Files.walk(repoDir)) {
            for (Path p : walk.toList()) {
                if (Files.isSymbolicLink(p)) {
                    throw new IllegalStateException("Symbolic link forbidden under staged repo: " + p);
                }
                String rel = repoDir.relativize(p).toString().replace('\\', '/');
                if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
                    actualDirs.add(rel);
                } else if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                    actualFiles.add(rel);
                } else {
                    throw new IllegalStateException("Unexpected non-regular file under staged repo: " + p);
                }
            }
        }

        if (!expectedDirs.equals(actualDirs)) {
            Set<String> missingDirs = new TreeSet<>(expectedDirs);
            missingDirs.removeAll(actualDirs);
            Set<String> extraDirs = new TreeSet<>(actualDirs);
            extraDirs.removeAll(expectedDirs);
            throw new IllegalStateException(
                "Staged repository directory layout mismatch: missing=" + missingDirs + ", unexpected=" + extraDirs);
        }
        if (!expectedFiles.equals(actualFiles)) {
            Set<String> missingFiles = new TreeSet<>(expectedFiles);
            missingFiles.removeAll(actualFiles);
            Set<String> extraFiles = new TreeSet<>(actualFiles);
            extraFiles.removeAll(expectedFiles);
            throw new IllegalStateException(
                "Staged repository file inventory mismatch: missing=" + missingFiles + ", unexpected=" + extraFiles);
        }
        return actualFiles.size();
    }

    /**
     * Adds a primary staged path together with its required {@code .md5}, {@code .sha1}, {@code .sha256},
     * and {@code .sha512} checksum sidecar paths to {@code target}.
     *
     * @param target mutable set of expected relative POSIX paths
     * @param primaryRel relative POSIX path of the primary file
     */
    private static void addWithSidecars(Set<String> target, String primaryRel) {
        target.add(primaryRel);
        for (String ext : CHECKSUM_ALGORITHMS.keySet()) {
            target.add(primaryRel + ext);
        }
    }

    /**
     * Verifies all four checksum sidecar files ({@code .md5}, {@code .sha1}, {@code .sha256}, {@code .sha512})
     * against the exact bytes of {@code primaryFile}.
     *
     * @param primaryFile regular staged primary artifact, descriptor, or metadata file
     * @throws IOException if reading the file or any sidecar fails
     */
    private static void verifyChecksums(Path primaryFile) throws IOException {
        byte[] content = Files.readAllBytes(primaryFile);
        for (Map.Entry<String, String> entry : CHECKSUM_ALGORITHMS.entrySet()) {
            Path sidecar = primaryFile.resolveSibling(primaryFile.getFileName() + entry.getKey());
            if (!Files.isRegularFile(sidecar, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalStateException("Missing checksum sidecar: " + sidecar);
            }
            String expected = digestHex(content, entry.getValue());
            String actual = Files.readString(sidecar, StandardCharsets.UTF_8).strip();
            if (!expected.equals(actual)) {
                throw new IllegalStateException(
                    "Checksum mismatch for " + sidecar + ": expected " + expected + ", got " + actual);
            }
        }
    }

    /**
     * Verifies {@code maven-metadata.xml} using an XXE-disabled XML parser for exact coordinates,
     * single expected version, and zero {@code SNAPSHOT} references.
     *
     * @param metadataFile path to {@code maven-metadata.xml}
     * @param artifactId expected artifact ID
     * @param expectedVersion expected immutable version string
     * @throws IOException if reading the metadata file fails
     */
    private static void verifyMavenMetadata(Path metadataFile, String artifactId, String expectedVersion)
            throws IOException {
        String xml = Files.readString(metadataFile, StandardCharsets.UTF_8);
        if (xml.toUpperCase(Locale.ROOT).contains("SNAPSHOT")) {
            throw new IllegalStateException("SNAPSHOT forbidden in " + metadataFile);
        }
        Document doc = parseXmlSecure(xml, metadataFile.toString());
        var xpath = XPathFactory.newDefaultInstance().newXPath();
        try {
            if (!"io.github.izuloom.korda".equals(xpath.evaluate("/metadata/groupId", doc))
                    || !artifactId.equals(xpath.evaluate("/metadata/artifactId", doc))) {
                throw new IllegalStateException("Incorrect groupId/artifactId in " + metadataFile);
            }
            XPathNodes versions = xpath.evaluateExpression("/metadata/versioning/versions/version", doc, XPathNodes.class);
            if (versions.size() != 1 || !expectedVersion.equals(versions.get(0).getTextContent().trim())) {
                throw new IllegalStateException(
                    "maven-metadata.xml must list strictly version " + expectedVersion + " in " + metadataFile);
            }
            String latest = xpath.evaluate("/metadata/versioning/latest", doc).trim();
            if (!latest.isEmpty() && !expectedVersion.equals(latest)) {
                throw new IllegalStateException("Unexpected <latest> version in " + metadataFile + ": " + latest);
            }
            String release = xpath.evaluate("/metadata/versioning/release", doc).trim();
            if (!release.isEmpty() && !expectedVersion.equals(release)) {
                throw new IllegalStateException("Unexpected <release> version in " + metadataFile + ": " + release);
            }
        } catch (XPathException ex) {
            throw new IllegalStateException("Failed XPath evaluation on " + metadataFile, ex);
        }
    }

    /**
     * Checks a release POM for the exact coordinates and direct dependencies. Forbids inherited,
     * managed and profile-specific dependencies or repository overrides that change resolution.
     *
     * @param pomFile path to staged {@code .pom}
     * @param artifactId expected artifact ID
     * @param expectedVersion expected immutable version
     * @throws IOException if reading the POM fails
     */
    private static void verifyPom(Path pomFile, String artifactId, String expectedVersion) throws IOException {
        String xml = Files.readString(pomFile, StandardCharsets.UTF_8);
        if (xml.toUpperCase(Locale.ROOT).contains("SNAPSHOT")) {
            throw new IllegalStateException("SNAPSHOT forbidden in POM: " + pomFile);
        }
        Document doc = parseXmlSecure(xml, pomFile.toString());
        var xpath = XPathFactory.newDefaultInstance().newXPath();
        boolean adapter = "signalr-spring".equals(artifactId);
        Map<String, String> expectedDeps = expectedDependencies(adapter, expectedVersion);
        String expectedScope = adapter ? "compile" : "runtime";
        try {
            for (String forbiddenTag : List.of("parent", "profiles", "dependencyManagement",
                    "repositories", "pluginRepositories", "distributionManagement")) {
                int count = xpath.evaluateExpression("count(//" + forbiddenTag + ")", doc, Integer.class);
                if (count != 0) {
                    throw new IllegalStateException("Forbidden <" + forbiddenTag + "> element in POM: " + pomFile);
                }
            }
            if (!"io.github.izuloom.korda".equals(xpath.evaluate("/project/groupId", doc))
                    || !artifactId.equals(xpath.evaluate("/project/artifactId", doc))
                    || !expectedVersion.equals(xpath.evaluate("/project/version", doc))) {
                throw new IllegalStateException("Incorrect POM coordinates in " + pomFile);
            }
            XPathNodes deps = xpath.evaluateExpression("/project/dependencies/dependency", doc, XPathNodes.class);
            if (deps.size() != expectedDeps.size()) {
                throw new IllegalStateException(
                    "Unexpected dependency count in " + pomFile + ": expected " + expectedDeps.size()
                        + ", got " + deps.size());
            }
            Set<String> seen = new HashSet<>();
            for (Node dep : deps) {
                String key = xpath.evaluate("groupId", dep) + ":" + xpath.evaluate("artifactId", dep);
                String depVersion = xpath.evaluate("version", dep);
                String depScope = xpath.evaluate("scope", dep);
                int childCount = xpath.evaluateExpression("count(*)", dep, Integer.class);
                if (!seen.add(key)
                        || !expectedDeps.containsKey(key)
                        || !expectedDeps.get(key).equals(depVersion)
                        || !expectedScope.equals(depScope)
                        || childCount != 4) {
                    throw new IllegalStateException(
                        "Invalid POM dependency '" + key + "' (version=" + depVersion + ", scope=" + depScope
                            + ", children=" + childCount + ") in " + pomFile);
                }
            }
        } catch (XPathExpressionException ex) {
            throw new IllegalStateException("Failed XPath verification on " + pomFile, ex);
        }
    }

    /**
     * Verifies a staged Gradle Module Metadata ({@code .module}) descriptor for zero SNAPSHOT, exact component,
     * four variants with their selection attributes, exact variant dependencies, and exact on-disk
     * file name, URL, size, MD5, SHA-1, SHA-256, and SHA-512 digests.
     *
     * @param moduleFile path to staged {@code .module} file
     * @param versionDir staged version directory containing the referenced JARs
     * @param artifactId expected module artifact ID
     * @param expectedVersion expected immutable version
     * @throws IOException if reading the descriptor or referenced JARs fails
     */
    private static void verifyGradleModule(
            Path moduleFile,
            Path versionDir,
            String artifactId,
            String expectedVersion) throws IOException {
        String json = Files.readString(moduleFile, StandardCharsets.UTF_8);
        if (json.toUpperCase(Locale.ROOT).contains("SNAPSHOT")) {
            throw new IllegalStateException("SNAPSHOT forbidden in Gradle module metadata: " + moduleFile);
        }
        Map<String, Object> root = JsonStrict.parseObject(json);
        if (!(root.get("component") instanceof Map<?, ?> comp)) {
            throw new IllegalStateException("Missing component block in " + moduleFile);
        }
        if (!"io.github.izuloom.korda".equals(comp.get("group"))
                || !artifactId.equals(comp.get("module"))
                || !expectedVersion.equals(comp.get("version"))) {
            throw new IllegalStateException("Component coordinates mismatch in " + moduleFile + ": " + comp);
        }
        if (!(root.get("variants") instanceof List<?> variants)) {
            throw new IllegalStateException("Missing variants array in " + moduleFile);
        }

        boolean adapter = "signalr-spring".equals(artifactId);
        String stem = artifactId + "-" + expectedVersion;
        Map<String, String> variantSuffixes = Map.of(
            "apiElements", ".jar",
            "runtimeElements", ".jar",
            "sourcesElements", "-sources.jar",
            "javadocElements", "-javadoc.jar"
        );
        Set<String> remaining = new HashSet<>(variantSuffixes.keySet());

        for (Object item : variants) {
            if (!(item instanceof Map<?, ?> variant) || !(variant.get("name") instanceof String name)) {
                throw new IllegalStateException("Malformed variant entry in " + moduleFile);
            }
            if (!remaining.remove(name)) {
                throw new IllegalStateException("Unexpected or duplicate variant '" + name + "' in " + moduleFile);
            }
            boolean library = "apiElements".equals(name) || "runtimeElements".equals(name);
            Map<String, Object> expectedAttributes = library
                ? Map.of("org.gradle.category", "library",
                    "org.gradle.dependency.bundling", "external",
                    "org.gradle.jvm.version", (long) JvmIdentity.REQUIRED_FEATURE,
                    "org.gradle.libraryelements", "jar",
                    "org.gradle.usage", "apiElements".equals(name) ? "java-api" : "java-runtime")
                : Map.of("org.gradle.category", "documentation",
                    "org.gradle.dependency.bundling", "external",
                    "org.gradle.docstype", "sourcesElements".equals(name) ? "sources" : "javadoc",
                    "org.gradle.usage", "java-runtime");
            if (!expectedAttributes.equals(variant.get("attributes"))) {
                throw new IllegalStateException("Unexpected selection attributes on " + name + " in " + moduleFile
                    + ": expected " + expectedAttributes + ", got " + variant.get("attributes"));
            }
            if (library) {
                Map<String, String> expectedDeps = (!adapter && "apiElements".equals(name))
                    ? Map.of()
                    : expectedDependencies(adapter, expectedVersion);
                Object depsRaw = variant.containsKey("dependencies") ? variant.get("dependencies") : List.of();
                if (!(depsRaw instanceof List<?> deps) || deps.size() != expectedDeps.size()) {
                    throw new IllegalStateException(
                        "Unexpected dependency list on variant '" + name + "' in " + moduleFile);
                }
                Set<String> seenDeps = new HashSet<>();
                for (Object depObj : deps) {
                    if (!(depObj instanceof Map<?, ?> dep)
                            || !dep.keySet().equals(Set.of("group", "module", "version"))) {
                        throw new IllegalStateException("Malformed dependency entry in " + moduleFile);
                    }
                    String key = dep.get("group") + ":" + dep.get("module");
                    if (!seenDeps.add(key)
                            || !expectedDeps.containsKey(key)
                            || !Map.of("requires", expectedDeps.get(key)).equals(dep.get("version"))) {
                        throw new IllegalStateException(
                            "Unexpected dependency '" + key + "' on variant '" + name + "' in " + moduleFile);
                    }
                }
            } else if (variant.containsKey("dependencies") && !List.of().equals(variant.get("dependencies"))) {
                throw new IllegalStateException("Unexpected dependencies on " + name + " in " + moduleFile);
            }

            if (!(variant.get("files") instanceof List<?> files) || files.size() != 1
                    || !(files.getFirst() instanceof Map<?, ?> fileObj)) {
                throw new IllegalStateException(
                    "Variant '" + name + "' in " + moduleFile + " must reference strictly 1 artifact file");
            }
            String expectedFileName = stem + variantSuffixes.get(name);
            Path stagedJar = versionDir.resolve(expectedFileName);
            byte[] jarBytes = Files.readAllBytes(stagedJar);
            if (!expectedFileName.equals(fileObj.get("name"))
                    || !expectedFileName.equals(fileObj.get("url"))
                    || !Long.valueOf(jarBytes.length).equals(fileObj.get("size"))
                    || !digestHex(jarBytes, "SHA-512").equals(fileObj.get("sha512"))
                    || !digestHex(jarBytes, "SHA-256").equals(fileObj.get("sha256"))
                    || !digestHex(jarBytes, "SHA-1").equals(fileObj.get("sha1"))
                    || !digestHex(jarBytes, "MD5").equals(fileObj.get("md5"))) {
                throw new IllegalStateException(
                    "Variant '" + name + "' file metadata mismatch for " + expectedFileName + " in " + moduleFile);
            }
        }
        if (!remaining.isEmpty()) {
            throw new IllegalStateException("Missing required variants in " + moduleFile + ": " + remaining);
        }
    }

    /**
     * Audits a main publication JAR ({@code signalr.jar} or {@code signalr-spring.jar}) for ZIP hygiene,
     * bytecode version 71.0, class loader paths, package ownership, Kotlin metadata, exact public surface,
     * generic signatures, sealed/record attributes, auto-configuration imports, and constant-pool isolation.
     *
     * @param jarPath staged main JAR path
     * @param artifactId publication artifact ID ({@code signalr} or {@code signalr-spring})
     * @return number of verified class files inside the JAR
     * @throws IOException if opening or reading the JAR fails
     */
    private static int auditMainJar(Path jarPath, String artifactId) throws IOException {
        Set<String> entryNames = auditZipHygiene(jarPath);
        boolean isCore = "signalr".equals(artifactId);
        String modulePackage = isCore ? "io/github/izuloom/korda/signalr" : "io/github/izuloom/korda/signalr/spring";

        int classCount = 0;
        Set<String> publicSurface = new TreeSet<>();
        Map<String, ClassModel> parsedPublic = new HashMap<>();
        boolean sawAutoConfigImports = false;

        try (ZipFile zip = new ZipFile(jarPath.toFile())) {
            for (String name : entryNames) {
                ZipEntry entry = zip.getEntry(name);
                if (entry == null || entry.isDirectory()) {
                    continue;
                }
                if (name.endsWith(".java")) {
                    throw new IllegalStateException("Source file forbidden in main JAR " + jarPath + ": " + name);
                }
                if (name.endsWith(".kotlin_module") || name.endsWith(".kotlin_builtins")) {
                    throw new IllegalStateException("Kotlin metadata asset forbidden in main JAR " + jarPath + ": " + name);
                }
                for (String forbiddenPrefix : FORBIDDEN_MAIN_PREFIXES) {
                    if (name.startsWith(forbiddenPrefix)) {
                        throw new IllegalStateException(
                            "Forbidden shaded/host/test/Kotlin entry in " + jarPath + ": " + name);
                    }
                }
                if (name.endsWith("Test.class") || name.matches(".*Test\\$.*\\.class$")) {
                    throw new IllegalStateException("Test class forbidden in main JAR " + jarPath + ": " + name);
                }
                if (AUTO_CONFIG_IMPORTS.equals(name)) {
                    sawAutoConfigImports = true;
                    if (isCore) {
                        throw new IllegalStateException(
                            "Core signalr.jar must not contain Spring Boot AutoConfiguration.imports");
                    }
                    String importsText = new String(readEntryBytes(zip, entry), StandardCharsets.UTF_8).trim();
                    if (!EXPECTED_AUTO_CONFIG_CLASS.equals(importsText)) {
                        throw new IllegalStateException(
                            "Unexpected AutoConfiguration.imports content in " + jarPath + ": '" + importsText + "'");
                    }
                }
                if (!name.endsWith(".class")) {
                    continue;
                }

                classCount++;
                byte[] classBytes = readEntryBytes(zip, entry);
                JvmIdentity.verifyClassfileHeader(classBytes, jarPath.getFileName() + "!/" + name);
                ClassModel model = ClassFile.of().parse(classBytes);
                rejectKotlinMetadataAnnotation(model, jarPath, name);

                String internalName = model.thisClass().asInternalName();
                if (!name.equals(internalName + ".class")) {
                    throw new IllegalStateException("Class " + internalName + " stored at wrong path " + jarPath + "!/" + name);
                }
                if (isDirectPackageMember(internalName, modulePackage)
                        || (isCore && isDirectPackageMember(internalName, modulePackage + "/spi"))) {
                    if (!model.flags().has(AccessFlag.PUBLIC)) {
                        throw new IllegalStateException("Non-public class in " + artifactId + " API: " + internalName);
                    }
                    publicSurface.add(internalName);
                    parsedPublic.put(internalName, model);
                } else if (!internalName.startsWith(modulePackage + "/internal/")) {
                    throw new IllegalStateException("Class outside " + artifactId + " packages: " + internalName);
                }
                if (!isCore) {
                    verifySpringConstantPoolIsolation(model, jarPath);
                }
            }
        }

        if (classCount == 0) {
            throw new IllegalStateException("Main JAR contains zero class files: " + jarPath);
        }

        if (isCore) {
            verifyCoreApiSurface(publicSurface, parsedPublic, jarPath);
        } else {
            if (!sawAutoConfigImports) {
                throw new IllegalStateException(
                    "Missing required " + AUTO_CONFIG_IMPORTS + " in " + jarPath);
            }
            verifySpringApiSurface(publicSurface, parsedPublic, jarPath);
        }
        return classCount;
    }

    /**
     * Verifies the exact 40 public classes of SR-API along with sealed permitted subclasses,
     * generic {@code SignatureAttribute} retention, and {@code RecordAttribute} metadata.
     *
     * @param publicSurface discovered public internal class names under root and SPI packages
     * @param parsedPublic parsed {@link ClassModel} map for public classes
     * @param jarPath audited JAR path for diagnostics
     */
    private static void verifyCoreApiSurface(
            Set<String> publicSurface,
            Map<String, ClassModel> parsedPublic,
            Path jarPath) {
        Set<String> expected = new TreeSet<>(EXPECTED_CORE_PUBLIC_CLASSES);
        if (!expected.equals(publicSurface)) {
            Set<String> missing = new TreeSet<>(expected);
            missing.removeAll(publicSurface);
            Set<String> extra = new TreeSet<>(publicSurface);
            extra.removeAll(expected);
            throw new IllegalStateException(
                "SR-API 40-class public surface mismatch in " + jarPath
                    + ": missing=" + missing + ", unexpected=" + extra);
        }

        ClassModel hubValue = parsedPublic.get("io/github/izuloom/korda/signalr/HubValue");
        Optional<PermittedSubclassesAttribute> permittedAttr = hubValue.findAttribute(Attributes.permittedSubclasses());
        if (permittedAttr.isEmpty()) {
            throw new IllegalStateException("HubValue missing PermittedSubclassesAttribute in " + jarPath);
        }
        Set<String> actualPermitted = new TreeSet<>();
        for (ClassEntry ce : permittedAttr.get().permittedSubclasses()) {
            actualPermitted.add(ce.asInternalName());
        }
        if (actualPermitted.size() != 8 || !actualPermitted.equals(new TreeSet<>(EXPECTED_HUB_VALUE_PERMITTED))) {
            throw new IllegalStateException(
                "HubValue must declare exact 8 permitted subclasses in " + jarPath + ", got " + actualPermitted);
        }

        for (String sigType : EXPECTED_CLASS_SIGNATURE_TYPES) {
            ClassModel model = parsedPublic.get(sigType);
            if (model.findAttribute(Attributes.signature()).isEmpty()) {
                throw new IllegalStateException("Missing generic SignatureAttribute on " + sigType + " in " + jarPath);
            }
        }
        for (String memberSigType : EXPECTED_MEMBER_SIGNATURE_TYPES) {
            ClassModel model = parsedPublic.get(memberSigType);
            boolean hasSignature = model.findAttribute(Attributes.signature()).isPresent();
            if (!hasSignature) {
                for (MethodModel m : model.methods()) {
                    if (m.findAttribute(Attributes.signature()).isPresent()) {
                        hasSignature = true;
                        break;
                    }
                }
            }
            if (!hasSignature) {
                throw new IllegalStateException(
                    "Missing generic SignatureAttribute on type or methods of " + memberSigType + " in " + jarPath);
            }
        }
        for (String recordType : EXPECTED_CORE_RECORD_TYPES) {
            ClassModel model = parsedPublic.get(recordType);
            Optional<RecordAttribute> recAttr = model.findAttribute(Attributes.record());
            if (recAttr.isEmpty() || recAttr.get().components().isEmpty()) {
                throw new IllegalStateException("Missing RecordAttribute on " + recordType + " in " + jarPath);
            }
        }
    }

    /**
     * Verifies the exact 4 public classes of SR-SPRING and the 3-component {@code SignalRSecurity} record.
     *
     * @param publicSurface discovered public internal class names in {@code io/github/izuloom/korda/signalr/spring}
     * @param parsedPublic parsed {@link ClassModel} map for public classes
     * @param jarPath audited JAR path for diagnostics
     */
    private static void verifySpringApiSurface(
            Set<String> publicSurface,
            Map<String, ClassModel> parsedPublic,
            Path jarPath) {
        Set<String> expected = new TreeSet<>(EXPECTED_SPRING_PUBLIC_CLASSES);
        if (!expected.equals(publicSurface)) {
            throw new IllegalStateException(
                "SR-SPRING 4-class public surface mismatch in " + jarPath
                    + ": expected=" + expected + ", actual=" + publicSurface);
        }
        ClassModel security = parsedPublic.get("io/github/izuloom/korda/signalr/spring/SignalRSecurity");
        Optional<RecordAttribute> recAttr = security.findAttribute(Attributes.record());
        if (recAttr.isEmpty() || recAttr.get().components().size() != 3) {
            int count = recAttr.map(r -> r.components().size()).orElse(-1);
            throw new IllegalStateException(
                "SignalRSecurity must be a record with 3 components in " + jarPath + ", got " + count);
        }
    }

    /**
     * Enforces constant-pool isolation inside {@code signalr-spring.jar}: only {@code SignalRAutoConfiguration}
     * may reference {@code org/springframework/boot/} and only {@code JakartaUpgrade} (plus nested classes)
     * may reference {@code jakarta/websocket/}.
     *
     * @param model parsed classfile model
     * @param jarPath audited JAR path for diagnostics
     */
    private static void verifySpringConstantPoolIsolation(ClassModel model, Path jarPath) {
        String thisName = model.thisClass().asInternalName();
        boolean allowBoot = "io/github/izuloom/korda/signalr/spring/SignalRAutoConfiguration".equals(thisName);
        boolean allowJakartaWs = "io/github/izuloom/korda/signalr/spring/internal/JakartaUpgrade".equals(thisName)
            || thisName.startsWith("io/github/izuloom/korda/signalr/spring/internal/JakartaUpgrade$");

        for (PoolEntry entry : model.constantPool()) {
            String value = null;
            if (entry instanceof ClassEntry ce) {
                value = ce.asInternalName();
            } else if (entry instanceof Utf8Entry ue) {
                value = ue.stringValue();
            }
            if (value == null) {
                continue;
            }
            if (!allowBoot && value.contains("org/springframework/boot/")) {
                throw new IllegalStateException(
                    "Forbidden org/springframework/boot/ constant-pool reference in " + thisName
                        + " (" + jarPath + "): " + value);
            }
            if (!allowJakartaWs && value.contains("jakarta/websocket/")) {
                throw new IllegalStateException(
                    "Forbidden jakarta/websocket/ constant-pool reference in " + thisName
                        + " (" + jarPath + "): " + value);
            }
        }
    }

    /**
     * Rejects any {@code Lkotlin/Metadata;} annotation on a compiled class file.
     *
     * @param model parsed classfile model
     * @param jarPath audited JAR path
     * @param entryName JAR entry name
     */
    private static void rejectKotlinMetadataAnnotation(ClassModel model, Path jarPath, String entryName) {
        Optional<RuntimeVisibleAnnotationsAttribute> visible =
            model.findAttribute(Attributes.runtimeVisibleAnnotations());
        if (visible.isPresent()) {
            for (Annotation ann : visible.get().annotations()) {
                if ("Lkotlin/Metadata;".equals(ann.className().stringValue())) {
                    throw new IllegalStateException(
                        "Forbidden Lkotlin/Metadata; annotation in " + jarPath + "!/" + entryName);
                }
            }
        }
        Optional<RuntimeInvisibleAnnotationsAttribute> invisible =
            model.findAttribute(Attributes.runtimeInvisibleAnnotations());
        if (invisible.isPresent()) {
            for (Annotation ann : invisible.get().annotations()) {
                if ("Lkotlin/Metadata;".equals(ann.className().stringValue())) {
                    throw new IllegalStateException(
                        "Forbidden Lkotlin/Metadata; annotation in " + jarPath + "!/" + entryName);
                }
            }
        }
    }

    /**
     * Audits a staged {@code -sources.jar} for ZIP hygiene, zero {@code .class} files, non-empty Java sources,
     * absence of leaked checkout paths, and byte-for-byte parity against committed module sources when
     * {@code kordaRoot} is provided.
     *
     * @param jarPath staged {@code -sources.jar} path
     * @param artifactId publication artifact ID ({@code signalr} or {@code signalr-spring})
     * @param kordaRoot optional Korda repository root for exact source-parity checks
     * @param runDir run root path whose absolute path must not leak into sources
     * @throws IOException if reading the JAR or source files fails
     */
    private static void auditSourcesJar(Path jarPath, String artifactId, Path kordaRoot, Path runDir)
            throws IOException {
        Set<String> entryNames = auditZipHygiene(jarPath);
        String expectedPackagePrefix = "signalr".equals(artifactId)
            ? "io/github/izuloom/korda/signalr/"
            : "io/github/izuloom/korda/signalr/spring/";
        List<String> forbiddenPaths = forbiddenLocalPathStrings(kordaRoot, runDir);

        Map<String, byte[]> jarJavaSources = new HashMap<>();
        try (ZipFile zip = new ZipFile(jarPath.toFile())) {
            for (String name : entryNames) {
                ZipEntry entry = zip.getEntry(name);
                if (entry == null || entry.isDirectory()) {
                    continue;
                }
                if (name.endsWith(".class")) {
                    throw new IllegalStateException("Compiled .class entry forbidden in sources JAR: " + jarPath + "!/" + name);
                }
                if (name.endsWith(".java")) {
                    if (!name.startsWith(expectedPackagePrefix)) {
                        throw new IllegalStateException(
                            "Unexpected .java path outside module root in " + jarPath + ": " + name);
                    }
                    byte[] bytes = readEntryBytes(zip, entry);
                    if (bytes.length == 0) {
                        throw new IllegalStateException("Empty .java entry in sources JAR: " + jarPath + "!/" + name);
                    }
                    String text = new String(bytes, StandardCharsets.UTF_8);
                    for (String leak : forbiddenPaths) {
                        if (text.contains(leak)) {
                            throw new IllegalStateException(
                                "Leaked local checkout/run path in sources JAR " + jarPath + "!/" + name);
                        }
                    }
                    jarJavaSources.put(name, bytes);
                }
            }
        }

        if (jarJavaSources.isEmpty()) {
            throw new IllegalStateException("Sources JAR contains zero .java entries: " + jarPath);
        }

        if (kordaRoot != null) {
            Path srcMainJava = kordaRoot.resolve("modules").resolve(artifactId).resolve("src/main/java");
            if (!Files.isDirectory(srcMainJava, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalStateException("Missing committed module source root: " + srcMainJava);
            }
            Map<String, byte[]> committed = new HashMap<>();
            try (var walk = Files.walk(srcMainJava)) {
                for (Path p : walk.toList()) {
                    if (Files.isSymbolicLink(p)) {
                        throw new IllegalStateException("Symlink forbidden in module sources: " + p);
                    }
                    if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS) && p.toString().endsWith(".java")) {
                        String rel = srcMainJava.relativize(p).toString().replace('\\', '/');
                        committed.put(rel, Files.readAllBytes(p));
                    }
                }
            }
            if (!committed.keySet().equals(jarJavaSources.keySet())) {
                Set<String> missing = new TreeSet<>(committed.keySet());
                missing.removeAll(jarJavaSources.keySet());
                Set<String> extra = new TreeSet<>(jarJavaSources.keySet());
                extra.removeAll(committed.keySet());
                throw new IllegalStateException(
                    "Stale or mismatched source file set in " + jarPath
                        + ": missing=" + missing + ", unexpected=" + extra);
            }
            for (Map.Entry<String, byte[]> entry : committed.entrySet()) {
                if (!Arrays.equals(entry.getValue(), jarJavaSources.get(entry.getKey()))) {
                    throw new IllegalStateException(
                        "Stale source bytes detected in " + jarPath + "!/" + entry.getKey());
                }
            }
        }
    }

    /**
     * Audits a staged {@code -javadoc.jar} for ZIP hygiene, required index and public type HTML pages,
     * zero {@code .class} entries, zero {@code internal/} pages, zero {@code -SNAPSHOT}, and zero
     * leaked local checkout/run paths.
     *
     * @param jarPath staged {@code -javadoc.jar} path
     * @param artifactId publication artifact ID ({@code signalr} or {@code signalr-spring})
     * @param kordaRoot optional Korda checkout root whose path must not leak
     * @param runDir run root whose path must not leak
     * @throws IOException if reading the Javadoc archive fails
     */
    private static void auditJavadocJar(Path jarPath, String artifactId, Path kordaRoot, Path runDir)
            throws IOException {
        Set<String> entryNames = auditZipHygiene(jarPath);
        List<String> forbiddenPaths = forbiddenLocalPathStrings(kordaRoot, runDir);

        if (!entryNames.contains("index.html")) {
            throw new IllegalStateException("Javadoc JAR missing index.html: " + jarPath);
        }
        if (!entryNames.contains("element-list")) {
            throw new IllegalStateException("Javadoc JAR missing element-list: " + jarPath);
        }
        Set<String> requiredPages = "signalr".equals(artifactId)
            ? EXPECTED_CORE_JAVADOC_PAGES
            : EXPECTED_SPRING_JAVADOC_PAGES;
        for (String page : requiredPages) {
            if (!entryNames.contains(page)) {
                throw new IllegalStateException("Javadoc JAR missing required public type page " + page + " in " + jarPath);
            }
        }

        try (ZipFile zip = new ZipFile(jarPath.toFile())) {
            for (String name : entryNames) {
                ZipEntry entry = zip.getEntry(name);
                if (entry == null || entry.isDirectory()) {
                    continue;
                }
                if (name.endsWith(".class")) {
                    throw new IllegalStateException("Compiled .class entry forbidden in Javadoc JAR: " + jarPath + "!/" + name);
                }
                if (name.contains("/internal/") || name.startsWith("internal/")) {
                    throw new IllegalStateException("Internal package documentation leaked in Javadoc JAR: " + jarPath + "!/" + name);
                }
                if (name.endsWith(".html") || name.equals("element-list") || name.endsWith(".js")) {
                    String content = new String(readEntryBytes(zip, entry), StandardCharsets.UTF_8);
                    if (content.contains("-SNAPSHOT")) {
                        throw new IllegalStateException("-SNAPSHOT leaked in Javadoc JAR " + jarPath + "!/" + name);
                    }
                    for (String leak : forbiddenPaths) {
                        if (content.contains(leak)) {
                            throw new IllegalStateException(
                                "Local checkout/run path leaked in Javadoc JAR " + jarPath + "!/" + name);
                        }
                    }
                    if (name.equals("element-list") && content.contains(".internal")) {
                        throw new IllegalStateException("Internal package listed in Javadoc element-list: " + jarPath);
                    }
                }
            }
        }
    }

    /**
     * Scans a JAR using raw {@link ZipInputStream} (to detect duplicate ZIP entries) and {@link ZipFile},
     * rejecting duplicate names, unsafe paths, control characters, native binaries, and credential assets.
     *
     * @param jarPath archive path to audit
     * @return verified set of unique ZIP entry names
     * @throws IOException if reading the archive fails
     */
    private static Set<String> auditZipHygiene(Path jarPath) throws IOException {
        Set<String> streamNames = new TreeSet<>();
        try (InputStream fileIn = Files.newInputStream(jarPath);
             ZipInputStream zis = new ZipInputStream(fileIn, StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                String name = entry.getName();
                validateZipEntryName(name, jarPath);
                if (!streamNames.add(name)) {
                    throw new IllegalStateException("Duplicate ZIP entry in " + jarPath + ": " + name);
                }
                zis.closeEntry();
            }
        }
        Set<String> centralNames = new TreeSet<>();
        try (ZipFile zip = new ZipFile(jarPath.toFile())) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                validateZipEntryName(name, jarPath);
                if (!centralNames.add(name)) {
                    throw new IllegalStateException("Duplicate central-directory ZIP entry in " + jarPath + ": " + name);
                }
            }
        }
        if (!streamNames.equals(centralNames)) {
            throw new IllegalStateException("ZIP local-header vs central-directory entry mismatch in " + jarPath);
        }
        return streamNames;
    }

    /**
     * Validates one ZIP entry path against empty/absolute paths, backslashes, dot segments,
     * control characters, native binary extensions, and credential file extensions.
     *
     * @param name raw ZIP entry name
     * @param jarPath owning archive path for diagnostics
     */
    private static void validateZipEntryName(String name, Path jarPath) {
        if (name == null || name.isEmpty()) {
            throw new IllegalStateException("Empty ZIP entry name in " + jarPath);
        }
        if (name.startsWith("/") || name.contains("\\")) {
            throw new IllegalStateException("Absolute or backslash ZIP entry forbidden in " + jarPath + ": " + name);
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                throw new IllegalStateException("Control character forbidden in ZIP entry of " + jarPath);
            }
        }
        String trimmed = name.endsWith("/") ? name.substring(0, name.length() - 1) : name;
        if (trimmed.isEmpty()) {
            throw new IllegalStateException("Root slash ZIP entry forbidden in " + jarPath);
        }
        for (String segment : trimmed.split("/", -1)) {
            if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment)) {
                throw new IllegalStateException("Unsafe ZIP path segment in " + jarPath + ": " + name);
            }
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        for (String ext : FORBIDDEN_NATIVE_EXTENSIONS) {
            if (lower.endsWith(ext)) {
                throw new IllegalStateException("Native binary asset forbidden in " + jarPath + ": " + name);
            }
        }
        for (String ext : FORBIDDEN_CREDENTIAL_EXTENSIONS) {
            if (lower.endsWith(ext)) {
                throw new IllegalStateException("Credential asset forbidden in " + jarPath + ": " + name);
            }
        }
    }

    /**
     * Parses XML text using an XXE-disabled {@link DocumentBuilderFactory}.
     *
     * @param xml UTF-8 XML text
     * @param label source label for error diagnostics
     * @return parsed DOM document
     */
    private static Document parseXmlSecure(String xml, String label) {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newDefaultInstance();
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            return factory.newDocumentBuilder().parse(new InputSource(new StringReader(xml)));
        } catch (ParserConfigurationException | SAXException | IOException ex) {
            throw new IllegalStateException("Failed to parse XML safely for " + label, ex);
        }
    }

    /**
     * Checks whether a JVM internal class name belongs directly to {@code packagePrefix} (not a subpackage).
     *
     * @param internalName JVM slash-separated internal class name
     * @param packagePrefix slash-separated package prefix without trailing slash
     * @return {@code true} if directly in {@code packagePrefix}
     */
    private static boolean isDirectPackageMember(String internalName, String packagePrefix) {
        String prefix = packagePrefix + "/";
        return internalName.startsWith(prefix) && internalName.indexOf('/', prefix.length()) < 0;
    }

    /**
     * Reads all bytes of a ZIP entry from an open {@link ZipFile}.
     *
     * @param zip open ZIP archive
     * @param entry target entry
     * @return entry byte content
     * @throws IOException if reading fails
     */
    private static byte[] readEntryBytes(ZipFile zip, ZipEntry entry) throws IOException {
        try (InputStream in = zip.getInputStream(entry)) {
            return in.readAllBytes();
        }
    }

    /**
     * Computes a lowercase hexadecimal digest of {@code bytes} with the specified JCA algorithm.
     *
     * @param bytes input bytes
     * @param algorithm JCA message digest algorithm name
     * @return lowercase hexadecimal digest string
     */
    private static String digestHex(byte[] bytes, String algorithm) {
        try {
            MessageDigest md = MessageDigest.getInstance(algorithm);
            return LOWER_HEX.formatHex(md.digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("Required digest algorithm unavailable: " + algorithm, ex);
        }
    }

    /**
     * Builds the list of local absolute path strings that must never leak into packaged sources or Javadoc.
     *
     * @param kordaRoot optional normalized Korda repository root
     * @param runDir normalized exclusive run directory
     * @return list of forbidden absolute path substrings
     */
    private static List<String> forbiddenLocalPathStrings(Path kordaRoot, Path runDir) {
        List<String> paths = new ArrayList<>();
        if (kordaRoot != null) {
            paths.add(kordaRoot.toString());
        }
        if (runDir != null) {
            paths.add(runDir.toString());
        }
        return paths;
    }

    /**
     * Returns the exact direct dependencies mandated by SR-ARCH and SR-SPRING for the core or adapter publication.
     *
     * @param adapter {@code true} for {@code signalr-spring}, {@code false} for {@code signalr}
     * @param expectedVersion exact immutable publication version
     * @return map of {@code group:artifact} to exact required version
     */
    private static Map<String, String> expectedDependencies(boolean adapter, String expectedVersion) {
        return adapter
            ? Map.of(
                "io.github.izuloom.korda:signalr", expectedVersion,
                "org.springframework:spring-webmvc", "7.1.0")
            : Map.of(
                "tools.jackson.core:jackson-core", "3.1.8",
                "org.msgpack:msgpack-core", "0.9.12");
    }

    /**
     * Summary of a verified two-family staged publication set.
     *
     * @param version verified immutable publication version
     * @param coreClassCount verified 71.0 class count in {@code signalr.jar}
     * @param springClassCount verified 71.0 class count in {@code signalr-spring.jar}
     * @param totalStagedFiles total regular files audited under {@code repo/}
     */
    public record VerificationReport(
            String version,
            int coreClassCount,
            int springClassCount,
            int totalStagedFiles) {}
}
