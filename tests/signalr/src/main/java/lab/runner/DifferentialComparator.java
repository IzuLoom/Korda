package lab.runner;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * Independent SR-LAB §5–§7 and SR-I12 differential comparator requiring a valid {@code reference-host}
 * ({@code kestrel}) stream before interpreting {@code java-host} ({@code mvc} or {@code boot}) observations,
 * verifying host PID, 128-bit challenge, JDK 27 identity, sealed JAR SHA-256 digests, teardown cleanliness,
 * alias equivalence, and every required field-level invariant.
 */
public final class DifferentialComparator {
    /** Canonical deviation identifier permitting strict Java rejections for DEV-07 parser ambiguities. */
    public static final String DEV_07 = "DEV-07";

    /** Opt-in SR-LAB §6 waiver permitting legal JSON Unicode escaping differences on {@code SR-P02:utf8-4byte-split}. */
    public static final String NORMALIZE_JSON_UNICODE_ESCAPING = "SR-LAB-UNICODE-ESCAPE";

    /** Opt-in SR-LAB §7 waiver removing random server connection IDs on {@code SR-P10:live-ws-replacement}. */
    public static final String NORMALIZE_RANDOM_CONN_ID = "SR-LAB-RANDOM-CONN-ID";

    /**
     * Opt-in exact-key equivalence for {@code SR-I11-testhub-core:*:upload-error} across the five forced
     * transport/encoding pairs where TypeScript classifies Kestrel's wording as {@code HubException} and
     * Java's SR-RUN text {@code Hub invocation failed.} as {@code Error} (see
     * {@code Korda-Design/docs/signalr/contracts/runtime.md:141} and
     * {@code Korda-Plan/ledger/evidence/batches/SignalR-Java-01/handoff.md:625}).
     */
    public static final String SR_RUN_UPLOAD_ERROR_LABEL = "SR-RUN-UPLOAD-ERROR-LABEL";

    /** Monotonic peer shutdown limit in milliseconds per SR-LAB §8. */
    public static final long MAX_STOP_ELAPSED_MS = 10_000L;

    /** Prevents instantiation of this stateless comparator utility. */
    private DifferentialComparator() {}

    /** Specific defect codes reported on any SR-I12 or differential divergence. */
    public enum DefectCode {
        /** Streams and provenance matched cleanly. */
        NONE,
        /** Reference stream or provenance was missing or empty. */
        MISSING_REFERENCE_STREAM,
        /** Candidate JVM identity or sealed JAR digest provenance was missing or mismatched. */
        INVALID_PROVENANCE,
        /** Endpoint role, profile, PID, or 128-bit challenge indicated a substituted peer. */
        SUBSTITUTED_ENDPOINT_ROLE,
        /** One or more expected case rows were absent. */
        MISSING_CASE_ROW,
        /** A case row appeared more than once. */
        DUPLICATE_CASE_ROW,
        /** An unexpected extra case row was emitted. */
        UNEXPECTED_CASE_ROW,
        /** A step was emitted out of order within one scenario or connection. */
        EVENT_ORDER_MISMATCH,
        /** One peer dropped, split, or conflated a connection or invocation alias. */
        ALIAS_MISMATCH,
        /** Ordinary reconnect failed to rotate to a fresh logical connection ID. */
        UNCHANGED_ID_ON_ORDINARY_RECONNECT,
        /** Stateful WebSocket recovery failed to preserve the same logical connection ID. */
        CHANGED_ID_ON_STATEFUL_REPLAY,
        /** Observed transport differed from or downgraded the reference transport. */
        DOWNGRADED_TRANSPORT,
        /** Observed wire codec differed from the reference encoding. */
        WRONG_CODEC,
        /** An expected completion event was lost or omitted. */
        LOST_COMPLETION,
        /** A stream item ordinal was repeated or duplicated. */
        REPEATED_STREAM_ITEM,
        /** A peer process survived shutdown, exceeded the stop deadline, or leaked connections/resources. */
        SURVIVING_PROCESS_OR_LEAK,
        /** Hub protocol version differed from reference. */
        HUB_VERSION_MISMATCH,
        /** Message direction differed from reference. */
        DIRECTION_MISMATCH,
        /** Fault injection phase differed from reference. */
        FAULT_PHASE_MISMATCH,
        /** Outcome label or event kind differed from reference. */
        OUTCOME_MISMATCH,
        /** Sanitized public error class differed from reference. */
        ERROR_CLASS_MISMATCH,
        /** Payload SHA-256 digest differed from reference outside allowed SR-I01/DEV-* rules. */
        PAYLOAD_DIGEST_MISMATCH,
        /** Framed wire length differed from reference. */
        FRAME_LENGTH_MISMATCH,
        /** Fragmentation split offset differed from reference. */
        SPLIT_OFFSET_MISMATCH,
        /** Handler dispatch count differed from reference. */
        DISPATCH_COUNT_MISMATCH,
        /** Cancellation flag differed from reference. */
        CANCELLED_MISMATCH,
        /** Net resource delta differed from reference. */
        RESOURCE_DELTA_MISMATCH
    }

    /**
     * Verified runtime and teardown provenance attached to one host observation stream.
     *
     * @param role reported peer role ({@code reference-host} or {@code java-host})
     * @param profile reported host profile ({@code kestrel}, {@code mvc}, or {@code boot})
     * @param pid observed child PID
     * @param expectedPid expected spawned OS PID
     * @param challenge echoed 128-bit lowercase hex challenge
     * @param expectedChallenge expected 128-bit lowercase hex challenge
     * @param javaVersion observed JDK identity (required for {@code java-host}, nullable for {@code reference-host})
     * @param expectedJavaVersion manifest {@code tools.java} (required for {@code java-host})
     * @param coreJarSha256 loaded {@code signalr} JAR SHA-256 (required for {@code java-host})
     * @param expectedCoreJarSha256 sealed manifest {@code signalr} JAR SHA-256 (required for {@code java-host})
     * @param springJarSha256 loaded {@code signalr-spring} JAR SHA-256 (required for {@code java-host})
     * @param expectedSpringJarSha256 sealed manifest {@code signalr-spring} JAR SHA-256 (required for {@code java-host})
     * @param survivingProcesses count of owned processes still alive after teardown
     * @param activeConnectionsAfterTeardown count of active hub connections remaining after teardown
     * @param exitCode process exit code after graceful shutdown
     * @param stopElapsedMs elapsed shutdown time in milliseconds
     */
    public record PeerProvenance(
        String role,
        String profile,
        long pid,
        long expectedPid,
        String challenge,
        String expectedChallenge,
        String javaVersion,
        String expectedJavaVersion,
        String coreJarSha256,
        String expectedCoreJarSha256,
        String springJarSha256,
        String expectedSpringJarSha256,
        int survivingProcesses,
        long activeConnectionsAfterTeardown,
        int exitCode,
        long stopElapsedMs
    ) {
        /**
         * Creates a provenance record for the Microsoft ASP.NET Core {@code ReferenceHost} ({@code kestrel}).
         *
         * @param role reported role
         * @param profile reported profile
         * @param pid reported PID
         * @param expectedPid spawned PID
         * @param challenge echoed challenge
         * @param expectedChallenge expected challenge
         * @param survivingProcesses surviving process count after teardown
         * @param activeConnectionsAfterTeardown active connections after teardown
         * @param exitCode shutdown exit status
         * @param stopElapsedMs elapsed stop milliseconds
         * @return reference provenance instance
         */
        public static PeerProvenance reference(
                String role,
                String profile,
                long pid,
                long expectedPid,
                String challenge,
                String expectedChallenge,
                int survivingProcesses,
                long activeConnectionsAfterTeardown,
                int exitCode,
                long stopElapsedMs) {
            return new PeerProvenance(
                role, profile, pid, expectedPid, challenge, expectedChallenge,
                null, null, null, null, null, null,
                survivingProcesses, activeConnectionsAfterTeardown, exitCode, stopElapsedMs
            );
        }
    }

    /**
     * Immutable result produced by {@link #compare}.
     *
     * @param passed {@code true} strictly when reference, candidate, provenance, and teardown all match
     * @param defectCode exact SR-I12 defect code
     * @param firstDivergentIndex zero-based index of the first divergent row, or {@code -1} when inapplicable
     * @param firstDivergentKey formatted {@code case:variant:step} key of first divergence, or {@code ""}
     * @param field divergent field name, or {@code ""}
     * @param expectedValue expected value description, or {@code ""}
     * @param actualValue actual value description, or {@code ""}
     * @param reproductionHint concise reproduction hint referencing key and divergence
     */
    public record ComparisonVerdict(
        boolean passed,
        DefectCode defectCode,
        int firstDivergentIndex,
        String firstDivergentKey,
        String field,
        String expectedValue,
        String actualValue,
        String reproductionHint
    ) {
        /**
         * Constructs a clean passing comparison verdict.
         *
         * @return passing verdict
         */
        public static ComparisonVerdict pass() {
            return pass("Streams matched cleanly");
        }

        /**
         * Constructs a clean passing comparison verdict with an explicit note (for example documenting
         * applied exact-key equivalences).
         *
         * @param note human-readable pass summary or recorded equivalence identifiers
         * @return passing verdict
         */
        public static ComparisonVerdict pass(String note) {
            return new ComparisonVerdict(true, DefectCode.NONE, -1, "", "", "", "", note);
        }

        /**
         * Constructs a failing comparison verdict recording the exact first divergence.
         *
         * @param code exact defect classification
         * @param index zero-based divergent index or {@code -1}
         * @param key offending step key text
         * @param field offending field name
         * @param expected expected value text
         * @param actual actual value text
         * @param hint concise reproduction hint
         * @return failing verdict
         */
        public static ComparisonVerdict fail(
                DefectCode code,
                int index,
                String key,
                String field,
                String expected,
                String actual,
                String hint) {
            return new ComparisonVerdict(false, code, index, key, field, expected, actual, hint);
        }
    }

    /**
     * Compares reference and candidate observation streams with no active intentional deviation waivers.
     *
     * @param expectedKeys frozen expected unique step keys
     * @param refProvenance reference host provenance
     * @param refEvents reference host observation stream
     * @param candProvenance Java candidate host provenance
     * @param candEvents Java candidate observation stream
     * @return immutable {@link ComparisonVerdict}
     */
    public static ComparisonVerdict compare(
            Set<AcceptanceMatrix.StepKey> expectedKeys,
            PeerProvenance refProvenance,
            List<ObservationEvent> refEvents,
            PeerProvenance candProvenance,
            List<ObservationEvent> candEvents) {
        return compare(expectedKeys, refProvenance, refEvents, candProvenance, candEvents, Set.of());
    }

    /**
     * Compares a validated {@code reference-host} ({@code kestrel}) stream against a {@code java-host}
     * ({@code mvc} or {@code boot}) stream under explicit documented deviation rules.
     *
     * @param expectedKeys frozen expected unique step keys (must be non-empty)
     * @param refProvenance reference host provenance
     * @param refEvents reference observation stream collected before interpreting candidate
     * @param candProvenance candidate Java host provenance
     * @param candEvents candidate observation stream
     * @param activeDeviations explicitly enabled deviation or equivalence IDs ({@link #DEV_07},
     *     {@link #NORMALIZE_JSON_UNICODE_ESCAPING}, {@link #NORMALIZE_RANDOM_CONN_ID},
     *     {@link #SR_RUN_UPLOAD_ERROR_LABEL})
     * @return immutable {@link ComparisonVerdict}
     */
    public static ComparisonVerdict compare(
            Set<AcceptanceMatrix.StepKey> expectedKeys,
            PeerProvenance refProvenance,
            List<ObservationEvent> refEvents,
            PeerProvenance candProvenance,
            List<ObservationEvent> candEvents,
            Set<String> activeDeviations) {
        Set<String> waivers = activeDeviations == null ? Set.of() : activeDeviations;

        // 1. Reference stream and provenance must be valid first.
        if (refProvenance == null || refEvents == null || refEvents.isEmpty()) {
            return ComparisonVerdict.fail(DefectCode.MISSING_REFERENCE_STREAM, -1, "", "reference",
                "non-empty reference-host stream", "missing/empty",
                "Collect and validate ReferenceHost (kestrel) observations before comparing Java.");
        }
        ComparisonVerdict refProvCheck = verifyReferenceProvenance(refProvenance);
        if (!refProvCheck.passed()) {
            return refProvCheck;
        }
        if (expectedKeys == null || expectedKeys.isEmpty()) {
            return ComparisonVerdict.fail(DefectCode.MISSING_CASE_ROW, -1, "", "expectedKeys",
                "non-empty expected inventory", "empty",
                "Freeze the expected (case, variant, step) inventory before comparison.");
        }
        Map<AcceptanceMatrix.StepKey, ObservationEvent> refByKey = new LinkedHashMap<>();
        ComparisonVerdict refKeyCheck = indexAndCheckKeys("reference", expectedKeys, refEvents, refByKey);
        if (!refKeyCheck.passed()) {
            return refKeyCheck;
        }

        // 2. Candidate provenance, role separation, sealed digests, and teardown cleanliness.
        if (candProvenance == null) {
            return ComparisonVerdict.fail(DefectCode.INVALID_PROVENANCE, -1, "", "candidateProvenance",
                "non-null java-host provenance", "null",
                "Bind candidate observations to verified PID, challenge, tools.java, and sealed JAR digests.");
        }
        ComparisonVerdict candProvCheck = verifyCandidateProvenance(refProvenance, candProvenance);
        if (!candProvCheck.passed()) {
            return candProvCheck;
        }
        if (candEvents == null || candEvents.isEmpty()) {
            AcceptanceMatrix.StepKey first = expectedKeys.iterator().next();
            return ComparisonVerdict.fail(DefectCode.MISSING_CASE_ROW, 0, first.toString(), "candidate",
                "non-empty java-host stream", "missing/empty",
                "Execute candidate driver against " + candProvenance.profile() + " host.");
        }

        // 3. Check candidate key completeness, duplicates, and unexpected rows.
        Map<AcceptanceMatrix.StepKey, ObservationEvent> candByKey = new LinkedHashMap<>();
        ComparisonVerdict candKeyCheck = indexAndCheckKeys("candidate", expectedKeys, candEvents, candByKey);
        if (!candKeyCheck.passed()) {
            return candKeyCheck;
        }

        // 4. Pairwise field-by-field comparison in reference observation order.
        ObservationEvent reference = refEvents.getFirst();
        ObservationEvent candidate = candEvents.getFirst();
        if (reference.attempt().equals(candidate.attempt())) {
            return ComparisonVerdict.fail(DefectCode.INVALID_PROVENANCE, 0, candidate.stepKey().toString(),
                "attempt", "distinct peer attempts", candidate.attempt(), "Launch a separate candidate attempt.");
        }
        Map<AcceptanceMatrix.StepKey, Integer> positions = new HashMap<>();
        for (int i = 0; i < candEvents.size(); i++) {
            positions.put(candEvents.get(i).stepKey(), i);
        }
        Map<Scenario, Integer> scenarioPositions = new HashMap<>();
        Map<String, Integer> connectionPositions = new HashMap<>();
        Aliases connections = new Aliases();
        Map<InvocationScope, Aliases> invocations = new HashMap<>();
        Set<StreamPosition> seenStreamOrdinals = new HashSet<>();
        boolean allowDev07 = waivers.contains(DEV_07);
        boolean allowUnicodeEscape = waivers.contains(NORMALIZE_JSON_UNICODE_ESCAPING);
        boolean allowRandomConnId = waivers.contains(NORMALIZE_RANDOM_CONN_ID);
        boolean allowUploadErrorLabel = waivers.contains(SR_RUN_UPLOAD_ERROR_LABEL);
        List<String> appliedEquivalences = new ArrayList<>();

        int idx = 0;
        for (Map.Entry<AcceptanceMatrix.StepKey, ObservationEvent> entry : refByKey.entrySet()) {
            AcceptanceMatrix.StepKey key = entry.getKey();
            ObservationEvent ref = entry.getValue();
            ObservationEvent cand = candByKey.get(key);
            String keyStr = key.toString();

            if (!ref.matchesOrigin(reference.runId(), reference.attempt(), refProvenance.profile(), reference.source())
                    || !cand.matchesOrigin(reference.runId(), candidate.attempt(), candProvenance.profile(), reference.source())) {
                return ComparisonVerdict.fail(DefectCode.INVALID_PROVENANCE, idx, keyStr, "origin",
                    "one run, driver and attempt per host", ref.profile() + "/" + cand.profile(),
                    "Inspect the source, process role, profile, run and attempt on " + keyStr + ".");
            }

            // Independent scenarios may interleave. Never reorder a single scenario or connection by key.
            int position = positions.get(key);
            Integer previous = scenarioPositions.put(new Scenario(ref.caseId(), ref.variant()), position);
            Integer priorOnConnection = ref.connectionAlias() == null ? null
                : connectionPositions.put(ref.connectionAlias(), position);
            if ((previous != null && previous > position) || (priorOnConnection != null && priorOnConnection > position)) {
                return ComparisonVerdict.fail(DefectCode.EVENT_ORDER_MISMATCH, idx, keyStr, "step",
                    "after previous observation", "candidate index " + position,
                    "Inspect emission order within the scenario and connection on " + keyStr + ".");
            }

            if (cand.ordinal() != null && cand.invocationAlias() != null
                    && !seenStreamOrdinals.add(new StreamPosition(cand.caseId(), cand.variant(), cand.direction(),
                        cand.connectionAlias(), cand.invocationAlias(), cand.ordinal()))) {
                return ComparisonVerdict.fail(DefectCode.REPEATED_STREAM_ITEM, idx, keyStr, "ordinal",
                    String.valueOf(ref.ordinal()), String.valueOf(cand.ordinal()),
                    "Inspect stream item delivery on " + keyStr + " (" + candProvenance.profile() + ").");
            }
            if (("complete".equals(ref.step()) || "invocation_completed".equals(ref.event())
                    || "echo_result".equals(ref.event()))
                    && ("timeout".equals(cand.outcome()) || "missing".equals(cand.outcome()))) {
                return ComparisonVerdict.fail(DefectCode.LOST_COMPLETION, idx, keyStr, "outcome",
                    ref.outcome(), cand.outcome(),
                    "Inspect completion delivery on " + keyStr + " (" + candProvenance.profile() + ").");
            }
            if (cand.resourceDelta() != null && cand.resourceDelta() > 0L
                    && (ref.resourceDelta() == null || ref.resourceDelta() == 0L)) {
                return ComparisonVerdict.fail(DefectCode.SURVIVING_PROCESS_OR_LEAK, idx, keyStr,
                    "resourceDelta", String.valueOf(ref.resourceDelta()), String.valueOf(cand.resourceDelta()),
                    "Check retained resources after " + keyStr + " on " + candProvenance.profile() + ".");
            }

            if (AcceptanceMatrix.FORCED_PAIRS.contains(ref.variant())) {
                String[] pair = ref.variant().split("-", 2);
                if (!pair[0].equals(ref.transport()) || !pair[1].equals(ref.encoding())) {
                    boolean transport = !pair[0].equals(ref.transport());
                    return ComparisonVerdict.fail(transport ? DefectCode.DOWNGRADED_TRANSPORT : DefectCode.WRONG_CODEC,
                        idx, keyStr, transport ? "transport" : "encoding", ref.variant(),
                        ref.transport() + "-" + ref.encoding(), "Check the forced pair on the reference host.");
                }
            }
            if (!Objects.equals(ref.transport(), cand.transport())) {
                return ComparisonVerdict.fail(DefectCode.DOWNGRADED_TRANSPORT, idx, keyStr, "transport",
                    String.valueOf(ref.transport()), String.valueOf(cand.transport()),
                    "Force transport " + ref.transport() + " without fallback on " + keyStr + ".");
            }
            if (!Objects.equals(ref.encoding(), cand.encoding())) {
                return ComparisonVerdict.fail(DefectCode.WRONG_CODEC, idx, keyStr, "encoding",
                    String.valueOf(ref.encoding()), String.valueOf(cand.encoding()),
                    "Verify wire protocol codec " + ref.encoding() + " on " + keyStr + ".");
            }
            if (!Objects.equals(ref.hubVersion(), cand.hubVersion())) {
                return ComparisonVerdict.fail(DefectCode.HUB_VERSION_MISMATCH, idx, keyStr, "hubVersion",
                    String.valueOf(ref.hubVersion()), String.valueOf(cand.hubVersion()),
                    "Verify negotiated Hub protocol version on " + keyStr + ".");
            }
            if (!Objects.equals(ref.direction(), cand.direction())) {
                return ComparisonVerdict.fail(DefectCode.DIRECTION_MISMATCH, idx, keyStr, "direction",
                    String.valueOf(ref.direction()), String.valueOf(cand.direction()),
                    "Check observation direction on " + keyStr + ".");
            }
            if (!Objects.equals(ref.faultPhase(), cand.faultPhase())) {
                return ComparisonVerdict.fail(DefectCode.FAULT_PHASE_MISMATCH, idx, keyStr, "faultPhase",
                    String.valueOf(ref.faultPhase()), String.valueOf(cand.faultPhase()),
                    "Check fault injection phase on " + keyStr + ".");
            }

            boolean dev07Waived = allowDev07 && isExactDev07Divergence(ref, cand);
            boolean expectedRejection = "SR-P03".equals(key.caseId()) && "expected_error".equals(ref.outcome());
            if (!dev07Waived && !expectedRejection && !"pass".equals(ref.outcome())) {
                return ComparisonVerdict.fail(DefectCode.OUTCOME_MISMATCH, idx, keyStr, "reference.outcome",
                    "pass or documented rejection", ref.outcome(), "Verify the reference result on " + keyStr + ".");
            }
            if (!dev07Waived) {
                if (!Objects.equals(ref.outcome(), cand.outcome())) {
                    return ComparisonVerdict.fail(DefectCode.OUTCOME_MISMATCH, idx, keyStr, "outcome",
                        ref.outcome(), cand.outcome(),
                        "Compare outcome on " + keyStr + " between kestrel and " + candProvenance.profile() + ".");
                }
                if (!Objects.equals(ref.event(), cand.event())) {
                    return ComparisonVerdict.fail(DefectCode.OUTCOME_MISMATCH, idx, keyStr, "event",
                        ref.event(), cand.event(),
                        "Compare event kind on " + keyStr + " between kestrel and " + candProvenance.profile() + ".");
                }
                boolean uploadErrorLabelWaived = allowUploadErrorLabel && isUploadErrorLabelEquivalence(ref, cand);
                if (uploadErrorLabelWaived) {
                    appliedEquivalences.add(SR_RUN_UPLOAD_ERROR_LABEL + " on " + keyStr
                        + " (runtime.md:141, handoff.md:625)");
                }
                if (!uploadErrorLabelWaived && !Objects.equals(ref.errorClass(), cand.errorClass())) {
                    return ComparisonVerdict.fail(DefectCode.ERROR_CLASS_MISMATCH, idx, keyStr, "errorClass",
                        String.valueOf(ref.errorClass()), String.valueOf(cand.errorClass()),
                        "Compare sanitized errorClass on " + keyStr + ".");
                }
                boolean digestWaived = isSrI01IntegrityStep(key)
                    || (allowUnicodeEscape && isUtf8EscapeRawStep(ref, cand))
                    || (allowRandomConnId && isRandomConnIdRawStep(ref, cand));
                if (!digestWaived && !Objects.equals(ref.payloadDigest(), cand.payloadDigest())) {
                    return ComparisonVerdict.fail(DefectCode.PAYLOAD_DIGEST_MISMATCH, idx, keyStr, "payloadDigest",
                        String.valueOf(ref.payloadDigest()), String.valueOf(cand.payloadDigest()),
                        "Inspect wire payload SHA-256 on " + keyStr + " between kestrel and " + candProvenance.profile() + ".");
                }
            }

            if (!Objects.equals(ref.frameLength(), cand.frameLength())) {
                return ComparisonVerdict.fail(DefectCode.FRAME_LENGTH_MISMATCH, idx, keyStr, "frameLength",
                    String.valueOf(ref.frameLength()), String.valueOf(cand.frameLength()),
                    "Inspect framed wire length on " + keyStr + ".");
            }
            if (!Objects.equals(ref.splitOffset(), cand.splitOffset())) {
                return ComparisonVerdict.fail(DefectCode.SPLIT_OFFSET_MISMATCH, idx, keyStr, "splitOffset",
                    String.valueOf(ref.splitOffset()), String.valueOf(cand.splitOffset()),
                    "Inspect split offset on " + keyStr + ".");
            }
            if (!Objects.equals(ref.dispatchCount(), cand.dispatchCount())) {
                return ComparisonVerdict.fail(DefectCode.DISPATCH_COUNT_MISMATCH, idx, keyStr, "dispatchCount",
                    String.valueOf(ref.dispatchCount()), String.valueOf(cand.dispatchCount()),
                    "Verify handler dispatch count on " + keyStr + ".");
            }
            if (!Objects.equals(ref.cancelled(), cand.cancelled())) {
                return ComparisonVerdict.fail(DefectCode.CANCELLED_MISMATCH, idx, keyStr, "cancelled",
                    String.valueOf(ref.cancelled()), String.valueOf(cand.cancelled()),
                    "Verify cancellation status on " + keyStr + ".");
            }
            if (!Objects.equals(ref.resourceDelta(), cand.resourceDelta())) {
                return ComparisonVerdict.fail(DefectCode.RESOURCE_DELTA_MISMATCH, idx, keyStr, "resourceDelta",
                    String.valueOf(ref.resourceDelta()), String.valueOf(cand.resourceDelta()),
                    "Verify resource delta on " + keyStr + ".");
            }
            if (!Objects.equals(ref.ordinal(), cand.ordinal())) {
                return ComparisonVerdict.fail(DefectCode.REPEATED_STREAM_ITEM, idx, keyStr, "ordinal",
                    String.valueOf(ref.ordinal()), String.valueOf(cand.ordinal()),
                    "Verify stream ordinal ordering on " + keyStr + ".");
            }

            if (!connections.match(ref.connectionAlias(), cand.connectionAlias())) {
                DefectCode code = isStatefulReplayCase(ref.caseId(), ref.variant())
                    ? DefectCode.CHANGED_ID_ON_STATEFUL_REPLAY
                    : ("SR-I08".equals(ref.caseId()) || "SR-I11-ordinary-reconnect".equals(ref.caseId()))
                        ? DefectCode.UNCHANGED_ID_ON_ORDINARY_RECONNECT : DefectCode.ALIAS_MISMATCH;
                return ComparisonVerdict.fail(code, idx, keyStr, "connectionAlias",
                    String.valueOf(ref.connectionAlias()), String.valueOf(cand.connectionAlias()),
                    "Verify logical connection alias continuity on " + keyStr + ".");
            }
            InvocationScope scope = new InvocationScope(ref.connectionAlias(), ref.direction());
            if (!invocations.computeIfAbsent(scope, ignored -> new Aliases())
                    .match(ref.invocationAlias(), cand.invocationAlias())) {
                return ComparisonVerdict.fail(DefectCode.ALIAS_MISMATCH, idx, keyStr, "invocationAlias",
                    String.valueOf(ref.invocationAlias()), String.valueOf(cand.invocationAlias()),
                    "Check invocation correlation in the same direction and connection on " + keyStr + ".");
            }
            idx++;
        }

        if (!appliedEquivalences.isEmpty()) {
            return ComparisonVerdict.pass("Streams matched with documented equivalence(s): "
                + String.join("; ", appliedEquivalences));
        }
        return ComparisonVerdict.pass();
    }

    /**
     * Validates reference host role, profile, PID, challenge, and clean shutdown invariants.
     *
     * @param ref reference host provenance
     * @return passing verdict or exact provenance/teardown failure
     */
    private static ComparisonVerdict verifyReferenceProvenance(PeerProvenance ref) {
        if (!"reference-host".equals(ref.role()) || !"kestrel".equals(ref.profile())) {
            return ComparisonVerdict.fail(DefectCode.SUBSTITUTED_ENDPOINT_ROLE, -1, "", "reference.role",
                "reference-host/kestrel", ref.role() + "/" + ref.profile(),
                "Reference stream must originate from ReferenceHost (kestrel).");
        }
        if (ref.pid() <= 0 || ref.pid() != ref.expectedPid()) {
            return ComparisonVerdict.fail(DefectCode.SUBSTITUTED_ENDPOINT_ROLE, -1, "", "reference.pid",
                Long.toString(ref.expectedPid()), Long.toString(ref.pid()),
                "ReferenceHost PID did not match spawned child process.");
        }
        if (ref.challenge() == null || ref.expectedChallenge() == null
                || !ref.expectedChallenge().equals(ref.challenge())) {
            return ComparisonVerdict.fail(DefectCode.SUBSTITUTED_ENDPOINT_ROLE, -1, "", "reference.challenge",
                String.valueOf(ref.expectedChallenge()), String.valueOf(ref.challenge()),
                "ReferenceHost 128-bit challenge mismatch.");
        }
        return verifyTeardown("reference", ref);
    }

    /**
     * Validates candidate Java host role, profile, distinct PID, challenge, JDK 27 identity,
     * sealed JAR digests, and clean teardown invariants.
     *
     * @param ref verified reference provenance
     * @param cand candidate Java host provenance
     * @return passing verdict or exact provenance/teardown failure
     */
    private static ComparisonVerdict verifyCandidateProvenance(PeerProvenance ref, PeerProvenance cand) {
        if (!"java-host".equals(cand.role()) || !AcceptanceMatrix.DIFFERENTIAL_PROFILES.contains(cand.profile())) {
            return ComparisonVerdict.fail(DefectCode.SUBSTITUTED_ENDPOINT_ROLE, -1, "", "candidate.role",
                "java-host/(mvc|boot)", cand.role() + "/" + cand.profile(),
                "Reject substituted non-Java host endpoint even if behavior matches.");
        }
        if (cand.pid() <= 0 || cand.pid() != cand.expectedPid() || cand.pid() == ref.pid()) {
            return ComparisonVerdict.fail(DefectCode.SUBSTITUTED_ENDPOINT_ROLE, -1, "", "candidate.pid",
                Long.toString(cand.expectedPid()), Long.toString(cand.pid()),
                "Candidate Java host PID must match its spawned process and differ from ReferenceHost.");
        }
        if (cand.challenge() == null || cand.expectedChallenge() == null
                || !cand.expectedChallenge().equals(cand.challenge())) {
            return ComparisonVerdict.fail(DefectCode.SUBSTITUTED_ENDPOINT_ROLE, -1, "", "candidate.challenge",
                String.valueOf(cand.expectedChallenge()), String.valueOf(cand.challenge()),
                "Candidate Java host 128-bit challenge mismatch.");
        }
        if (cand.expectedJavaVersion() == null || cand.expectedJavaVersion().isBlank()
                || !cand.expectedJavaVersion().equals(cand.javaVersion())) {
            return ComparisonVerdict.fail(DefectCode.INVALID_PROVENANCE, -1, "", "tools.java",
                String.valueOf(cand.expectedJavaVersion()), String.valueOf(cand.javaVersion()),
                "Candidate Java host runtime did not match manifest tools.java.");
        }
        if (cand.expectedCoreJarSha256() == null || cand.expectedCoreJarSha256().isBlank()
                || !cand.expectedCoreJarSha256().equals(cand.coreJarSha256())) {
            return ComparisonVerdict.fail(DefectCode.INVALID_PROVENANCE, -1, "", "signalr.jar.sha256",
                String.valueOf(cand.expectedCoreJarSha256()), String.valueOf(cand.coreJarSha256()),
                "Candidate loaded signalr JAR digest did not match sealed manifest.");
        }
        if (cand.expectedSpringJarSha256() == null || cand.expectedSpringJarSha256().isBlank()
                || !cand.expectedSpringJarSha256().equals(cand.springJarSha256())) {
            return ComparisonVerdict.fail(DefectCode.INVALID_PROVENANCE, -1, "", "signalr-spring.jar.sha256",
                String.valueOf(cand.expectedSpringJarSha256()), String.valueOf(cand.springJarSha256()),
                "Candidate loaded signalr-spring JAR digest did not match sealed manifest.");
        }
        return verifyTeardown("candidate", cand);
    }

    /**
     * Checks zero surviving processes, zero active connections, exit code 0, and {@code <= 10 s} shutdown time.
     *
     * @param side diagnostic label ({@code reference} or {@code candidate})
     * @param prov provenance record
     * @return passing verdict or {@link DefectCode#SURVIVING_PROCESS_OR_LEAK}
     */
    private static ComparisonVerdict verifyTeardown(String side, PeerProvenance prov) {
        if (prov.survivingProcesses() != 0 || prov.activeConnectionsAfterTeardown() != 0L
                || prov.exitCode() != 0 || prov.stopElapsedMs() < 0L || prov.stopElapsedMs() > MAX_STOP_ELAPSED_MS) {
            return ComparisonVerdict.fail(DefectCode.SURVIVING_PROCESS_OR_LEAK, -1, "", side + ".teardown",
                "surviving=0,active=0,exit=0,stopMs<=10000",
                "surviving=" + prov.survivingProcesses() + ",active=" + prov.activeConnectionsAfterTeardown()
                    + ",exit=" + prov.exitCode() + ",stopMs=" + prov.stopElapsedMs(),
                "Ensure graceful shutdown leaves zero live connections and exits 0 within 10 s.");
        }
        return ComparisonVerdict.pass();
    }

    /**
     * Indexes events by {@link AcceptanceMatrix.StepKey} and rejects duplicates, missing rows, and unexpected rows.
     *
     * @param side stream label
     * @param expectedKeys frozen expected unique key set
     * @param events observation list in emission order
     * @param out populated map preserving emission order
     * @return passing verdict or exact row-set defect
     */
    private static ComparisonVerdict indexAndCheckKeys(
            String side,
            Set<AcceptanceMatrix.StepKey> expectedKeys,
            List<ObservationEvent> events,
            Map<AcceptanceMatrix.StepKey, ObservationEvent> out) {
        for (int i = 0; i < events.size(); i++) {
            ObservationEvent ev = events.get(i);
            if (ev == null) {
                return ComparisonVerdict.fail(DefectCode.MISSING_CASE_ROW, i, "", side,
                    "non-null event", "null", "Observation stream contains a null element.");
            }
            AcceptanceMatrix.StepKey key = ev.stepKey();
            if (out.putIfAbsent(key, ev) != null) {
                return ComparisonVerdict.fail(DefectCode.DUPLICATE_CASE_ROW, i, key.toString(), "key",
                    "unique", "duplicate", "Remove duplicate observation row for " + key + " in " + side + ".");
            }
        }
        Set<AcceptanceMatrix.StepKey> missing = new TreeSet<>(expectedKeys);
        missing.removeAll(out.keySet());
        if (!missing.isEmpty()) {
            AcceptanceMatrix.StepKey first = missing.iterator().next();
            return ComparisonVerdict.fail(DefectCode.MISSING_CASE_ROW, -1, first.toString(), "key",
                first.toString(), "absent", "Missing required " + side + " row(s): " + missing);
        }
        Set<AcceptanceMatrix.StepKey> unexpected = new TreeSet<>(out.keySet());
        unexpected.removeAll(expectedKeys);
        if (!unexpected.isEmpty()) {
            AcceptanceMatrix.StepKey first = unexpected.iterator().next();
            return ComparisonVerdict.fail(DefectCode.UNEXPECTED_CASE_ROW, -1, first.toString(), "key",
                "absent", first.toString(), "Unexpected extra " + side + " row(s): " + unexpected);
        }
        return ComparisonVerdict.pass();
    }

    /**
     * Checks whether the pair matches the exact documented {@code DEV-07} strict-rejection difference
     * for nonpositive Hub handshake versions ({@code 0} and {@code -1}) in {@code RawPeerCli --mode live}.
     *
     * @param ref reference observation event
     * @param cand candidate observation event
     * @return {@code true} only for exact documented {@code DEV-07} divergence
     */
    private static boolean isExactDev07Divergence(ObservationEvent ref, ObservationEvent cand) {
        if (!"SR-P03".equals(ref.caseId())) {
            return false;
        }
        if (!"handshake-version-0".equals(ref.variant()) && !"handshake-version-neg1".equals(ref.variant())) {
            return false;
        }
        boolean refAccepted = "reference_accepted".equals(ref.outcome())
            && "accepted_reference_quirk".equals(ref.event());
        boolean candRejected = "expected_error".equals(cand.outcome())
            && (("handshake_error".equals(cand.event()) && "HandshakeError".equals(cand.errorClass()))
                || ("closed".equals(cand.event()) && cand.errorClass() == null));
        return refAccepted && candRejected;
    }

    /**
     * Identifies the {@code SR-I01} pre-connection integrity observation whose digest is verified separately.
     *
     * @param key step key
     * @return {@code true} for {@code SR-I01:pre-connection-integrity:integrity-check}
     */
    private static boolean isSrI01IntegrityStep(AcceptanceMatrix.StepKey key) {
        return "SR-I01".equals(key.caseId())
            && "pre-connection-integrity".equals(key.variant())
            && "integrity-check".equals(key.step());
    }

    /**
     * Matches the exact {@code SR-P02:utf8-4byte-split} Echo observation where {@code System.Text.Json} and
     * Jackson Core 3 may emit different legal JSON Unicode escape sequences for the verified identical string.
     *
     * @param ref reference observation event
     * @param cand candidate observation event
     * @return {@code true} only for passing {@code SR-P02:utf8-4byte-split} Echo rows
     */
    private static boolean isUtf8EscapeRawStep(ObservationEvent ref, ObservationEvent cand) {
        return "SR-P02".equals(ref.caseId())
            && "utf8-4byte-split".equals(ref.variant())
            && "echo_result".equals(ref.event())
            && "echo_result".equals(cand.event())
            && "pass".equals(ref.outcome())
            && "pass".equals(cand.outcome());
    }

    /**
     * Matches the exact {@code SR-P10:live-ws-replacement} observation whose raw reply carries a randomly
     * generated server connection ID already verified for logical continuity by {@code RawProbes}.
     *
     * @param ref reference observation event
     * @param cand candidate observation event
     * @return {@code true} only for passing {@code SR-P10:live-ws-replacement} rows
     */
    private static boolean isRandomConnIdRawStep(ObservationEvent ref, ObservationEvent cand) {
        return "SR-P10".equals(ref.caseId())
            && "live-ws-replacement".equals(ref.variant())
            && "stateful_replay_ok".equals(ref.event())
            && "stateful_replay_ok".equals(cand.event())
            && "after_cut".equals(ref.faultPhase())
            && "after_cut".equals(cand.faultPhase())
            && "pass".equals(ref.outcome())
            && "pass".equals(cand.outcome());
    }

    /**
     * Matches the exact {@code SR-I11-testhub-core:*:upload-error} label divergence across the five forced
     * transport/encoding pairs where TypeScript maps Kestrel's wording to {@code HubException} and Java's
     * SR-RUN text {@code Hub invocation failed.} to {@code Error} (see {@code runtime.md:141} and
     * {@code handoff.md:625}).
     *
     * @param ref reference observation event
     * @param cand candidate observation event
     * @return {@code true} only for the exact passing upload-error label pair
     */
    private static boolean isUploadErrorLabelEquivalence(ObservationEvent ref, ObservationEvent cand) {
        return "SR-I11-testhub-core".equals(ref.caseId())
            && "upload-error".equals(ref.step())
            && AcceptanceMatrix.FORCED_PAIRS.contains(ref.variant())
            && "pass".equals(ref.outcome())
            && "pass".equals(cand.outcome())
            && "HubException".equals(ref.errorClass())
            && "Error".equals(cand.errorClass())
            && Objects.equals(ref.event(), cand.event());
    }

    /** A scenario's ordered steps are independent of the execution order of other scenarios. */
    private record Scenario(String caseId, String variant) {}

    /** Invocation IDs are local to one connection and sending direction. */
    private record InvocationScope(String connection, String direction) {}

    /** Unique ordered item position within an invocation. */
    private record StreamPosition(String caseId, String variant, String direction,
                                  String connection, String invocation, long ordinal) {}

    /** One bidirectional alias mapping confined to a single comparison. */
    private static final class Aliases {
        private final Map<String, String> forward = new HashMap<>();
        private final Map<String, String> reverse = new HashMap<>();

        /** Starts with no observed aliases. */
        private Aliases() {}

        /**
         * Records a fresh alias pair or checks that an earlier pair is still bijective.
         *
         * @param reference reference identifier, absent on uncorrelated events
         * @param candidate candidate identifier, absent on uncorrelated events
         * @return true for identical absence or a bijective mapping
         */
        private boolean match(String reference, String candidate) {
            if (reference == null || candidate == null) {
                return reference == candidate;
            }
            return forward.computeIfAbsent(reference, ignored -> candidate).equals(candidate)
                && reverse.computeIfAbsent(candidate, ignored -> reference).equals(reference);
        }
    }

    /**
     * Identifies whether a case represents stateful WebSocket recovery requiring logical ID preservation.
     *
     * @param caseId case identifier
     * @param variant variant identifier
     * @return {@code true} for stateful replay cases
     */
    private static boolean isStatefulReplayCase(String caseId, String variant) {
        return "SR-I09".equals(caseId)
            || caseId.startsWith("SR-I11-stateful-ws")
            || ("SR-P10".equals(caseId) && "live-ws-replacement".equals(variant));
    }
}
