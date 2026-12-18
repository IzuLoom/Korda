package io.github.izuloom.korda.release.gradle.internal;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Shared validation, allowlist, and SHA-256 helpers for the Korda release verification Gradle
 * plugin and its lifecycle tasks.
 */
public final class PluginValidation {

    /** Maximum length of any REL-1.1 identifier or derived artifact scenario key. */
    public static final int MAX_IDENTIFIER_LENGTH = 128;

    /** Approved retention profile names in non-decreasing strength order. */
    public static final Set<String> APPROVED_RETENTION_PROFILES =
            Set.of("standard", "extended", "strict");

    /** Approved artifact verifier identifiers permitted in {@code artifactsToVerify}. */
    public static final Set<String> APPROVED_VERIFIERS =
            Set.of("maven", "gradle-module", "gradle-pom", "abi", "signature");

    /** Approved scenario profile names permitted in {@code profiles}. */
    public static final Set<String> APPROVED_SCENARIO_PROFILES =
            Set.of("standard", "strict", "extended", "smoke", "release");

    /** Exact name of the local staging Maven repository managed by the plugin. */
    public static final String RELEASE_STAGING_REPO = "releaseStaging";

    /** Prefix used to construct artifact-only verification keys. */
    public static final String ARTIFACT_KEY_PREFIX = "artifact.";

    private static final Pattern IDENTIFIER_PATTERN =
            Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9._-]{0,127}");
    private static final HexFormat LOWER_HEX = HexFormat.of();

    /** Prevents instantiation of this stateless validation utility. */
    private PluginValidation() {}

    /**
     * Validates a REL-1.1 identifier matching {@code [a-zA-Z0-9][a-zA-Z0-9._-]{0,127}}.
     *
     * @param value candidate identifier
     * @param field field name for error reporting
     * @return validated identifier
     * @throws NullPointerException if {@code value} is null
     * @throws IllegalArgumentException if {@code value} violates REL-1.1 identifier syntax
     */
    public static String requireIdentifier(String value, String field) {
        Objects.requireNonNull(value, field);
        if (!IDENTIFIER_PATTERN.matcher(value).matches()) {
            throw new IllegalArgumentException("Invalid " + field + " identifier: '" + value + "'");
        }
        return value;
    }

    /**
     * Validates that {@code publicationName} yields a legal artifact key
     * {@code artifact.<publicationName>} fitting within 128 characters.
     *
     * @param publicationName candidate publication name
     * @return derived artifact verification key
     */
    public static String requireArtifactKey(String publicationName) {
        requireIdentifier(publicationName, "publicationName");
        String fullKey = ARTIFACT_KEY_PREFIX + publicationName;
        if (fullKey.length() > MAX_IDENTIFIER_LENGTH) {
            throw new IllegalArgumentException(
                    "Derived artifact key exceeds 128 characters: " + fullKey);
        }
        return requireIdentifier(fullKey, "artifactKey");
    }

    /**
     * Validates that {@code verifierId} is in the protected verifier allowlist.
     *
     * @param verifierId verifier identifier
     * @return validated verifier identifier
     */
    public static String requireApprovedVerifier(String verifierId) {
        requireIdentifier(verifierId, "verifierId");
        if (!APPROVED_VERIFIERS.contains(verifierId)) {
            throw new IllegalArgumentException(
                    "Unapproved artifact verifier '" + verifierId + "'; allowed: " + APPROVED_VERIFIERS);
        }
        return verifierId;
    }

    /**
     * Validates that {@code retention} is an approved retention policy profile.
     *
     * @param retention retention profile name
     * @return validated retention profile name
     */
    public static String requireRetentionPolicy(String retention) {
        Objects.requireNonNull(retention, "retentionPolicy");
        if (!APPROVED_RETENTION_PROFILES.contains(retention)) {
            throw new IllegalArgumentException(
                    "Unknown or weaker retentionPolicy '"
                            + retention
                            + "'; allowed: "
                            + APPROVED_RETENTION_PROFILES);
        }
        return retention;
    }

    /**
     * Validates that {@code profile} is an approved scenario profile name.
     *
     * @param profile scenario profile name
     * @return validated profile name
     */
    public static String requireScenarioProfile(String profile) {
        requireIdentifier(profile, "profile");
        if (!APPROVED_SCENARIO_PROFILES.contains(profile)) {
            throw new IllegalArgumentException(
                    "Unknown scenario profile '" + profile + "'; allowed: " + APPROVED_SCENARIO_PROFILES);
        }
        return profile;
    }

    /**
     * Capitalizes the first ASCII character of a Gradle publication name to derive its publish task
     * name.
     *
     * @param publicationName publication identifier
     * @return capitalized name
     */
    public static String capitalizePublication(String publicationName) {
        requireIdentifier(publicationName, "publicationName");
        return Character.toUpperCase(publicationName.charAt(0)) + publicationName.substring(1);
    }

    /**
     * Computes lowercase 64-character hex SHA-256 of raw bytes.
     *
     * @param bytes raw input bytes
     * @return lowercase 64-hex SHA-256 digest
     */
    public static String sha256Hex(byte[] bytes) {
        Objects.requireNonNull(bytes, "bytes");
        try {
            return LOWER_HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    /**
     * Computes lowercase 64-character hex SHA-256 of a UTF-8 string.
     *
     * @param text UTF-8 string
     * @return lowercase 64-hex SHA-256 digest
     */
    public static String sha256Hex(String text) {
        return sha256Hex(Objects.requireNonNull(text, "text").getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Verifies that neither {@code path} nor any existing ancestor directory is a symbolic link.
     *
     * @param path path to inspect
     * @throws IOException if any symbolic link component is present
     */
    public static void requireNoSymlinks(Path path) throws IOException {
        Path cursor = path.toAbsolutePath().normalize();
        while (cursor != null) {
            if (Files.exists(cursor, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(cursor)) {
                throw new IOException("Symbolic link is forbidden: " + cursor);
            }
            cursor = cursor.getParent();
        }
    }

    /**
     * Escapes a string literal as a canonical JSON string.
     *
     * @param value text to escape
     * @return double-quoted JSON string literal
     */
    public static String jsonString(String value) {
        Objects.requireNonNull(value, "value");
        StringBuilder sb = new StringBuilder(value.length() + 2);
        sb.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '"') {
                sb.append("\\\"");
            } else if (c == '\\') {
                sb.append("\\\\");
            } else if (c < 0x20) {
                sb.append("\\u00");
                sb.append(Character.forDigit((c >>> 4) & 0xF, 16));
                sb.append(Character.forDigit(c & 0xF, 16));
            } else {
                sb.append(c);
            }
        }
        sb.append('"');
        return sb.toString();
    }
}
