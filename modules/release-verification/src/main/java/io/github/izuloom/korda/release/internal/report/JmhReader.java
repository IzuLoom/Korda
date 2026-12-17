package io.github.izuloom.korda.release.internal.report;

import io.github.izuloom.korda.release.Counts;
import io.github.izuloom.korda.release.Direction;
import io.github.izuloom.korda.release.Evidence;
import io.github.izuloom.korda.release.EvidenceReader;
import io.github.izuloom.korda.release.Finding;
import io.github.izuloom.korda.release.Identity;
import io.github.izuloom.korda.release.ReportFacts;
import io.github.izuloom.korda.release.Verdict;
import io.github.izuloom.korda.release.internal.Validation;
import io.github.izuloom.korda.release.internal.integrity.SecureFiles;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;

/**
 * Streaming {@code jmh-json/1} {@link EvidenceReader} built on Jackson Core 3.3.0.
 *
 * <p>Requires an exact unique match on {@code benchmark}, {@code mode}, and complete {@code params}
 * map (absent {@code params} equals empty map), exact {@code primaryMetric.scoreUnit} without unit
 * conversion, and finite decimal {@code primaryMetric.score} compared via
 * {@link BigDecimal#compareTo}.
 */
public final class JmhReader {

    /** Supported v1 JMH JSON report schema token. */
    public static final String JMH_JSON_SCHEMA_V1 = "jmh-json/1";

    /** Prevents instantiation of this stateless JMH reader factory. */
    private JmhReader() {}

    /**
     * Validates control inputs and returns an immutable, thread-safe {@code jmh-json/1} reader.
     *
     * @param facts host-authenticated process facts
     * @param benchmark nonempty exact benchmark name
     * @param params complete exact parameter map
     * @param mode nonempty exact benchmark mode
     * @param unit nonempty exact scoreUnit
     * @param threshold finite decimal score threshold
     * @param direction optimization comparison direction
     * @return immutable {@link EvidenceReader}
     */
    public static EvidenceReader create(
            ReportFacts facts,
            String benchmark,
            Map<String, String> params,
            String mode,
            String unit,
            BigDecimal threshold,
            Direction direction) {
        Objects.requireNonNull(facts, "facts");
        Validation.requireBoundedUnicode(benchmark, "benchmark");
        if (benchmark.isBlank()) {
            throw new IllegalArgumentException("benchmark must not be blank");
        }
        Map<String, String> expectedParams = Validation.copyMap(params, "params");
        for (Map.Entry<String, String> e : expectedParams.entrySet()) {
            Validation.requireBoundedUnicode(e.getKey(), "params key");
            Validation.requireBoundedUnicode(e.getValue(), "params value");
        }
        Validation.requireBoundedUnicode(mode, "mode");
        if (mode.isBlank()) {
            throw new IllegalArgumentException("mode must not be blank");
        }
        Validation.requireUnit(unit, "unit");
        Objects.requireNonNull(threshold, "threshold");
        Objects.requireNonNull(direction, "direction");

        return (Path file, Identity expected, String producer, String schema) -> readFile(
                facts, benchmark, expectedParams, mode, unit, threshold, direction, file, expected, producer, schema);
    }

    /**
     * Reads, hashes, streams, and evaluates a JMH JSON report file.
     *
     * @param facts host process facts
     * @param benchmark target benchmark name
     * @param expectedParams exact parameter map
     * @param mode target mode
     * @param unit exact expected score unit
     * @param threshold decimal threshold
     * @param direction LOWER or HIGHER
     * @param file regular JMH JSON report file
     * @param expected expected job identity
     * @param producer producer identifier
     * @param schema expected schema token ({@code jmh-json/1})
     * @return verified {@link Evidence}
     * @throws IOException on unreadable, hash-mismatched, duplicate, missing, or unit-mismatched
     *     input
     */
    private static Evidence readFile(
            ReportFacts facts,
            String benchmark,
            Map<String, String> expectedParams,
            String mode,
            String unit,
            BigDecimal threshold,
            Direction direction,
            Path file,
            Identity expected,
            String producer,
            String schema)
            throws IOException {
        Objects.requireNonNull(file, "file");
        Objects.requireNonNull(expected, "expected");
        Validation.requireIdentifier(producer, "producer");
        Objects.requireNonNull(schema, "schema");
        if (!JMH_JSON_SCHEMA_V1.equals(schema)) {
            throw new IOException("INVALID_REPORT: unsupported schema '" + schema + "', expected " + JMH_JSON_SCHEMA_V1);
        }

        SecureFiles.HashedBytes hashed = SecureFiles.readAndHashRegularFile(file, SecureFiles.MAX_REPORT_BYTES);
        if (!hashed.sha256().equals(facts.rawSha256())) {
            throw new IOException("PAYLOAD_CHANGED: raw JMH SHA-256 mismatch: expected "
                    + facts.rawSha256() + " actual " + hashed.sha256());
        }

        MatchedMetric matched = findUniqueMatch(hashed.bytes(), benchmark, expectedParams, mode);
        if (matched == null) {
            throw new IOException("INVALID_REPORT: no JMH entry matched benchmark/params/mode");
        }
        if (matched.scoreUnit == null || !matched.scoreUnit.equals(unit)) {
            throw new IOException(
                    "INVALID_REPORT: JMH scoreUnit mismatch: expected '" + unit + "' got '" + matched.scoreUnit + "'");
        }
        if (matched.score == null) {
            throw new IOException("INVALID_REPORT: missing or non-finite JMH primaryMetric.score");
        }

        int cmp = matched.score.compareTo(threshold);
        boolean passedThreshold = (direction == Direction.LOWER) ? (cmp <= 0) : (cmp >= 0);
        long activeNanos = Validation.toNanosChecked(
                Duration.between(facts.start(), facts.end()), "process elapsed");

        List<Finding> findings = new ArrayList<>();
        boolean failed = false;
        if (!passedThreshold) {
            failed = true;
            String op = (direction == Direction.LOWER) ? "<=" : ">=";
            findings.add(new Finding(
                    "ASSERTION",
                    "score" + op + threshold.toPlainString() + " " + unit,
                    "score=" + matched.score.toPlainString() + " " + unit,
                    OptionalLong.empty()));
        }
        if (facts.exit() != 0) {
            failed = true;
            findings.add(new Finding("PROCESS_EXIT", "exit=0", "exit=" + facts.exit(), OptionalLong.empty()));
        }

        Verdict verdict = failed ? Verdict.FAIL : Verdict.PASS;
        Counts counts = failed
                ? new Counts(1L, 1L, 0L, 1L, 0L, 0L, 0L, 0L, activeNanos, List.of())
                : new Counts(1L, 1L, 1L, 0L, 0L, 0L, 0L, 0L, activeNanos, List.of());

        return new Evidence(
                expected,
                facts.key(),
                producer,
                facts.toolVersion(),
                facts.start(),
                facts.end(),
                facts.exit(),
                verdict,
                counts,
                facts.rawSha256(),
                facts.environmentDigest(),
                facts.cleanupRef(),
                findings);
    }

    /**
     * Streams the top-level JMH JSON array, locating the single entry matching {@code benchmark},
     * {@code expectedParams}, and {@code mode}, rejecting duplicate matches.
     *
     * @param bytes raw JMH JSON bytes
     * @param benchmark target benchmark name
     * @param expectedParams exact parameter map
     * @param mode target mode
     * @return unique matched metric, or null if zero entries matched
     * @throws IOException on syntax error, non-array root, duplicate match, or non-finite score
     */
    private static MatchedMetric findUniqueMatch(
            byte[] bytes, String benchmark, Map<String, String> expectedParams, String mode) throws IOException {
        try (JsonParser p = StrictJson.openParser(bytes)) {
            if (StrictJson.nextToken(p) != JsonToken.START_ARRAY) {
                throw new IOException("INVALID_REPORT: JMH report root must be a JSON array");
            }
            MatchedMetric found = null;
            while (StrictJson.nextToken(p) != JsonToken.END_ARRAY) {
                if (p.currentToken() != JsonToken.START_OBJECT) {
                    throw new IOException("INVALID_REPORT: JMH array element must be an object");
                }
                String entryBench = null;
                String entryMode = null;
                Map<String, String> entryParams = Map.of();
                MatchedMetric metric = null;

                while (StrictJson.nextToken(p) != JsonToken.END_OBJECT) {
                    String field = p.currentName();
                    StrictJson.nextToken(p);
                    switch (field) {
                        case "benchmark" -> entryBench = StrictJson.readString(p, "benchmark");
                        case "mode" -> entryMode = StrictJson.readString(p, "mode");
                        case "params" -> entryParams = readParamsObject(p);
                        case "primaryMetric" -> metric = readPrimaryMetric(p);
                        default -> StrictJson.skipValueStrictly(p);
                    }
                }
                if (benchmark.equals(entryBench)
                        && mode.equals(entryMode)
                        && expectedParams.equals(entryParams)) {
                    if (found != null) {
                        throw new IOException("INVALID_REPORT: duplicate matching JMH benchmark entries");
                    }
                    found = metric != null ? metric : new MatchedMetric(null, null);
                }
            }
            StrictJson.expectEndOfInput(p);
            return found;
        }
    }

    /**
     * Reads a JMH {@code params} object mapping string keys to string values.
     *
     * @param p parser positioned at {@code START_OBJECT}
     * @return parameter map
     * @throws IOException if malformed
     */
    private static Map<String, String> readParamsObject(JsonParser p) throws IOException {
        if (p.currentToken() != JsonToken.START_OBJECT) {
            throw new IOException("INVALID_REPORT: JMH params must be a JSON object");
        }
        Map<String, String> map = new LinkedHashMap<>();
        while (StrictJson.nextToken(p) != JsonToken.END_OBJECT) {
            String key = Validation.requireBoundedUnicode(p.currentName(), "params key");
            StrictJson.nextToken(p);
            String value = StrictJson.readString(p, "params[" + key + "]");
            map.put(key, value);
        }
        return map;
    }

    /**
     * Reads {@code score} (finite decimal) and {@code scoreUnit} from a JMH {@code primaryMetric}
     * object.
     *
     * @param p parser positioned at {@code START_OBJECT}
     * @return extracted metric values
     * @throws IOException if malformed or score is non-finite
     */
    private static MatchedMetric readPrimaryMetric(JsonParser p) throws IOException {
        if (p.currentToken() != JsonToken.START_OBJECT) {
            throw new IOException("INVALID_REPORT: JMH primaryMetric must be a JSON object");
        }
        BigDecimal score = null;
        String scoreUnit = null;
        while (StrictJson.nextToken(p) != JsonToken.END_OBJECT) {
            String field = p.currentName();
            StrictJson.nextToken(p);
            switch (field) {
                case "score" -> {
                    JsonToken tok = p.currentToken();
                    if (tok != JsonToken.VALUE_NUMBER_INT && tok != JsonToken.VALUE_NUMBER_FLOAT) {
                        throw new IOException("INVALID_REPORT: JMH score must be a finite JSON number");
                    }
                    String lexeme = p.getString();
                    try {
                        score = new BigDecimal(lexeme);
                    } catch (NumberFormatException ex) {
                        throw new IOException("INVALID_REPORT: non-finite or malformed JMH score: " + lexeme, ex);
                    }
                }
                case "scoreUnit" -> scoreUnit = StrictJson.readString(p, "scoreUnit");
                default -> StrictJson.skipValueStrictly(p);
            }
        }
        return new MatchedMetric(score, scoreUnit);
    }

    /** Extracted JMH primary metric score and unit. */
    private record MatchedMetric(BigDecimal score, String scoreUnit) {}
}
