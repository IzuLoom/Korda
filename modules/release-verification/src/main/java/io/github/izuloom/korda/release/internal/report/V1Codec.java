package io.github.izuloom.korda.release.internal.report;

import io.github.izuloom.korda.release.Bucket;
import io.github.izuloom.korda.release.Counts;
import io.github.izuloom.korda.release.Decision;
import io.github.izuloom.korda.release.Evidence;
import io.github.izuloom.korda.release.EvidenceReader;
import io.github.izuloom.korda.release.Finding;
import io.github.izuloom.korda.release.Identity;
import io.github.izuloom.korda.release.Level;
import io.github.izuloom.korda.release.Mode;
import io.github.izuloom.korda.release.Policy;
import io.github.izuloom.korda.release.ReportFacts;
import io.github.izuloom.korda.release.ScenarioKey;
import io.github.izuloom.korda.release.Settings;
import io.github.izuloom.korda.release.Verdict;
import io.github.izuloom.korda.release.internal.Validation;
import io.github.izuloom.korda.release.internal.integrity.CanonicalDigest;
import io.github.izuloom.korda.release.internal.integrity.SecureFiles;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;

/**
 * Authoritative v1 JSON codec and {@code korda-release/1} {@link EvidenceReader} built on Jackson
 * Core 3.3.0 streaming tokens with zero reflection, strict duplicate-key rejection, schema version
 * verification, and full evidence digest cross-checking.
 */
public final class V1Codec {

    /** Supported v1 Korda release report schema token. */
    public static final String KORDA_SCHEMA_V1 = "korda-release/1";

    /** Prevents instantiation of this stateless codec utility. */
    private V1Codec() {}

    /**
     * Parsed authoritative v1 report pairing decision and evidence record list.
     *
     * @param decision decoded gate decision
     * @param records decoded evidence records
     */
    public record V1Report(Decision decision, List<Evidence> records) {
        /**
         * Validates non-null report fields.
         *
         * @param decision gate decision
         * @param records evidence records
         */
        public V1Report {
            Objects.requireNonNull(decision, "decision");
            records = List.copyOf(records);
        }
    }

    /**
     * Creates an immutable, thread-safe {@code korda-release/1} {@link EvidenceReader} bound to
     * {@code facts}.
     *
     * @param facts host-authenticated process facts
     * @return immutable {@code korda-release/1} reader
     */
    public static EvidenceReader kordaReader(ReportFacts facts) {
        Objects.requireNonNull(facts, "facts");
        return (Path file, Identity expected, String producer, String schema) -> {
            Objects.requireNonNull(file, "file");
            Objects.requireNonNull(expected, "expected");
            Validation.requireIdentifier(producer, "producer");
            Objects.requireNonNull(schema, "schema");
            if (!KORDA_SCHEMA_V1.equals(schema)) {
                throw new IOException("INVALID_REPORT: unsupported schema '" + schema + "', expected " + KORDA_SCHEMA_V1);
            }
            SecureFiles.HashedBytes hashed = SecureFiles.readAndHashRegularFile(file, SecureFiles.MAX_REPORT_BYTES);
            if (!hashed.sha256().equals(facts.rawSha256())) {
                throw new IOException("PAYLOAD_CHANGED: raw file SHA-256 mismatch: expected "
                        + facts.rawSha256() + " actual " + hashed.sha256());
            }
            V1Report report = parseV1Report(hashed.bytes());
            String computedDigest = CanonicalDigest.evidenceArrayDigest(report.records());
            if (!computedDigest.equals(report.decision().evidenceDigest())) {
                throw new IOException("INVALID_REPORT: outer decision.evidenceDigest mismatch");
            }
            Evidence matched = null;
            for (Evidence row : report.records()) {
                if (row.identity().equals(expected)
                        && row.key().equals(facts.key())
                        && row.producer().equals(producer)) {
                    if (matched != null) {
                        throw new IOException("INVALID_REPORT: duplicate matching record in korda-release/1 report");
                    }
                    matched = row;
                }
            }
            if (matched == null) {
                throw new IOException("INVALID_REPORT: no matching record for expected identity, key, and producer");
            }
            if (!matched.toolVersion().equals(facts.toolVersion())
                    || !matched.start().equals(facts.start())
                    || !matched.end().equals(facts.end())
                    || !matched.environmentDigest().equals(facts.environmentDigest())
                    || !matched.cleanupRef().equals(facts.cleanupRef())) {
                throw new IOException("IDENTITY_MISMATCH: selected korda-release/1 record disagrees with ReportFacts");
            }

            // Propagate negative outer verdict or nonzero host process exit without discarding inner trace hash.
            Verdict outerVerdict = report.decision().verdict();
            Verdict finalVerdict = matched.verdict();
            List<Finding> findings = new ArrayList<>(matched.findings());
            int effectiveExit = facts.exit() != 0 ? facts.exit() : matched.exit();
            if (facts.exit() != 0) {
                finalVerdict = Verdict.FAIL;
                if (findings.size() < Validation.MAX_EVIDENCE_FINDINGS) {
                    findings.add(new Finding("PROCESS_EXIT", "exit=0", "exit=" + facts.exit(), OptionalLong.empty()));
                }
            }
            if (outerVerdict == Verdict.FAIL) {
                finalVerdict = Verdict.FAIL;
                if (findings.size() < Validation.MAX_EVIDENCE_FINDINGS && matched.verdict() == Verdict.PASS) {
                    findings.add(new Finding("OUTER_VERDICT_BLOCKED", "PASS", "FAIL", OptionalLong.empty()));
                }
            } else if (outerVerdict == Verdict.INCOMPLETE && finalVerdict == Verdict.PASS) {
                finalVerdict = Verdict.INCOMPLETE;
                if (findings.size() < Validation.MAX_EVIDENCE_FINDINGS) {
                    findings.add(new Finding("OUTER_VERDICT_BLOCKED", "PASS", "INCOMPLETE", OptionalLong.empty()));
                }
            }

            return new Evidence(
                    matched.identity(),
                    matched.key(),
                    matched.producer(),
                    matched.toolVersion(),
                    matched.start(),
                    matched.end(),
                    effectiveExit,
                    finalVerdict,
                    matched.counts(),
                    matched.rawSha256(),
                    matched.environmentDigest(),
                    matched.cleanupRef(),
                    findings);
        };
    }

    /**
     * Parses a canonical v1 JSON report document ({@code schemaVersion=1, decision, records})
     * strictly without reflection.
     *
     * @param bytes raw UTF-8 JSON report bytes
     * @return parsed {@link V1Report}
     * @throws IOException if syntax, schema version, bounds, or field contracts fail
     */
    public static V1Report parseV1Report(byte[] bytes) throws IOException {
        try (JsonParser p = StrictJson.openParser(bytes)) {
            if (StrictJson.nextToken(p) != JsonToken.START_OBJECT) {
                throw new IOException("Expected JSON object at root of v1 report");
            }
            Long schemaVersion = null;
            Decision decision = null;
            List<Evidence> records = null;
            while (StrictJson.nextToken(p) != JsonToken.END_OBJECT) {
                String name = requirePropertyName(p);
                StrictJson.nextToken(p);
                switch (name) {
                    case "schemaVersion" -> schemaVersion = StrictJson.readCanonicalLong(p, "schemaVersion");
                    case "decision" -> decision = readDecision(p);
                    case "records" -> records = readEvidenceList(p);
                    default -> throw new IOException("Unknown top-level field in v1 report: " + name);
                }
            }
            StrictJson.expectEndOfInput(p);
            if (schemaVersion == null || schemaVersion != 1L) {
                throw new IOException("Unsupported schemaVersion: " + schemaVersion);
            }
            if (decision == null || records == null) {
                throw new IOException("Missing required fields in v1 report");
            }
            return new V1Report(decision, records);
        } catch (IllegalArgumentException ex) {
            throw new IOException("Invalid domain value in v1 report: " + ex.getMessage(), ex);
        }
    }

    /**
     * Parses a canonical protected policy JSON document (the five payload fields
     * {@code required, floors, requiredProducers, maxAge, maxWorkers}) and embeds its computed
     * SHA-256 digest into the returned {@link Policy}.
     *
     * @param bytes raw UTF-8 policy JSON bytes
     * @return validated {@link Policy} whose {@link Policy#digest()} equals the SHA-256 of the
     *     canonical policy payload
     * @throws IOException if syntax, duplicate keys, unknown fields, noncanonical integers, or
     *     domain constraints fail
     */
    public static Policy parsePolicyPayload(byte[] bytes) throws IOException {
        try (JsonParser p = StrictJson.openParser(bytes)) {
            if (StrictJson.nextToken(p) != JsonToken.START_OBJECT) {
                throw new IOException("Expected JSON object for policy payload");
            }
            Set<ScenarioKey> required = null;
            Map<ScenarioKey, Settings> floors = null;
            Set<String> requiredProducers = null;
            Duration maxAge = null;
            Integer maxWorkers = null;

            while (StrictJson.nextToken(p) != JsonToken.END_OBJECT) {
                String name = requirePropertyName(p);
                StrictJson.nextToken(p);
                switch (name) {
                    case "required" -> required = readScenarioKeySet(p);
                    case "floors" -> floors = readFloorsArray(p);
                    case "requiredProducers" -> requiredProducers = readStringSet(p, "requiredProducers");
                    case "maxAge" -> maxAge = parseDuration(StrictJson.readString(p, "maxAge"), "maxAge");
                    case "maxWorkers" -> maxWorkers = StrictJson.readCanonicalInt(p, "maxWorkers");
                    default -> throw new IOException("Unknown policy field: " + name);
                }
            }
            StrictJson.expectEndOfInput(p);
            if (required == null || floors == null || requiredProducers == null
                    || maxAge == null || maxWorkers == null) {
                throw new IOException("Missing required policy payload field");
            }
            String dummyDigest = "0".repeat(64);
            Policy temp = new Policy(dummyDigest, required, floors, requiredProducers, maxAge, maxWorkers);
            String digest = CanonicalDigest.policyDigest(temp);
            return new Policy(digest, required, floors, requiredProducers, maxAge, maxWorkers);
        } catch (IllegalArgumentException ex) {
            throw new IOException("Invalid policy payload: " + ex.getMessage(), ex);
        }
    }

    /**
     * Reads a JSON property name token.
     *
     * @param p active parser
     * @return property name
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
     * Reads a {@link ScenarioKey} JSON object.
     *
     * @param p parser positioned at {@code START_OBJECT}
     * @return parsed scenario key
     * @throws IOException on malformed structure
     */
    private static ScenarioKey readScenarioKey(JsonParser p) throws IOException {
        if (p.currentToken() != JsonToken.START_OBJECT) {
            throw new IOException("Expected ScenarioKey object");
        }
        String id = null;
        String target = null;
        while (StrictJson.nextToken(p) != JsonToken.END_OBJECT) {
            String name = requirePropertyName(p);
            StrictJson.nextToken(p);
            switch (name) {
                case "id" -> id = StrictJson.readString(p, "id");
                case "target" -> target = StrictJson.readString(p, "target");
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
     * @throws IOException on malformed structure or duplicates
     */
    private static Set<ScenarioKey> readScenarioKeySet(JsonParser p) throws IOException {
        if (p.currentToken() != JsonToken.START_ARRAY) {
            throw new IOException("Expected required ScenarioKey array");
        }
        Set<ScenarioKey> set = new LinkedHashSet<>();
        while (StrictJson.nextToken(p) != JsonToken.END_ARRAY) {
            ScenarioKey k = readScenarioKey(p);
            if (!set.add(k)) {
                throw new IOException("Duplicate ScenarioKey in required array: " + k);
            }
        }
        return set;
    }

    /**
     * Reads the policy {@code floors} JSON array of {@code {"key":..., "value":...}} objects.
     *
     * @param p parser positioned at {@code START_ARRAY}
     * @return map of scenario keys to floor settings
     * @throws IOException on malformed structure or duplicate keys
     */
    private static Map<ScenarioKey, Settings> readFloorsArray(JsonParser p) throws IOException {
        if (p.currentToken() != JsonToken.START_ARRAY) {
            throw new IOException("Expected floors array");
        }
        Map<ScenarioKey, Settings> map = new LinkedHashMap<>();
        while (StrictJson.nextToken(p) != JsonToken.END_ARRAY) {
            if (p.currentToken() != JsonToken.START_OBJECT) {
                throw new IOException("Expected floor entry object");
            }
            ScenarioKey key = null;
            Settings value = null;
            while (StrictJson.nextToken(p) != JsonToken.END_OBJECT) {
                String name = requirePropertyName(p);
                StrictJson.nextToken(p);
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
                throw new IOException("Duplicate key in floors array: " + key);
            }
        }
        return map;
    }

    /**
     * Reads a {@link Settings} JSON object.
     *
     * @param p parser positioned at {@code START_OBJECT}
     * @return parsed settings
     * @throws IOException on malformed structure
     */
    private static Settings readSettings(JsonParser p) throws IOException {
        if (p.currentToken() != JsonToken.START_OBJECT) {
            throw new IOException("Expected Settings object");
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

        while (StrictJson.nextToken(p) != JsonToken.END_OBJECT) {
            String name = requirePropertyName(p);
            StrictJson.nextToken(p);
            switch (name) {
                case "mode" -> mode = Mode.valueOf(StrictJson.readString(p, "mode"));
                case "level" -> level = Level.valueOf(StrictJson.readString(p, "level"));
                case "iterations" -> iterations = OptionalLong.of(StrictJson.readCanonicalLong(p, "iterations"));
                case "duration" -> duration = Optional.of(parseDuration(StrictJson.readString(p, "duration"), "duration"));
                case "parallelism" -> parallelism = StrictJson.readCanonicalInt(p, "parallelism");
                case "ratePerSecond" -> ratePerSecond = OptionalInt.of(StrictJson.readCanonicalInt(p, "ratePerSecond"));
                case "tolerancePpm" -> tolerancePpm = StrictJson.readCanonicalInt(p, "tolerancePpm");
                case "opTimeout" -> opTimeout = parseDuration(StrictJson.readString(p, "opTimeout"), "opTimeout");
                case "deadline" -> deadline = parseDuration(StrictJson.readString(p, "deadline"), "deadline");
                case "seed" -> seed = StrictJson.readCanonicalLong(p, "seed");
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
     * Reads a JSON array of unique strings.
     *
     * @param p parser positioned at {@code START_ARRAY}
     * @param field field name for diagnostics
     * @return set of strings
     * @throws IOException on malformed structure or duplicate elements
     */
    private static Set<String> readStringSet(JsonParser p, String field) throws IOException {
        if (p.currentToken() != JsonToken.START_ARRAY) {
            throw new IOException("Expected string array for " + field);
        }
        Set<String> set = new LinkedHashSet<>();
        while (StrictJson.nextToken(p) != JsonToken.END_ARRAY) {
            String item = StrictJson.readString(p, field + " element");
            if (!set.add(item)) {
                throw new IOException("Duplicate element in " + field + ": " + item);
            }
        }
        return set;
    }

    /**
     * Reads a {@link Decision} JSON object.
     *
     * @param p parser positioned at {@code START_OBJECT}
     * @return parsed decision
     * @throws IOException on malformed structure
     */
    private static Decision readDecision(JsonParser p) throws IOException {
        if (p.currentToken() != JsonToken.START_OBJECT) {
            throw new IOException("Expected Decision object");
        }
        Verdict verdict = null;
        List<Finding> findings = null;
        String evidenceDigest = null;
        while (StrictJson.nextToken(p) != JsonToken.END_OBJECT) {
            String name = requirePropertyName(p);
            StrictJson.nextToken(p);
            switch (name) {
                case "verdict" -> verdict = Verdict.valueOf(StrictJson.readString(p, "verdict"));
                case "findings" -> findings = readFindingList(p);
                case "evidenceDigest" -> evidenceDigest = StrictJson.readString(p, "evidenceDigest");
                default -> throw new IOException("Unknown Decision field: " + name);
            }
        }
        if (verdict == null || findings == null || evidenceDigest == null) {
            throw new IOException("Missing required Decision field");
        }
        return new Decision(verdict, findings, evidenceDigest);
    }

    /**
     * Reads a JSON array of {@link Evidence} objects.
     *
     * @param p parser positioned at {@code START_ARRAY}
     * @return list of evidence records
     * @throws IOException on malformed structure
     */
    private static List<Evidence> readEvidenceList(JsonParser p) throws IOException {
        if (p.currentToken() != JsonToken.START_ARRAY) {
            throw new IOException("Expected Evidence array");
        }
        List<Evidence> list = new ArrayList<>();
        while (StrictJson.nextToken(p) != JsonToken.END_ARRAY) {
            list.add(readEvidence(p));
        }
        return list;
    }

    /**
     * Reads one {@link Evidence} JSON object.
     *
     * @param p parser positioned at {@code START_OBJECT}
     * @return parsed evidence record
     * @throws IOException on malformed structure
     */
    private static Evidence readEvidence(JsonParser p) throws IOException {
        if (p.currentToken() != JsonToken.START_OBJECT) {
            throw new IOException("Expected Evidence object");
        }
        Identity identity = null;
        ScenarioKey key = null;
        String producer = null;
        String toolVersion = null;
        Instant start = null;
        Instant end = null;
        Integer exit = null;
        Verdict verdict = null;
        Counts counts = null;
        String rawSha256 = null;
        String environmentDigest = null;
        String cleanupRef = null;
        List<Finding> findings = null;

        while (StrictJson.nextToken(p) != JsonToken.END_OBJECT) {
            String name = requirePropertyName(p);
            StrictJson.nextToken(p);
            switch (name) {
                case "identity" -> identity = readIdentity(p);
                case "key" -> key = readScenarioKey(p);
                case "producer" -> producer = StrictJson.readString(p, "producer");
                case "toolVersion" -> toolVersion = StrictJson.readString(p, "toolVersion");
                case "start" -> start = parseInstant(StrictJson.readString(p, "start"), "start");
                case "end" -> end = parseInstant(StrictJson.readString(p, "end"), "end");
                case "exit" -> exit = StrictJson.readCanonicalInt(p, "exit");
                case "verdict" -> verdict = Verdict.valueOf(StrictJson.readString(p, "verdict"));
                case "counts" -> counts = readCounts(p);
                case "rawSha256" -> rawSha256 = StrictJson.readString(p, "rawSha256");
                case "environmentDigest" -> environmentDigest = StrictJson.readString(p, "environmentDigest");
                case "cleanupRef" -> cleanupRef = StrictJson.readString(p, "cleanupRef");
                case "findings" -> findings = readFindingList(p);
                default -> throw new IOException("Unknown Evidence field: " + name);
            }
        }
        if (identity == null || key == null || producer == null || toolVersion == null
                || start == null || end == null || exit == null || verdict == null
                || counts == null || rawSha256 == null || environmentDigest == null
                || cleanupRef == null || findings == null) {
            throw new IOException("Missing required Evidence field");
        }
        return new Evidence(
                identity, key, producer, toolVersion, start, end, exit, verdict,
                counts, rawSha256, environmentDigest, cleanupRef, findings);
    }

    /**
     * Reads an {@link Identity} JSON object.
     *
     * @param p parser positioned at {@code START_OBJECT}
     * @return parsed identity
     * @throws IOException on malformed structure
     */
    private static Identity readIdentity(JsonParser p) throws IOException {
        if (p.currentToken() != JsonToken.START_OBJECT) {
            throw new IOException("Expected Identity object");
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

        while (StrictJson.nextToken(p) != JsonToken.END_OBJECT) {
            String name = requirePropertyName(p);
            StrictJson.nextToken(p);
            switch (name) {
                case "releaseId" -> releaseId = StrictJson.readString(p, "releaseId");
                case "commit" -> commit = StrictJson.readString(p, "commit");
                case "tag" -> tag = StrictJson.readString(p, "tag");
                case "pipeline" -> pipeline = StrictJson.readString(p, "pipeline");
                case "job" -> job = StrictJson.readString(p, "job");
                case "attempt" -> attempt = StrictJson.readCanonicalInt(p, "attempt");
                case "candidateDigest" -> candidateDigest = StrictJson.readString(p, "candidateDigest");
                case "policyDigest" -> policyDigest = StrictJson.readString(p, "policyDigest");
                case "planDigest" -> planDigest = StrictJson.readString(p, "planDigest");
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
     * Reads a {@link Counts} JSON object.
     *
     * @param p parser positioned at {@code START_OBJECT}
     * @return parsed counts
     * @throws IOException on malformed structure
     */
    private static Counts readCounts(JsonParser p) throws IOException {
        if (p.currentToken() != JsonToken.START_OBJECT) {
            throw new IOException("Expected Counts object");
        }
        Long scheduled = null;
        Long started = null;
        Long succeeded = null;
        Long failed = null;
        Long cancelled = null;
        Long skipped = null;
        Long retried = null;
        Long warmup = null;
        Long activeNanos = null;
        List<Bucket> buckets = null;

        while (StrictJson.nextToken(p) != JsonToken.END_OBJECT) {
            String name = requirePropertyName(p);
            StrictJson.nextToken(p);
            switch (name) {
                case "scheduled" -> scheduled = StrictJson.readCanonicalLong(p, "scheduled");
                case "started" -> started = StrictJson.readCanonicalLong(p, "started");
                case "succeeded" -> succeeded = StrictJson.readCanonicalLong(p, "succeeded");
                case "failed" -> failed = StrictJson.readCanonicalLong(p, "failed");
                case "cancelled" -> cancelled = StrictJson.readCanonicalLong(p, "cancelled");
                case "skipped" -> skipped = StrictJson.readCanonicalLong(p, "skipped");
                case "retried" -> retried = StrictJson.readCanonicalLong(p, "retried");
                case "warmup" -> warmup = StrictJson.readCanonicalLong(p, "warmup");
                case "activeNanos" -> activeNanos = StrictJson.readCanonicalLong(p, "activeNanos");
                case "buckets" -> buckets = readBucketList(p);
                default -> throw new IOException("Unknown Counts field: " + name);
            }
        }
        if (scheduled == null || started == null || succeeded == null || failed == null
                || cancelled == null || skipped == null || retried == null || warmup == null
                || activeNanos == null || buckets == null) {
            throw new IOException("Missing required Counts field");
        }
        return new Counts(scheduled, started, succeeded, failed, cancelled, skipped, retried, warmup, activeNanos, buckets);
    }

    /**
     * Reads a JSON array of {@link Bucket} objects.
     *
     * @param p parser positioned at {@code START_ARRAY}
     * @return list of buckets
     * @throws IOException on malformed structure
     */
    private static List<Bucket> readBucketList(JsonParser p) throws IOException {
        if (p.currentToken() != JsonToken.START_ARRAY) {
            throw new IOException("Expected Bucket array");
        }
        List<Bucket> list = new ArrayList<>();
        while (StrictJson.nextToken(p) != JsonToken.END_ARRAY) {
            if (p.currentToken() != JsonToken.START_OBJECT) {
                throw new IOException("Expected Bucket object");
            }
            Integer second = null;
            Long due = null;
            Long started = null;
            Long completed = null;
            Long late = null;
            Long maxJitterNanos = null;
            while (StrictJson.nextToken(p) != JsonToken.END_OBJECT) {
                String name = requirePropertyName(p);
                StrictJson.nextToken(p);
                switch (name) {
                    case "second" -> second = StrictJson.readCanonicalInt(p, "second");
                    case "due" -> due = StrictJson.readCanonicalLong(p, "due");
                    case "started" -> started = StrictJson.readCanonicalLong(p, "started");
                    case "completed" -> completed = StrictJson.readCanonicalLong(p, "completed");
                    case "late" -> late = StrictJson.readCanonicalLong(p, "late");
                    case "maxJitterNanos" -> maxJitterNanos = StrictJson.readCanonicalLong(p, "maxJitterNanos");
                    default -> throw new IOException("Unknown Bucket field: " + name);
                }
            }
            if (second == null || due == null || started == null || completed == null
                    || late == null || maxJitterNanos == null) {
                throw new IOException("Missing required Bucket field");
            }
            list.add(new Bucket(second, due, started, completed, late, maxJitterNanos));
        }
        return list;
    }

    /**
     * Reads a JSON array of {@link Finding} objects.
     *
     * @param p parser positioned at {@code START_ARRAY}
     * @return list of findings
     * @throws IOException on malformed structure
     */
    private static List<Finding> readFindingList(JsonParser p) throws IOException {
        if (p.currentToken() != JsonToken.START_ARRAY) {
            throw new IOException("Expected Finding array");
        }
        List<Finding> list = new ArrayList<>();
        while (StrictJson.nextToken(p) != JsonToken.END_ARRAY) {
            if (p.currentToken() != JsonToken.START_OBJECT) {
                throw new IOException("Expected Finding object");
            }
            String code = null;
            String expected = null;
            String actual = null;
            OptionalLong index = OptionalLong.empty();
            Set<String> seen = new HashSet<>();
            while (StrictJson.nextToken(p) != JsonToken.END_OBJECT) {
                String name = requirePropertyName(p);
                if (!seen.add(name)) {
                    throw new IOException("Duplicate Finding field: " + name);
                }
                StrictJson.nextToken(p);
                switch (name) {
                    case "code" -> code = StrictJson.readString(p, "code");
                    case "expected" -> expected = StrictJson.readString(p, "expected");
                    case "actual" -> actual = StrictJson.readString(p, "actual");
                    case "index" -> index = OptionalLong.of(StrictJson.readCanonicalLong(p, "index"));
                    default -> throw new IOException("Unknown Finding field: " + name);
                }
            }
            if (code == null || expected == null || actual == null) {
                throw new IOException("Missing required Finding field");
            }
            list.add(new Finding(code, expected, actual, index));
        }
        return list;
    }

    /**
     * Parses an ISO-8601 duration string.
     *
     * @param raw string value
     * @param field field name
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
     * Parses a UTC ISO-8601 instant string.
     *
     * @param raw string value
     * @param field field name
     * @return parsed instant
     * @throws IOException if malformed
     */
    private static Instant parseInstant(String raw, String field) throws IOException {
        try {
            return Instant.parse(raw);
        } catch (DateTimeParseException ex) {
            throw new IOException("Invalid instant for " + field + ": " + raw, ex);
        }
    }
}
