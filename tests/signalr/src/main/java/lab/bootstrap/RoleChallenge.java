package lab.bootstrap;

import java.net.URI;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Generates 128-bit per-process challenges and verifies child process readiness JSON lines per SR-LAB.
 * Distinguishes host role, profile, PID, loopback URI and challenge echo so a substituted server fails closed.
 */
public final class RoleChallenge {
    /** Shared entropy source for independent peer challenges. */
    private static final SecureRandom RANDOM = new SecureRandom();
    /** Encoding shared by generated tokens and the readiness protocol. */
    private static final HexFormat LOWER_HEX = HexFormat.of();
    /** Exact wire representation of a 128-bit challenge. */
    private static final Pattern CHALLENGE_HEX = Pattern.compile("^[0-9a-f]{32}$");
    /** Closed set of fields accepted on the peer control stream. */
    private static final Set<String> REQUIRED_KEYS = Set.of(
        "runNonce", "pid", "role", "profile", "uri", "challenge", "runtimeVersions", "libraryHashes"
    );

    /** Prevents instantiation of this utility class. */
    private RoleChallenge() {}

    /**
     * Generates a fresh cryptographically secure 128-bit lowercase hexadecimal challenge token.
     *
     * @return 32-character lowercase hexadecimal challenge
     */
    public static String generateChallengeHex() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        return LOWER_HEX.formatHex(bytes);
    }

    /**
     * Validated representation of a spawned peer's single readiness JSON line.
     *
     * @param runNonce per-run nonce string
     * @param pid operating system process identifier reported by the peer
     * @param role expected process role (e.g., {@code reference-host}, {@code java-host}, {@code dotnet-driver})
     * @param profile host or client profile (e.g., {@code boot}, {@code mvc}, {@code kestrel})
     * @param uri actual loopback listening URI
     * @param challenge echoed 128-bit challenge token
     * @param runtimeVersions map of observed runtime versions
     * @param libraryHashes map of loaded library hashes
     */
    public record ReadinessLine(
        String runNonce,
        long pid,
        String role,
        String profile,
        URI uri,
        String challenge,
        Map<String, String> runtimeVersions,
        Map<String, String> libraryHashes
    ) {
        /**
         * Validates non-empty immutable readiness attributes.
         *
         * @param runNonce run nonce
         * @param pid process ID
         * @param role peer role
         * @param profile peer profile
         * @param uri loopback URI
         * @param challenge 128-bit challenge hex
         * @param runtimeVersions runtime versions map
         * @param libraryHashes loaded library hash map
         */
        public ReadinessLine {
            if (runNonce == null || runNonce.isBlank()) {
                throw new IllegalArgumentException("runNonce must not be blank");
            }
            if (pid <= 0) {
                throw new IllegalArgumentException("pid must be positive: " + pid);
            }
            if (role == null || role.isBlank()) {
                throw new IllegalArgumentException("role must not be blank");
            }
            if (profile == null || profile.isBlank()) {
                throw new IllegalArgumentException("profile must not be blank");
            }
            if (uri == null) {
                throw new IllegalArgumentException("uri must not be null");
            }
            if (challenge == null || !CHALLENGE_HEX.matcher(challenge).matches()) {
                throw new IllegalArgumentException("challenge must be 32 lowercase hex characters");
            }
            runtimeVersions = Map.copyOf(runtimeVersions);
            libraryHashes = Map.copyOf(libraryHashes);
        }
    }

    /**
     * Parses a readiness JSON line and verifies its nonce, PID, role, profile, 128-bit challenge, and loopback URI.
     *
     * @param jsonLine single UTF-8 JSON line emitted by the child process
     * @param expectedNonce expected run nonce
     * @param expectedPid actual spawned OS PID of the child process
     * @param expectedRole expected peer role
     * @param expectedProfile expected peer profile
     * @param expectedChallenge expected 128-bit challenge token
     * @return verified readiness line
     */
    public static ReadinessLine parseAndVerify(
            String jsonLine,
            String expectedNonce,
            long expectedPid,
            String expectedRole,
            String expectedProfile,
            String expectedChallenge) {
        if (expectedChallenge == null || !CHALLENGE_HEX.matcher(expectedChallenge).matches()) {
            throw new IllegalArgumentException("Expected challenge must be 32 lowercase hex characters");
        }
        Map<String, Object> obj = JsonStrict.parseObject(jsonLine);
        for (String key : REQUIRED_KEYS) {
            if (!obj.containsKey(key)) {
                throw new IllegalArgumentException("Readiness line missing required field '" + key + "'");
            }
        }
        for (String key : obj.keySet()) {
            if (!REQUIRED_KEYS.contains(key)) {
                throw new IllegalArgumentException("Readiness line contains unknown field '" + key + "'");
            }
        }
        String runNonce = requireString(obj, "runNonce");
        long pid = requireLong(obj, "pid");
        String role = requireString(obj, "role");
        String profile = requireString(obj, "profile");
        String uriStr = requireString(obj, "uri");
        String challenge = requireString(obj, "challenge");
        Map<String, String> runtimeVersions = requireStringMap(obj, "runtimeVersions");
        Map<String, String> libraryHashes = requireStringMap(obj, "libraryHashes");

        URI uri;
        try {
            uri = URI.create(uriStr);
        } catch (IllegalArgumentException invalidUri) {
            // The URI parser's diagnostic may contain credentials or a query string.
            throw new IllegalArgumentException("Malformed readiness URI");
        }
        validateLoopbackUri(uri);

        if (!expectedNonce.equals(runNonce)) {
            throw new IllegalStateException("Readiness nonce mismatch");
        }
        if (expectedPid != pid) {
            throw new IllegalStateException("Readiness PID mismatch: expected " + expectedPid + ", got " + pid);
        }
        if (!expectedRole.equals(role)) {
            throw new IllegalStateException("Readiness role mismatch: expected '" + expectedRole + "', got '" + role + "'");
        }
        if (!expectedProfile.equals(profile)) {
            throw new IllegalStateException("Readiness profile mismatch: expected '" + expectedProfile + "', got '" + profile + "'");
        }
        if (!expectedChallenge.equals(challenge)) {
            throw new IllegalStateException("Readiness 128-bit challenge mismatch");
        }
        return new ReadinessLine(runNonce, pid, role, profile, uri, challenge, runtimeVersions, libraryHashes);
    }

    /**
     * Serializes a readiness record into a single JSON line for tests and helper processes.
     *
     * @param line readiness record to format
     * @return single-line JSON string
     */
    public static String formatLine(ReadinessLine line) {
        Map<String, Object> obj = new LinkedHashMap<>();
        obj.put("runNonce", line.runNonce());
        obj.put("pid", line.pid());
        obj.put("role", line.role());
        obj.put("profile", line.profile());
        obj.put("uri", line.uri().toString());
        obj.put("challenge", line.challenge());
        obj.put("runtimeVersions", line.runtimeVersions());
        obj.put("libraryHashes", line.libraryHashes());
        return JsonStrict.stringify(obj);
    }

    /**
     * Requires HTTP or HTTPS on loopback with an explicit positive port and no embedded credentials or query.
     *
     * @param uri candidate URI
     * @throws IllegalStateException if the URI is not a private peer address
     */
    private static void validateLoopbackUri(URI uri) {
        String scheme = uri.getScheme();
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new IllegalStateException("Readiness URI must use http or https");
        }
        if (uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new IllegalStateException("Readiness URI cannot carry credentials, a query or a fragment");
        }
        String host = uri.getHost();
        if (!"127.0.0.1".equals(host) && !"localhost".equals(host) && !"[::1]".equals(host) && !"::1".equals(host)) {
            throw new IllegalStateException("Readiness URI must bind strictly to loopback");
        }
        if (uri.getPort() <= 0 || uri.getPort() > 65535) {
            throw new IllegalStateException("Readiness URI must include an explicit OS-assigned port");
        }
    }

    /**
     * Extracts a required string property from a JSON object.
     *
     * @param obj JSON object
     * @param key property name
     * @return string value
     */
    private static String requireString(Map<String, Object> obj, String key) {
        Object val = obj.get(key);
        if (!(val instanceof String s)) {
            throw new IllegalArgumentException("Expected string for readiness field '" + key + "'");
        }
        return s;
    }

    /**
     * Extracts a required integral property from a JSON object.
     *
     * @param obj JSON object
     * @param key property name
     * @return long value
     */
    private static long requireLong(Map<String, Object> obj, String key) {
        Object val = obj.get(key);
        if (!(val instanceof Long l)) {
            throw new IllegalArgumentException("Expected integer for readiness field '" + key + "'");
        }
        return l;
    }

    /**
     * Extracts a required string-to-string map from a JSON object.
     *
     * @param obj JSON object
     * @param key property name
     * @return string map
     */
    private static Map<String, String> requireStringMap(Map<String, Object> obj, String key) {
        Object raw = obj.get(key);
        if (!(raw instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("Expected object for readiness field '" + key + "'");
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (!(entry.getKey() instanceof String k) || !(entry.getValue() instanceof String v)) {
                throw new IllegalArgumentException("Expected string entries inside readiness field '" + key + "'");
            }
            out.put(k, v);
        }
        return out;
    }
}
