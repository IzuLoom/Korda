package lab.bootstrap;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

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

    private static final Set<String> RECEIPT_KEYS = Set.of(
        "schema", "selector", "runId", "attemptId", "korda", "version",
        "toolsJava", "fixtures", "locks", "status"
    );

    /** Prevents instantiation of this utility class. */
    private StagingVerifier() {}

    /**
     * Verifies a staged Gradle {@code .module} descriptor declares {@code org.gradle.jvm.version=27} on both
     * {@code apiElements} and {@code runtimeElements}, and optionally checks an exact external dependency on core.
     *
     * @param moduleJson UTF-8 contents of the {@code .module} file
     * @param artifactId artifact identifier being verified
     * @param expectedVersion expected exact version string
     * @param requireExternalCoreDep when true, requires an external {@code io.github.izuloom.korda:signalr} dependency at {@code expectedVersion}
     */
    @SuppressWarnings("unchecked")
    public static void verifyGradleModuleMetadata(
            String moduleJson,
            String artifactId,
            String expectedVersion,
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
        boolean foundApi = false;
        boolean foundRuntime = false;
        boolean apiHasCoreDep = false;
        boolean runtimeHasCoreDep = false;
        for (Object item : variants) {
            if (!(item instanceof Map<?, ?> variant)) {
                continue;
            }
            Object nameObj = variant.get("name");
            if (!"apiElements".equals(nameObj) && !"runtimeElements".equals(nameObj)) {
                continue;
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
            if ("apiElements".equals(nameObj)) {
                foundApi = true;
                apiHasCoreDep = hasExternalCoreDependency((List<Object>) variant.get("dependencies"), expectedVersion);
            } else {
                foundRuntime = true;
                runtimeHasCoreDep = hasExternalCoreDependency((List<Object>) variant.get("dependencies"), expectedVersion);
            }
        }
        if (!foundApi || !foundRuntime) {
            throw new IllegalStateException(
                artifactId + ".module must declare both apiElements and runtimeElements");
        }
        if (requireExternalCoreDep && (!apiHasCoreDep || !runtimeHasCoreDep)) {
            throw new IllegalStateException(
                artifactId + ".module must declare external io.github.izuloom.korda:signalr:"
                    + expectedVersion + " on both apiElements and runtimeElements");
        }
    }

    /**
     * Verifies the staged adapter POM declares an exact external compile dependency on {@code io.github.izuloom.korda:signalr}
     * and contains no snapshot or local file references.
     *
     * @param pomXml UTF-8 POM XML content
     * @param expectedVersion expected exact version string
     */
    public static void verifyAdapterPom(String pomXml, String expectedVersion) {
        if (pomXml == null || pomXml.isBlank()) {
            throw new IllegalStateException("Adapter POM must not be blank");
        }
        if (pomXml.contains("0-SNAPSHOT") && !expectedVersion.equals("0-SNAPSHOT")) {
            throw new IllegalStateException("Sealed adapter POM must not reference 0-SNAPSHOT");
        }
        if (pomXml.contains("<systemPath>") || pomXml.contains("file://")) {
            throw new IllegalStateException("Adapter POM must not contain file or systemPath dependencies");
        }
        String compact = pomXml.replaceAll("\\s+", "");
        String expectedCoreDep = "<dependency>"
            + "<groupId>io.github.izuloom.korda</groupId>"
            + "<artifactId>signalr</artifactId>"
            + "<version>" + expectedVersion + "</version>"
            + "<scope>compile</scope>"
            + "</dependency>";
        if (!compact.contains(expectedCoreDep)) {
            throw new IllegalStateException(
                "Adapter POM missing exact external compile dependency on io.github.izuloom.korda:signalr:"
                    + expectedVersion);
        }
        String expectedSpringDep = "<groupId>org.springframework</groupId><artifactId>spring-webmvc</artifactId>";
        if (!compact.contains(expectedSpringDep)) {
            throw new IllegalStateException("Adapter POM missing spring-webmvc compile dependency");
        }
    }

    /**
     * Verifies all staged artifacts and descriptors for both {@code signalr} and {@code signalr-spring} inside {@code <runDir>/repo}.
     *
     * @param runDir run root directory
     * @param version sealed artifact version ({@code 0.1.0-sr.<40-hex>})
     * @throws IOException if reading staged files fails
     */
    public static void verifyStagedPublications(Path runDir, String version) throws IOException {
        Path repo = runDir.resolve("repo");
        Path coreDir = repo.resolve("io/github/izuloom/korda/signalr").resolve(version);
        Path springDir = repo.resolve("io/github/izuloom/korda/signalr-spring").resolve(version);

        List<Path> requiredFiles = List.of(
            coreDir.resolve("signalr-" + version + ".jar"),
            coreDir.resolve("signalr-" + version + "-sources.jar"),
            coreDir.resolve("signalr-" + version + "-javadoc.jar"),
            coreDir.resolve("signalr-" + version + ".pom"),
            coreDir.resolve("signalr-" + version + ".module"),
            springDir.resolve("signalr-spring-" + version + ".jar"),
            springDir.resolve("signalr-spring-" + version + "-sources.jar"),
            springDir.resolve("signalr-spring-" + version + "-javadoc.jar"),
            springDir.resolve("signalr-spring-" + version + ".pom"),
            springDir.resolve("signalr-spring-" + version + ".module")
        );
        for (Path required : requiredFiles) {
            if (!Files.isRegularFile(required, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalStateException("Missing required staged publication artifact: " + required);
            }
        }
        JvmIdentity.verifyJarBytecode(coreDir.resolve("signalr-" + version + ".jar"), true);
        JvmIdentity.verifyJarBytecode(springDir.resolve("signalr-spring-" + version + ".jar"), true);

        verifyGradleModuleMetadata(
            Files.readString(coreDir.resolve("signalr-" + version + ".module"), StandardCharsets.UTF_8),
            "signalr",
            version,
            false
        );
        verifyGradleModuleMetadata(
            Files.readString(springDir.resolve("signalr-spring-" + version + ".module"), StandardCharsets.UTF_8),
            "signalr-spring",
            version,
            true
        );
        verifyAdapterPom(
            Files.readString(springDir.resolve("signalr-spring-" + version + ".pom"), StandardCharsets.UTF_8),
            version
        );
    }

    /**
     * Verifies that all seven mandatory reader selectors produced valid passing receipts bound to the exact manifest.
     * Fails closed if any selector directory or receipt is missing, malformed, non-passing, or mismatched.
     *
     * @param runDir run root directory
     * @param manifest verified {@link RunManifest}
     * @throws IOException if scanning or reading receipts fails
     */
    public static void verifyAllReaderReceipts(Path runDir, RunManifest manifest) throws IOException {
        Path resultsDir = runDir.resolve("results");
        if (!Files.isDirectory(resultsDir, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("Missing results directory for verifyRun: " + resultsDir);
        }
        for (String selector : REQUIRED_READERS) {
            Path selectorDir = resultsDir.resolve(selector);
            if (!Files.isDirectory(selectorDir, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalStateException("Missing required child reader result directory for '" + selector + "'");
            }
            List<Path> receiptFiles;
            try (var attempts = Files.list(selectorDir)) {
                receiptFiles = attempts
                    .filter(p -> Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS))
                    .map(p -> p.resolve("receipt.json"))
                    .filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
                    .sorted()
                    .toList();
            }
            if (receiptFiles.isEmpty()) {
                throw new IllegalStateException("Missing child reader receipt.json for selector '" + selector + "'");
            }
            boolean passed = false;
            for (Path receiptPath : receiptFiles) {
                Map<String, Object> receipt = JsonStrict.parseObject(
                    Files.readString(receiptPath, StandardCharsets.UTF_8));
                for (String key : RECEIPT_KEYS) {
                    if (!receipt.containsKey(key)) {
                        throw new IllegalStateException("Receipt " + receiptPath + " missing field '" + key + "'");
                    }
                }
                for (String key : receipt.keySet()) {
                    if (!RECEIPT_KEYS.contains(key)) {
                        throw new IllegalStateException("Receipt " + receiptPath + " has unknown field '" + key + "'");
                    }
                }
                if (!Long.valueOf(1L).equals(receipt.get("schema"))
                        || !selector.equals(receipt.get("selector"))
                        || !manifest.runId().equals(receipt.get("runId"))
                        || !manifest.korda().equals(receipt.get("korda"))
                        || !manifest.version().equals(receipt.get("version"))
                        || !manifest.tools().java().equals(receipt.get("toolsJava"))
                        || !manifest.fixtures().equals(receipt.get("fixtures"))
                        || !manifest.locks().equals(receipt.get("locks"))) {
                    throw new IllegalStateException("Receipt identity mismatch in " + receiptPath);
                }
                if ("PASS".equals(receipt.get("status"))) {
                    passed = true;
                } else {
                    throw new IllegalStateException(
                        "Child reader '" + selector + "' did not pass (" + receipt.get("status") + ") in " + receiptPath);
                }
            }
            if (!passed) {
                throw new IllegalStateException("No passing receipt found for selector '" + selector + "'");
            }
        }
    }

    /**
     * Checks whether a Gradle variant dependency list declares an exact external dependency on {@code io.github.izuloom.korda:signalr}.
     *
     * @param deps parsed dependency list from a variant
     * @param expectedVersion required exact version
     * @return true if matching external dependency is present
     */
    private static boolean hasExternalCoreDependency(List<Object> deps, String expectedVersion) {
        if (deps == null) {
            return false;
        }
        for (Object item : deps) {
            if (!(item instanceof Map<?, ?> dep)) {
                continue;
            }
            if ("io.github.izuloom.korda".equals(dep.get("group"))
                    && "signalr".equals(dep.get("module"))
                    && dep.get("version") instanceof Map<?, ?> ver
                    && expectedVersion.equals(ver.get("requires"))) {
                return true;
            }
        }
        return false;
    }
}
