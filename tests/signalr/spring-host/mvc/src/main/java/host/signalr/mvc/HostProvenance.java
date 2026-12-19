package host.signalr.mvc;

import io.github.izuloom.korda.signalr.SignalRServer;
import io.github.izuloom.korda.signalr.spring.SignalRMvcConfiguration;
import java.io.IOException;
import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Enumeration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import org.apache.catalina.util.ServerInfo;
import org.springframework.core.SpringVersion;

/**
 * Startup provenance verifier for the plain MVC host per SR-S01.
 * Enforces GA JDK 27 identity, sealed Korda JAR hashes, absence of Spring Boot, single API providers,
 * zero host classes in library JARs, 71.0 library bytecode, and exact pinned framework versions.
 */
public final class HostProvenance {
    /** Required Java 27 GA 71.0 classfile magic and version header. */
    private static final byte[] EXPECTED_CLASSFILE_HEADER = new byte[] {
        (byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE,
        0x00, 0x00, 0x00, 0x47
    };

    /** Prevents instantiation of this utility class. */
    private HostProvenance() {}

    /**
     * Verified runtime versions and loaded library SHA-256 digests published in readiness JSON.
     *
     * @param runtimeVersions verified runtime and framework versions
     * @param libraryHashes SHA-256 hex digests of actually loaded Korda JARs
     */
    public record Report(Map<String, String> runtimeVersions, Map<String, String> libraryHashes) {
        /**
         * Creates defensive immutable copies of version and digest maps.
         *
         * @param runtimeVersions version map
         * @param libraryHashes library hash map
         */
        public Report {
            runtimeVersions = Map.copyOf(runtimeVersions);
            libraryHashes = Map.copyOf(libraryHashes);
        }
    }

    /**
     * Verifies all SR-S01 runtime, classpath, JAR hash, and version provenance invariants for plain MVC.
     *
     * @param securityEnabled whether Spring Security 7.2.0 is active
     * @param assertNoSecurity whether absence of Spring Security classes must be enforced
     * @return immutable verified provenance report
     * @throws IOException if inspecting loaded JARs fails
     */
    public static Report verify(boolean securityEnabled, boolean assertNoSecurity) throws IOException {
        String javaIdentity = verifyGaJdk27();
        ClassLoader cl = HostProvenance.class.getClassLoader();

        // Plain MVC MUST never have Spring Boot on its classpath.
        assertClassAbsent("org.springframework.boot.SpringApplication", cl,
            "Plain MVC host classpath must not contain Spring Boot");
        if (assertNoSecurity) {
            assertClassAbsent("org.springframework.security.web.SecurityFilterChain", cl,
                "Unsecured plain MVC host classpath must not contain Spring Security");
        }

        // Reject duplicate Korda or Jakarta API providers.
        requireSingleClassResource(cl, "io/github/izuloom/korda/signalr/SignalRServer.class");
        requireSingleClassResource(cl, "io/github/izuloom/korda/signalr/spring/SignalRMvcConfiguration.class");
        requireSingleClassResource(cl, "jakarta/servlet/Servlet.class");
        int wsProviders = countClassResources(cl, "jakarta/websocket/server/ServerContainer.class");
        if (wsProviders > 1) {
            throw new IllegalStateException("Duplicate Jakarta WebSocket API providers on classpath: " + wsProviders);
        }

        Path coreJar = requireJarPath(SignalRServer.class, "signalr");
        Path springJar = requireJarPath(SignalRMvcConfiguration.class, "signalr-spring");
        if (coreJar.equals(springJar)) {
            throw new IllegalStateException("signalr and signalr-spring must load from distinct JARs");
        }

        String coreHash = inspectLibraryJar(coreJar, "signalr");
        String springHash = inspectLibraryJar(springJar, "signalr-spring");

        verifyExpectedHashProperty("sr.expectedCoreSha256", coreHash, "signalr");
        verifyExpectedHashProperty("sr.expectedSpringSha256", springHash, "signalr-spring");

        String springVersion = SpringVersion.getVersion();
        if (!"7.1.0".equals(springVersion)) {
            throw new IllegalStateException("Expected Spring Framework 7.1.0, got " + springVersion);
        }
        String tomcatVersion = ServerInfo.getServerNumber();
        if (tomcatVersion == null || !tomcatVersion.startsWith("11.0.27")) {
            throw new IllegalStateException("Expected Tomcat 11.0.27, got " + tomcatVersion);
        }
        String jacksonVersion = resolveJacksonCoreVersion(cl);
        if (!"3.1.8".equals(jacksonVersion)) {
            throw new IllegalStateException("Expected Jackson Core 3.1.8, got " + jacksonVersion);
        }

        Map<String, String> versions = new LinkedHashMap<>();
        versions.put("java", javaIdentity);
        versions.put("spring", springVersion);
        versions.put("tomcat", tomcatVersion);
        versions.put("jacksonCore", jacksonVersion);
        versions.put("webSocketApiPresent", Boolean.toString(wsProviders == 1));

        if (securityEnabled) {
            String securityVersion = resolveSpringSecurityVersion(cl);
            if (!"7.2.0".equals(securityVersion)) {
                throw new IllegalStateException("Expected Spring Security 7.2.0, got " + securityVersion);
            }
            versions.put("springSecurity", securityVersion);
        }

        Map<String, String> hashes = new LinkedHashMap<>();
        hashes.put("signalr", coreHash);
        hashes.put("signalr-spring", springHash);
        return new Report(versions, hashes);
    }

    /**
     * Verifies the JVM is GA JDK 27 without preview flags and matches {@code sr.expectedJava} if supplied.
     *
     * @return formatted {@code <vendor> <runtimeVersion>} string
     */
    private static String verifyGaJdk27() {
        Runtime.Version version = Runtime.version();
        if (version.feature() != 27 || version.pre().isPresent()) {
            throw new IllegalStateException("Expected GA JDK 27, got " + version);
        }
        String runtimeVer = System.getProperty("java.runtime.version", version.toString());
        String lower = runtimeVer.toLowerCase(Locale.ROOT);
        if (lower.contains("-ea") || lower.contains("+ea") || lower.endsWith("ea")) {
            throw new IllegalStateException("Rejected early-access JDK: " + runtimeVer);
        }
        List<String> args = ManagementFactory.getRuntimeMXBean().getInputArguments();
        for (String arg : args) {
            if (arg != null && arg.contains("--enable-preview")) {
                throw new IllegalStateException("--enable-preview is forbidden");
            }
        }
        String actual = System.getProperty("java.vendor", "") + " " + runtimeVer;
        String expected = System.getProperty("sr.expectedJava");
        if (expected != null && !expected.isBlank() && !expected.equals(actual)) {
            throw new IllegalStateException("JDK identity mismatch: expected '" + expected + "', got '" + actual + "'");
        }
        return actual;
    }

    /**
     * Asserts that a forbidden class name cannot be loaded by the given class loader.
     *
     * @param className binary class name
     * @param cl target class loader
     * @param message failure message if the class is present
     */
    private static void assertClassAbsent(String className, ClassLoader cl, String message) {
        try {
            Class.forName(className, false, cl);
        } catch (ClassNotFoundException expected) {
            return;
        }
        throw new IllegalStateException(message + ": found " + className);
    }

    /**
     * Verifies that exactly one classpath resource provides the given class file.
     *
     * @param cl class loader to query
     * @param resourcePath slash-delimited class resource path
     * @throws IOException if resource enumeration fails
     */
    private static void requireSingleClassResource(ClassLoader cl, String resourcePath) throws IOException {
        int count = countClassResources(cl, resourcePath);
        if (count != 1) {
            throw new IllegalStateException("Expected exactly 1 provider for " + resourcePath + ", found " + count);
        }
    }

    /**
     * Counts classpath resources matching the given path.
     *
     * @param cl class loader to query
     * @param resourcePath resource path
     * @return number of matching resources
     * @throws IOException if enumeration fails
     */
    private static int countClassResources(ClassLoader cl, String resourcePath) throws IOException {
        Enumeration<URL> urls = cl.getResources(resourcePath);
        int count = 0;
        while (urls.hasMoreElements()) {
            urls.nextElement();
            count++;
        }
        return count;
    }

    /**
     * Resolves the backing JAR path for a class via its {@link CodeSource}, rejecting non-JAR directories.
     *
     * @param type loaded class
     * @param label library name for diagnostics
     * @return real path to backing JAR file
     * @throws IOException if resolving the real path fails
     */
    private static Path requireJarPath(Class<?> type, String label) throws IOException {
        CodeSource cs = type.getProtectionDomain().getCodeSource();
        if (cs == null || cs.getLocation() == null) {
            throw new IllegalStateException("Missing ProtectionDomain CodeSource for " + label);
        }
        URI uri;
        try {
            uri = cs.getLocation().toURI();
        } catch (URISyntaxException ex) {
            throw new IllegalStateException("Invalid CodeSource URI for " + label, ex);
        }
        if (!"file".equals(uri.getScheme())) {
            throw new IllegalStateException("Expected file:// JAR for " + label + ", got " + uri);
        }
        Path path = Path.of(uri).toRealPath();
        if (!Files.isRegularFile(path) || !path.getFileName().toString().endsWith(".jar")) {
            throw new IllegalStateException("Expected sealed JAR file for " + label + ", got " + path);
        }
        return path;
    }

    /**
     * Scans a loaded Korda library JAR for forbidden application classes, verifies 71.0 bytecode headers,
     * and computes its lowercase SHA-256 digest.
     *
     * @param jarPath path to JAR file
     * @param label library name
     * @return 64-character lowercase SHA-256 hex digest
     * @throws IOException if opening or hashing the JAR fails
     */
    private static String inspectLibraryJar(Path jarPath, String label) throws IOException {
        int classCount = 0;
        try (ZipFile zip = new ZipFile(jarPath.toFile())) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                if (name.startsWith("host/signalr/") || name.startsWith("lab/")) {
                    throw new IllegalStateException("Forbidden host/lab class in " + label + " JAR: " + name);
                }
                if (!entry.isDirectory() && name.endsWith(".class")) {
                    classCount++;
                    try (InputStream in = zip.getInputStream(entry)) {
                        byte[] header = in.readNBytes(8);
                        if (header.length != 8) {
                            throw new IllegalStateException("Truncated classfile in " + label + "!/" + name);
                        }
                        for (int i = 0; i < 8; i++) {
                            if (header[i] != EXPECTED_CLASSFILE_HEADER[i]) {
                                throw new IllegalStateException("Non-71.0 bytecode in " + label + "!/" + name);
                            }
                        }
                    }
                }
            }
        }
        if (classCount == 0) {
            throw new IllegalStateException("Empty library JAR for " + label + ": " + jarPath);
        }
        return sha256Hex(jarPath);
    }

    /**
     * Checks an optional expected SHA-256 system property against the actual loaded JAR digest.
     *
     * @param property system property key
     * @param actualHash actual SHA-256 hex digest
     * @param label library name
     */
    private static void verifyExpectedHashProperty(String property, String actualHash, String label) {
        String expected = System.getProperty(property);
        if (expected != null && !expected.isBlank() && !expected.equals(actualHash)) {
            throw new IllegalStateException(
                "Loaded " + label + " JAR SHA-256 mismatch: expected " + expected + ", got " + actualHash);
        }
    }

    /**
     * Resolves the runtime version of Jackson Core 3.x without compile-time coupling.
     *
     * @param cl class loader
     * @return Jackson Core version string
     */
    private static String resolveJacksonCoreVersion(ClassLoader cl) {
        try {
            Class<?> pkgVer = Class.forName("tools.jackson.core.json.PackageVersion", true, cl);
            Object version = pkgVer.getField("VERSION").get(null);
            return version == null ? "" : version.toString();
        } catch (ReflectiveOperationException ex) {
            throw new IllegalStateException("Unable to inspect Jackson Core version on runtime classpath", ex);
        }
    }

    /**
     * Resolves the runtime version of Spring Security without compile-time coupling.
     *
     * @param cl class loader
     * @return Spring Security version string
     */
    private static String resolveSpringSecurityVersion(ClassLoader cl) {
        try {
            Class<?> secVer = Class.forName("org.springframework.security.core.SpringSecurityCoreVersion", true, cl);
            Object version = secVer.getMethod("getVersion").invoke(null);
            return version == null ? "" : version.toString();
        } catch (ReflectiveOperationException ex) {
            throw new IllegalStateException("Spring Security requested but unavailable on classpath", ex);
        }
    }

    /**
     * Computes lowercase SHA-256 hex digest of a regular file.
     *
     * @param file file path
     * @return 64-character lowercase SHA-256 digest
     * @throws IOException if reading fails
     */
    private static String sha256Hex(Path file) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[8192];
            try (InputStream in = Files.newInputStream(file)) {
                int n;
                while ((n = in.read(buf)) >= 0) {
                    if (n > 0) {
                        md.update(buf, 0, n);
                    }
                }
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
