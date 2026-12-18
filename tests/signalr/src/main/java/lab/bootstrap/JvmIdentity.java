package lab.bootstrap;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Validates Java 27 GA runtime identity and 71.0 classfile headers as required by SR-ARCH and SR-B01.
 *
 * @param feature JVM feature release number (must be 27)
 * @param vendor JVM vendor string
 * @param runtimeVersion full JVM runtime version string
 * @param javaHome resolved JVM installation path
 */
public record JvmIdentity(int feature, String vendor, String runtimeVersion, String javaHome) {
    /** Required Java feature release for SignalR-Java-01. */
    public static final int REQUIRED_FEATURE = 27;

    /** Exact 8-byte header required for every compiled SignalR class file (magic + minor 0 + major 71). */
    public static final byte[] EXPECTED_CLASSFILE_HEADER = new byte[] {
        (byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE,
        0x00, 0x00, 0x00, 0x47
    };

    /**
     * Validates non-blank identity metadata fields.
     *
     * @param feature JVM feature version
     * @param vendor JVM vendor name
     * @param runtimeVersion full JVM runtime version
     * @param javaHome JVM home path
     */
    public JvmIdentity {
        if (vendor == null || vendor.isBlank()) {
            throw new IllegalArgumentException("JVM vendor must not be blank");
        }
        if (runtimeVersion == null || runtimeVersion.isBlank()) {
            throw new IllegalArgumentException("JVM runtimeVersion must not be blank");
        }
        if (javaHome == null || javaHome.isBlank()) {
            throw new IllegalArgumentException("JVM javaHome must not be blank");
        }
    }

    /**
     * Captures the running JVM identity from standard system properties.
     *
     * @return current process JVM identity
     */
    public static JvmIdentity current() {
        return new JvmIdentity(
            Runtime.version().feature(),
            System.getProperty("java.vendor", ""),
            System.getProperty("java.runtime.version", Runtime.version().toString()),
            System.getProperty("java.home", "")
        );
    }

    /**
     * Formats this identity into the deterministic {@code tools.java} manifest string.
     *
     * @return vendor and full runtime version separated by a space
     */
    public String formatToolsJava() {
        return vendor + " " + runtimeVersion;
    }

    /**
     * Validates that the given JVM identity and launch flags represent a GA JDK 27 build without preview features.
     *
     * @param identity JVM identity to validate
     * @param jvmArgs JVM input arguments to inspect
     */
    public static void validateGa27(JvmIdentity identity, List<String> jvmArgs) {
        if (identity == null) {
            throw new IllegalArgumentException("JvmIdentity must not be null");
        }
        if (identity.feature() != REQUIRED_FEATURE) {
            throw new IllegalStateException(
                "SR-ARCH requires GA JDK " + REQUIRED_FEATURE + ", got feature " + identity.feature());
        }
        String lower = identity.runtimeVersion().toLowerCase(Locale.ROOT);
        if (lower.contains("-ea") || lower.contains("+ea") || lower.endsWith("ea")
                || lower.contains("early-access") || lower.contains("beta") || lower.contains("rc")) {
            throw new IllegalStateException(
                "SR-ARCH rejects early-access/pre-release JDK builds: " + identity.runtimeVersion());
        }
        try {
            Runtime.Version parsed = Runtime.Version.parse(identity.runtimeVersion());
            if (parsed.feature() != REQUIRED_FEATURE || parsed.pre().isPresent()) {
                throw new IllegalStateException(
                    "SR-ARCH rejects non-GA or non-27 runtime version: " + identity.runtimeVersion());
            }
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException(
                "Unparseable JDK runtime version: " + identity.runtimeVersion(), ex);
        }
        if (jvmArgs != null) {
            for (String arg : jvmArgs) {
                if (arg != null && arg.contains("--enable-preview")) {
                    throw new IllegalStateException("SR-ARCH forbids --enable-preview in JVM arguments");
                }
            }
        }
    }

    /**
     * Validates the current JVM process against GA JDK 27 requirements and optional expected manifest {@code tools.java}.
     *
     * @param expectedToolsJava expected {@code tools.java} value from {@code run.json}, or null to check GA 27 only
     * @return verified current JVM identity
     */
    public static JvmIdentity validateCurrent(String expectedToolsJava) {
        JvmIdentity actual = current();
        List<String> args = ManagementFactory.getRuntimeMXBean().getInputArguments();
        validateGa27(actual, args);
        if (expectedToolsJava != null) {
            verifyMatchesProducer(expectedToolsJava, actual, args);
        }
        return actual;
    }

    /**
     * Verifies that an observed JVM identity is GA JDK 27 and exactly matches the producer's {@code tools.java}.
     *
     * @param expectedToolsJava recorded producer {@code tools.java} string
     * @param actual observed JVM identity
     * @param jvmArgs observed JVM arguments
     */
    public static void verifyMatchesProducer(String expectedToolsJava, JvmIdentity actual, List<String> jvmArgs) {
        validateGa27(actual, jvmArgs);
        if (expectedToolsJava == null || expectedToolsJava.isBlank()) {
            throw new IllegalArgumentException("Expected producer tools.java must not be blank");
        }
        String formatted = actual.formatToolsJava();
        if (!expectedToolsJava.equals(formatted)) {
            throw new IllegalStateException(
                "JVM identity mismatch: expected '" + expectedToolsJava + "', got '" + formatted + "'");
        }
    }

    /**
     * Verifies that a classfile byte array begins with the exact Java 27 GA 71.0 header without preview bits.
     *
     * @param classBytes classfile bytes (at least 8 bytes)
     * @param entryName display name for diagnostics
     */
    public static void verifyClassfileHeader(byte[] classBytes, String entryName) {
        if (classBytes == null || classBytes.length < 8) {
            throw new IllegalStateException("Truncated classfile header for " + entryName);
        }
        for (int i = 0; i < 8; i++) {
            if (classBytes[i] != EXPECTED_CLASSFILE_HEADER[i]) {
                int minor = ((classBytes[4] & 0xFF) << 8) | (classBytes[5] & 0xFF);
                int major = ((classBytes[6] & 0xFF) << 8) | (classBytes[7] & 0xFF);
                throw new IllegalStateException(
                    "Invalid classfile version in " + entryName + ": expected 71.0 (Java 27 GA), got "
                        + major + "." + minor);
            }
        }
    }

    /**
     * Scans every {@code .class} entry inside a JAR archive and verifies each has header 71.0.
     *
     * @param jarPath path to JAR file
     * @param requireNonEmpty whether zero class entries must fail
     * @return count of verified class files
     * @throws IOException if the JAR cannot be opened or read
     */
    public static int verifyJarBytecode(Path jarPath, boolean requireNonEmpty) throws IOException {
        int count = 0;
        try (ZipFile zip = new ZipFile(jarPath.toFile())) {
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (!entry.isDirectory() && entry.getName().endsWith(".class")) {
                    count++;
                    try (var in = zip.getInputStream(entry)) {
                        byte[] header = in.readNBytes(8);
                        verifyClassfileHeader(header, jarPath.getFileName() + "!/" + entry.getName());
                    }
                }
            }
        }
        if (requireNonEmpty && count == 0) {
            throw new IllegalStateException("JAR contains 0 class entries: " + jarPath);
        }
        return count;
    }
}
