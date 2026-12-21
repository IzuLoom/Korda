package lab.runner;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import lab.bootstrap.JsonStrict;
import lab.bootstrap.WorkRoots;

/**
 * Immutable representation and strict parser for the 26-field SR-LAB JSON Lines observation record.
 * Uses {@link JsonStrict} to reject unknown, missing, or duplicate keys, coerced scalar types,
 * control characters, and unredacted bearer, query, or lab-control secrets.
 *
 * @param runId run identifier
 * @param attempt attempt identifier
 * @param caseId acceptance case identifier (JSON key {@code "case"})
 * @param variant scenario variant identifier
 * @param source emitting source label
 * @param step step label within the variant
 * @param processRole process role label
 * @param profile target host or runtime profile
 * @param transport optional transport name
 * @param encoding optional wire encoding name
 * @param hubVersion optional negotiated hub protocol version
 * @param direction optional message direction label
 * @param connectionAlias optional bijective connection alias
 * @param invocationAlias optional bijective invocation alias
 * @param event observed event name
 * @param ordinal optional ordinal sequence number
 * @param payloadDigest optional lowercase SHA-256 payload digest
 * @param frameLength optional wire frame length in bytes
 * @param splitOffset optional fragmentation split offset in bytes
 * @param faultPhase optional fault injection phase label
 * @param outcome observed outcome label
 * @param errorClass optional sanitized error class or status category
 * @param dispatchCount optional observed dispatch count
 * @param cancelled optional cancellation indicator
 * @param resourceDelta optional net retained resource delta
 * @param elapsedNanos monotonic elapsed nanoseconds since scenario start
 */
public record ObservationEvent(
    String runId,
    String attempt,
    String caseId,
    String variant,
    String source,
    String step,
    String processRole,
    String profile,
    String transport,
    String encoding,
    Integer hubVersion,
    String direction,
    String connectionAlias,
    String invocationAlias,
    String event,
    Long ordinal,
    String payloadDigest,
    Integer frameLength,
    Integer splitOffset,
    String faultPhase,
    String outcome,
    String errorClass,
    Integer dispatchCount,
    Boolean cancelled,
    Long resourceDelta,
    long elapsedNanos
) {
    /** Exact ordered 26 field names defined by SR-LAB §5. */
    public static final List<String> FIELD_NAMES = List.of(
        "runId", "attempt", "case", "variant", "source", "step", "processRole", "profile",
        "transport", "encoding", "hubVersion", "direction", "connectionAlias", "invocationAlias",
        "event", "ordinal", "payloadDigest", "frameLength", "splitOffset", "faultPhase",
        "outcome", "errorClass", "dispatchCount", "cancelled", "resourceDelta", "elapsedNanos"
    );

    private static final Set<String> EXACT_KEYS = Set.copyOf(new LinkedHashSet<>(FIELD_NAMES));
    private static final Pattern LOWER_HEX_64 = Pattern.compile("^[0-9a-f]{64}$");
    private static final Pattern UNREDACTED_BEARER =
        Pattern.compile("(?i)Bearer\\s+(?!<redacted>)([A-Za-z0-9._~+/=-]{6,})");
    private static final Pattern UNREDACTED_QUERY_SECRET =
        Pattern.compile("(?i)[?&](?:access_token|id|token|code)=(?!<redacted>)([^&\\s\"'`]+)");
    private static final Pattern UNREDACTED_CONTROL_HEADER =
        Pattern.compile("(?i)X-(?:Lab|Relay)-Control-Token\\s*[:=]\\s*(?!<redacted>)(\\S+)");
    private static final Pattern UNREDACTED_TOKEN_KV =
        Pattern.compile("(?i)(?:controlToken|authSecret|connectionToken)\\s*[:=]\\s*(?!<redacted>)([^\\s,;\"']+)");

    /**
     * Validates mandatory non-null strings, SHA-256 format, non-negative timing, and absence of unredacted secrets.
     *
     * @param runId run identifier
     * @param attempt attempt identifier
     * @param caseId case identifier
     * @param variant variant identifier
     * @param source emitting source
     * @param step step name
     * @param processRole process role
     * @param profile target profile
     * @param transport transport name or null
     * @param encoding encoding name or null
     * @param hubVersion hub version or null
     * @param direction direction label or null
     * @param connectionAlias connection alias or null
     * @param invocationAlias invocation alias or null
     * @param event event name
     * @param ordinal ordinal value or null
     * @param payloadDigest 64-hex SHA-256 digest or null
     * @param frameLength byte length or null
     * @param splitOffset split offset or null
     * @param faultPhase fault phase or null
     * @param outcome outcome label
     * @param errorClass error class or null
     * @param dispatchCount dispatch count or null
     * @param cancelled cancelled flag or null
     * @param resourceDelta resource delta or null
     * @param elapsedNanos monotonic elapsed nanoseconds
     */
    public ObservationEvent {
        requireCleanNonBlank("runId", runId);
        requireCleanNonBlank("attempt", attempt);
        requireCleanNonBlank("case", caseId);
        requireCleanNonBlank("variant", variant);
        requireCleanNonBlank("source", source);
        requireCleanNonBlank("step", step);
        requireCleanNonBlank("processRole", processRole);
        requireCleanNonBlank("profile", profile);
        requireCleanNullable("transport", transport);
        requireCleanNullable("encoding", encoding);
        requireCleanNullable("direction", direction);
        requireCleanNullable("connectionAlias", connectionAlias);
        requireCleanNullable("invocationAlias", invocationAlias);
        requireCleanNonBlank("event", event);
        requireCleanNullable("payloadDigest", payloadDigest);
        if (payloadDigest != null && !LOWER_HEX_64.matcher(payloadDigest).matches()) {
            throw new IllegalArgumentException("payloadDigest must be 64-char lowercase hex: " + payloadDigest);
        }
        requireCleanNullable("faultPhase", faultPhase);
        requireCleanNonBlank("outcome", outcome);
        requireCleanNullable("errorClass", errorClass);
        if (elapsedNanos < 0L) {
            throw new IllegalArgumentException("elapsedNanos must be non-negative: " + elapsedNanos);
        }
    }

    /**
     * Parses a single compact or formatted UTF-8 JSON object line into a validated {@link ObservationEvent}.
     *
     * @param jsonLine single SR-LAB JSONL record line
     * @return immutable validated observation event
     * @throws IllegalArgumentException on syntax error, duplicate/missing/unknown keys, type coercion, or unredacted secret
     */
    public static ObservationEvent parseLine(String jsonLine) {
        if (jsonLine == null || jsonLine.isBlank()) {
            throw new IllegalArgumentException("Observation JSONL line must not be blank");
        }
        Map<String, Object> obj = JsonStrict.parseObject(jsonLine);
        for (String key : EXACT_KEYS) {
            if (!obj.containsKey(key)) {
                throw new IllegalArgumentException("Observation record missing required field '" + key + "'");
            }
        }
        for (String key : obj.keySet()) {
            if (!EXACT_KEYS.contains(key)) {
                throw new IllegalArgumentException("Observation record contains unknown field '" + key + "'");
            }
        }
        return new ObservationEvent(
            requireString(obj, "runId"),
            requireString(obj, "attempt"),
            requireString(obj, "case"),
            requireString(obj, "variant"),
            requireString(obj, "source"),
            requireString(obj, "step"),
            requireString(obj, "processRole"),
            requireString(obj, "profile"),
            optionalString(obj, "transport"),
            optionalString(obj, "encoding"),
            optionalInt(obj, "hubVersion"),
            optionalString(obj, "direction"),
            optionalString(obj, "connectionAlias"),
            optionalString(obj, "invocationAlias"),
            requireString(obj, "event"),
            optionalLong(obj, "ordinal"),
            optionalString(obj, "payloadDigest"),
            optionalInt(obj, "frameLength"),
            optionalInt(obj, "splitOffset"),
            optionalString(obj, "faultPhase"),
            requireString(obj, "outcome"),
            optionalString(obj, "errorClass"),
            optionalInt(obj, "dispatchCount"),
            optionalBoolean(obj, "cancelled"),
            optionalLong(obj, "resourceDelta"),
            requireLong(obj, "elapsedNanos")
        );
    }

    /**
     * Parses every line of a UTF-8 JSONL file, rejecting symlinks, blank interior lines, and malformed records.
     *
     * @param jsonlPath path to the UTF-8 JSON Lines observation file
     * @return immutable list of parsed observation events in stream order
     * @throws IOException if reading the file fails
     */
    public static List<ObservationEvent> parseJsonlFile(Path jsonlPath) throws IOException {
        Path normalized = jsonlPath.toAbsolutePath().normalize();
        WorkRoots.rejectSymlinkComponents(normalized);
        if (!Files.isRegularFile(normalized, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("Observation JSONL file does not exist: " + normalized);
        }
        return parseJsonlLines(Files.readAllLines(normalized, StandardCharsets.UTF_8));
    }

    /**
     * Reads observations bound to the actual driver invocation, including the first row. A matching
     * file digest alone does not establish the identity of the events inside it.
     *
     * @param file driver output file
     * @param runId sealed run identifier
     * @param attempt unique invocation identifier supplied to the driver
     * @param profile challenged host profile
     * @param driver emitting executable's role
     * @return immutable rows in emission order
     * @throws IOException if the file cannot be read
     * @throws IllegalArgumentException if the stream is empty, malformed or contains an unrelated event
     */
    public static List<ObservationEvent> readDriverStream(
            Path file, String runId, String attempt, String profile, String driver) throws IOException {
        List<ObservationEvent> events = parseJsonlFile(file);
        if (events.isEmpty()) {
            throw new IllegalArgumentException("Empty observation stream for " + profile);
        }
        for (int index = 0; index < events.size(); index++) {
            ObservationEvent event = events.get(index);
            if (!event.matchesOrigin(runId, attempt, profile, driver)) {
                throw new IllegalArgumentException("Unexpected observation origin at " + index + " ("
                    + event.stepKey() + ") for " + driver + "/" + profile + " attempt " + attempt);
            }
        }
        return events;
    }

    /**
     * Checks that the event belongs to one driver invocation.
     *
     * @param expectedRun sealed run identifier
     * @param expectedAttempt driver attempt
     * @param expectedProfile host profile
     * @param driver emitting source and process role
     * @return true when all five identity fields match
     */
    boolean matchesOrigin(String expectedRun, String expectedAttempt, String expectedProfile, String driver) {
        return runId.equals(expectedRun) && attempt.equals(expectedAttempt) && profile.equals(expectedProfile)
            && source.equals(driver) && processRole.equals(driver);
    }

    /**
     * Parses a list of JSONL lines into immutable {@link ObservationEvent} instances.
     *
     * @param lines UTF-8 JSONL lines
     * @return immutable list of parsed events
     */
    public static List<ObservationEvent> parseJsonlLines(List<String> lines) {
        if (lines == null) {
            throw new IllegalArgumentException("JSONL lines list must not be null");
        }
        List<ObservationEvent> events = new ArrayList<>(lines.size());
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line == null || line.isBlank()) {
                throw new IllegalArgumentException("Blank observation JSONL line at index " + i);
            }
            events.add(parseLine(line));
        }
        return List.copyOf(events);
    }

    /**
     * Rejects unredacted bearer credentials, query tokens, and lab-control secrets in any string field or log.
     *
     * @param label field or stream label for diagnostics
     * @param text string to inspect
     * @throws IllegalArgumentException if any unredacted secret pattern is detected
     */
    public static void rejectUnredactedSecrets(String label, String text) {
        if (text == null) {
            return;
        }
        if (UNREDACTED_BEARER.matcher(text).find()) {
            throw new IllegalArgumentException("Unredacted bearer secret detected in '" + label + "'");
        }
        if (UNREDACTED_QUERY_SECRET.matcher(text).find()) {
            throw new IllegalArgumentException("Unredacted query token secret detected in '" + label + "'");
        }
        if (UNREDACTED_CONTROL_HEADER.matcher(text).find()) {
            throw new IllegalArgumentException("Unredacted control token header detected in '" + label + "'");
        }
        if (UNREDACTED_TOKEN_KV.matcher(text).find()) {
            throw new IllegalArgumentException("Unredacted token material detected in '" + label + "'");
        }
    }

    /**
     * Returns the {@link AcceptanceMatrix.StepKey} identifying this observation's {@code (case, variant, step)}.
     *
     * @return immutable step key
     */
    public AcceptanceMatrix.StepKey stepKey() {
        return new AcceptanceMatrix.StepKey(caseId, variant, step);
    }

    /**
     * Serializes this observation into a deterministic compact UTF-8 JSON line with all 26 SR-LAB fields in order.
     *
     * @return single-line JSON string without trailing newline
     */
    public String toJsonLine() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("runId", runId);
        map.put("attempt", attempt);
        map.put("case", caseId);
        map.put("variant", variant);
        map.put("source", source);
        map.put("step", step);
        map.put("processRole", processRole);
        map.put("profile", profile);
        map.put("transport", transport);
        map.put("encoding", encoding);
        map.put("hubVersion", hubVersion);
        map.put("direction", direction);
        map.put("connectionAlias", connectionAlias);
        map.put("invocationAlias", invocationAlias);
        map.put("event", event);
        map.put("ordinal", ordinal);
        map.put("payloadDigest", payloadDigest);
        map.put("frameLength", frameLength);
        map.put("splitOffset", splitOffset);
        map.put("faultPhase", faultPhase);
        map.put("outcome", outcome);
        map.put("errorClass", errorClass);
        map.put("dispatchCount", dispatchCount);
        map.put("cancelled", cancelled);
        map.put("resourceDelta", resourceDelta);
        map.put("elapsedNanos", elapsedNanos);
        return JsonStrict.stringify(map);
    }

    /**
     * Ensures a required string field is non-blank, free of control characters, and redacted.
     *
     * @param field field name
     * @param value candidate string
     */
    private static void requireCleanNonBlank(String field, String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Observation field '" + field + "' must not be blank");
        }
        rejectControlChars(field, value);
        rejectUnredactedSecrets(field, value);
    }

    /**
     * Ensures an optional string field, when non-null, is free of control characters and redacted.
     *
     * @param field field name
     * @param value candidate string or null
     */
    private static void requireCleanNullable(String field, String value) {
        if (value == null) {
            return;
        }
        rejectControlChars(field, value);
        rejectUnredactedSecrets(field, value);
    }

    /**
     * Rejects ASCII control characters in any observation string field.
     *
     * @param field field name
     * @param value string value to inspect
     */
    private static void rejectControlChars(String field, String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                throw new IllegalArgumentException("Control character forbidden in observation field '" + field + "'");
            }
        }
    }

    /**
     * Reads a required non-null string property without coercion.
     *
     * @param obj JSON map
     * @param key field key
     * @return string value
     */
    private static String requireString(Map<String, Object> obj, String key) {
        Object val = obj.get(key);
        if (!(val instanceof String s)) {
            throw new IllegalArgumentException("Expected string for observation field '" + key + "'");
        }
        return s;
    }

    /**
     * Reads a nullable string property without coercion.
     *
     * @param obj JSON map
     * @param key field key
     * @return string value or null
     */
    private static String optionalString(Map<String, Object> obj, String key) {
        Object val = obj.get(key);
        if (val == null) {
            return null;
        }
        if (!(val instanceof String s)) {
            throw new IllegalArgumentException("Expected string or null for observation field '" + key + "'");
        }
        return s;
    }

    /**
     * Reads a required integral property without coercion.
     *
     * @param obj JSON map
     * @param key field key
     * @return long value
     */
    private static long requireLong(Map<String, Object> obj, String key) {
        Object val = obj.get(key);
        if (!(val instanceof Long l)) {
            throw new IllegalArgumentException("Expected integer for observation field '" + key + "'");
        }
        return l;
    }

    /**
     * Reads a nullable integral property without coercion.
     *
     * @param obj JSON map
     * @param key field key
     * @return long value or null
     */
    private static Long optionalLong(Map<String, Object> obj, String key) {
        Object val = obj.get(key);
        if (val == null) {
            return null;
        }
        if (!(val instanceof Long l)) {
            throw new IllegalArgumentException("Expected integer or null for observation field '" + key + "'");
        }
        return l;
    }

    /**
     * Reads a nullable 32-bit integer property without coercion.
     *
     * @param obj JSON map
     * @param key field key
     * @return integer value or null
     */
    private static Integer optionalInt(Map<String, Object> obj, String key) {
        Long l = optionalLong(obj, key);
        if (l == null) {
            return null;
        }
        return Math.toIntExact(l);
    }

    /**
     * Reads a nullable boolean property without coercion.
     *
     * @param obj JSON map
     * @param key field key
     * @return boolean value or null
     */
    private static Boolean optionalBoolean(Map<String, Object> obj, String key) {
        Object val = obj.get(key);
        if (val == null) {
            return null;
        }
        if (!(val instanceof Boolean b)) {
            throw new IllegalArgumentException("Expected boolean or null for observation field '" + key + "'");
        }
        return b;
    }
}
