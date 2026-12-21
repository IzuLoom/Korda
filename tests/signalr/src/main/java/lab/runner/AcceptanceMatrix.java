package lab.runner;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import lab.bootstrap.JsonStrict;
import lab.bootstrap.RunManifest;
import lab.bootstrap.WorkRoots;

/**
 * Loads, validates, and cross-checks the frozen SR-ACCEPT mandatory validation matrix, exposing exact
 * expected {@code (case, variant, step)} sets for .NET, TypeScript, raw live probes, protocol probes,
 * and SR-C06 stress phases while enforcing nonempty set equality and uniqueness.
 */
public final class AcceptanceMatrix {
    /** Repository-relative path to the reviewed mandatory matrix JSON document. */
    public static final Path DEFAULT_MATRIX_RELATIVE_PATH =
        Path.of("tests/signalr/src/testFixtures/resources/lab/accept/mandatory-matrix.json");

    /** Exact five valid forced transport-and-encoding pairs required across ordinary scenarios. */
    public static final List<String> FORCED_PAIRS = List.of(
        "WebSockets-json",
        "WebSockets-messagepack",
        "LongPolling-json",
        "LongPolling-messagepack",
        "ServerSentEvents-json"
    );

    /** Exact Java host profiles compared differentially against {@code ReferenceHost} ({@code kestrel}). */
    public static final List<String> DIFFERENTIAL_PROFILES = List.of("mvc", "boot");

    /** Exact 38 mandatory SR validation group identifiers excluding optional {@code SR-S03}. */
    public static final List<String> MANDATORY_GROUP_IDS = List.of(
        "SR-B01", "SR-B02", "SR-B03",
        "SR-C01", "SR-C02", "SR-C03", "SR-C04", "SR-C05", "SR-C06",
        "SR-P01", "SR-P02", "SR-P03", "SR-P04", "SR-P05", "SR-P06",
        "SR-P07", "SR-P08", "SR-P09", "SR-P10", "SR-P11", "SR-P12",
        "SR-I01", "SR-I02", "SR-I03", "SR-I04", "SR-I05", "SR-I06",
        "SR-I07", "SR-I08", "SR-I09", "SR-I10", "SR-I11", "SR-I12",
        "SR-S01", "SR-S02",
        "SR-G01", "SR-G02", "SR-G03"
    );

    /** Sole optional validation group excluded from mandatory JVM qualification. */
    public static final String OPTIONAL_GROUP_ID = "SR-S03";

    /** Pinned Korda-Design commit SHA matched against matrix and vector manifests. */
    public static final String EXPECTED_DESIGN_COMMIT = "d16fe4fe38708b95a9270cee854c8828fc9cceea";

    /** Outcome strings representing skipped or non-executed steps that fail qualification closed. */
    private static final Set<String> FORBIDDEN_SKIP_OUTCOMES = Set.of("skip", "skipped", "ignored", "aborted", "not_run");

    /**
     * Immutable identifier for one required observation row inside a suite or driver stream.
     *
     * @param caseId acceptance case identifier
     * @param variant scenario variant or transport-encoding pair
     * @param step step label within the variant
     */
    public record StepKey(String caseId, String variant, String step) implements Comparable<StepKey> {
        /**
         * Validates that all three components of the step key are non-blank.
         *
         * @param caseId acceptance case ID
         * @param variant variant name
         * @param step step name
         */
        public StepKey {
            requireNonBlank("StepKey.caseId", caseId);
            requireNonBlank("StepKey.variant", variant);
            requireNonBlank("StepKey.step", step);
        }

        /**
         * Orders step keys lexicographically by case ID, variant, and step for deterministic diagnostics.
         *
         * @param other other step key to compare against
         * @return negative, zero, or positive ordering result
         */
        @Override
        public int compareTo(StepKey other) {
            return Comparator.comparing(StepKey::caseId)
                .thenComparing(StepKey::variant)
                .thenComparing(StepKey::step)
                .compare(this, other);
        }

        /**
         * Formats the step key in compact colon-delimited notation.
         *
         * @return formatted {@code caseId:variant:step} string
         */
        @Override
        public String toString() {
            return caseId + ":" + variant + ":" + step;
        }
    }

    /**
     * Metadata for one validation group declared in the frozen acceptance matrix.
     *
     * @param id group identifier such as {@code SR-P01} or {@code SR-S03}
     * @param optional whether the group is optional and excluded from mandatory JVM acceptance
     * @param owner owning task or team identifier
     * @param selector owning Gradle selector or verification phase
     * @param summary concise human-readable scope summary
     */
    public record GroupEntry(String id, boolean optional, String owner, String selector, String summary) {
        /**
         * Validates that all descriptive fields of the group entry are non-blank.
         *
         * @param id group identifier
         * @param optional optional flag
         * @param owner owning area
         * @param selector owning selector
         * @param summary scope description
         */
        public GroupEntry {
            requireNonBlank("GroupEntry.id", id);
            requireNonBlank("GroupEntry.owner", owner);
            requireNonBlank("GroupEntry.selector", selector);
            requireNonBlank("GroupEntry.summary", summary);
        }
    }

    /**
     * Mapping of one contract gate (SR-ARCH, SR-API, SR-WIRE, SR-HTTP, SR-RUN, SR-ACK, SR-SPRING, SR-LAB)
     * to its owner, selector, and test entry point.
     *
     * @param family contract family name
     * @param gateId gate identifier within the family
     * @param owner owning task identifier
     * @param selector owning reader selector or test phase
     * @param testRef owning test class, package filter, or entry name
     * @param optional whether the gate is optional (only {@code SPR-04})
     */
    public record GateEntry(
        String family,
        String gateId,
        String owner,
        String selector,
        String testRef,
        boolean optional
    ) {
        /**
         * Validates that all gate mapping fields are non-blank.
         *
         * @param family contract family
         * @param gateId gate identifier
         * @param owner owner name
         * @param selector owning selector
         * @param testRef test reference
         * @param optional optional flag
         */
        public GateEntry {
            requireNonBlank("GateEntry.family", family);
            requireNonBlank("GateEntry.gateId", gateId);
            requireNonBlank("GateEntry.owner", owner);
            requireNonBlank("GateEntry.selector", selector);
            requireNonBlank("GateEntry.testRef", testRef);
        }
    }

    /**
     * Frozen cardinality expectations for one official external client driver.
     *
     * @param role emitting process role
     * @param version pinned client library version
     * @param baselineCases ordinary baseline case count
     * @param negativeControls deliberate negative control case count
     * @param totalCases total baseline plus control case count
     * @param observationSteps total JSONL observation rows emitted for one complete host run
     */
    public record ClientSpec(
        String role,
        String version,
        int baselineCases,
        int negativeControls,
        int totalCases,
        int observationSteps
    ) {
        /**
         * Validates positive case counts and internal sum consistency.
         *
         * @param role client process role
         * @param version client library version
         * @param baselineCases baseline count
         * @param negativeControls negative control count
         * @param totalCases sum count
         * @param observationSteps observation row count
         */
        public ClientSpec {
            requireNonBlank("ClientSpec.role", role);
            requireNonBlank("ClientSpec.version", version);
            if (baselineCases <= 0 || negativeControls <= 0 || totalCases != baselineCases + negativeControls) {
                throw new IllegalArgumentException("Inconsistent client case counts for " + role);
            }
            if (observationSteps <= 0) {
                throw new IllegalArgumentException("observationSteps must be positive for " + role);
            }
        }
    }

    /**
     * Frozen SR-C06 sustained stress and teardown parameters.
     *
     * @param cyclesPerPair lifecycle cycles required per forced pair
     * @param totalCyclesPerHost total lifecycle cycles required per host
     * @param warmupMinutes warmup duration in minutes
     * @param sustainedMinutes sustained mixed workload duration in minutes
     * @param windowCount number of equal measurement windows
     * @param windowMinutes duration of each measurement window in minutes
     * @param connectionsPerPair active connections per forced pair
     * @param connectionsPerHost total active connections per host
     * @param wsCutsRequired minimum WebSocket frame-boundary cuts required
     * @param wsCutHoldMs minimum replacement hold duration in milliseconds
     * @param httpStallsRequired minimum HTTP writer stalls required
     * @param httpStallMs minimum HTTP stall duration in milliseconds
     * @param stopDeadlineSeconds maximum graceful teardown deadline in seconds
     */
    public record StressSpec(
        int cyclesPerPair,
        int totalCyclesPerHost,
        int warmupMinutes,
        int sustainedMinutes,
        int windowCount,
        int windowMinutes,
        int connectionsPerPair,
        int connectionsPerHost,
        int wsCutsRequired,
        long wsCutHoldMs,
        int httpStallsRequired,
        long httpStallMs,
        long stopDeadlineSeconds
    ) {
        /**
         * Validates SR-C06 numeric consistency constraints.
         *
         * @param cyclesPerPair cycles per pair
         * @param totalCyclesPerHost total cycles per host
         * @param warmupMinutes warmup minutes
         * @param sustainedMinutes sustained minutes
         * @param windowCount window count
         * @param windowMinutes minutes per window
         * @param connectionsPerPair connections per pair
         * @param connectionsPerHost total connections per host
         * @param wsCutsRequired required WS cuts
         * @param wsCutHoldMs WS hold milliseconds
         * @param httpStallsRequired required HTTP stalls
         * @param httpStallMs HTTP stall milliseconds
         * @param stopDeadlineSeconds teardown deadline seconds
         */
        public StressSpec {
            if (totalCyclesPerHost != cyclesPerPair * FORCED_PAIRS.size()
                    || sustainedMinutes != windowCount * windowMinutes
                    || connectionsPerHost != connectionsPerPair * FORCED_PAIRS.size()
                    || wsCutsRequired <= 0 || httpStallsRequired <= 0 || stopDeadlineSeconds <= 0) {
                throw new IllegalArgumentException("Inconsistent SR-C06 stress plan parameters");
            }
        }
    }

    /** Pinned upstream ASP.NET Core commit SHA. */
    private final String upstreamCommit;
    /** Pinned Korda-Design commit SHA. */
    private final String designCommit;
    /** Deterministic workload seed. */
    private final long seed;
    /** Frozen list of 38 mandatory validation groups. */
    private final List<GroupEntry> mandatoryGroups;
    /** Optional validation groups excluded from mandatory JVM qualification. */
    private final List<GroupEntry> optionalGroups;
    /** Mapped contract gates across SR-ARCH/API/WIRE/HTTP/RUN/ACK/SPRING/LAB. */
    private final List<GateEntry> contractGates;
    /** Five valid forced transport-and-encoding pairs. */
    private final List<String> forcedPairs;
    /** Negative transport-and-encoding pairs expected to fail negotiation or startup. */
    private final List<String> negativePairs;
    /** Direct WebSocket skip-negotiation variants. */
    private final List<String> directVariants;
    /** Automatic transport fallback variants. */
    private final List<String> fallbackVariants;
    /** Supported stateful WebSocket recovery codecs. */
    private final List<String> statefulWsCodecs;
    /** Ordinary reconnect pairs and edge variants. */
    private final List<String> ordinaryReconnectPairs;
    /** Authentication refresh transport-and-encoding pairs. */
    private final List<String> authRefreshPairs;
    /** Expected reference host role identifier. */
    private final String referenceRole;
    /** Expected reference host profile identifier. */
    private final String referenceProfile;
    /** Expected Java host role identifier. */
    private final String javaRole;
    /** Differential Java host profile identifiers. */
    private final List<String> differentialProfiles;
    /** Java-only fixture routes excluded from the differential denominator. */
    private final List<String> javaOnlyRoutes;
    /** Pinned .NET client inventory specification. */
    private final ClientSpec dotnetSpec;
    /** Pinned TypeScript client inventory specification. */
    private final ClientSpec typescriptSpec;
    /** Documented intentional deviation identifiers. */
    private final List<String> deviations;
    /** Expected raw-peer live check counts keyed by suite name. */
    private final Map<String, Integer> rawLiveSuiteChecks;
    /** Expected raw-peer live observation step names. */
    private final Set<String> rawLiveExpectedSteps;
    /** Frozen SR-C06 stress workload specification. */
    private final StressSpec stressSpec;

    /**
     * Stores validated immutable matrix state after parsing and cross-checking.
     *
     * @param upstreamCommit pinned ASP.NET Core SHA
     * @param designCommit pinned Korda-Design SHA
     * @param seed deterministic seed
     * @param mandatoryGroups 38 mandatory groups
     * @param optionalGroups optional groups containing {@code SR-S03}
     * @param contractGates mapped contract gates
     * @param forcedPairs five forced transport/encoding pairs
     * @param negativePairs negative transport/encoding pairs
     * @param directVariants direct WS variants
     * @param fallbackVariants automatic fallback variants
     * @param statefulWsCodecs stateful WS codecs
     * @param ordinaryReconnectPairs ordinary reconnect pairs plus edges
     * @param authRefreshPairs auth refresh pairs
     * @param referenceRole reference host role
     * @param referenceProfile reference host profile
     * @param javaRole Java host role
     * @param differentialProfiles Java differential host profiles
     * @param javaOnlyRoutes Java-only fixture routes
     * @param dotnetSpec .NET client spec
     * @param typescriptSpec TypeScript client spec
     * @param deviations documented deviation IDs
     * @param rawLiveSuiteChecks expected raw live check counts by suite
     * @param rawLiveExpectedSteps expected raw live observation step names
     * @param stressSpec SR-C06 stress parameters
     */
    private AcceptanceMatrix(
            String upstreamCommit,
            String designCommit,
            long seed,
            List<GroupEntry> mandatoryGroups,
            List<GroupEntry> optionalGroups,
            List<GateEntry> contractGates,
            List<String> forcedPairs,
            List<String> negativePairs,
            List<String> directVariants,
            List<String> fallbackVariants,
            List<String> statefulWsCodecs,
            List<String> ordinaryReconnectPairs,
            List<String> authRefreshPairs,
            String referenceRole,
            String referenceProfile,
            String javaRole,
            List<String> differentialProfiles,
            List<String> javaOnlyRoutes,
            ClientSpec dotnetSpec,
            ClientSpec typescriptSpec,
            List<String> deviations,
            Map<String, Integer> rawLiveSuiteChecks,
            Set<String> rawLiveExpectedSteps,
            StressSpec stressSpec) {
        this.upstreamCommit = upstreamCommit;
        this.designCommit = designCommit;
        this.seed = seed;
        this.mandatoryGroups = List.copyOf(mandatoryGroups);
        this.optionalGroups = List.copyOf(optionalGroups);
        this.contractGates = List.copyOf(contractGates);
        this.forcedPairs = List.copyOf(forcedPairs);
        this.negativePairs = List.copyOf(negativePairs);
        this.directVariants = List.copyOf(directVariants);
        this.fallbackVariants = List.copyOf(fallbackVariants);
        this.statefulWsCodecs = List.copyOf(statefulWsCodecs);
        this.ordinaryReconnectPairs = List.copyOf(ordinaryReconnectPairs);
        this.authRefreshPairs = List.copyOf(authRefreshPairs);
        this.referenceRole = referenceRole;
        this.referenceProfile = referenceProfile;
        this.javaRole = javaRole;
        this.differentialProfiles = List.copyOf(differentialProfiles);
        this.javaOnlyRoutes = List.copyOf(javaOnlyRoutes);
        this.dotnetSpec = dotnetSpec;
        this.typescriptSpec = typescriptSpec;
        this.deviations = List.copyOf(deviations);
        this.rawLiveSuiteChecks = Collections.unmodifiableMap(new LinkedHashMap<>(rawLiveSuiteChecks));
        this.rawLiveExpectedSteps = Collections.unmodifiableSet(new LinkedHashSet<>(rawLiveExpectedSteps));
        this.stressSpec = stressSpec;
    }

    /**
     * Loads and validates {@code mandatory-matrix.json} from a Korda checkout root and cross-checks
     * {@code tests/signalr/vectors/}.
     *
     * @param kordaRoot clean Korda repository root
     * @return validated acceptance matrix
     * @throws IOException if reading matrix or vector files fails
     */
    public static AcceptanceMatrix loadFromCheckout(Path kordaRoot) throws IOException {
        Path normalized = kordaRoot.toAbsolutePath().normalize();
        return load(normalized.resolve(DEFAULT_MATRIX_RELATIVE_PATH), normalized.resolve("tests/signalr/vectors"));
    }

    /**
     * Loads and strictly validates a matrix file and cross-checks it against the supplied vectors directory.
     *
     * @param matrixPath path to {@code mandatory-matrix.json}
     * @param vectorsDir path to {@code tests/signalr/vectors}
     * @return validated acceptance matrix
     * @throws IOException if reading files fails
     */
    public static AcceptanceMatrix load(Path matrixPath, Path vectorsDir) throws IOException {
        Path normalizedMatrix = matrixPath.toAbsolutePath().normalize();
        WorkRoots.rejectSymlinkComponents(normalizedMatrix);
        if (!Files.isRegularFile(normalizedMatrix, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("Missing acceptance matrix file: " + normalizedMatrix);
        }
        Map<String, Object> root = JsonStrict.parseObject(Files.readString(normalizedMatrix, StandardCharsets.UTF_8));
        if (!Long.valueOf(1L).equals(root.get("schema"))) {
            throw new IllegalArgumentException("Acceptance matrix schema must be 1");
        }
        String upstreamCommit = requireString(root, "upstreamCommit");
        String designCommit = requireString(root, "designCommit");
        if (!RunManifest.EXPECTED_UPSTREAM_SHA.equals(upstreamCommit)) {
            throw new IllegalStateException("Matrix upstreamCommit mismatch: " + upstreamCommit);
        }
        if (!EXPECTED_DESIGN_COMMIT.equals(designCommit)) {
            throw new IllegalStateException("Matrix designCommit mismatch: " + designCommit);
        }
        long seed = requireLong(root, "seed");
        List<GroupEntry> mandatoryGroups = parseGroups(requireList(root, "mandatoryGroups"), false);
        List<GroupEntry> optionalGroups = parseGroups(requireList(root, "optionalGroups"), true);
        if (requireLong(root, "mandatoryGroupCount") != 38L || mandatoryGroups.size() != 38) {
            throw new IllegalStateException("Matrix must declare exactly 38 mandatory groups");
        }
        if (requireLong(root, "optionalGroupCount") != 1L || optionalGroups.size() != 1) {
            throw new IllegalStateException("Matrix must declare exactly 1 optional group (SR-S03)");
        }
        Set<String> mandatoryIds = new LinkedHashSet<>();
        for (GroupEntry entry : mandatoryGroups) {
            if (!mandatoryIds.add(entry.id())) {
                throw new IllegalStateException("Duplicate mandatory group ID: " + entry.id());
            }
        }
        if (!mandatoryIds.equals(new LinkedHashSet<>(MANDATORY_GROUP_IDS))) {
            throw new IllegalStateException("Mandatory group set mismatch: " + mandatoryIds);
        }
        if (!OPTIONAL_GROUP_ID.equals(optionalGroups.getFirst().id()) || !optionalGroups.getFirst().optional()) {
            throw new IllegalStateException("Sole optional group must be SR-S03 with optional=true");
        }

        List<GateEntry> contractGates = parseGates(requireList(root, "contractGates"));
        validateContractGateCoverage(contractGates);

        List<String> forcedPairs = requireStringList(root, "forcedPairs");
        if (!FORCED_PAIRS.equals(forcedPairs)) {
            throw new IllegalStateException("Unexpected forcedPairs: " + forcedPairs);
        }
        List<String> negativePairs = requireStringList(root, "negativePairs");
        if (!List.of("ServerSentEvents-messagepack").equals(negativePairs)) {
            throw new IllegalStateException("Unexpected negativePairs: " + negativePairs);
        }
        List<String> directVariants = requireStringList(root, "directVariants");
        List<String> fallbackVariants = requireStringList(root, "fallbackVariants");
        List<String> statefulWsCodecs = requireStringList(root, "statefulWsCodecs");
        List<String> ordinaryReconnectPairs = requireStringList(root, "ordinaryReconnectPairs");
        List<String> authRefreshPairs = requireStringList(root, "authRefreshPairs");
        String referenceRole = requireString(root, "referenceRole");
        String referenceProfile = requireString(root, "referenceProfile");
        String javaRole = requireString(root, "javaRole");
        List<String> differentialProfiles = requireStringList(root, "differentialProfiles");
        if (!"reference-host".equals(referenceRole) || !"kestrel".equals(referenceProfile)
                || !"java-host".equals(javaRole) || !DIFFERENTIAL_PROFILES.equals(differentialProfiles)) {
            throw new IllegalStateException("Matrix host role/profile configuration mismatch");
        }

        List<String> javaOnlyRoutes = new ArrayList<>();
        for (Object item : requireList(root, "javaOnlyFixtures")) {
            Map<String, Object> obj = requireObjectMap(item, "javaOnlyFixtures[]");
            if (!"local-policy".equals(requireString(obj, "disposition"))
                    || !"DEV-06".equals(requireString(obj, "deviation"))) {
                throw new IllegalStateException("Java-only fixture must carry local-policy and DEV-06");
            }
            javaOnlyRoutes.add(requireString(obj, "route"));
        }
        if (!List.of("/chat", "/anonymous").equals(javaOnlyRoutes)) {
            throw new IllegalStateException("Unexpected javaOnlyFixtures routes: " + javaOnlyRoutes);
        }

        Map<String, Object> clients = requireObjectMap(root.get("clients"), "clients");
        ClientSpec dotnetSpec = parseClientSpec(requireObjectMap(clients.get("dotnet"), "clients.dotnet"));
        ClientSpec tsSpec = parseClientSpec(requireObjectMap(clients.get("typescript"), "clients.typescript"));
        List<String> deviations = requireStringList(root, "deviations");
        if (!List.of("DEV-01", "DEV-02", "DEV-03", "DEV-04", "DEV-05", "DEV-06", "DEV-07").equals(deviations)) {
            throw new IllegalStateException("Unexpected deviation roster: " + deviations);
        }

        Map<String, Object> rawChecksObj = requireObjectMap(root.get("rawLiveSuiteChecks"), "rawLiveSuiteChecks");
        Map<String, Integer> rawSuiteChecks = new LinkedHashMap<>();
        int totalRawChecks = 0;
        for (Map.Entry<String, Object> entry : rawChecksObj.entrySet()) {
            if (!(entry.getValue() instanceof Long l) || l <= 0) {
                throw new IllegalStateException("Invalid check count for raw suite " + entry.getKey());
            }
            rawSuiteChecks.put(entry.getKey(), Math.toIntExact(l));
            totalRawChecks += Math.toIntExact(l);
        }
        if (rawSuiteChecks.size() != 8 || totalRawChecks != 58) {
            throw new IllegalStateException("Expected 8 raw live suites totaling 58 checks, got "
                + rawSuiteChecks.size() + " / " + totalRawChecks);
        }

        List<String> rawStepsList = requireStringList(root, "rawLiveExpectedSteps");
        Set<String> rawExpectedSteps = new LinkedHashSet<>(rawStepsList);
        if (rawStepsList.size() != 23 || rawExpectedSteps.size() != 23) {
            throw new IllegalStateException("Expected 23 unique raw live observation steps");
        }

        StressSpec stressSpec = parseStressSpec(requireObjectMap(root.get("stressPlan"), "stressPlan"));

        AcceptanceMatrix matrix = new AcceptanceMatrix(
            upstreamCommit, designCommit, seed, mandatoryGroups, optionalGroups, contractGates,
            forcedPairs, negativePairs, directVariants, fallbackVariants, statefulWsCodecs,
            ordinaryReconnectPairs, authRefreshPairs, referenceRole, referenceProfile, javaRole,
            differentialProfiles, javaOnlyRoutes, dotnetSpec, tsSpec, deviations, rawSuiteChecks,
            rawExpectedSteps, stressSpec
        );
        if (vectorsDir != null) {
            matrix.crossCheckVectors(vectorsDir);
        }
        return matrix;
    }

    /**
     * Cross-checks this matrix against {@code manifest.json}, {@code fixture-deviations.json},
     * {@code sr-wire-gates.json}, and {@code wire-f-cases.json} in the vectors directory.
     *
     * @param vectorsDir path to {@code tests/signalr/vectors}
     * @throws IOException if reading vector files fails
     */
    public void crossCheckVectors(Path vectorsDir) throws IOException {
        Path normalized = vectorsDir.toAbsolutePath().normalize();
        WorkRoots.rejectSymlinkComponents(normalized);

        Map<String, Object> manifest = JsonStrict.parseObject(
            Files.readString(normalized.resolve("manifest.json"), StandardCharsets.UTF_8));
        if (!upstreamCommit.equals(manifest.get("upstreamCommit"))) {
            throw new IllegalStateException("vectors/manifest.json upstreamCommit mismatch");
        }
        if (!designCommit.equals(manifest.get("designCommit"))) {
            throw new IllegalStateException("vectors/manifest.json designCommit mismatch");
        }
        if (requireLong(manifest, "seed") != seed) {
            throw new IllegalStateException("vectors/manifest.json seed mismatch");
        }
        Map<String, Object> familyCounts = requireObjectMap(manifest.get("familyCounts"), "familyCounts");
        if (!Long.valueOf(32L).equals(familyCounts.get("wire_f_vectors"))
                || !Long.valueOf(666L).equals(familyCounts.get("wire_f_json_proper_prefixes"))
                || !Long.valueOf(141L).equals(familyCounts.get("wire_f_binary_proper_prefixes"))
                || !Long.valueOf(12L).equals(familyCounts.get("sr_wire_gates"))
                || !Long.valueOf(7L).equals(familyCounts.get("fixture_deviations"))) {
            throw new IllegalStateException("vectors/manifest.json familyCounts mismatch: " + familyCounts);
        }

        Map<String, Object> devDoc = JsonStrict.parseObject(
            Files.readString(normalized.resolve("fixture-deviations.json"), StandardCharsets.UTF_8));
        Set<String> fileDeviations = new LinkedHashSet<>();
        for (Object item : requireList(devDoc, "deviations")) {
            Map<String, Object> dev = requireObjectMap(item, "deviations[]");
            fileDeviations.add(requireString(dev, "id"));
        }
        if (!new LinkedHashSet<>(deviations).equals(fileDeviations)) {
            throw new IllegalStateException("Deviation mismatch between matrix and fixture-deviations.json");
        }

        Map<String, Object> wireDoc = JsonStrict.parseObject(
            Files.readString(normalized.resolve("sr-wire-gates.json"), StandardCharsets.UTF_8));
        Set<String> wireGates = new LinkedHashSet<>();
        for (Object item : requireList(wireDoc, "gates")) {
            Map<String, Object> gate = requireObjectMap(item, "gates[]");
            wireGates.add(requireString(gate, "gateId"));
        }
        Set<String> matrixWGates = new LinkedHashSet<>();
        for (GateEntry g : contractGates) {
            if ("SR-WIRE".equals(g.family()) && g.gateId().startsWith("W")) {
                matrixWGates.add(g.gateId());
            }
        }
        if (!matrixWGates.equals(wireGates)) {
            throw new IllegalStateException("SR-WIRE gate mismatch between matrix and sr-wire-gates.json");
        }
    }

    /**
     * Cross-checks the 38 mandatory group IDs against the union of the Plan nodes' validation
     * lists, excluding optional {@code SR-S03}. The node inventory takes precedence over
     * legacy task lists and summaries because several nodes may own the same group.
     *
     * @param graphPath path to {@code implementation-graph.json}
     * @throws IOException if reading the graph file fails
     * @throws IllegalArgumentException if the inventory is missing or malformed
     * @throws IllegalStateException if a mandatory group is missing or an unknown group is present
     */
    public void crossCheckImplementationGraph(Path graphPath) throws IOException {
        Path normalized = graphPath.toAbsolutePath().normalize();
        WorkRoots.rejectSymlinkComponents(normalized);
        Map<String, Object> graph = JsonStrict.parseObject(Files.readString(normalized, StandardCharsets.UTF_8));
        Set<String> discovered = new LinkedHashSet<>();
        if (graph.containsKey("nodes") || graph.containsKey("tasks")) {
            String key = graph.containsKey("nodes") ? "nodes" : "tasks";
            for (Object item : requireList(graph, key)) {
                Map<String, Object> node = requireObjectMap(item, key + "[]");
                discovered.addAll(requireStringList(node, "validation"));
            }
            discovered.remove(OPTIONAL_GROUP_ID);
        } else if (graph.containsKey("mandatoryValidationIds")) {
            discovered.addAll(requireStringList(graph, "mandatoryValidationIds"));
        } else {
            throw new IllegalArgumentException("Implementation graph lacks nodes, tasks or mandatoryValidationIds");
        }
        Set<String> expected = new LinkedHashSet<>(MANDATORY_GROUP_IDS);
        if (!expected.equals(discovered)) {
            Set<String> missing = new LinkedHashSet<>(expected);
            missing.removeAll(discovered);
            discovered.removeAll(expected);
            throw new IllegalStateException("Implementation graph mandatory validation IDs mismatch: missing "
                + missing + ", unexpected " + discovered);
        }
    }

    /**
     * Returns the frozen expected observation step set for one complete .NET 11.0.1 host run (57 rows:
     * 1 {@code SR-I01} integrity check, 48 baseline cases, and 8 {@code SR-I12} negative controls).
     *
     * @return immutable expected .NET step keys
     */
    public Set<StepKey> expectedDotnetSteps() {
        Set<StepKey> steps = new LinkedHashSet<>();
        steps.add(new StepKey("SR-I01", "pre-connection-integrity", "integrity-check"));
        steps.add(new StepKey("SR-I02-negative-sse-msgpack", "ServerSentEvents-messagepack", "connect"));
        for (String pair : forcedPairs) {
            for (String id : List.of("SR-I02-forced", "SR-I03", "SR-I04", "SR-I05", "SR-I06", "SR-I07", "SR-I10")) {
                steps.add(new StepKey(id, pair, "complete"));
            }
            steps.add(new StepKey("SR-I08", pair, "reconnected"));
        }
        for (String codec : statefulWsCodecs) {
            steps.add(new StepKey("SR-I02-direct-ws", "DirectWebSockets-" + codec, "complete"));
            steps.add(new StepKey("SR-I02-fallback", "Auto-" + codec, "fallback"));
            steps.add(new StepKey("SR-I09", "WebSockets-" + codec, "complete"));
        }
        steps.add(new StepKey("SR-I08-edges", "edges", "complete"));
        for (String fault : List.of("wrong-host-challenge", "missed-relay-barrier", "corrupt-response",
                "lost-completion", "repeated-stream-item", "wrong-id-continuity", "wrong-codec",
                "silently-downgraded-transport")) {
            steps.add(new StepKey("SR-I12", fault, "negative-control"));
        }
        if (steps.size() != dotnetSpec.observationSteps()) {
            throw new IllegalStateException("Internal .NET expected step count mismatch: " + steps.size());
        }
        return Collections.unmodifiableSet(steps);
    }

    /**
     * Returns the frozen expected observation step set for one complete TypeScript 11.0.0 host run (140 rows:
     * 1 {@code SR-I01} integrity check, 30 baseline cases expanded to 130 steps, and 9 {@code SR-I12} controls).
     *
     * @return immutable expected TypeScript step keys
     */
    public Set<StepKey> expectedTypescriptSteps() {
        Set<StepKey> steps = new LinkedHashSet<>();
        steps.add(new StepKey("SR-I01", "pre-connection-integrity", "integrity-check"));
        steps.add(new StepKey("SR-I11-negative-sse-msgpack", "ServerSentEvents-messagepack", "connect"));
        for (String pair : forcedPairs) {
            for (String name : List.of("connect", "echo-0", "echo-1", "echo-2", "echo-3", "echo-4", "echo-5",
                    "echo-6", "notification", "push-message", "custom-object", "stream-abc", "stream-empty",
                    "stream-infinite-cancel", "upload-concat", "upload-error", "unary-error", "stream-error",
                    "stop-start")) {
                steps.add(new StepKey("SR-I11-testhub-core", pair, name));
            }
            steps.add(new StepKey("SR-I11-default-common-duplex", pair, "complete"));
            steps.add(new StepKey("SR-I11-lab-clientresult-groups", pair, "complete"));
            for (String name : List.of("manual-refresh", "auto-refresh", "expiry-blocked")) {
                steps.add(new StepKey("SR-I11-auth-refresh", pair, name));
            }
            steps.add(new StepKey("SR-I11-ordinary-reconnect", pair, "reconnected"));
        }
        for (String codec : statefulWsCodecs) {
            steps.add(new StepKey("SR-I11-stateful-ws-testhub", "WebSockets-" + codec, "resumed"));
            steps.add(new StepKey("SR-I11-stateful-ws-lab", "WebSockets-" + codec, "resumed"));
        }
        for (String fault : List.of("wrong-custom-object-casing", "wrong-host-challenge", "missed-relay-barrier",
                "corrupt-response", "lost-completion", "repeated-stream-item", "wrong-id-continuity",
                "wrong-codec", "silently-downgraded-transport")) {
            steps.add(new StepKey("SR-I12", fault, "negative-control"));
        }
        if (steps.size() != typescriptSpec.observationSteps()) {
            throw new IllegalStateException("Internal TS expected step count mismatch: " + steps.size());
        }
        return Collections.unmodifiableSet(steps);
    }

    /**
     * Returns the frozen 23 expected {@code (case, variant, step)} keys emitted by {@code RawPeerCli --mode live}.
     *
     * @return immutable set of 23 raw live step keys
     */
    public Set<StepKey> expectedRawLiveSteps() {
        Set<StepKey> steps = new LinkedHashSet<>();
        for (String step : rawLiveExpectedSteps) {
            String caseId;
            if ("split-handshake-3".equals(step) || step.startsWith("coalesced-")
                    || step.startsWith("handshake-") || "msgpack-over-sse".equals(step)) {
                caseId = "SR-P03";
            } else if ("utf8-4byte-split".equals(step)) {
                caseId = "SR-P02";
            } else if ("neg-omitted".equals(step) || "negotiate-matrix".equals(step)) {
                caseId = "SR-P07";
            } else if ("sse-format-and-post".equals(step) || "lp-replace-and-echo".equals(step)
                    || "lp-empty-delete".equals(step)) {
                caseId = "SR-P08";
            } else if ("auth-refresh-matrix".equals(step)) {
                caseId = "SR-P09";
            } else if ("raw-forged-and-late-dup".equals(step)) {
                caseId = "SR-I04";
            } else if ("raw-upload-anomalies".equals(step)) {
                caseId = "SR-I06";
            } else if ("raw-cancel-races".equals(step)) {
                caseId = "SR-I07";
            } else if ("live-ws-replacement".equals(step)) {
                caseId = "SR-P10";
            } else {
                throw new IllegalStateException("Unmapped raw live step: " + step);
            }
            steps.add(new StepKey(caseId, step, step));
        }
        return Collections.unmodifiableSet(steps);
    }

    /**
     * Returns the frozen set of sealed-core protocol probe steps executed across both default and unsafe-denied JDK 27 runs.
     *
     * @return immutable expected sealed-core probe step keys
     */
    public Set<StepKey> expectedProtocolProbeSteps() {
        Set<StepKey> steps = new LinkedHashSet<>();
        for (String mode : List.of("default", "unsafe-deny")) {
            steps.add(new StepKey("SR-P01", mode, "f-vectors-32-and-prefixes-807"));
            steps.add(new StepKey("SR-P01", mode, "type99-skip-and-trailing-ping"));
            steps.add(new StepKey("SR-P01", mode, "dotnet-codec-bidirectional"));
            steps.add(new StepKey("SR-P02", mode, "framing-cuts-utf8-varint"));
            steps.add(new StepKey("SR-P03", mode, "handshake-and-dev07"));
            steps.add(new StepKey("SR-P04", mode, "json-envelopes"));
            steps.add(new StepKey("SR-P05", mode, "msgpack-envelopes-and-deep-skip"));
            steps.add(new StepKey("SR-P06", mode, "binding-correlation-controls"));
            steps.add(new StepKey("SR-P07", mode, "scripted-spi-negotiate"));
            steps.add(new StepKey("SR-P08", mode, "http06-and-http11-boundaries"));
            steps.add(new StepKey("SR-P10", mode, "replay-23-and-100k-credit"));
            steps.add(new StepKey("SR-P11", mode, "frame-timer-depth-number-limits"));
        }
        return Collections.unmodifiableSet(steps);
    }

    /**
     * Returns the frozen expected SR-C06 stress phase keys for one host profile.
     *
     * @return immutable expected stress phase step keys
     */
    public Set<StepKey> expectedStressPhases() {
        Set<StepKey> steps = new LinkedHashSet<>();
        for (String pair : forcedPairs) {
            steps.add(new StepKey("SR-C06", pair, "lifecycle-100"));
        }
        steps.add(new StepKey("SR-C06", "sustained", "warmup-5m"));
        for (int w = 1; w <= stressSpec.windowCount(); w++) {
            steps.add(new StepKey("SR-C06", "sustained", "window-" + w));
        }
        steps.add(new StepKey("SR-C06", "faults", "ws-frame-boundary-cuts-60"));
        steps.add(new StepKey("SR-C06", "faults", "http-writer-stalls-60"));
        steps.add(new StepKey("SR-C06", "teardown", "clean-exit"));
        return Collections.unmodifiableSet(steps);
    }

    /**
     * Enforces nonempty exact set equality and uniqueness between expected and observed step keys.
     * Rejects empty expected sets, empty observed collections, duplicates, missing keys, and unexpected keys.
     *
     * @param label diagnostic suite label
     * @param expected frozen expected unique key set
     * @param observed observed step key collection preserving duplicates
     * @throws IllegalStateException if emptiness, duplication, missing rows, or unexpected rows are detected
     */
    public static void requireExactSetEquality(
            String label,
            Set<StepKey> expected,
            Collection<StepKey> observed) {
        if (expected == null || expected.isEmpty()) {
            throw new IllegalStateException(label + ": EMPTY_EXPECTED_INVENTORY");
        }
        if (observed == null || observed.isEmpty()) {
            throw new IllegalStateException(label + ": EMPTY_OBSERVED_INVENTORY");
        }
        Set<StepKey> seen = new HashSet<>();
        Set<StepKey> duplicates = new TreeSet<>();
        for (StepKey key : observed) {
            if (key == null) {
                throw new IllegalStateException(label + ": NULL_OBSERVED_KEY");
            }
            if (!seen.add(key)) {
                duplicates.add(key);
            }
        }
        if (!duplicates.isEmpty()) {
            throw new IllegalStateException(label + ": DUPLICATE_KEYS " + duplicates);
        }
        Set<StepKey> missing = new TreeSet<>(expected);
        missing.removeAll(seen);
        if (!missing.isEmpty()) {
            throw new IllegalStateException(label + ": MISSING_KEYS " + missing);
        }
        Set<StepKey> unexpected = new TreeSet<>(seen);
        unexpected.removeAll(expected);
        if (!unexpected.isEmpty()) {
            throw new IllegalStateException(label + ": UNEXPECTED_KEYS " + unexpected);
        }
    }

    /**
     * Enforces nonempty exact set equality while also rejecting any skipped, ignored, or aborted outcome label.
     *
     * @param label diagnostic suite label
     * @param expected expected step keys
     * @param observed observed step keys
     * @param outcomes observed outcome labels aligned with the run
     * @throws IllegalStateException if any skip outcome or set mismatch is detected
     */
    public static void requireNoDuplicatesOrSkips(
            String label,
            Set<StepKey> expected,
            List<StepKey> observed,
            Collection<String> outcomes) {
        if (outcomes != null) {
            for (String outcome : outcomes) {
                if (outcome == null || FORBIDDEN_SKIP_OUTCOMES.contains(outcome.toLowerCase(java.util.Locale.ROOT))) {
                    throw new IllegalStateException(label + ": SKIPPED_OR_UNEXECUTED_ROW outcome=" + outcome);
                }
            }
        }
        requireExactSetEquality(label, expected, observed);
    }

    /**
     * Returns the pinned upstream ASP.NET Core commit SHA.
     *
     * @return upstream SHA
     */
    public String upstreamCommit() { return upstreamCommit; }

    /**
     * Returns the pinned Korda-Design commit SHA.
     *
     * @return design SHA
     */
    public String designCommit() { return designCommit; }

    /**
     * Returns the deterministic seed value.
     *
     * @return seed value
     */
    public long seed() { return seed; }

    /**
     * Returns the 38 mandatory validation groups.
     *
     * @return immutable group list
     */
    public List<GroupEntry> mandatoryGroups() { return mandatoryGroups; }

    /**
     * Returns the optional validation groups (containing only {@code SR-S03}).
     *
     * @return immutable optional group list
     */
    public List<GroupEntry> optionalGroups() { return optionalGroups; }

    /**
     * Returns all mapped contract gates across SR-ARCH/API/WIRE/HTTP/RUN/ACK/SPRING/LAB.
     *
     * @return immutable gate list
     */
    public List<GateEntry> contractGates() { return contractGates; }

    /**
     * Returns the five valid forced transport-and-encoding pairs.
     *
     * @return immutable pair list
     */
    public List<String> forcedPairs() { return forcedPairs; }

    /**
     * Returns the negative transport-and-encoding pairs.
     *
     * @return immutable negative pair list
     */
    public List<String> negativePairs() { return negativePairs; }

    /**
     * Returns the direct WebSocket variants.
     *
     * @return immutable direct variant list
     */
    public List<String> directVariants() { return directVariants; }

    /**
     * Returns the automatic fallback variants.
     *
     * @return immutable fallback variant list
     */
    public List<String> fallbackVariants() { return fallbackVariants; }

    /**
     * Returns the stateful WebSocket codecs.
     *
     * @return immutable codec list
     */
    public List<String> statefulWsCodecs() { return statefulWsCodecs; }

    /**
     * Returns ordinary reconnect pairs plus edges.
     *
     * @return immutable reconnect list
     */
    public List<String> ordinaryReconnectPairs() { return ordinaryReconnectPairs; }

    /**
     * Returns authentication refresh pairs.
     *
     * @return immutable refresh pair list
     */
    public List<String> authRefreshPairs() { return authRefreshPairs; }

    /**
     * Returns the reference host role name.
     *
     * @return {@code reference-host}
     */
    public String referenceRole() { return referenceRole; }

    /**
     * Returns the reference host profile name.
     *
     * @return {@code kestrel}
     */
    public String referenceProfile() { return referenceProfile; }

    /**
     * Returns the Java host role name.
     *
     * @return {@code java-host}
     */
    public String javaRole() { return javaRole; }

    /**
     * Returns the Java differential host profiles.
     *
     * @return immutable {@code [mvc, boot]} list
     */
    public List<String> differentialProfiles() { return differentialProfiles; }

    /**
     * Returns the Java-only fixture routes excluded from the differential denominator.
     *
     * @return route list
     */
    public List<String> javaOnlyRoutes() { return javaOnlyRoutes; }

    /**
     * Returns the pinned .NET 11.0.1 client specification.
     *
     * @return .NET client spec
     */
    public ClientSpec dotnetSpec() { return dotnetSpec; }

    /**
     * Returns the pinned TypeScript 11.0.0 client specification.
     *
     * @return TS client spec
     */
    public ClientSpec typescriptSpec() { return typescriptSpec; }

    /**
     * Returns the documented deviation IDs ({@code DEV-01}..{@code DEV-07}).
     *
     * @return deviation ID list
     */
    public List<String> deviations() { return deviations; }

    /**
     * Returns the expected raw live check counts per suite.
     *
     * @return immutable suite-to-count map
     */
    public Map<String, Integer> rawLiveSuiteChecks() { return rawLiveSuiteChecks; }

    /**
     * Returns the 23 expected raw live observation step names.
     *
     * @return immutable step name set
     */
    public Set<String> rawLiveExpectedSteps() { return rawLiveExpectedSteps; }

    /**
     * Returns the frozen SR-C06 stress workload specification.
     *
     * @return stress spec
     */
    public StressSpec stressSpec() { return stressSpec; }

    /**
     * Parses group entries and enforces consistency with their expected optionality flag.
     *
     * @param raw raw JSON array of group objects
     * @param expectedOptional expected optional boolean value
     * @return validated group entry list
     */
    private static List<GroupEntry> parseGroups(List<Object> raw, boolean expectedOptional) {
        List<GroupEntry> out = new ArrayList<>(raw.size());
        for (Object item : raw) {
            Map<String, Object> obj = requireObjectMap(item, "group");
            boolean optional = requireBoolean(obj, "optional");
            if (optional != expectedOptional) {
                throw new IllegalStateException("Group " + obj.get("id") + " has optional=" + optional
                    + ", expected " + expectedOptional);
            }
            out.add(new GroupEntry(
                requireString(obj, "id"),
                optional,
                requireString(obj, "owner"),
                requireString(obj, "selector"),
                requireString(obj, "summary")
            ));
        }
        return out;
    }

    /**
     * Parses contract gate mapping records from the matrix JSON.
     *
     * @param raw raw JSON array of gate objects
     * @return validated gate entry list
     */
    private static List<GateEntry> parseGates(List<Object> raw) {
        List<GateEntry> out = new ArrayList<>(raw.size());
        Set<String> seen = new HashSet<>();
        for (Object item : raw) {
            Map<String, Object> obj = requireObjectMap(item, "contractGates[]");
            GateEntry entry = new GateEntry(
                requireString(obj, "family"),
                requireString(obj, "gateId"),
                requireString(obj, "owner"),
                requireString(obj, "selector"),
                requireString(obj, "testRef"),
                requireBoolean(obj, "optional")
            );
            if (!seen.add(entry.family() + "::" + entry.gateId())) {
                throw new IllegalStateException("Duplicate contract gate: " + entry.family() + "::" + entry.gateId());
            }
            out.add(entry);
        }
        return out;
    }

    /**
     * Ensures every required SR-ARCH, SR-API, SR-WIRE (W01..W12 and F01..F16), SR-HTTP (HTTP-01..HTTP-11),
     * SR-RUN (RUN-01..RUN-16), SR-ACK (ACK-01..ACK-14), mandatory SR-SPRING (SPR-01..SPR-03, SPR-05),
     * and SR-LAB gate is explicitly mapped, and that only {@code SPR-04} is optional.
     *
     * @param gates parsed contract gates
     */
    private static void validateContractGateCoverage(List<GateEntry> gates) {
        Set<String> required = new LinkedHashSet<>();
        required.add("SR-ARCH::ARCH-01");
        required.add("SR-LAB::LAB-01");
        addRange(required, "SR-API", "API-", 1, 4, true);
        addRange(required, "SR-WIRE", "W", 1, 12, true);
        addRange(required, "SR-WIRE", "F", 1, 16, true);
        addRange(required, "SR-HTTP", "HTTP-", 1, 11, true);
        addRange(required, "SR-RUN", "RUN-", 1, 16, true);
        addRange(required, "SR-ACK", "ACK-", 1, 14, true);
        required.add("SR-SPRING::SPR-01");
        required.add("SR-SPRING::SPR-02");
        required.add("SR-SPRING::SPR-03");
        required.add("SR-SPRING::SPR-05");

        Set<String> mandatoryPresent = new LinkedHashSet<>();
        for (GateEntry gate : gates) {
            String key = gate.family() + "::" + gate.gateId();
            if (gate.optional()) {
                if (!"SR-SPRING::SPR-04".equals(key)) {
                    throw new IllegalStateException("Unexpected optional contract gate: " + key);
                }
            } else {
                mandatoryPresent.add(key);
            }
        }
        if (!required.equals(mandatoryPresent)) {
            Set<String> missing = new TreeSet<>(required);
            missing.removeAll(mandatoryPresent);
            Set<String> extra = new TreeSet<>(mandatoryPresent);
            extra.removeAll(required);
            throw new IllegalStateException("Contract gate coverage mismatch; missing=" + missing + ", extra=" + extra);
        }
    }

    /**
     * Adds a contiguous zero-padded identifier range to the target set.
     *
     * @param target destination set
     * @param family family prefix
     * @param prefix gate prefix
     * @param start inclusive start number
     * @param end inclusive end number
     * @param padTwo whether to zero-pad numbers below 10 to two digits
     */
    private static void addRange(Set<String> target, String family, String prefix, int start, int end, boolean padTwo) {
        for (int i = start; i <= end; i++) {
            String num = padTwo && i < 10 ? "0" + i : Integer.toString(i);
            target.add(family + "::" + prefix + num);
        }
    }

    /**
     * Parses a client cardinality specification object.
     *
     * @param obj JSON object for a client entry
     * @return validated {@link ClientSpec}
     */
    private static ClientSpec parseClientSpec(Map<String, Object> obj) {
        return new ClientSpec(
            requireString(obj, "role"),
            requireString(obj, "version"),
            Math.toIntExact(requireLong(obj, "baselineCases")),
            Math.toIntExact(requireLong(obj, "negativeControls")),
            Math.toIntExact(requireLong(obj, "totalCases")),
            Math.toIntExact(requireLong(obj, "observationSteps"))
        );
    }

    /**
     * Parses the SR-C06 stress workload specification object.
     *
     * @param obj JSON object for {@code stressPlan}
     * @return validated {@link StressSpec}
     */
    private static StressSpec parseStressSpec(Map<String, Object> obj) {
        return new StressSpec(
            Math.toIntExact(requireLong(obj, "cyclesPerPair")),
            Math.toIntExact(requireLong(obj, "totalCyclesPerHost")),
            Math.toIntExact(requireLong(obj, "warmupMinutes")),
            Math.toIntExact(requireLong(obj, "sustainedMinutes")),
            Math.toIntExact(requireLong(obj, "windowCount")),
            Math.toIntExact(requireLong(obj, "windowMinutes")),
            Math.toIntExact(requireLong(obj, "connectionsPerPair")),
            Math.toIntExact(requireLong(obj, "connectionsPerHost")),
            Math.toIntExact(requireLong(obj, "wsCutsRequired")),
            requireLong(obj, "wsCutHoldMs"),
            Math.toIntExact(requireLong(obj, "httpStallsRequired")),
            requireLong(obj, "httpStallMs"),
            requireLong(obj, "stopDeadlineSeconds")
        );
    }

    /**
     * Extracts a required non-blank string field from a JSON map.
     *
     * @param map JSON object map
     * @param key property name
     * @return non-blank string value
     */
    private static String requireString(Map<String, Object> map, String key) {
        Object val = map.get(key);
        if (!(val instanceof String s) || s.isBlank()) {
            throw new IllegalArgumentException("Expected non-blank string for '" + key + "'");
        }
        return s;
    }

    /**
     * Extracts a required integral field from a JSON map without scalar coercion.
     *
     * @param map JSON object map
     * @param key property name
     * @return integral long value
     */
    private static long requireLong(Map<String, Object> map, String key) {
        Object val = map.get(key);
        if (!(val instanceof Long l)) {
            throw new IllegalArgumentException("Expected integer for '" + key + "'");
        }
        return l;
    }

    /**
     * Extracts a required boolean field from a JSON map without scalar coercion.
     *
     * @param map JSON object map
     * @param key property name
     * @return boolean value
     */
    private static boolean requireBoolean(Map<String, Object> map, String key) {
        Object val = map.get(key);
        if (!(val instanceof Boolean b)) {
            throw new IllegalArgumentException("Expected boolean for '" + key + "'");
        }
        return b;
    }

    /**
     * Extracts a required JSON array field from a JSON map.
     *
     * @param map JSON object map
     * @param key property name
     * @return parsed JSON list
     */
    @SuppressWarnings("unchecked")
    private static List<Object> requireList(Map<String, Object> map, String key) {
        Object val = map.get(key);
        if (!(val instanceof List<?> list)) {
            throw new IllegalArgumentException("Expected array for '" + key + "'");
        }
        return (List<Object>) list;
    }

    /**
     * Extracts a required list of non-blank strings from a JSON map.
     *
     * @param map JSON object map
     * @param key property name
     * @return immutable string list
     */
    private static List<String> requireStringList(Map<String, Object> map, String key) {
        List<Object> raw = requireList(map, key);
        List<String> out = new ArrayList<>(raw.size());
        for (Object item : raw) {
            if (!(item instanceof String s) || s.isBlank()) {
                throw new IllegalArgumentException("Expected non-blank string element in '" + key + "'");
            }
            out.add(s);
        }
        return out;
    }

    /**
     * Casts a JSON value to a typed string-keyed object map or fails closed.
     *
     * @param value parsed JSON value
     * @param label diagnostic label
     * @return string-keyed object map
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> requireObjectMap(Object value, String label) {
        if (!(value instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("Expected JSON object for '" + label + "'");
        }
        return (Map<String, Object>) map;
    }

    /**
     * Ensures a string argument is non-null and non-blank.
     *
     * @param label field label
     * @param value candidate string
     */
    private static void requireNonBlank(String label, String value) {
        Objects.requireNonNull(value, label);
        if (value.isBlank()) {
            throw new IllegalArgumentException(label + " must not be blank");
        }
    }
}
