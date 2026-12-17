package io.github.izuloom.korda.harness.internal.usage;

import io.github.izuloom.korda.harness.AttemptId;
import io.github.izuloom.korda.harness.CallContext;
import io.github.izuloom.korda.harness.Cursor;
import io.github.izuloom.korda.harness.ModelCallId;
import io.github.izuloom.korda.harness.ModelRef;
import io.github.izuloom.korda.harness.RunId;
import io.github.izuloom.korda.harness.internal.CanonicalJson;
import io.github.izuloom.korda.harness.internal.Validation;
import io.github.izuloom.korda.harness.usage.AttemptUsage;
import io.github.izuloom.korda.harness.usage.CallTimings;
import io.github.izuloom.korda.harness.usage.Count;
import io.github.izuloom.korda.harness.usage.Operation;
import io.github.izuloom.korda.harness.usage.RawUsageRef;
import io.github.izuloom.korda.harness.usage.TokenVector;
import io.github.izuloom.korda.harness.usage.UsageCorrection;
import io.github.izuloom.korda.harness.usage.UsageFactId;
import io.github.izuloom.korda.harness.usage.UsageKind;
import io.github.izuloom.korda.harness.usage.UsageObservation;
import io.github.izuloom.korda.harness.usage.UsageScope;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;

/**
 * Deterministic fact ID derivation, RFC 8785 canonical source digests, model group keys, event IDs,
 * and scope-bound opaque cursor encoding for USG-01.
 */
public final class UsageCodec {
    private static final Base64.Encoder B64_ENC = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder B64_DEC = Base64.getUrlDecoder();

    /** Prevents instantiation of this static utility class. */
    private UsageCodec() {
        throw new UnsupportedOperationException("Static utility class");
    }

    /**
     * Derives the deterministic {@link UsageFactId} for a physical attempt:
     * {@code sha256(JCS([partition, providerScope, attemptId, operation]))}.
     *
     * @param partition ledger partition identifier
     * @param providerScope provider boundary scope
     * @param attemptId physical attempt identifier
     * @param operation provider operation category
     * @return deterministic {@link UsageFactId}
     */
    public static UsageFactId factIdForAttempt(
            String partition,
            String providerScope,
            AttemptId attemptId,
            Operation operation) {
        String jcs = CanonicalJson.encodeStringArray(
                partition, providerScope, attemptId.value(), operation.name());
        return new UsageFactId(Validation.sha256Hex(jcs));
    }

    /**
     * Derives the deterministic {@link UsageFactId} for an opaque blind-spot gap:
     * {@code sha256(JCS([partition, "gap", providerScope, modelCallId, observationId]))}.
     *
     * @param partition ledger partition identifier
     * @param providerScope provider boundary scope
     * @param modelCallId logical model call identifier
     * @param observationId observation identifier
     * @return deterministic {@link UsageFactId}
     */
    public static UsageFactId factIdForGap(
            String partition,
            String providerScope,
            ModelCallId modelCallId,
            String observationId) {
        String jcs = CanonicalJson.encodeStringArray(
                partition, "gap", providerScope, modelCallId.value(), observationId);
        return new UsageFactId(Validation.sha256Hex(jcs));
    }

    /**
     * Derives the deterministic {@link UsageFactId} for any {@link UsageObservation}.
     *
     * @param partition ledger partition identifier
     * @param observation observation payload
     * @return deterministic {@link UsageFactId}
     */
    public static UsageFactId factIdFor(String partition, UsageObservation observation) {
        if (observation.attempt().isPresent()) {
            return factIdForAttempt(
                    partition,
                    observation.providerScope(),
                    observation.attempt().get().attemptId(),
                    observation.operation());
        }
        return factIdForGap(
                partition,
                observation.providerScope(),
                observation.modelCallId(),
                observation.observationId());
    }

    /**
     * Formats the kind-prefixed durable source ID for an observation.
     *
     * @param observation observation payload
     * @return {@code "o/" + observation.observationId()}
     */
    public static String sourceIdFor(UsageObservation observation) {
        return "o/" + observation.observationId();
    }

    /**
     * Formats the kind-prefixed durable source ID for a correction.
     *
     * @param correction correction payload
     * @return {@code "c/" + correction.correctionId()}
     */
    public static String sourceIdFor(UsageCorrection correction) {
        return "c/" + correction.correctionId();
    }

    /**
     * Computes the canonical RFC 8785 JSON representation of a {@link UsageObservation}.
     *
     * @param obs observation payload
     * @return compact canonical UTF-8 JSON string
     */
    public static String canonicalObservationJson(UsageObservation obs) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("observationId", obs.observationId());
        m.put("scope", scopeToMap(obs.scope()));
        List<String> ancestors = new ArrayList<>(obs.ancestorRunIds().size());
        for (RunId r : obs.ancestorRunIds()) {
            ancestors.add(r.value());
        }
        m.put("ancestorRunIds", ancestors);
        m.put("providerScope", obs.providerScope());
        m.put("modelCallId", obs.modelCallId().value());
        m.put("agentId", obs.agentId());
        m.put("operation", obs.operation().name());
        m.put("purpose", obs.purpose().name());
        m.put("attempt", obs.attempt().map(UsageCodec::attemptToMap).orElse(null));
        m.put("source", obs.source());
        m.put("sourceSeq", obs.sourceSeq());
        m.put("mode", obs.mode().name());
        m.put("observedAt", Validation.formatInstant9(obs.observedAt()));
        m.put("authoritativeFinal", obs.authoritativeFinal());
        m.put("selectedResult", obs.selectedResult());
        m.put("gapReason", obs.gapReason().orElse(null));
        m.put("unresolvedVector", obs.unresolvedVector().map(UsageCodec::vectorToMap).orElse(null));
        return CanonicalJson.encode(m);
    }

    /**
     * Computes the lowercase SHA-256 canonical source digest for a {@link UsageObservation}.
     *
     * @param obs observation payload
     * @return 64-character lowercase hex SHA-256 digest
     */
    public static String sourceDigest(UsageObservation obs) {
        return Validation.sha256Hex(canonicalObservationJson(obs));
    }

    /**
     * Estimates the UTF-8 byte footprint of a {@link UsageObservation} for DELTA buffer bounding.
     *
     * @param obs observation payload
     * @return canonical UTF-8 byte length
     */
    public static long observationByteSize(UsageObservation obs) {
        return canonicalObservationJson(obs).getBytes(StandardCharsets.UTF_8).length;
    }

    /**
     * Computes the lowercase SHA-256 canonical source digest for a {@link UsageCorrection}.
     *
     * @param corr correction payload
     * @return 64-character lowercase hex SHA-256 digest
     */
    public static String sourceDigest(UsageCorrection corr) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("factId", corr.factId().value());
        m.put("correctionId", corr.correctionId());
        m.put("expectedRevision", corr.expectedRevision());
        m.put("replacement", vectorToMap(corr.replacement()));
        m.put("proofDigest", corr.proofDigest());
        m.put("correctedAt", Validation.formatInstant9(corr.correctedAt()));
        m.put("reason", corr.reason());
        return Validation.sha256Hex(CanonicalJson.encode(m));
    }

    /**
     * Encodes the canonical model grouping key {@code JCS([publisher, name, version])}.
     *
     * @param model model reference
     * @return canonical JSON array string distinguishing embedded delimiters
     */
    public static String modelGroupKey(ModelRef model) {
        return CanonicalJson.encodeStringArray(model.publisher(), model.name(), model.version());
    }

    /**
     * Derives a deterministic, replay-stable event identifier from partition, fact, sequence, and kind.
     *
     * @param partition ledger partition identifier
     * @param factId fact identifier
     * @param seq committed ledger sequence
     * @param kind event kind
     * @return deterministic event identifier
     */
    public static String eventId(String partition, UsageFactId factId, long seq, UsageKind kind) {
        String jcs = CanonicalJson.encodeStringArray(
                partition, factId.value(), Long.toString(seq), kind.name());
        return "ue-" + Validation.sha256Hex(jcs).substring(0, 32);
    }

    /**
     * Encodes an exclusive scope-bound watch resume cursor.
     *
     * @param partition ledger partition
     * @param scope watched usage scope
     * @param caller authenticated caller context
     * @param seq last delivered ledger sequence
     * @return opaque unpadded base64url {@link Cursor}
     */
    public static Cursor encodeWatchCursor(
            String partition,
            UsageScope scope,
            CallContext caller,
            long seq) {
        String bindHash = watchBindHash(partition, scope, caller);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("k", "w");
        payload.put("h", bindHash);
        payload.put("s", seq);
        String encoded = B64_ENC.encodeToString(CanonicalJson.encode(payload).getBytes(StandardCharsets.UTF_8));
        return new Cursor(encoded);
    }

    /**
     * Decodes and validates a watch resume cursor against {@code partition}, {@code scope}, and {@code caller}.
     *
     * @param cursor caller-supplied cursor (empty selects origin sequence {@code 0})
     * @param partition ledger partition
     * @param scope watched usage scope
     * @param caller authenticated caller context
     * @return exclusive starting sequence number ({@code >= 0})
     */
    public static long decodeWatchCursor(
            Cursor cursor,
            String partition,
            UsageScope scope,
            CallContext caller) {
        if (cursor.value().isEmpty()) {
            return 0L;
        }
        Map<String, Object> map = decodeCursorJson(cursor, caller);
        if (!"w".equals(map.get("k"))) {
            throw UsageProblems.exception("CURSOR_INVALID", "Cursor kind does not match watch stream", caller);
        }
        String expectedHash = watchBindHash(partition, scope, caller);
        if (!expectedHash.equals(map.get("h"))) {
            throw UsageProblems.exception("DENIED", "Cursor is not valid for caller scope or grant revision", caller);
        }
        long seq = extractLong(map.get("s"), "s", caller);
        if (seq < 0L) {
            throw UsageProblems.exception("CURSOR_INVALID", "Cursor sequence must be nonnegative", caller);
        }
        return seq;
    }

    /**
     * Encodes an exclusive attempts pagination cursor bound to caller, filter, watermark, and ordering tuple.
     *
     * @param partition ledger partition
     * @param modelCallId queried logical model call ID
     * @param caller authenticated caller context
     * @param watermark pinned ledger watermark
     * @param submittedAt last returned attempt's submission timestamp
     * @param attemptId last returned attempt's identifier
     * @return opaque unpadded base64url {@link Cursor}
     */
    public static Cursor encodeAttemptsCursor(
            String partition,
            ModelCallId modelCallId,
            CallContext caller,
            long watermark,
            Instant submittedAt,
            AttemptId attemptId) {
        String bindHash = attemptsBindHash(partition, modelCallId, caller);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("k", "a");
        payload.put("h", bindHash);
        payload.put("w", watermark);
        payload.put("ts", submittedAt.getEpochSecond());
        payload.put("tn", submittedAt.getNano());
        payload.put("a", attemptId.value());
        String encoded = B64_ENC.encodeToString(CanonicalJson.encode(payload).getBytes(StandardCharsets.UTF_8));
        return new Cursor(encoded);
    }

    /**
     * Decodes and validates an attempts pagination cursor.
     *
     * @param cursor caller-supplied cursor
     * @param partition ledger partition
     * @param modelCallId queried logical model call ID
     * @param caller authenticated caller context
     * @return optional decoded attempts cursor; empty when {@code cursor} is empty
     */
    public static Optional<AttemptsCursorData> decodeAttemptsCursor(
            Cursor cursor,
            String partition,
            ModelCallId modelCallId,
            CallContext caller) {
        if (cursor.value().isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> map = decodeCursorJson(cursor, caller);
        if (!"a".equals(map.get("k"))) {
            throw UsageProblems.exception("CURSOR_INVALID", "Cursor kind does not match attempts query", caller);
        }
        String expectedHash = attemptsBindHash(partition, modelCallId, caller);
        if (!expectedHash.equals(map.get("h"))) {
            throw UsageProblems.exception("DENIED", "Cursor is not valid for caller, scope, or grant revision", caller);
        }
        long watermark = extractLong(map.get("w"), "w", caller);
        long epochSec = extractLong(map.get("ts"), "ts", caller);
        long nano = extractLong(map.get("tn"), "tn", caller);
        Object aidObj = map.get("a");
        if (watermark < 0L || nano < 0L || nano > 999_999_999L || !(aidObj instanceof String aidStr)) {
            throw UsageProblems.exception("CURSOR_INVALID", "Malformed attempts cursor payload", caller);
        }
        try {
            return Optional.of(new AttemptsCursorData(
                    watermark,
                    Instant.ofEpochSecond(epochSec, nano),
                    new AttemptId(aidStr)));
        } catch (RuntimeException e) {
            throw UsageProblems.exception("CURSOR_INVALID", "Malformed attempts cursor tuple", caller);
        }
    }

    /**
     * Decoded pagination tuple for {@link io.github.izuloom.korda.harness.usage.UsageService#attempts}.
     *
     * @param watermark pinned ledger watermark
     * @param submittedAt exclusive last attempt submission timestamp
     * @param attemptId exclusive last attempt identifier
     */
    public record AttemptsCursorData(long watermark, Instant submittedAt, AttemptId attemptId) {}

    /**
     * Computes a compact 24-hex binding hash for watch cursors.
     *
     * @param partition partition identifier
     * @param scope watched scope
     * @param caller authenticated caller
     * @return 24-character lowercase hex digest prefix
     */
    private static String watchBindHash(String partition, UsageScope scope, CallContext caller) {
        String jcs = CanonicalJson.encodeStringArray(
                "watch",
                partition,
                caller.subject(),
                caller.namespace(),
                Long.toString(caller.grantRevision()),
                scope.namespace(),
                scope.sessionId().value(),
                scope.runId().map(RunId::value).orElse(""),
                scope.modelCallId().map(ModelCallId::value).orElse(""));
        return Validation.sha256Hex(jcs).substring(0, 24);
    }

    /**
     * Computes a compact 24-hex binding hash for attempts pagination cursors.
     *
     * @param partition partition identifier
     * @param modelCallId model call identifier
     * @param caller authenticated caller
     * @return 24-character lowercase hex digest prefix
     */
    private static String attemptsBindHash(String partition, ModelCallId modelCallId, CallContext caller) {
        String jcs = CanonicalJson.encodeStringArray(
                "attempts",
                partition,
                caller.subject(),
                caller.namespace(),
                Long.toString(caller.grantRevision()),
                modelCallId.value());
        return Validation.sha256Hex(jcs).substring(0, 24);
    }

    /**
     * Base64url-decodes and strictly parses a cursor JSON object.
     *
     * @param cursor non-empty cursor
     * @param caller caller context
     * @return parsed map
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> decodeCursorJson(Cursor cursor, CallContext caller) {
        try {
            byte[] raw = B64_DEC.decode(cursor.value());
            String json = new String(raw, StandardCharsets.UTF_8);
            Object parsed = CanonicalJson.parseStrict(json, 1024, 4);
            if (!(parsed instanceof Map<?, ?> map)) {
                throw UsageProblems.exception("CURSOR_INVALID", "Cursor payload is not a JSON object", caller);
            }
            return (Map<String, Object>) map;
        } catch (IllegalArgumentException e) {
            throw UsageProblems.exception("CURSOR_INVALID", "Cursor could not be decoded", caller);
        }
    }

    /**
     * Extracts an integral {@code long} field from a parsed JSON object.
     *
     * @param value parsed JSON value
     * @param field field name
     * @param caller caller context
     * @return exact {@code long} value
     */
    private static long extractLong(Object value, String field, CallContext caller) {
        if (value instanceof BigDecimal bd) {
            try {
                return bd.longValueExact();
            } catch (ArithmeticException e) {
                throw UsageProblems.exception("CURSOR_INVALID", "Cursor field is not an exact integer: " + field, caller);
            }
        }
        throw UsageProblems.exception("CURSOR_INVALID", "Missing or invalid cursor field: " + field, caller);
    }

    /**
     * Converts a {@link UsageScope} into a canonical JSON map.
     *
     * @param scope scope to convert
     * @return map representation
     */
    private static Map<String, Object> scopeToMap(UsageScope scope) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("sessionId", scope.sessionId().value());
        m.put("runId", scope.runId().map(RunId::value).orElse(null));
        m.put("modelCallId", scope.modelCallId().map(ModelCallId::value).orElse(null));
        m.put("namespace", scope.namespace());
        return m;
    }

    /**
     * Converts a {@link ModelRef} into a canonical JSON map.
     *
     * @param model model reference
     * @return map representation
     */
    private static Map<String, Object> modelToMap(ModelRef model) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("publisher", model.publisher());
        m.put("name", model.name());
        m.put("version", model.version());
        return m;
    }

    /**
     * Converts a {@link Count} into a canonical JSON map.
     *
     * @param c count to convert
     * @return map representation
     */
    private static Map<String, Object> countToMap(Count c) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("value", c.value().isPresent() ? c.value().getAsLong() : null);
        m.put("state", c.state().name());
        m.put("source", c.source());
        m.put("asOf", Validation.formatInstant9(c.asOf()));
        m.put("reason", c.reason().orElse(null));
        return m;
    }

    /**
     * Converts a {@link TokenVector} into a canonical JSON map.
     *
     * @param v vector to convert
     * @return map representation
     */
    private static Map<String, Object> vectorToMap(TokenVector v) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("input", countToMap(v.input()));
        m.put("cachedInput", countToMap(v.cachedInput()));
        m.put("uncachedInput", countToMap(v.uncachedInput()));
        m.put("candidateOutput", countToMap(v.candidateOutput()));
        m.put("reasoning", countToMap(v.reasoning()));
        m.put("providerToolPrompt", countToMap(v.providerToolPrompt()));
        m.put("providerTotal", countToMap(v.providerTotal()));
        m.put("derivedTotal", countToMap(v.derivedTotal()));
        Map<String, Object> modOuter = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, Count>> oe : v.byModality().entrySet()) {
            Map<String, Object> modInner = new LinkedHashMap<>();
            for (Map.Entry<String, Count> ie : oe.getValue().entrySet()) {
                modInner.put(ie.getKey(), countToMap(ie.getValue()));
            }
            modOuter.put(oe.getKey(), modInner);
        }
        m.put("byModality", modOuter);
        m.put("trafficType", v.trafficType().orElse(null));
        m.put("firstHopPromptTokenCount",
                v.firstHopPromptTokenCount().isPresent() ? v.firstHopPromptTokenCount().getAsLong() : null);
        m.put("discrepancies", v.discrepancies());
        return m;
    }

    /**
     * Converts {@link CallTimings} into a canonical JSON map with sorted execution references.
     *
     * @param t timings to convert
     * @return map representation
     */
    private static Map<String, Object> timingsToMap(CallTimings t) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("submittedAt", Validation.formatInstant9(t.submittedAt()));
        m.put("requestStartedAt", t.requestStartedAt().map(Validation::formatInstant9).orElse(null));
        m.put("firstChunk", t.firstChunk().map(Validation::formatInstant9).orElse(null));
        m.put("firstVisibleText", t.firstVisibleText().map(Validation::formatInstant9).orElse(null));
        m.put("lastChunk", t.lastChunk().map(Validation::formatInstant9).orElse(null));
        m.put("finishedAt", t.finishedAt().map(Validation::formatInstant9).orElse(null));
        m.put("providerLatencyNanos", t.providerLatency().map(d -> d.toSeconds() + ":" + d.getNano()).orElse(null));
        m.put("queueTime", t.queueTime().toSeconds() + ":" + t.queueTime().getNano());
        m.put("approvalTime", t.approvalTime().toSeconds() + ":" + t.approvalTime().getNano());
        m.put("toolWall", t.toolWall().toSeconds() + ":" + t.toolWall().getNano());
        m.put("executionRefs", List.copyOf(new TreeSet<>(t.executionRefs())));
        return m;
    }

    /**
     * Converts a {@link RawUsageRef} into a canonical JSON map.
     *
     * @param r raw reference to convert
     * @return map representation
     */
    private static Map<String, Object> rawRefToMap(RawUsageRef r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("sdkType", r.sdkType());
        m.put("sdkVersion", r.sdkVersion());
        m.put("apiVersion", r.apiVersion());
        m.put("captureLayer", r.captureLayer());
        m.put("kind", r.kind().name());
        m.put("objectId", r.objectId());
        m.put("sha256", r.sha256());
        m.put("accessPolicy", r.accessPolicy());
        m.put("expiresAt", Validation.formatInstant9(r.expiresAt()));
        return m;
    }

    /**
     * Converts an {@link AttemptUsage} into a canonical JSON map.
     *
     * @param a attempt usage to convert
     * @return map representation
     */
    private static Map<String, Object> attemptToMap(AttemptUsage a) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("scope", scopeToMap(a.scope()));
        m.put("modelCallId", a.modelCallId().value());
        m.put("attemptId", a.attemptId().value());
        m.put("providerResponseId", a.providerResponseId().orElse(null));
        m.put("operation", a.operation().name());
        m.put("purpose", a.purpose().name());
        m.put("requestedModel", modelToMap(a.requestedModel()));
        m.put("resolvedModel", a.resolvedModel().map(UsageCodec::modelToMap).orElse(null));
        m.put("projectRef", a.projectRef());
        m.put("location", a.location());
        m.put("status", a.status().name());
        m.put("tokenVector", vectorToMap(a.tokenVector()));
        m.put("timings", timingsToMap(a.timings()));
        m.put("rawRef", a.rawRef().map(UsageCodec::rawRefToMap).orElse(null));
        m.put("revision", a.revision());
        m.put("coverage", a.coverage().name());
        m.put("reasons", a.reasons());
        return m;
    }
}
