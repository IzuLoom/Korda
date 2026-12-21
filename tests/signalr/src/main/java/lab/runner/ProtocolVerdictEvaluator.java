package lab.runner;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * Independent SR-P12 protocol verdict evaluator verifying bidirectional vector key equality, SHA-256 digests,
 * consumed framing offsets, null-versus-void-versus-error completion distinctions, stream ordering, write-lease
 * ownership, foreign-token HTTP denial, required read execution, and cross-codec semantic agreement.
 */
public final class ProtocolVerdictEvaluator {
    /** Prevents instantiation of this stateless evaluator utility. */
    private ProtocolVerdictEvaluator() {}

    /** Specific defect classifications required by SR-P12. */
    public enum DefectCode {
        /** Evaluation passed with zero protocol defects. */
        NONE,
        /** Expected or observed vector inventory was empty. */
        EMPTY_INVENTORY,
        /** One or more expected vector keys were missing from the observed stream. */
        MISSING_VECTOR,
        /** A vector key appeared more than once. */
        DUPLICATE_VECTOR_KEY,
        /** An unexpected extra vector key appeared in the observed stream. */
        UNEXPECTED_VECTOR,
        /** Recorded SHA-256 digest differed from the expected fixture digest. */
        VECTOR_SHA256_MISMATCH,
        /** Consumed framing byte offset differed from the expected boundary. */
        FRAMING_OFFSET_MISMATCH,
        /** Completion kind (null vs void vs value vs error) differed from expectation. */
        NULL_VS_VOID_COMPLETION_MISMATCH,
        /** Ordered stream items did not match expected sequence order. */
        STREAM_ITEM_ORDER_MISMATCH,
        /** Wrong write-lease owner was released. */
        WRONG_WRITE_LEASE_RELEASED,
        /** A foreign-token HTTP request was not rejected with a 4xx status. */
        FOREIGN_TOKEN_ACCEPTED,
        /** A required read step was marked passed without having actually executed. */
        MISSING_READ_MARKED_PASSED,
        /** A required read step was skipped and was not marked passed. */
        READ_NOT_EXECUTED,
        /** A required read ran but the reported check failed. */
        VECTOR_NOT_PASSED,
        /** The selected codec differed from the codec specified by the frozen vector. */
        CODEC_MISMATCH,
        /** Decoder semantics differed from the frozen fixture, even if both codecs agreed. */
        SEMANTIC_FINGERPRINT_MISMATCH,
        /** Paired JSON and MessagePack vectors disagreed on their logical semantic fingerprint. */
        CROSS_CODEC_DISAGREEMENT
    }

    /**
     * One vector expectation or observed outcome checked by {@link ProtocolVerdictEvaluator}.
     *
     * @param key unique vector key (for example {@code design/wire-cases.md::F01::json})
     * @param codec encoding label ({@code json} or {@code messagepack})
     * @param sha256 lowercase 64-char SHA-256 digest of the wire bytes
     * @param consumedOffset expected or actual consumed framing length in bytes
     * @param completionKind completion shape ({@code null}, {@code void}, {@code value}, {@code error}, or {@code none})
     * @param streamItems ordered sequence of stream item representations
     * @param leaseOwner expected or released write-lease owner identifier
     * @param foreignTokenHttpStatus observed HTTP status for foreign-token probe (0 if inapplicable)
     * @param readExecuted whether the required independent read actually executed
     * @param markedPassed whether the vector row was reported as passed
     * @param semanticFingerprint optional cross-codec canonical semantic fingerprint
     */
    public record VectorObservation(
        String key,
        String codec,
        String sha256,
        int consumedOffset,
        String completionKind,
        List<String> streamItems,
        String leaseOwner,
        int foreignTokenHttpStatus,
        boolean readExecuted,
        boolean markedPassed,
        String semanticFingerprint
    ) {
        /**
         * Validates non-null identifiers and makes an immutable defensive copy of stream items.
         *
         * @param key unique vector key
         * @param codec encoding label
         * @param sha256 SHA-256 digest
         * @param consumedOffset consumed framing offset
         * @param completionKind completion kind
         * @param streamItems ordered stream items
         * @param leaseOwner lease owner label
         * @param foreignTokenHttpStatus HTTP status for foreign token denial
         * @param readExecuted whether read executed
         * @param markedPassed whether marked passed
         * @param semanticFingerprint optional canonical semantic fingerprint
         */
        public VectorObservation {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(codec, "codec");
            Objects.requireNonNull(sha256, "sha256");
            Objects.requireNonNull(completionKind, "completionKind");
            streamItems = streamItems == null ? List.of() : List.copyOf(streamItems);
        }
    }

    /**
     * Immutable evaluation outcome returned by {@link #evaluate(List, List)}.
     *
     * @param passed {@code true} only when all checks succeed with zero defects
     * @param defectCode exact SR-P12 defect classification
     * @param key first offending vector key, or {@code ""} on pass
     * @param field first offending field name, or {@code ""} on pass
     * @param expectedValue expected value description, or {@code ""} on pass
     * @param actualValue actual observed value description, or {@code ""} on pass
     * @param message human-readable diagnostic summary
     */
    public record ProtocolVerdict(
        boolean passed,
        DefectCode defectCode,
        String key,
        String field,
        String expectedValue,
        String actualValue,
        String message
    ) {
        /**
         * Constructs a clean passing protocol verdict.
         *
         * @return passing verdict
         */
        public static ProtocolVerdict pass() {
            return new ProtocolVerdict(true, DefectCode.NONE, "", "", "", "", "All SR-P12 protocol checks passed");
        }

        /**
         * Constructs a failing protocol verdict pinned to its exact defect code and first divergence.
         *
         * @param code defect code
         * @param key offending vector key
         * @param field offending field name
         * @param expected expected value text
         * @param actual actual value text
         * @param message concise diagnostic message
         * @return failing verdict
         */
        public static ProtocolVerdict fail(
                DefectCode code,
                String key,
                String field,
                String expected,
                String actual,
                String message) {
            return new ProtocolVerdict(false, code, key, field, expected, actual, message);
        }
    }

    /**
     * Evaluates observed vector outcomes against the frozen expected vector inventory and cross-codec pairing.
     *
     * @param expected frozen expected vector observations
     * @param observed observed vector outcomes from verification
     * @return immutable {@link ProtocolVerdict}
     */
    public static ProtocolVerdict evaluate(List<VectorObservation> expected, List<VectorObservation> observed) {
        if (expected == null || expected.isEmpty()) {
            return ProtocolVerdict.fail(DefectCode.EMPTY_INVENTORY, "", "expected", "non-empty", "empty",
                "Expected vector inventory must not be empty");
        }
        if (observed == null || observed.isEmpty()) {
            return ProtocolVerdict.fail(DefectCode.EMPTY_INVENTORY, "", "observed", "non-empty", "empty",
                "Observed vector inventory must not be empty");
        }

        Map<String, VectorObservation> expectedMap = new LinkedHashMap<>();
        for (VectorObservation exp : expected) {
            if (exp == null) {
                return ProtocolVerdict.fail(DefectCode.EMPTY_INVENTORY, "", "expected", "non-null", "null",
                    "Null entry in expected vector list");
            }
            if (expectedMap.putIfAbsent(exp.key(), exp) != null) {
                return ProtocolVerdict.fail(DefectCode.DUPLICATE_VECTOR_KEY, exp.key(), "key",
                    "unique", "duplicate", "Duplicate expected vector key: " + exp.key());
            }
        }

        Map<String, VectorObservation> observedMap = new LinkedHashMap<>();
        for (VectorObservation obs : observed) {
            if (obs == null) {
                return ProtocolVerdict.fail(DefectCode.EMPTY_INVENTORY, "", "observed", "non-null", "null",
                    "Null entry in observed vector list");
            }
            if (observedMap.putIfAbsent(obs.key(), obs) != null) {
                return ProtocolVerdict.fail(DefectCode.DUPLICATE_VECTOR_KEY, obs.key(), "key",
                    "unique", "duplicate", "Duplicate observed vector key: " + obs.key());
            }
        }

        Set<String> missing = new TreeSet<>(expectedMap.keySet());
        missing.removeAll(observedMap.keySet());
        if (!missing.isEmpty()) {
            String first = missing.iterator().next();
            return ProtocolVerdict.fail(DefectCode.MISSING_VECTOR, first, "key",
                first, "absent", "Missing expected vector key(s): " + missing);
        }

        Set<String> unexpected = new TreeSet<>(observedMap.keySet());
        unexpected.removeAll(expectedMap.keySet());
        if (!unexpected.isEmpty()) {
            String first = unexpected.iterator().next();
            return ProtocolVerdict.fail(DefectCode.UNEXPECTED_VECTOR, first, "key",
                "absent", first, "Unexpected extra vector key(s): " + unexpected);
        }

        for (Map.Entry<String, VectorObservation> entry : expectedMap.entrySet()) {
            String key = entry.getKey();
            VectorObservation exp = entry.getValue();
            VectorObservation obs = observedMap.get(key);

            if (!obs.readExecuted()) {
                DefectCode defect = obs.markedPassed()
                    ? DefectCode.MISSING_READ_MARKED_PASSED : DefectCode.READ_NOT_EXECUTED;
                return ProtocolVerdict.fail(defect, key, "readExecuted",
                    "true", "false", "Required read did not execute for vector " + key);
            }
            if (!obs.markedPassed()) {
                return ProtocolVerdict.fail(DefectCode.VECTOR_NOT_PASSED, key, "markedPassed",
                    "true", "false", "Read did not pass for vector " + key);
            }
            if (!exp.codec().equals(obs.codec())) {
                return ProtocolVerdict.fail(DefectCode.CODEC_MISMATCH, key, "codec",
                    exp.codec(), obs.codec(), "Unexpected decoder for vector " + key);
            }
            if (!exp.sha256().equals(obs.sha256())) {
                return ProtocolVerdict.fail(DefectCode.VECTOR_SHA256_MISMATCH, key, "sha256",
                    exp.sha256(), obs.sha256(), "SHA-256 mismatch for vector " + key);
            }
            if (exp.consumedOffset() != obs.consumedOffset()) {
                return ProtocolVerdict.fail(DefectCode.FRAMING_OFFSET_MISMATCH, key, "consumedOffset",
                    Integer.toString(exp.consumedOffset()), Integer.toString(obs.consumedOffset()),
                    "Consumed framing offset mismatch for vector " + key);
            }
            if (!exp.completionKind().equals(obs.completionKind())) {
                return ProtocolVerdict.fail(DefectCode.NULL_VS_VOID_COMPLETION_MISMATCH, key, "completionKind",
                    exp.completionKind(), obs.completionKind(),
                    "Completion kind mismatch (null/void/value/error) for vector " + key);
            }
            if (!Objects.equals(exp.streamItems(), obs.streamItems())) {
                return ProtocolVerdict.fail(DefectCode.STREAM_ITEM_ORDER_MISMATCH, key, "streamItems",
                    exp.streamItems().toString(), obs.streamItems().toString(),
                    "Stream item sequence mismatch for vector " + key);
            }
            if (!Objects.equals(exp.leaseOwner(), obs.leaseOwner())) {
                return ProtocolVerdict.fail(DefectCode.WRONG_WRITE_LEASE_RELEASED, key, "leaseOwner",
                    String.valueOf(exp.leaseOwner()), String.valueOf(obs.leaseOwner()),
                    "Wrong write lease owner released for vector " + key);
            }
            if (exp.foreignTokenHttpStatus() >= 400
                    && (obs.foreignTokenHttpStatus() < 400 || obs.foreignTokenHttpStatus() >= 500
                        || obs.foreignTokenHttpStatus() != exp.foreignTokenHttpStatus())) {
                return ProtocolVerdict.fail(DefectCode.FOREIGN_TOKEN_ACCEPTED, key, "foreignTokenHttpStatus",
                    Integer.toString(exp.foreignTokenHttpStatus()), Integer.toString(obs.foreignTokenHttpStatus()),
                    "Foreign token was not rejected with expected HTTP status for vector " + key);
            }
            VectorObservation peer = pairedVector(observedMap, obs);
            if (!Objects.equals(exp.semanticFingerprint(), obs.semanticFingerprint())) {
                DefectCode defect = peer != null && !Objects.equals(peer.semanticFingerprint(), obs.semanticFingerprint())
                    ? DefectCode.CROSS_CODEC_DISAGREEMENT : DefectCode.SEMANTIC_FINGERPRINT_MISMATCH;
                return ProtocolVerdict.fail(defect, key, "semanticFingerprint",
                    String.valueOf(exp.semanticFingerprint()), String.valueOf(obs.semanticFingerprint()),
                    "Decoded message differs from frozen semantics for vector " + key);
            }
            VectorObservation expectedPeer = pairedVector(expectedMap, exp);
            if (expectedPeer != null && !Objects.equals(expectedPeer.semanticFingerprint(), exp.semanticFingerprint())) {
                return ProtocolVerdict.fail(DefectCode.CROSS_CODEC_DISAGREEMENT, key,
                    "semanticFingerprint", String.valueOf(expectedPeer.semanticFingerprint()),
                    String.valueOf(exp.semanticFingerprint()), "Frozen codec pair disagrees for " + key);
            }
        }

        return ProtocolVerdict.pass();
    }

    /**
     * Finds the other codec's row for a vector with a protocol-qualified key.
     *
     * @param rows inventory indexed by full vector key
     * @param row one JSON or MessagePack vector
     * @return matching row for the other codec, or null for an unpaired vector
     */
    private static VectorObservation pairedVector(Map<String, VectorObservation> rows, VectorObservation row) {
        String suffix = "::" + row.codec();
        if (!row.key().endsWith(suffix)) {
            return null;
        }
        String base = row.key().substring(0, row.key().length() - suffix.length());
        return switch (row.codec()) {
            case "json" -> rows.get(base + "::messagepack");
            case "messagepack" -> rows.get(base + "::json");
            default -> null;
        };
    }
}
