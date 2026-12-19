package host.signalr.boot;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Immutable command-line configuration for the standalone Spring Boot acceptance host.
 * Mirrors the ReferenceHost CLI surface plus Java-host options for context path, security, CORS, and chat mode.
 *
 * @param runNonce per-run nonce echoed on readiness
 * @param challenge 32-character lowercase hex 128-bit challenge
 * @param controlToken shared secret required in {@code X-Lab-Control-Token}
 * @param authSecret HMAC-SHA256 signing key bytes for lab bearer tokens
 * @param tlsCertPath optional PEM certificate chain or PKCS#12 keystore path
 * @param tlsKeyPath optional PKCS#8 PEM private key path
 * @param tlsPassword optional PKCS#12 keystore password
 * @param httpsOnly when true, disables plaintext HTTP listener and binds HTTPS only
 * @param statefulReconnectBufferBytes configured replay buffer size in bytes
 * @param contextPath normalized Servlet context path (empty string for root, or {@code /segment})
 * @param chatExtended when true, adds {@code RequestName} to {@code /chat}
 * @param securityEnabled when true, activates Spring Security 7.2.0 filter chain
 * @param assertNoSecurity when true, asserts Spring Security classes cannot load on this classpath
 * @param enableQueryToken when true, permits query {@code access_token} on TLS WS/SSE GET
 * @param allowedOrigins explicit allowed CORS/WebSocket origins
 * @param allowCredentials whether CORS credential allowance is enabled
 */
public record HostConfig(
    String runNonce,
    String challenge,
    String controlToken,
    byte[] authSecret,
    Path tlsCertPath,
    Path tlsKeyPath,
    String tlsPassword,
    boolean httpsOnly,
    int statefulReconnectBufferBytes,
    String contextPath,
    boolean chatExtended,
    boolean securityEnabled,
    boolean assertNoSecurity,
    boolean enableQueryToken,
    Set<String> allowedOrigins,
    boolean allowCredentials
) {
    /** Secure random source for ephemeral default secrets and challenges. */
    private static final SecureRandom RANDOM = new SecureRandom();
    /** Lowercase hexadecimal encoder for default nonces and secrets. */
    private static final HexFormat LOWER_HEX = HexFormat.of();

    /**
     * Validates host configuration invariants and defensively copies mutable fields.
     *
     * @param runNonce run nonce
     * @param challenge 128-bit lowercase hex challenge
     * @param controlToken private lab control secret
     * @param authSecret token HMAC secret
     * @param tlsCertPath optional TLS certificate path
     * @param tlsKeyPath optional TLS private key path
     * @param tlsPassword optional TLS password
     * @param httpsOnly whether HTTPS-only mode is enabled
     * @param statefulReconnectBufferBytes replay buffer size
     * @param contextPath servlet context path
     * @param chatExtended whether extended chat route is enabled
     * @param securityEnabled whether Spring Security is enabled
     * @param assertNoSecurity whether missing Spring Security is asserted
     * @param enableQueryToken whether query access tokens are permitted
     * @param allowedOrigins allowed origin set
     * @param allowCredentials whether CORS credentials are allowed
     */
    public HostConfig {
        if (runNonce == null || runNonce.isBlank()) {
            throw new IllegalArgumentException("runNonce must not be blank");
        }
        if (challenge == null || !challenge.matches("^[0-9a-f]{32}$")) {
            throw new IllegalArgumentException("challenge must be 32 lowercase hex characters");
        }
        if (controlToken == null || controlToken.isBlank()) {
            throw new IllegalArgumentException("controlToken must not be blank");
        }
        if (authSecret == null || authSecret.length < 16) {
            throw new IllegalArgumentException("authSecret must be at least 16 bytes");
        }
        if (httpsOnly && tlsCertPath == null) {
            throw new IllegalArgumentException("--https-only requires --tls-cert");
        }
        if (statefulReconnectBufferBytes < 1 || statefulReconnectBufferBytes > 16_777_216) {
            throw new IllegalArgumentException("statefulReconnectBufferBytes out of range: " + statefulReconnectBufferBytes);
        }
        contextPath = normalizeContextPath(contextPath);
        authSecret = authSecret.clone();
        allowedOrigins = Set.copyOf(allowedOrigins);
    }

    /**
     * Returns an independent copy of the HMAC signing secret bytes.
     *
     * @return cloned secret byte array
     */
    @Override
    public byte[] authSecret() {
        return authSecret.clone();
    }

    /**
     * Parses command-line arguments into a validated {@link HostConfig}.
     *
     * @param args CLI argument array
     * @return immutable host configuration
     * @throws IOException if reading a secret file fails
     */
    public static HostConfig parseArgs(String[] args) throws IOException {
        String runNonce = randomHex(16);
        String challenge = randomHex(16);
        String controlToken = randomHex(32);
        byte[] authSecret = randomBytes(32);
        Path tlsCertPath = null;
        Path tlsKeyPath = null;
        String tlsPassword = null;
        boolean httpsOnly = false;
        int bufferBytes = 100_000;
        String contextPath = "";
        boolean chatExtended = false;
        boolean securityEnabled = false;
        boolean assertNoSecurity = false;
        boolean enableQueryToken = false;
        Set<String> allowedOrigins = new LinkedHashSet<>();
        boolean allowCredentials = false;

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--run-nonce" -> runNonce = requireArg(args, ++i, "--run-nonce");
                case "--challenge" -> challenge = requireArg(args, ++i, "--challenge");
                case "--control-token" -> controlToken = requireArg(args, ++i, "--control-token");
                case "--control-token-file" ->
                    controlToken = Files.readString(Path.of(requireArg(args, ++i, "--control-token-file")), StandardCharsets.UTF_8).trim();
                case "--auth-secret" -> authSecret = requireArg(args, ++i, "--auth-secret").getBytes(StandardCharsets.UTF_8);
                case "--auth-secret-file" ->
                    authSecret = Files.readString(Path.of(requireArg(args, ++i, "--auth-secret-file")), StandardCharsets.UTF_8)
                        .trim().getBytes(StandardCharsets.UTF_8);
                case "--tls-cert" -> tlsCertPath = Path.of(requireArg(args, ++i, "--tls-cert"));
                case "--tls-key" -> tlsKeyPath = Path.of(requireArg(args, ++i, "--tls-key"));
                case "--tls-password" -> tlsPassword = requireArg(args, ++i, "--tls-password");
                case "--https-only" -> httpsOnly = true;
                case "--stateful-reconnect-buffer-bytes" ->
                    bufferBytes = Integer.parseInt(requireArg(args, ++i, "--stateful-reconnect-buffer-bytes"));
                case "--context-path" -> contextPath = requireArg(args, ++i, "--context-path");
                case "--chat-extended" -> chatExtended = true;
                case "--security-enabled" -> securityEnabled = true;
                case "--assert-no-security" -> assertNoSecurity = true;
                case "--enable-query-token" -> enableQueryToken = true;
                case "--allowed-origin" -> allowedOrigins.add(requireArg(args, ++i, "--allowed-origin"));
                case "--allow-credentials" -> allowCredentials = true;
                default -> throw new IllegalArgumentException("Unknown host option: " + args[i]);
            }
        }

        return new HostConfig(
            runNonce,
            challenge,
            controlToken,
            authSecret,
            tlsCertPath,
            tlsKeyPath,
            tlsPassword,
            httpsOnly,
            bufferBytes,
            contextPath,
            chatExtended,
            securityEnabled,
            assertNoSecurity,
            enableQueryToken,
            allowedOrigins,
            allowCredentials
        );
    }

    /**
     * Normalizes a Servlet context path to either empty string (root) or a leading-slash path with no trailing slash.
     *
     * @param raw raw context path input
     * @return normalized context path
     */
    private static String normalizeContextPath(String raw) {
        if (raw == null || raw.isBlank() || "/".equals(raw.trim())) {
            return "";
        }
        String trimmed = raw.trim();
        if (!trimmed.startsWith("/") || trimmed.endsWith("/") || trimmed.contains("//")) {
            throw new IllegalArgumentException("Invalid --context-path: " + raw);
        }
        return trimmed;
    }

    /**
     * Extracts the required value for a CLI flag.
     *
     * @param args CLI array
     * @param idx value index
     * @param flag option flag name
     * @return argument value
     */
    private static String requireArg(String[] args, int idx, String flag) {
        if (idx >= args.length) {
            throw new IllegalArgumentException("Missing value for " + flag);
        }
        return args[idx];
    }

    /**
     * Generates cryptographically secure random bytes.
     *
     * @param count number of bytes
     * @return random byte array
     */
    private static byte[] randomBytes(int count) {
        byte[] bytes = new byte[count];
        RANDOM.nextBytes(bytes);
        return bytes;
    }

    /**
     * Generates a lowercase hexadecimal string from {@code byteCount} random bytes.
     *
     * @param byteCount number of random bytes
     * @return lowercase hex string
     */
    private static String randomHex(int byteCount) {
        return LOWER_HEX.formatHex(randomBytes(byteCount));
    }

    /**
     * Returns a redacted string representation omitting all secrets.
     *
     * @return redacted configuration summary
     */
    @Override
    public String toString() {
        return "HostConfig[contextPath=" + contextPath + ", securityEnabled=" + securityEnabled + ", REDACTED]";
    }
}
