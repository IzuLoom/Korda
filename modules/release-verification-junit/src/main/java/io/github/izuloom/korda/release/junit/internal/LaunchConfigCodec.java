package io.github.izuloom.korda.release.junit.internal;

import io.github.izuloom.korda.release.Bucket;
import io.github.izuloom.korda.release.Counts;
import io.github.izuloom.korda.release.Evidence;
import io.github.izuloom.korda.release.Finding;
import io.github.izuloom.korda.release.Identity;
import io.github.izuloom.korda.release.Level;
import io.github.izuloom.korda.release.Mode;
import io.github.izuloom.korda.release.Policy;
import io.github.izuloom.korda.release.ReleasePlan;
import io.github.izuloom.korda.release.Resolved;
import io.github.izuloom.korda.release.ScenarioKey;
import io.github.izuloom.korda.release.Settings;
import io.github.izuloom.korda.release.junit.ScenarioManifest;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.regex.Pattern;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;

/**
 * Strict Jackson Core 3.3.0 streaming JSON parser, canonical REL-1.3 digest validator, and atomic
 * evidence writer for {@code korda.release.plan}, {@code korda.release.identity}, and per-test
 * worker evidence files.
 */
public final class LaunchConfigCodec {

    /** Expected JVM method parameter and return descriptor for {@code @ReleaseScenario} methods. */
    public static final String SCENARIO_METHOD_SIG =
            "(Lio/github/izuloom/korda/release/ReleaseContext;)V";

    private static final int MAX_JSON_BYTES = 32 * 1024 * 1024;
    private static final int MAX_SCALAR_BYTES = 65_536;
    private static final int MAX_DEPTH = 64;
    private static final Pattern IDENTIFIER_PATTERN = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9._-]{0,127}");
    private static final Pattern SHA256_PATTERN = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern CANONICAL_INT_PATTERN = Pattern.compile("0|-?[1-9][0-9]*");
    private static final Pattern CLASS_NAME_PATTERN =
            Pattern.compile("[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)*");
    private static final Pattern METHOD_NAME_PATTERN = Pattern.compile("[A-Za-z_$][A-Za-z0-9_$]*");
    private static final HexFormat LOWER_HEX = HexFormat.of();

    private static final JsonFactory JSON_FACTORY = JsonFactory.builder()
            .streamReadConstraints(
                    StreamReadConstraints.builder()
                            .maxNestingDepth(MAX_DEPTH)
                            .maxStringLength(MAX_SCALAR_BYTES)
                            .maxNameLength(MAX_SCALAR_BYTES)
                            .maxNumberLength(64)
                            .build())
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .build();

    /** Prevents instantiation of this stateless codec utility. */
    private LaunchConfigCodec() {}

    /**
     * Parsed launch plan envelope read from {@code korda.release.plan}.
     *
     * @param policy validated release policy with matching recomputed digest
     * @param plan validated release plan with matching recomputed digest
     * @param target concrete target identifier for this worker fork
     * @param manifest validated scenario manifest matching the target's required scenario IDs
     * @param environmentDigest 64-character lowercase hex environment fingerprint
     * @param toolVersion non-empty host tool version identifier
     */
    public record LaunchPlanFile(
            Policy policy,
            ReleasePlan plan,
            String target,
            ScenarioManifest manifest,
            String environmentDigest,
            String toolVersion) {

        /**
         * Validates non-null fields and target consistency.
         *
         * @param policy release policy
         * @param plan release plan
         * @param target worker target identifier
         * @param manifest scenario manifest
         * @param environmentDigest 64-hex environment digest
         * @param toolVersion tool version string
         */
        public LaunchPlanFile {
            Objects.requireNonNull(policy, "policy");
            Objects.requireNonNull(plan, "plan");
            requireIdentifier(target, "target");
            Objects.requireNonNull(manifest, "manifest");
            requireSha256(environmentDigest, "environmentDigest");
            requireIdentifier(toolVersion, "toolVersion");
        }
    }

    /**
     * Compares two strings by unsigned UTF-8 byte sequence per REL-1.3.
     *
     * @param a first string
     * @param b second string
     * @return negative, zero, or positive comparison result
     */
    public static int compareUtf8(String a, String b) {
        return Arrays.compareUnsigned(
                a.getBytes(StandardCharsets.UTF_8),
                b.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Compares two {@link ScenarioKey} values by unsigned UTF-8 {@code id} then {@code target}.
     *
     * @param a first key
     * @param b second key
     * @return comparison result
     */
    public static int compareScenarioKey(ScenarioKey a, ScenarioKey b) {
        int cmp = compareUtf8(a.id(), b.id());
        return cmp != 0 ? cmp : compareUtf8(a.target(), b.target());
    }

    /**
     * Validates an identifier against the REL-1.1 grammar {@code [a-zA-Z0-9][a-zA-Z0-9._-]{0,127}}.
     *
     * @param value candidate identifier
     * @param name field name for diagnostics
     * @throws NullPointerException if {@code value} is null
     * @throws IllegalArgumentException if {@code value} does not match REL-1.1 identifier syntax
     */
    public static void requireIdentifier(String value, String name) {
        Objects.requireNonNull(value, name);
        if (!IDENTIFIER_PATTERN.matcher(value).matches()) {
            throw new IllegalArgumentException("Invalid " + name + ": " + value);
        }
    }

    /**
     * Validates a 64-character lowercase hexadecimal SHA-256 digest.
     *
     * @param value candidate digest
     * @param name field name for diagnostics
     * @throws NullPointerException if {@code value} is null
     * @throws IllegalArgumentException if {@code value} is not 64 lowercase hex digits
     */
    public static void requireSha256(String value, String name) {
        Objects.requireNonNull(value, name);
        if (!SHA256_PATTERN.matcher(value).matches()) {
            throw new IllegalArgumentException("Invalid SHA-256 for " + name);
        }
    }

    /**
     * Validates a {@link ScenarioManifest} method descriptor of the form
     * {@code pkg.BinaryClass#method(Lio/github/izuloom/korda/release/ReleaseContext;)V}.
     *
     * @param descriptor candidate method descriptor
     * @throws NullPointerException if {@code descriptor} is null
     * @throws IllegalArgumentException if {@code descriptor} does not match the required format
     */
    public static void requireMethodDescriptor(String descriptor) {
        Objects.requireNonNull(descriptor, "method descriptor");
        int hash = descriptor.indexOf('#');
        if (hash <= 0 || hash != descriptor.lastIndexOf('#')) {
            throw new IllegalArgumentException("Invalid method descriptor: " + descriptor);
        }
        String className = descriptor.substring(0, hash);
        String tail = descriptor.substring(hash + 1);
        if (!tail.endsWith(SCENARIO_METHOD_SIG)) {
            throw new IllegalArgumentException("Invalid scenario method signature: " + descriptor);
        }
        String methodName = tail.substring(0, tail.length() - SCENARIO_METHOD_SIG.length());
        if (!CLASS_NAME_PATTERN.matcher(className).matches()
                || !METHOD_NAME_PATTERN.matcher(methodName).matches()) {
            throw new IllegalArgumentException("Invalid class or method name in descriptor: " + descriptor);
        }
    }

    /**
     * Computes the lowercase 64-character SHA-256 hex digest of UTF-8 text.
     *
     * @param utf8 input text
     * @return lowercase 64-hex SHA-256 digest
     */
    public static String sha256Hex(String utf8) {
        Objects.requireNonNull(utf8, "utf8");
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(utf8.getBytes(StandardCharsets.UTF_8));
            return LOWER_HEX.formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    /**
     * Reads a regular non-symlink file into memory after checking that no ancestor is a symlink
     * and the byte size fits within {@value #MAX_JSON_BYTES}.
     *
     * @param path absolute regular file path
     * @return raw file bytes
     * @throws IOException if the file does not exist, is a symlink, escapes bounds, or fails I/O
     */
    public static byte[] readSecureRegularFile(Path path) throws IOException {
        Objects.requireNonNull(path, "path");
        if (!path.isAbsolute()) {
            throw new IOException("Expected absolute file path: " + path);
        }
        requireNoSymlinkAncestors(path);
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Expected regular non-symlink file: " + path);
        }
        long size = Files.size(path);
        if (size <= 0L || size > MAX_JSON_BYTES) {
            throw new IOException("File size out of bounds (" + size + "): " + path);
        }
        return Files.readAllBytes(path);
    }

    /**
     * Verifies that neither {@code path} nor any existing ancestor directory is a symbolic link.
     *
     * @param path path to inspect
     * @throws IOException if any existing component is a symbolic link
     */
    public static void requireNoSymlinkAncestors(Path path) throws IOException {
        Path cursor = path.toAbsolutePath().normalize();
        while (cursor != null) {
            if (Files.exists(cursor, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(cursor)) {
                throw new IOException("Symbolic link component is forbidden: " + cursor);
            }
            cursor = cursor.getParent();
        }
    }

    /**
     * Parses a {@code korda.release.plan} file strictly and verifies its embedded policy digest,
     * plan digest, target consistency, and manifest bindings.
     *
     * @param path path to {@code korda.release.plan}
     * @return validated {@link LaunchPlanFile}
     * @throws IOException on I/O, JSON syntax, schema, or digest validation errors
     */
    public static LaunchPlanFile readLaunchPlanFile(Path path) throws IOException {
        byte[] bytes = readSecureRegularFile(path);
        try (JsonParser p = openParser(bytes)) {
            if (nextToken(p) != JsonToken.START_OBJECT) {
                throw new IOException("Expected JSON object at root of launch plan file");
            }
            Long schemaVersion = null;
            Policy policy = null;
            ReleasePlan plan = null;
            String target = null;
            ScenarioManifest manifest = null;
            String environmentDigest = null;
            String toolVersion = null;
            while (nextToken(p) != JsonToken.END_OBJECT) {
                String name = requirePropertyName(p);
                nextToken(p);
                switch (name) {
                    case "schemaVersion" -> schemaVersion = readCanonicalLong(p, "schemaVersion");
                    case "policy" -> policy = readPolicy(p);
                    case "plan" -> plan = readReleasePlan(p);
                    case "target" -> target = readString(p, "target");
                    case "manifest" -> manifest = readScenarioManifest(p);
                    case "environmentDigest" -> environmentDigest = readString(p, "environmentDigest");
                    case "toolVersion" -> toolVersion = readString(p, "toolVersion");
                    default -> throw new IOException("Unknown field in launch plan file: " + name);
                }
            }
            expectEndOfInput(p);
            if (schemaVersion == null || schemaVersion != 1L) {
                throw new IOException("Unsupported launch plan schemaVersion: " + schemaVersion);
            }
            if (policy == null || plan == null || target == null || manifest == null
                    || environmentDigest == null || toolVersion == null) {
                throw new IOException("Missing required field in launch plan file");
            }
            String computedPolicyDigest = policyDigest(policy);
            if (!computedPolicyDigest.equals(policy.digest())) {
                throw new IOException("Launch plan policy digest mismatch");
            }
            if (!plan.policyDigest().equals(policy.digest())) {
                throw new IOException("Launch plan policyDigest disagrees with policy");
            }
            String computedPlanDigest = planDigest(plan);
            if (!computedPlanDigest.equals(plan.planDigest())) {
                throw new IOException("Launch plan planDigest mismatch");
            }
            Set<String> targetScenarioIds = new LinkedHashSet<>();
            for (Resolved resolved : plan.scenarios()) {
                if (!resolved.key().target().equals(target)) {
                    throw new IOException("Plan scenario target mismatch: " + resolved.key().target());
                }
                targetScenarioIds.add(resolved.key().id());
            }
            if (!targetScenarioIds.equals(manifest.requiredIds())) {
                throw new IOException("Manifest requiredIds disagree with launch plan scenarios");
            }
            return new LaunchPlanFile(policy, plan, target, manifest, environmentDigest, toolVersion);
        } catch (IllegalArgumentException ex) {
            throw new IOException("Invalid launch plan content: " + ex.getMessage(), ex);
        }
    }

    /**
     * Parses a v1 {@link Identity} JSON file from {@code korda.release.identity}.
     *
     * @param path path to {@code korda.release.identity}
     * @return validated {@link Identity}
     * @throws IOException on I/O, JSON syntax, or field validation errors
     */
    public static Identity readIdentityFile(Path path) throws IOException {
        byte[] bytes = readSecureRegularFile(path);
        try (JsonParser p = openParser(bytes)) {
            if (nextToken(p) != JsonToken.START_OBJECT) {
                throw new IOException("Expected JSON object at root of identity file");
            }
            Identity id = readIdentity(p);
            expectEndOfInput(p);
            return id;
        } catch (IllegalArgumentException ex) {
            throw new IOException("Invalid identity file content: " + ex.getMessage(), ex);
        }
    }

    /**
     * Atomically writes one canonical v1 {@link Evidence} JSON file into {@code targetFile}
     * without overwriting any preexisting file or following symbolic links.
     *
     * @param targetFile destination path {@code <outputDir>/<sha256(uniqueId)>.json}
     * @param evidence sealed evidence object to serialize
     * @throws IOException if the destination exists, contains symlinks, or atomic write fails
     */
    public static void writeEvidenceAtomically(Path targetFile, Evidence evidence) throws IOException {
        Objects.requireNonNull(targetFile, "targetFile");
        Objects.requireNonNull(evidence, "evidence");
        Path normalized = targetFile.toAbsolutePath().normalize();
        Path parent = normalized.getParent();
        if (parent == null) {
            throw new IOException("Evidence target has no parent directory: " + normalized);
        }
        requireNoSymlinkAncestors(parent);
        if (!Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Evidence output directory does not exist: " + parent);
        }
        if (Files.exists(normalized, LinkOption.NOFOLLOW_LINKS)) {
            throw new FileAlreadyExistsException(normalized.toString(), null, "Refusing to overwrite evidence file");
        }
        byte[] payload = canonicalEvidenceJson(evidence).getBytes(StandardCharsets.UTF_8);
        Path tmp = Files.createTempFile(parent, ".evidence-", ".tmp");
        try {
            try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                ByteBuffer buf = ByteBuffer.wrap(payload);
                while (buf.hasRemaining()) {
                    ch.write(buf);
                }
                ch.force(true);
            }
            if (Files.exists(normalized, LinkOption.NOFOLLOW_LINKS)) {
                throw new FileAlreadyExistsException(normalized.toString(), null, "Concurrent evidence file creation");
            }
            try {
                Files.move(tmp, normalized, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicEx) {
                if (Files.exists(normalized, LinkOption.NOFOLLOW_LINKS)) {
                    throw new FileAlreadyExistsException(normalized.toString(), null, "Evidence file already exists");
                }
                Files.move(tmp, normalized);
            }
            fsyncDirectoryBestEffort(parent);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /**
     * Serializes a {@link LaunchPlanFile} to canonical compact UTF-8 JSON for tests and hosts.
     *
     * @param launch launch plan envelope
     * @return compact canonical UTF-8 JSON string
     */
    public static String canonicalLaunchPlanJson(LaunchPlanFile launch) {
        Objects.requireNonNull(launch, "launch");
        StringBuilder sb = new StringBuilder();
        sb.append("{\"schemaVersion\":1,\"policy\":");
        appendPolicyWithDigest(sb, launch.policy());
        sb.append(",\"plan\":");
        appendReleasePlan(sb, launch.plan());
        sb.append(",\"target\":");
        appendJsonString(sb, launch.target());
        sb.append(",\"manifest\":");
        appendScenarioManifest(sb, launch.manifest());
        sb.append(",\"environmentDigest\":");
        appendJsonString(sb, launch.environmentDigest());
        sb.append(",\"toolVersion\":");
        appendJsonString(sb, launch.toolVersion());
        sb.append('}');
        return sb.toString();
    }

    /**
     * Serializes an {@link Identity} to canonical compact UTF-8 JSON.
     *
     * @param id execution identity
     * @return compact canonical UTF-8 JSON string
     */
    public static String canonicalIdentityJson(Identity id) {
        StringBuilder sb = new StringBuilder();
        appendIdentity(sb, id);
        return sb.toString();
    }

    /**
     * Serializes an {@link Evidence} object to canonical compact UTF-8 JSON matching REL-1.3.
     *
     * @param ev evidence record
     * @return compact canonical UTF-8 JSON string
     */
    public static String canonicalEvidenceJson(Evidence ev) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"identity\":");
        appendIdentity(sb, ev.identity());
        sb.append(",\"key\":");
        appendScenarioKey(sb, ev.key());
        sb.append(",\"producer\":");
        appendJsonString(sb, ev.producer());
        sb.append(",\"toolVersion\":");
        appendJsonString(sb, ev.toolVersion());
        sb.append(",\"start\":");
        appendJsonString(sb, ev.start().toString());
        sb.append(",\"end\":");
        appendJsonString(sb, ev.end().toString());
        sb.append(",\"exit\":").append(ev.exit());
        sb.append(",\"verdict\":");
        appendJsonString(sb, ev.verdict().name());
        sb.append(",\"counts\":");
        appendCounts(sb, ev.counts());
        sb.append(",\"rawSha256\":");
        appendJsonString(sb, ev.rawSha256());
        sb.append(",\"environmentDigest\":");
        appendJsonString(sb, ev.environmentDigest());
        sb.append(",\"cleanupRef\":");
        appendJsonString(sb, ev.cleanupRef());
        sb.append(",\"findings\":[");
        List<Finding> findings = ev.findings();
        for (int i = 0; i < findings.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            appendFinding(sb, findings.get(i));
        }
        sb.append("]}");
        return sb.toString();
    }

    /**
     * Recomputes the canonical SHA-256 digest of a {@link Policy}'s five payload fields.
     *
     * @param policy release policy
     * @return lowercase 64-hex SHA-256 digest
     */
    public static String policyDigest(Policy policy) {
        StringBuilder sb = new StringBuilder();
        List<ScenarioKey> sortedKeys = new ArrayList<>(policy.required());
        sortedKeys.sort(LaunchConfigCodec::compareScenarioKey);
        sb.append("{\"required\":[");
        for (int i = 0; i < sortedKeys.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            appendScenarioKey(sb, sortedKeys.get(i));
        }
        sb.append("],\"floors\":[");
        for (int i = 0; i < sortedKeys.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            ScenarioKey k = sortedKeys.get(i);
            sb.append("{\"key\":");
            appendScenarioKey(sb, k);
            sb.append(",\"value\":");
            appendSettings(sb, policy.floors().get(k));
            sb.append('}');
        }
        sb.append("],\"requiredProducers\":[");
        List<String> producers = new ArrayList<>(policy.requiredProducers());
        producers.sort(LaunchConfigCodec::compareUtf8);
        for (int i = 0; i < producers.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            appendJsonString(sb, producers.get(i));
        }
        sb.append("],\"maxAge\":");
        appendJsonString(sb, policy.maxAge().toString());
        sb.append(",\"maxWorkers\":").append(policy.maxWorkers()).append('}');
        return sha256Hex(sb.toString());
    }

    /**
     * Recomputes the canonical SHA-256 digest of a {@link ReleasePlan} excluding {@code planDigest}.
     *
     * @param plan release plan
     * @return lowercase 64-hex SHA-256 digest
     */
    public static String planDigest(ReleasePlan plan) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"scenarios\":[");
        List<Resolved> scenarios = plan.scenarios();
        for (int i = 0; i < scenarios.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            appendResolved(sb, scenarios.get(i));
        }
        sb.append("],\"policyDigest\":");
        appendJsonString(sb, plan.policyDigest());
        sb.append('}');
        return sha256Hex(sb.toString());
    }

    /**
     * Opens a strict Jackson Core 3.3.0 parser rejecting UTF-8 BOMs and invalid UTF-8 sequences.
     *
     * @param bytes raw JSON bytes
     * @return open parser positioned before the first token
     * @throws IOException if bytes are empty, carry a BOM, or fail UTF-8 decoding
     */
    private static JsonParser openParser(byte[] bytes) throws IOException {
        if (bytes.length == 0) {
            throw new IOException("Empty JSON input");
        }
        if (bytes.length >= 3
                && bytes[0] == (byte) 0xEF
                && bytes[1] == (byte) 0xBB
                && bytes[2] == (byte) 0xBF) {
            throw new IOException("UTF-8 BOM is forbidden in JSON input");
        }
        String decoded = new String(bytes, StandardCharsets.UTF_8);
        if (!Arrays.equals(decoded.getBytes(StandardCharsets.UTF_8), bytes)) {
            throw new IOException("Malformed UTF-8 byte sequence in JSON input");
        }
        try {
            return JSON_FACTORY.createParser(ObjectReadContext.empty(), bytes);
        } catch (RuntimeException ex) {
            throw new IOException("Failed to open JSON parser: " + ex.getMessage(), ex);
        }
    }

    /**
     * Advances the parser to the next JSON token, translating Jackson runtime errors to
     * {@link IOException}.
     *
     * @param p active parser
     * @return next token or null at end of stream
     * @throws IOException on malformed JSON syntax or duplicate property keys
     */
    private static JsonToken nextToken(JsonParser p) throws IOException {
        try {
            return p.nextToken();
        } catch (RuntimeException ex) {
            throw new IOException("Malformed JSON: " + ex.getMessage(), ex);
        }
    }

    /**
     * Verifies that no trailing tokens remain after the root JSON value.
     *
     * @param p active parser
     * @throws IOException if trailing content is present
     */
    private static void expectEndOfInput(JsonParser p) throws IOException {
        if (nextToken(p) != null) {
            throw new IOException("Unexpected trailing JSON content");
        }
    }

    /**
     * Reads the current JSON property name token.
     *
     * @param p active parser
     * @return non-null property name
     * @throws IOException if current token is not a property name
     */
    private static String requirePropertyName(JsonParser p) throws IOException {
        if (p.currentToken() != JsonToken.PROPERTY_NAME) {
            throw new IOException("Expected property name, got " + p.currentToken());
        }
        String name = p.currentName();
        if (name == null) {
            throw new IOException("Null property name");
        }
        return name;
    }

    /**
     * Reads a strict string scalar token.
     *
     * @param p active parser
     * @param field field label for diagnostics
     * @return string scalar value
     * @throws IOException if current token is not a string
     */
    private static String readString(JsonParser p, String field) throws IOException {
        if (p.currentToken() != JsonToken.VALUE_STRING) {
            throw new IOException("Expected string for " + field + ", got " + p.currentToken());
        }
        return p.getString();
    }

    /**
     * Reads a canonical base-10 integer token into a {@code long}.
     *
     * @param p active parser
     * @param field field label for diagnostics
     * @return parsed long integer
     * @throws IOException if current token is noncanonical or out of range
     */
    private static long readCanonicalLong(JsonParser p, String field) throws IOException {
        if (p.currentToken() != JsonToken.VALUE_NUMBER_INT) {
            throw new IOException("Expected canonical integer for " + field + ", got " + p.currentToken());
        }
        String raw = p.getString();
        if (!CANONICAL_INT_PATTERN.matcher(raw).matches()) {
            throw new IOException("Noncanonical integer for " + field + ": " + raw);
        }
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException ex) {
            throw new IOException("Integer overflow for " + field + ": " + raw, ex);
        }
    }

    /**
     * Reads a canonical base-10 integer token into an {@code int}.
     *
     * @param p active parser
     * @param field field label for diagnostics
     * @return parsed int value
     * @throws IOException if current token is noncanonical or out of range
     */
    private static int readCanonicalInt(JsonParser p, String field) throws IOException {
        long val = readCanonicalLong(p, field);
        if (val < Integer.MIN_VALUE || val > Integer.MAX_VALUE) {
            throw new IOException("32-bit integer overflow for " + field + ": " + val);
        }
        return (int) val;
    }

    /**
     * Reads a {@link Policy} JSON object including its {@code digest} field.
     *
     * @param p parser positioned at {@code START_OBJECT}
     * @return parsed {@link Policy}
     * @throws IOException on syntax or structural errors
     */
    private static Policy readPolicy(JsonParser p) throws IOException {
        if (p.currentToken() != JsonToken.START_OBJECT) {
            throw new IOException("Expected Policy JSON object");
        }
        String digest = null;
        Set<ScenarioKey> required = null;
        Map<ScenarioKey, Settings> floors = null;
        Set<String> requiredProducers = null;
        Duration maxAge = null;
        Integer maxWorkers = null;
        while (nextToken(p) != JsonToken.END_OBJECT) {
            String name = requirePropertyName(p);
            nextToken(p);
            switch (name) {
                case "digest" -> digest = readString(p, "policy.digest");
                case "required" -> required = readScenarioKeySet(p);
                case "floors" -> floors = readFloorsArray(p);
                case "requiredProducers" -> requiredProducers = readStringSet(p, "requiredProducers");
                case "maxAge" -> maxAge = parseDuration(readString(p, "maxAge"), "maxAge");
                case "maxWorkers" -> maxWorkers = readCanonicalInt(p, "maxWorkers");
                default -> throw new IOException("Unknown Policy field: " + name);
            }
        }
        if (required == null || floors == null || requiredProducers == null
                || maxAge == null || maxWorkers == null) {
            throw new IOException("Missing required Policy field");
        }
        if (digest == null) {
            Policy temp = new Policy("0".repeat(64), required, floors, requiredProducers, maxAge, maxWorkers);
            digest = policyDigest(temp);
        }
        return new Policy(digest, required, floors, requiredProducers, maxAge, maxWorkers);
    }

    /**
     * Reads a {@link ReleasePlan} JSON object.
     *
     * @param p parser positioned at {@code START_OBJECT}
     * @return parsed {@link ReleasePlan}
     * @throws IOException on syntax or structural errors
     */
    private static ReleasePlan readReleasePlan(JsonParser p) throws IOException {
        if (p.currentToken() != JsonToken.START_OBJECT) {
            throw new IOException("Expected ReleasePlan JSON object");
        }
        List<Resolved> scenarios = null;
        String policyDigest = null;
        String planDigest = null;
        while (nextToken(p) != JsonToken.END_OBJECT) {
            String name = requirePropertyName(p);
            nextToken(p);
            switch (name) {
                case "scenarios" -> scenarios = readResolvedList(p);
                case "policyDigest" -> policyDigest = readString(p, "plan.policyDigest");
                case "planDigest" -> planDigest = readString(p, "plan.planDigest");
                default -> throw new IOException("Unknown ReleasePlan field: " + name);
            }
        }
        if (scenarios == null || policyDigest == null || planDigest == null) {
            throw new IOException("Missing required ReleasePlan field");
        }
        return new ReleasePlan(scenarios, policyDigest, planDigest);
    }

    /**
     * Reads a JSON array of {@link Resolved} scenario entries.
     *
     * @param p parser positioned at {@code START_ARRAY}
     * @return list of resolved scenarios
     * @throws IOException on syntax or structural errors
     */
    private static List<Resolved> readResolvedList(JsonParser p) throws IOException {
        if (p.currentToken() != JsonToken.START_ARRAY) {
            throw new IOException("Expected scenarios JSON array");
        }
        List<Resolved> list = new ArrayList<>();
        while (nextToken(p) != JsonToken.END_ARRAY) {
            if (p.currentToken() != JsonToken.START_OBJECT) {
                throw new IOException("Expected Resolved JSON object");
            }
            ScenarioKey key = null;
            Settings effective = null;
            Map<String, String> origins = null;
            while (nextToken(p) != JsonToken.END_OBJECT) {
                String name = requirePropertyName(p);
                nextToken(p);
                switch (name) {
                    case "key" -> key = readScenarioKey(p);
                    case "effective" -> effective = readSettings(p);
                    case "origins" -> origins = readStringMap(p, "origins");
                    default -> throw new IOException("Unknown Resolved field: " + name);
                }
            }
            if (key == null || effective == null || origins == null) {
                throw new IOException("Missing required Resolved field");
            }
            list.add(new Resolved(key, effective, origins));
        }
        return list;
    }

    /**
     * Reads a {@link ScenarioManifest} JSON object.
     *
     * @param p parser positioned at {@code START_OBJECT}
     * @return parsed {@link ScenarioManifest}
     * @throws IOException on syntax or structural errors
     */
    private static ScenarioManifest readScenarioManifest(JsonParser p) throws IOException {
        if (p.currentToken() != JsonToken.START_OBJECT) {
            throw new IOException("Expected ScenarioManifest JSON object");
        }
        Map<String, String> methodsById = null;
        Set<String> requiredIds = null;
        while (nextToken(p) != JsonToken.END_OBJECT) {
            String name = requirePropertyName(p);
            nextToken(p);
            switch (name) {
                case "methodsById" -> methodsById = readStringMap(p, "methodsById");
                case "requiredIds" -> requiredIds = readStringSet(p, "requiredIds");
                default -> throw new IOException("Unknown ScenarioManifest field: " + name);
            }
        }
        if (methodsById == null || requiredIds == null) {
            throw new IOException("Missing required ScenarioManifest field");
        }
        return new ScenarioManifest(methodsById, requiredIds);
    }

    /**
     * Reads a {@link ScenarioKey} JSON object.
     *
     * @param p parser positioned at {@code START_OBJECT}
     * @return parsed scenario key
     * @throws IOException on syntax or structural errors
     */
    private static ScenarioKey readScenarioKey(JsonParser p) throws IOException {
        if (p.currentToken() != JsonToken.START_OBJECT) {
            throw new IOException("Expected ScenarioKey JSON object");
        }
        String id = null;
        String target = null;
        while (nextToken(p) != JsonToken.END_OBJECT) {
            String name = requirePropertyName(p);
            nextToken(p);
            switch (name) {
                case "id" -> id = readString(p, "ScenarioKey.id");
                case "target" -> target = readString(p, "ScenarioKey.target");
                default -> throw new IOException("Unknown ScenarioKey field: " + name);
            }
        }
        if (id == null || target == null) {
            throw new IOException("Missing ScenarioKey fields");
        }
        return new ScenarioKey(id, target);
    }

    /**
     * Reads a JSON array of distinct {@link ScenarioKey} objects.
     *
     * @param p parser positioned at {@code START_ARRAY}
     * @return set of scenario keys
     * @throws IOException on duplicates or structural errors
     */
    private static Set<ScenarioKey> readScenarioKeySet(JsonParser p) throws IOException {
        if (p.currentToken() != JsonToken.START_ARRAY) {
            throw new IOException("Expected ScenarioKey array");
        }
        Set<ScenarioKey> set = new LinkedHashSet<>();
        while (nextToken(p) != JsonToken.END_ARRAY) {
            ScenarioKey key = readScenarioKey(p);
            if (!set.add(key)) {
                throw new IOException("Duplicate ScenarioKey: " + key);
            }
        }
        return set;
    }

    /**
     * Reads the policy {@code floors} JSON array of {@code {"key":..., "value":...}} entries.
     *
     * @param p parser positioned at {@code START_ARRAY}
     * @return map of scenario keys to floor settings
     * @throws IOException on duplicates or structural errors
     */
    private static Map<ScenarioKey, Settings> readFloorsArray(JsonParser p) throws IOException {
        if (p.currentToken() != JsonToken.START_ARRAY) {
            throw new IOException("Expected floors array");
        }
        Map<ScenarioKey, Settings> map = new LinkedHashMap<>();
        while (nextToken(p) != JsonToken.END_ARRAY) {
            if (p.currentToken() != JsonToken.START_OBJECT) {
                throw new IOException("Expected floor entry object");
            }
            ScenarioKey key = null;
            Settings value = null;
            while (nextToken(p) != JsonToken.END_OBJECT) {
                String name = requirePropertyName(p);
                nextToken(p);
                switch (name) {
                    case "key" -> key = readScenarioKey(p);
                    case "value" -> value = readSettings(p);
                    default -> throw new IOException("Unknown floor entry field: " + name);
                }
            }
            if (key == null || value == null) {
                throw new IOException("Missing key or value in floor entry");
            }
            if (map.put(key, value) != null) {
                throw new IOException("Duplicate floor key: " + key);
            }
        }
        return map;
    }

    /**
     * Reads a {@link Settings} JSON object.
     *
     * @param p parser positioned at {@code START_OBJECT}
     * @return parsed settings
     * @throws IOException on syntax or structural errors
     */
    private static Settings readSettings(JsonParser p) throws IOException {
        if (p.currentToken() != JsonToken.START_OBJECT) {
            throw new IOException("Expected Settings JSON object");
        }
        Mode mode = null;
        Level level = null;
        OptionalLong iterations = OptionalLong.empty();
        Optional<Duration> duration = Optional.empty();
        Integer parallelism = null;
        OptionalInt ratePerSecond = OptionalInt.empty();
        Integer tolerancePpm = null;
        Duration opTimeout = null;
        Duration deadline = null;
        Long seed = null;
        Set<String> resources = null;
        while (nextToken(p) != JsonToken.END_OBJECT) {
            String name = requirePropertyName(p);
            nextToken(p);
            switch (name) {
                case "mode" -> mode = Mode.valueOf(readString(p, "mode"));
                case "level" -> level = Level.valueOf(readString(p, "level"));
                case "iterations" -> iterations = OptionalLong.of(readCanonicalLong(p, "iterations"));
                case "duration" -> duration = Optional.of(parseDuration(readString(p, "duration"), "duration"));
                case "parallelism" -> parallelism = readCanonicalInt(p, "parallelism");
                case "ratePerSecond" -> ratePerSecond = OptionalInt.of(readCanonicalInt(p, "ratePerSecond"));
                case "tolerancePpm" -> tolerancePpm = readCanonicalInt(p, "tolerancePpm");
                case "opTimeout" -> opTimeout = parseDuration(readString(p, "opTimeout"), "opTimeout");
                case "deadline" -> deadline = parseDuration(readString(p, "deadline"), "deadline");
                case "seed" -> seed = readCanonicalLong(p, "seed");
                case "resources" -> resources = readStringSet(p, "resources");
                default -> throw new IOException("Unknown Settings field: " + name);
            }
        }
        if (mode == null || level == null || parallelism == null || tolerancePpm == null
                || opTimeout == null || deadline == null || seed == null || resources == null) {
            throw new IOException("Missing required Settings field");
        }
        return new Settings(
                mode, level, iterations, duration, parallelism, ratePerSecond,
                tolerancePpm, opTimeout, deadline, seed, resources);
    }

    /**
     * Reads an {@link Identity} JSON object.
     *
     * @param p parser positioned at {@code START_OBJECT}
     * @return parsed identity
     * @throws IOException on syntax or structural errors
     */
    private static Identity readIdentity(JsonParser p) throws IOException {
        if (p.currentToken() != JsonToken.START_OBJECT) {
            throw new IOException("Expected Identity JSON object");
        }
        String releaseId = null;
        String commit = null;
        String tag = null;
        String pipeline = null;
        String job = null;
        Integer attempt = null;
        String candidateDigest = null;
        String policyDigest = null;
        String planDigest = null;
        while (nextToken(p) != JsonToken.END_OBJECT) {
            String name = requirePropertyName(p);
            nextToken(p);
            switch (name) {
                case "releaseId" -> releaseId = readString(p, "releaseId");
                case "commit" -> commit = readString(p, "commit");
                case "tag" -> tag = readString(p, "tag");
                case "pipeline" -> pipeline = readString(p, "pipeline");
                case "job" -> job = readString(p, "job");
                case "attempt" -> attempt = readCanonicalInt(p, "attempt");
                case "candidateDigest" -> candidateDigest = readString(p, "candidateDigest");
                case "policyDigest" -> policyDigest = readString(p, "policyDigest");
                case "planDigest" -> planDigest = readString(p, "planDigest");
                default -> throw new IOException("Unknown Identity field: " + name);
            }
        }
        if (releaseId == null || commit == null || tag == null || pipeline == null || job == null
                || attempt == null || candidateDigest == null || policyDigest == null || planDigest == null) {
            throw new IOException("Missing required Identity field");
        }
        return new Identity(releaseId, commit, tag, pipeline, job, attempt, candidateDigest, policyDigest, planDigest);
    }

    /**
     * Reads a JSON object mapping string keys to string values.
     *
     * @param p parser positioned at {@code START_OBJECT}
     * @param field field label for diagnostics
     * @return insertion-ordered string map
     * @throws IOException on syntax or structural errors
     */
    private static Map<String, String> readStringMap(JsonParser p, String field) throws IOException {
        if (p.currentToken() != JsonToken.START_OBJECT) {
            throw new IOException("Expected JSON object for " + field);
        }
        Map<String, String> map = new LinkedHashMap<>();
        while (nextToken(p) != JsonToken.END_OBJECT) {
            String key = requirePropertyName(p);
            nextToken(p);
            map.put(key, readString(p, field + "." + key));
        }
        return map;
    }

    /**
     * Reads a JSON array of distinct string values.
     *
     * @param p parser positioned at {@code START_ARRAY}
     * @param field field label for diagnostics
     * @return set of distinct strings
     * @throws IOException on duplicates or structural errors
     */
    private static Set<String> readStringSet(JsonParser p, String field) throws IOException {
        if (p.currentToken() != JsonToken.START_ARRAY) {
            throw new IOException("Expected string array for " + field);
        }
        Set<String> set = new LinkedHashSet<>();
        while (nextToken(p) != JsonToken.END_ARRAY) {
            String val = readString(p, field + " element");
            if (!set.add(val)) {
                throw new IOException("Duplicate element in " + field + ": " + val);
            }
        }
        return set;
    }

    /**
     * Parses an ISO-8601 duration string.
     *
     * @param raw string value
     * @param field field label
     * @return parsed duration
     * @throws IOException if malformed
     */
    private static Duration parseDuration(String raw, String field) throws IOException {
        try {
            return Duration.parse(raw);
        } catch (DateTimeParseException ex) {
            throw new IOException("Invalid duration for " + field + ": " + raw, ex);
        }
    }

    /**
     * Appends a JSON string literal escaped strictly per REL-1.3.
     *
     * @param out target string builder
     * @param value string value to escape
     */
    public static void appendJsonString(StringBuilder out, String value) {
        Objects.requireNonNull(value, "value");
        out.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= value.length() || !Character.isLowSurrogate(value.charAt(i + 1))) {
                    throw new IllegalArgumentException("Unpaired high surrogate in JSON string");
                }
                out.append(c).append(value.charAt(++i));
            } else if (Character.isLowSurrogate(c)) {
                throw new IllegalArgumentException("Unpaired low surrogate in JSON string");
            } else if (c == '"') {
                out.append("\\\"");
            } else if (c == '\\') {
                out.append("\\\\");
            } else if (c < 0x20) {
                out.append("\\u00");
                out.append(Character.forDigit((c >>> 4) & 0xF, 16));
                out.append(Character.forDigit(c & 0xF, 16));
            } else {
                out.append(c);
            }
        }
        out.append('"');
    }

    /**
     * Appends canonical JSON for a {@link Policy} including its {@code digest}.
     *
     * @param sb target builder
     * @param policy policy value
     */
    private static void appendPolicyWithDigest(StringBuilder sb, Policy policy) {
        List<ScenarioKey> sortedKeys = new ArrayList<>(policy.required());
        sortedKeys.sort(LaunchConfigCodec::compareScenarioKey);
        sb.append("{\"digest\":");
        appendJsonString(sb, policy.digest());
        sb.append(",\"required\":[");
        for (int i = 0; i < sortedKeys.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            appendScenarioKey(sb, sortedKeys.get(i));
        }
        sb.append("],\"floors\":[");
        for (int i = 0; i < sortedKeys.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            ScenarioKey k = sortedKeys.get(i);
            sb.append("{\"key\":");
            appendScenarioKey(sb, k);
            sb.append(",\"value\":");
            appendSettings(sb, policy.floors().get(k));
            sb.append('}');
        }
        sb.append("],\"requiredProducers\":[");
        List<String> producers = new ArrayList<>(policy.requiredProducers());
        producers.sort(LaunchConfigCodec::compareUtf8);
        for (int i = 0; i < producers.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            appendJsonString(sb, producers.get(i));
        }
        sb.append("],\"maxAge\":");
        appendJsonString(sb, policy.maxAge().toString());
        sb.append(",\"maxWorkers\":").append(policy.maxWorkers()).append('}');
    }

    /**
     * Appends canonical JSON for a {@link ReleasePlan}.
     *
     * @param sb target builder
     * @param plan release plan
     */
    private static void appendReleasePlan(StringBuilder sb, ReleasePlan plan) {
        sb.append("{\"scenarios\":[");
        List<Resolved> scenarios = plan.scenarios();
        for (int i = 0; i < scenarios.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            appendResolved(sb, scenarios.get(i));
        }
        sb.append("],\"policyDigest\":");
        appendJsonString(sb, plan.policyDigest());
        sb.append(",\"planDigest\":");
        appendJsonString(sb, plan.planDigest());
        sb.append('}');
    }

    /**
     * Appends canonical JSON for a {@link ScenarioManifest} with keys in unsigned UTF-8 order.
     *
     * @param sb target builder
     * @param manifest scenario manifest
     */
    private static void appendScenarioManifest(StringBuilder sb, ScenarioManifest manifest) {
        sb.append("{\"methodsById\":{");
        List<String> keys = new ArrayList<>(manifest.methodsById().keySet());
        keys.sort(LaunchConfigCodec::compareUtf8);
        for (int i = 0; i < keys.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            String k = keys.get(i);
            appendJsonString(sb, k);
            sb.append(':');
            appendJsonString(sb, manifest.methodsById().get(k));
        }
        sb.append("},\"requiredIds\":[");
        List<String> reqs = new ArrayList<>(manifest.requiredIds());
        reqs.sort(LaunchConfigCodec::compareUtf8);
        for (int i = 0; i < reqs.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            appendJsonString(sb, reqs.get(i));
        }
        sb.append("]}");
    }

    /**
     * Appends canonical JSON for a {@link ScenarioKey}.
     *
     * @param sb target builder
     * @param key scenario key
     */
    private static void appendScenarioKey(StringBuilder sb, ScenarioKey key) {
        sb.append("{\"id\":");
        appendJsonString(sb, key.id());
        sb.append(",\"target\":");
        appendJsonString(sb, key.target());
        sb.append('}');
    }

    /**
     * Appends canonical JSON for a {@link Settings} tuple.
     *
     * @param sb target builder
     * @param settings settings value
     */
    private static void appendSettings(StringBuilder sb, Settings settings) {
        sb.append("{\"mode\":");
        appendJsonString(sb, settings.mode().name());
        sb.append(",\"level\":");
        appendJsonString(sb, settings.level().name());
        if (settings.iterations().isPresent()) {
            sb.append(",\"iterations\":").append(settings.iterations().getAsLong());
        }
        if (settings.duration().isPresent()) {
            sb.append(",\"duration\":");
            appendJsonString(sb, settings.duration().get().toString());
        }
        sb.append(",\"parallelism\":").append(settings.parallelism());
        if (settings.ratePerSecond().isPresent()) {
            sb.append(",\"ratePerSecond\":").append(settings.ratePerSecond().getAsInt());
        }
        sb.append(",\"tolerancePpm\":").append(settings.tolerancePpm());
        sb.append(",\"opTimeout\":");
        appendJsonString(sb, settings.opTimeout().toString());
        sb.append(",\"deadline\":");
        appendJsonString(sb, settings.deadline().toString());
        sb.append(",\"seed\":").append(settings.seed());
        sb.append(",\"resources\":[");
        List<String> res = new ArrayList<>(settings.resources());
        res.sort(LaunchConfigCodec::compareUtf8);
        for (int i = 0; i < res.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            appendJsonString(sb, res.get(i));
        }
        sb.append("]}");
    }

    /**
     * Appends canonical JSON for a {@link Resolved} scenario.
     *
     * @param sb target builder
     * @param resolved resolved scenario
     */
    private static void appendResolved(StringBuilder sb, Resolved resolved) {
        sb.append("{\"key\":");
        appendScenarioKey(sb, resolved.key());
        sb.append(",\"effective\":");
        appendSettings(sb, resolved.effective());
        sb.append(",\"origins\":{");
        List<String> keys = new ArrayList<>(resolved.origins().keySet());
        keys.sort(LaunchConfigCodec::compareUtf8);
        for (int i = 0; i < keys.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            String k = keys.get(i);
            appendJsonString(sb, k);
            sb.append(':');
            appendJsonString(sb, resolved.origins().get(k));
        }
        sb.append("}}");
    }

    /**
     * Appends canonical JSON for an {@link Identity}.
     *
     * @param sb target builder
     * @param id identity record
     */
    private static void appendIdentity(StringBuilder sb, Identity id) {
        sb.append("{\"releaseId\":");
        appendJsonString(sb, id.releaseId());
        sb.append(",\"commit\":");
        appendJsonString(sb, id.commit());
        sb.append(",\"tag\":");
        appendJsonString(sb, id.tag());
        sb.append(",\"pipeline\":");
        appendJsonString(sb, id.pipeline());
        sb.append(",\"job\":");
        appendJsonString(sb, id.job());
        sb.append(",\"attempt\":").append(id.attempt());
        sb.append(",\"candidateDigest\":");
        appendJsonString(sb, id.candidateDigest());
        sb.append(",\"policyDigest\":");
        appendJsonString(sb, id.policyDigest());
        sb.append(",\"planDigest\":");
        appendJsonString(sb, id.planDigest());
        sb.append('}');
    }

    /**
     * Appends canonical JSON for {@link Counts}.
     *
     * @param sb target builder
     * @param counts sealed counts
     */
    private static void appendCounts(StringBuilder sb, Counts counts) {
        sb.append("{\"scheduled\":").append(counts.scheduled());
        sb.append(",\"started\":").append(counts.started());
        sb.append(",\"succeeded\":").append(counts.succeeded());
        sb.append(",\"failed\":").append(counts.failed());
        sb.append(",\"cancelled\":").append(counts.cancelled());
        sb.append(",\"skipped\":").append(counts.skipped());
        sb.append(",\"retried\":").append(counts.retried());
        sb.append(",\"warmup\":").append(counts.warmup());
        sb.append(",\"activeNanos\":").append(counts.activeNanos());
        sb.append(",\"buckets\":[");
        List<Bucket> buckets = counts.buckets();
        for (int i = 0; i < buckets.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            Bucket b = buckets.get(i);
            sb.append("{\"second\":").append(b.second());
            sb.append(",\"due\":").append(b.due());
            sb.append(",\"started\":").append(b.started());
            sb.append(",\"completed\":").append(b.completed());
            sb.append(",\"late\":").append(b.late());
            sb.append(",\"maxJitterNanos\":").append(b.maxJitterNanos()).append('}');
        }
        sb.append("]}");
    }

    /**
     * Appends canonical JSON for a {@link Finding}.
     *
     * @param sb target builder
     * @param finding discrepancy finding
     */
    private static void appendFinding(StringBuilder sb, Finding finding) {
        sb.append("{\"code\":");
        appendJsonString(sb, finding.code());
        sb.append(",\"expected\":");
        appendJsonString(sb, finding.expected());
        sb.append(",\"actual\":");
        appendJsonString(sb, finding.actual());
        if (finding.index().isPresent()) {
            sb.append(",\"index\":").append(finding.index().getAsLong());
        }
        sb.append('}');
    }

    /**
     * Flushes the parent directory metadata when supported by the host operating system.
     *
     * @param dir directory to flush
     */
    private static void fsyncDirectoryBestEffort(Path dir) {
        try (FileChannel ch = FileChannel.open(dir, StandardOpenOption.READ)) {
            ch.force(true);
        } catch (IOException ignored) {
            // Windows NTFS does not support FileChannel.open on directories.
        }
    }
}
