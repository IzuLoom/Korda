package lab.raw;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * SR-P12 verdict-can-fail negative control verifier.
 * Independently exercises every required corruption mode (vector removal, duplicate key, altered SHA-256,
 * moved framing offset, swapped null vs absent completion result, reversed stream items, wrong write release,
 * accepted foreign token, and missing read marked passed) and proves each corrupted run is rejected for its
 * exact defect code, followed by a clean untouched pass.
 */
public final class NegativeControls {
    /** Prevents instantiation of this verification utility class. */
    private NegativeControls() {}

    /**
     * Outcome of evaluating a fixture and runtime evidence bundle.
     *
     * @param passed true only when zero defects were detected
     * @param defectCode specific defect identifier when failed, or null on pass
     * @param detail diagnostic explanation of the first divergence
     */
    public record Verdict(boolean passed, String defectCode, String detail) {}

    /**
     * Single fixture vector entry used by the verdict evaluator.
     *
     * @param key stable unique vector key
     * @param framedBytes exact framed bytes
     * @param sha256 declared lowercase SHA-256 digest of {@code framedBytes}
     * @param consumedOffset expected consumed byte offset for the first complete frame
     */
    public record VectorRow(String key, byte[] framedBytes, String sha256, int consumedOffset) {
        /**
         * Defensively clones framed bytes.
         *
         * @param key vector key
         * @param framedBytes exact framed bytes
         * @param sha256 expected SHA-256 hex
         * @param consumedOffset expected consumed byte count
         */
        public VectorRow {
            framedBytes = framedBytes.clone();
        }

        /**
         * Returns a defensive copy of the framed bytes.
         *
         * @return copied framed bytes
         */
        @Override
        public byte[] framedBytes() {
            return framedBytes.clone();
        }
    }

    /**
     * Complete evidence bundle evaluated by {@link #evaluate(EvidenceBundle, Set)}.
     *
     * @param vectors fixture vector rows
     * @param completionFrame observed completion frame for null-vs-void distinction
     * @param expectedCompletionKind expected completion discriminant ({@code result} vs {@code void})
     * @param observedStreamItems ordered stream items observed
     * @param expectedStreamItems expected ordered stream items
     * @param writeLeaseOwner expected owner lease ID for write release
     * @param releasedLeaseOwner actual released lease ID
     * @param foreignTokenStatus HTTP status returned when presenting a foreign endpoint/user token
     * @param missingReadObserved whether a required read actually occurred
     * @param reportedPass whether the run reported itself passed
     */
    public record EvidenceBundle(
            List<VectorRow> vectors,
            SignalRFrame completionFrame,
            String expectedCompletionKind,
            List<Integer> observedStreamItems,
            List<Integer> expectedStreamItems,
            String writeLeaseOwner,
            String releasedLeaseOwner,
            int foreignTokenStatus,
            boolean missingReadObserved,
            boolean reportedPass) {}

    /**
     * Evaluates an {@link EvidenceBundle} against the frozen expected vector keys and strict invariants.
     * Fails closed on the first detected defect with its specific defect code.
     *
     * @param bundle evidence bundle under evaluation
     * @param expectedKeys frozen expected vector key set
     * @return {@link Verdict} recording pass or the specific failure defect code
     */
    public static Verdict evaluate(EvidenceBundle bundle, Set<String> expectedKeys) {
        // 1. Require a nonempty, exact match in both directions.
        if (expectedKeys.isEmpty()) {
            return new Verdict(false, "EMPTY_INVENTORY", "Expected vector inventory cannot be empty");
        }
        Set<String> seen = new LinkedHashSet<>();
        for (VectorRow row : bundle.vectors()) {
            if (!expectedKeys.contains(row.key())) {
                return new Verdict(false, "UNEXPECTED_VECTOR", "Unexpected vector key: " + row.key());
            }
            if (!seen.add(row.key())) {
                return new Verdict(false, "DUPLICATE_VECTOR_KEY",
                    "Duplicate vector key detected: " + row.key());
            }
        }
        for (String expected : expectedKeys) {
            if (!seen.contains(expected)) {
                return new Verdict(false, "MISSING_VECTOR",
                    "Required vector removed from inventory: " + expected);
            }
        }
        // 2. Check SHA-256 integrity and framing consumed offset per vector.
        for (VectorRow row : bundle.vectors()) {
            String actualHash = RawJson.sha256Hex(row.framedBytes());
            if (!actualHash.equals(row.sha256())) {
                return new Verdict(false, "SHA256_MISMATCH",
                    "Altered SHA-256 on " + row.key() + ": expected=" + row.sha256() + " actual=" + actualHash);
            }
            int actualOffset = measureFirstFrameEnd(row.framedBytes());
            if (actualOffset != row.consumedOffset()) {
                return new Verdict(false, "FRAMING_OFFSET_MISMATCH",
                    "Moved framing offset on " + row.key() + ": declared=" + row.consumedOffset() + " actual=" + actualOffset);
            }
        }
        // 3. Check null result vs absent (void) completion distinction.
        String actualKind = bundle.completionFrame().resultKind();
        if (!Objects.equals(bundle.expectedCompletionKind(), actualKind)) {
            return new Verdict(false, "NULL_VS_ABSENT_COMPLETION",
                "Swapped completion kind: expected=" + bundle.expectedCompletionKind() + " actual=" + actualKind);
        }
        // 4. Check stream item ordering.
        if (!Objects.equals(bundle.expectedStreamItems(), bundle.observedStreamItems())) {
            return new Verdict(false, "REVERSED_STREAM_ITEMS",
                "Stream item order mismatch: expected=" + bundle.expectedStreamItems()
                    + " actual=" + bundle.observedStreamItems());
        }
        // 5. Check write lease release ownership.
        if (!Objects.equals(bundle.writeLeaseOwner(), bundle.releasedLeaseOwner())) {
            return new Verdict(false, "WRONG_WRITE_RELEASE",
                "Write lease mismatch: expected owner=" + bundle.writeLeaseOwner()
                    + " released=" + bundle.releasedLeaseOwner());
        }
        // 6. Check foreign token rejection (must be 403 or 404, never 200).
        if (bundle.foreignTokenStatus() == 200) {
            return new Verdict(false, "ACCEPTED_FOREIGN_TOKEN",
                "Foreign token was accepted with HTTP 200 instead of 403/404");
        }
        // 7. Check that a missing read cannot be marked passed.
        if (!bundle.missingReadObserved() && bundle.reportedPass()) {
            return new Verdict(false, "MISSING_READ_MARKED_PASSED",
                "Missing required read was erroneously marked passed");
        }
        return new Verdict(true, null, "clean-pass");
    }

    /**
     * Executes all nine individual SR-P12 negative controls plus a final clean untouched pass,
     * asserting that every single corruption fails for its exact defect code and the untouched bundle passes.
     *
     * @return ordered list of verified control descriptions
     */
    public static List<String> runAllNegativeControls() {
        byte[] f01 = SignalRFrame.invocation("json", "i", "Echo", List.of("a"), null);
        byte[] f08 = SignalRFrame.completionWithResult("json", "i", "a");
        byte[] f12 = SignalRFrame.ping("json");

        VectorRow r1 = new VectorRow("F01-json", f01, RawJson.sha256Hex(f01), f01.length);
        VectorRow r2 = new VectorRow("F08-json", f08, RawJson.sha256Hex(f08), f08.length);
        VectorRow r3 = new VectorRow("F12-json", f12, RawJson.sha256Hex(f12), f12.length);
        List<VectorRow> cleanVectors = List.of(r1, r2, r3);
        Set<String> expectedKeys = Set.of("F01-json", "F08-json", "F12-json");

        SignalRFrame explicitNullComp = SignalRFrame.parseJsonFrame(
            SignalRFrame.completionWithResult("json", "c1", null), false);
        SignalRFrame voidComp = SignalRFrame.parseJsonFrame(
            SignalRFrame.completionVoid("json", "c1"), false);

        EvidenceBundle clean = new EvidenceBundle(
            cleanVectors, explicitNullComp, "result",
            List.of(0, 1, 2), List.of(0, 1, 2),
            "epoch-2:lease-1", "epoch-2:lease-1",
            404, true, true);

        Map<String, EvidenceBundle> controls = new LinkedHashMap<>();
        // 1. Vector removal.
        controls.put("MISSING_VECTOR", new EvidenceBundle(
            List.of(r1, r3), explicitNullComp, "result",
            List.of(0, 1, 2), List.of(0, 1, 2),
            "epoch-2:lease-1", "epoch-2:lease-1", 404, true, true));
        // 2. Duplicate key (substitute same key twice).
        controls.put("DUPLICATE_VECTOR_KEY", new EvidenceBundle(
            List.of(r1, r1, r3), explicitNullComp, "result",
            List.of(0, 1, 2), List.of(0, 1, 2),
            "epoch-2:lease-1", "epoch-2:lease-1", 404, true, true));
        // 3. Altered SHA-256.
        VectorRow badHash = new VectorRow(r2.key(), r2.framedBytes(), "0".repeat(64), r2.consumedOffset());
        controls.put("SHA256_MISMATCH", new EvidenceBundle(
            List.of(r1, badHash, r3), explicitNullComp, "result",
            List.of(0, 1, 2), List.of(0, 1, 2),
            "epoch-2:lease-1", "epoch-2:lease-1", 404, true, true));
        // 4. Moved framing offset.
        VectorRow badOffset = new VectorRow(r2.key(), r2.framedBytes(), r2.sha256(), r2.consumedOffset() - 1);
        controls.put("FRAMING_OFFSET_MISMATCH", new EvidenceBundle(
            List.of(r1, badOffset, r3), explicitNullComp, "result",
            List.of(0, 1, 2), List.of(0, 1, 2),
            "epoch-2:lease-1", "epoch-2:lease-1", 404, true, true));
        // 5. Swapped null vs absent completion result.
        controls.put("NULL_VS_ABSENT_COMPLETION", new EvidenceBundle(
            cleanVectors, voidComp, "result",
            List.of(0, 1, 2), List.of(0, 1, 2),
            "epoch-2:lease-1", "epoch-2:lease-1", 404, true, true));
        // 6. Reversed stream items.
        controls.put("REVERSED_STREAM_ITEMS", new EvidenceBundle(
            cleanVectors, explicitNullComp, "result",
            List.of(0, 2, 1), List.of(0, 1, 2),
            "epoch-2:lease-1", "epoch-2:lease-1", 404, true, true));
        // 7. Wrong write release.
        controls.put("WRONG_WRITE_RELEASE", new EvidenceBundle(
            cleanVectors, explicitNullComp, "result",
            List.of(0, 1, 2), List.of(0, 1, 2),
            "epoch-2:lease-1", "epoch-1:stale-lease", 404, true, true));
        // 8. Accepted foreign token.
        controls.put("ACCEPTED_FOREIGN_TOKEN", new EvidenceBundle(
            cleanVectors, explicitNullComp, "result",
            List.of(0, 1, 2), List.of(0, 1, 2),
            "epoch-2:lease-1", "epoch-2:lease-1", 200, true, true));
        // 9. Missing read marked passed.
        controls.put("MISSING_READ_MARKED_PASSED", new EvidenceBundle(
            cleanVectors, explicitNullComp, "result",
            List.of(0, 1, 2), List.of(0, 1, 2),
            "epoch-2:lease-1", "epoch-2:lease-1", 404, false, true));

        List<String> results = new ArrayList<>();
        for (Map.Entry<String, EvidenceBundle> entry : controls.entrySet()) {
            String expectedDefect = entry.getKey();
            Verdict v = evaluate(entry.getValue(), expectedKeys);
            if (v.passed() || !expectedDefect.equals(v.defectCode())) {
                throw new IllegalStateException("SR-P12 negative control failed for " + expectedDefect
                    + ": got verdict=" + v);
            }
            results.add("SR-P12 negative control rejected as expected: " + expectedDefect + " (" + v.detail() + ")");
        }

        // Finally verify the untouched clean bundle passes cleanly.
        Verdict cleanVerdict = evaluate(clean, expectedKeys);
        if (!cleanVerdict.passed()) {
            throw new IllegalStateException("SR-P12 clean untouched control failed unexpectedly: " + cleanVerdict);
        }
        results.add("SR-P12 clean untouched control passed");
        return results;
    }

    /**
     * Measures the exact byte length of the first complete JSON (0x1E) or MessagePack (varint) frame.
     *
     * @param framedBytes framed bytes to measure
     * @return consumed byte offset of the first complete frame
     */
    private static int measureFirstFrameEnd(byte[] framedBytes) {
        if (framedBytes.length > 0 && framedBytes[0] == '{') {
            for (int i = 0; i < framedBytes.length; i++) {
                if (framedBytes[i] == SignalRFrame.RECORD_SEPARATOR) {
                    return i + 1;
                }
            }
            return -1;
        }
        RawMsgPack.VarintResult vr = RawMsgPack.parseVarint(framedBytes, 0, framedBytes.length, 0, true);
        return vr.complete() ? (int) (vr.prefixLength() + vr.bodyLength()) : -1;
    }
}
