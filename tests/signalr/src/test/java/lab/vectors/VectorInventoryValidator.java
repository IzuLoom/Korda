package lab.vectors;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import lab.bootstrap.DigestSets;
import lab.bootstrap.JsonStrict;
import lab.bootstrap.RunManifest;

/**
 * Pure-JVM validator for the frozen SR-P01 SignalR vector inventory under {@code tests/signalr/vectors/}.
 * Verifies manifest digests, F01-F16 exact wire bytes and proper prefix counts, SR-WIRE gates W01-W12,
 * SR-I01 fixture deviations, and upstream roster keys, dispositions, and SHA-256 hashes without requiring
 * external toolchains.
 */
public final class VectorInventoryValidator {
    /** Reviewed SR-P01 manifest, independent of the file hashes supplied by the inventory itself. */
    private static final String FROZEN_MANIFEST_SHA256 = "84fc01e440387f0811302b2cda1d071f6d63c2660b9c35d317e83525eafbf82b";

    /** Valid SR-LAB dispositions for every inventoried test case or row. */
    public static final Set<String> VALID_DISPOSITIONS = Set.of(
        "execute", "negative", "local-policy", "upstream-internal"
    );

    /** Expected 40-character lowercase hexadecimal Git OID pattern. */
    private static final Pattern HEX_40 = Pattern.compile("^[0-9a-f]{40}$");

    /** Expected 64-character lowercase hexadecimal SHA-256 pattern. */
    private static final Pattern HEX_64 = Pattern.compile("^[0-9a-f]{64}$");

    /** Lowercase hexadecimal decoder and encoder. */
    private static final HexFormat LOWER_HEX = HexFormat.of();

    /** Required upstream provider counts specified by SR-P01. */
    private static final Map<String, Integer> REQUIRED_PROVIDER_COUNTS = Map.ofEntries(
        Map.entry("JsonHubProtocolTestsBase.ProtocolTestData", 55),
        Map.entry("JsonHubProtocolTestsBase.OutOfOrderJsonTestData", 6),
        Map.entry("JsonHubProtocolTests.CustomProtocolTestData", 5),
        Map.entry("JsonHubProtocolTestsBase.MessageSizeData", 14),
        Map.entry("JsonHubProtocolTestsBase.ClientResultData", 5),
        Map.entry("MessagePackHubProtocolTestBase.BaseTestData", 33),
        Map.entry("MessagePackHubProtocolTests.TestData", 20),
        Map.entry("MessagePackHubProtocolTestBase.BaseInvalidPayloads", 36),
        Map.entry("MessagePackHubProtocolTestBase.ArgumentBindingErrors", 10),
        Map.entry("MessagePackHubProtocolTestBase.MessageSizeData", 14),
        Map.entry("MessagePackHubProtocolTests.ClientResultData", 3)
    );

    /** Prevents instantiation of this stateless utility class. */
    private VectorInventoryValidator() {}

    /**
     * Immutable summary of a validated vector inventory directory.
     *
     * @param inventoryDigest 64-char SHA-256 digest over inventoried files
     * @param sourceBlobCount count of pinned upstream Git blob OIDs
     * @param fEncodingCount count of F01-F16 paired wire encodings
     * @param jsonProperPrefixes total proper prefix count across JSON F01-F16 frames
     * @param binaryProperPrefixes total proper prefix count across binary F01-F16 frames
     * @param gateCount count of SR-WIRE gates (W01-W12)
     * @param deviationCount count of SR-I01 route and fixture deviations
     * @param rosterRowCount total unique source-keyed upstream roster rows
     * @param familyCounts observed counts keyed by family name
     */
    public record ValidationSummary(
        String inventoryDigest,
        int sourceBlobCount,
        int fEncodingCount,
        int jsonProperPrefixes,
        int binaryProperPrefixes,
        int gateCount,
        int deviationCount,
        int rosterRowCount,
        Map<String, Integer> familyCounts
    ) {
        /**
         * Copies family counts defensively so summary instances remain immutable.
         *
         * @param inventoryDigest 64-char SHA-256 digest over inventoried files
         * @param sourceBlobCount count of pinned upstream Git blob OIDs
         * @param fEncodingCount count of F01-F16 paired wire encodings
         * @param jsonProperPrefixes total proper prefix count across JSON F01-F16 frames
         * @param binaryProperPrefixes total proper prefix count across binary F01-F16 frames
         * @param gateCount count of SR-WIRE gates
         * @param deviationCount count of SR-I01 fixture deviations
         * @param rosterRowCount total unique upstream roster rows
         * @param familyCounts observed family counts
         */
        public ValidationSummary {
            familyCounts = Map.copyOf(familyCounts);
        }
    }

    /**
     * Locates the enclosing Korda repository root starting from the current working directory
     * or an explicit {@code sr.kordaRoot} system property.
     *
     * @return normalized absolute path to the Korda repository root
     */
    public static Path locateKordaRoot() {
        String explicit = System.getProperty("sr.kordaRoot");
        if (explicit != null && !explicit.isBlank()) {
            Path p = Path.of(explicit).toAbsolutePath().normalize();
            if (isKordaRoot(p)) {
                return p;
            }
        }
        Path cursor = Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize();
        while (cursor != null) {
            if (isKordaRoot(cursor)) {
                return cursor;
            }
            cursor = cursor.getParent();
        }
        // Fallback: resolve from compiled test class location (<korda>/tests/signalr/build/classes/...)
        try {
            Path codeSource = Path.of(VectorInventoryValidator.class.getProtectionDomain()
                .getCodeSource().getLocation().toURI()).toAbsolutePath().normalize();
            cursor = codeSource;
            while (cursor != null) {
                if (isKordaRoot(cursor)) {
                    return cursor;
                }
                cursor = cursor.getParent();
            }
        } catch (Exception ignored) {
            // Handled below by throwing a descriptive failure.
        }
        throw new IllegalStateException("Could not locate Korda repository root containing tests/signalr/vectors/manifest.json");
    }

    /**
     * Checks whether a candidate directory is the Korda repository root containing the frozen vectors manifest.
     *
     * @param dir candidate directory path
     * @return true if the directory contains settings.gradle.kts and tests/signalr/vectors/manifest.json
     */
    private static boolean isKordaRoot(Path dir) {
        return Files.isRegularFile(dir.resolve("settings.gradle.kts"), LinkOption.NOFOLLOW_LINKS)
            && Files.isRegularFile(dir.resolve("tests/signalr/vectors/manifest.json"), LinkOption.NOFOLLOW_LINKS);
    }

    /**
     * Validates an entire vector inventory directory against SR-P01, SR-WIRE, and SR-LAB invariants.
     *
     * @param vectorsDir path to the directory containing {@code manifest.json} and its inventory files
     * @return verified inventory summary
     * @throws IOException if reading any inventory file fails
     */
    public static ValidationSummary validateInventory(Path vectorsDir) throws IOException {
        Path manifestPath = vectorsDir.resolve("manifest.json");
        if (!Files.isRegularFile(manifestPath, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("Missing manifest.json in " + vectorsDir);
        }
        byte[] manifestBytes = Files.readAllBytes(manifestPath);
        Map<String, Object> manifest = JsonStrict.parseObject(new String(manifestBytes, StandardCharsets.UTF_8));
        if (!Long.valueOf(1L).equals(manifest.get("schema"))) {
            throw new IllegalStateException("manifest.json schema must be 1");
        }
        if (!RunManifest.EXPECTED_UPSTREAM_SHA.equals(manifest.get("upstreamCommit"))) {
            throw new IllegalStateException("manifest.json upstreamCommit mismatch: " + manifest.get("upstreamCommit"));
        }

        Map<String, String> sourceBlobs = parseSourceBlobs(manifest);
        String inventoryDigest = verifyInventoryFiles(vectorsDir, manifest);
        WireCounts wireCounts = verifyWireFCases(vectorsDir.resolve("wire-f-cases.json"), sourceBlobs);
        int gateCount = verifySrWireGates(vectorsDir.resolve("sr-wire-gates.json"), sourceBlobs);
        int devCount = verifyFixtureDeviations(vectorsDir.resolve("fixture-deviations.json"), sourceBlobs);
        Map<String, Integer> rosterCounts = verifyUpstreamRoster(vectorsDir.resolve("upstream-roster.jsonl"), sourceBlobs);

        Map<String, Integer> observed = new HashMap<>(rosterCounts);
        observed.put("wire_f_vectors", wireCounts.totalEncodings());
        observed.put("wire_f_json_proper_prefixes", wireCounts.jsonPrefixes());
        observed.put("wire_f_binary_proper_prefixes", wireCounts.binaryPrefixes());
        observed.put("wire_type99_probes", wireCounts.type99Probes());
        observed.put("wire_handshake_probes", wireCounts.handshakeProbes());
        observed.put("wire_edge_probes", wireCounts.edgeProbes());
        observed.put("sr_wire_gates", gateCount);
        observed.put("fixture_deviations", devCount);

        verifyFamilyCounts(manifest, observed);
        // Preserve specific diagnostics above for missing rows, invalid fields and altered digests.
        if (!FROZEN_MANIFEST_SHA256.equals(DigestSets.sha256Hex(manifestBytes))) {
            throw new IllegalStateException("Inventory differs from the frozen manifest for SR-P01");
        }
        return new ValidationSummary(
            inventoryDigest,
            sourceBlobs.size(),
            wireCounts.totalEncodings(),
            wireCounts.jsonPrefixes(),
            wireCounts.binaryPrefixes(),
            gateCount,
            devCount,
            rosterCounts.getOrDefault("upstream_roster_total", 0),
            observed
        );
    }

    /**
     * Extracts and validates all pinned upstream Git blob OIDs from {@code manifest.json}.
     *
     * @param manifest parsed manifest object
     * @return map of upstream relative path to 40-hex blob OID
     */
    private static Map<String, String> parseSourceBlobs(Map<String, Object> manifest) {
        Map<String, Object> raw = requireObject(manifest, "sourceBlobs");
        if (raw.size() < 28) {
            throw new IllegalStateException("Expected at least 28 pinned sourceBlobs, got " + raw.size());
        }
        Map<String, String> blobs = new HashMap<>();
        for (Map.Entry<String, Object> entry : raw.entrySet()) {
            String oid = requireStringValue(entry.getValue(), "sourceBlobs." + entry.getKey());
            if (!HEX_40.matcher(oid).matches()) {
                throw new IllegalStateException("Malformed Git blob OID for " + entry.getKey() + ": " + oid);
            }
            blobs.put(entry.getKey(), oid);
        }
        return blobs;
    }

    /**
     * Verifies every file listed in {@code inventoryFiles}, rejects uninventoried extra files,
     * and recomputes {@code inventoryDigest}.
     *
     * @param vectorsDir inventory directory
     * @param manifest parsed manifest object
     * @return verified 64-char SHA-256 inventory digest
     * @throws IOException if walking or reading files fails
     */
    private static String verifyInventoryFiles(Path vectorsDir, Map<String, Object> manifest) throws IOException {
        List<Object> files = requireList(manifest, "inventoryFiles");
        String expectedDigest = requireString(manifest, "inventoryDigest");
        if (!HEX_64.matcher(expectedDigest).matches()) {
            throw new IllegalStateException("Invalid inventoryDigest format: " + expectedDigest);
        }

        Set<String> allowedNames = new HashSet<>();
        allowedNames.add("manifest.json");
        List<Map<String, Object>> entries = new ArrayList<>();
        for (Object item : files) {
            Map<String, Object> obj = asObject(item, "inventoryFiles entry");
            String file = requireString(obj, "file");
            if (!allowedNames.add(file)) {
                throw new IllegalStateException("Duplicate inventoryFiles entry: " + file);
            }
            entries.add(obj);
        }

        try (var stream = Files.walk(vectorsDir)) {
            List<Path> actual = stream.filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)).toList();
            for (Path p : actual) {
                String rel = vectorsDir.relativize(p).toString().replace('\\', '/');
                if (!allowedNames.contains(rel)) {
                    throw new IllegalStateException("Unexpected extra file in vectors directory: " + rel);
                }
            }
        }

        entries.sort((a, b) -> requireString(a, "file").compareTo(requireString(b, "file")));
        ByteArrayOutputStream digestStream = new ByteArrayOutputStream();
        for (Map<String, Object> entry : entries) {
            String file = requireString(entry, "file");
            long expectedBytes = requireLong(entry, "bytes");
            String expectedSha = requireString(entry, "sha256");
            Path full = vectorsDir.resolve(file);
            if (!Files.isRegularFile(full, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalStateException("Missing inventoried file: " + file);
            }
            byte[] raw = Files.readAllBytes(full);
            if (raw.length != expectedBytes) {
                throw new IllegalStateException("Byte length mismatch for " + file + ": expected " + expectedBytes + ", got " + raw.length);
            }
            String actualSha = DigestSets.sha256Hex(raw);
            if (!expectedSha.equals(actualSha)) {
                throw new IllegalStateException("SHA-256 mismatch for " + file + ": expected " + expectedSha + ", got " + actualSha);
            }
            digestStream.writeBytes((actualSha + " " + file + "\n").getBytes(StandardCharsets.UTF_8));
        }

        String computed = DigestSets.sha256Hex(digestStream.toByteArray());
        if (!expectedDigest.equals(computed)) {
            throw new IllegalStateException("inventoryDigest mismatch: manifest=" + expectedDigest + ", computed=" + computed);
        }
        return computed;
    }

    /**
     * Holds verified counts extracted from {@code wire-f-cases.json}.
     *
     * @param totalEncodings count of F01-F16 encodings
     * @param jsonPrefixes total JSON proper prefixes
     * @param binaryPrefixes total binary proper prefixes
     * @param type99Probes count of type-99 unknown-frame probes
     * @param handshakeProbes count of handshake probes
     * @param edgeProbes count of edge probes
     */
    private record WireCounts(
        int totalEncodings,
        int jsonPrefixes,
        int binaryPrefixes,
        int type99Probes,
        int handshakeProbes,
        int edgeProbes
    ) {}

    /**
     * Validates {@code wire-f-cases.json} including all 32 exact byte encodings, framing boundaries,
     * 666 JSON and 141 binary proper prefix counts, type 99 probes, handshake probes, and edge probes.
     *
     * @param wireFile path to {@code wire-f-cases.json}
     * @param sourceBlobs pinned source blob map
     * @return verified wire probe counts
     * @throws IOException if reading the file fails
     */
    private static WireCounts verifyWireFCases(Path wireFile, Map<String, String> sourceBlobs) throws IOException {
        Map<String, Object> root = JsonStrict.parseObject(Files.readString(wireFile, StandardCharsets.UTF_8));
        List<Object> cases = requireList(root, "cases");
        if (cases.size() != 32) {
            throw new IllegalStateException("Expected 32 F01-F16 encodings, got " + cases.size());
        }

        Set<String> seenPairs = new HashSet<>();
        int jsonPrefixes = 0;
        int binaryPrefixes = 0;
        for (Object item : cases) {
            Map<String, Object> obj = asObject(item, "wire-f case");
            String caseId = requireString(obj, "caseId");
            String variant = requireString(obj, "variant");
            String disp = requireString(obj, "disposition");
            requireValidDisposition(disp, caseId + ":" + variant);
            if (!seenPairs.add(caseId + ":" + variant)) {
                throw new IllegalStateException("Duplicate F-case entry: " + caseId + ":" + variant);
            }
            verifyBlobRef(obj, "sourcePath", "blobId", sourceBlobs, caseId + ":" + variant);

            byte[] unframed = LOWER_HEX.parseHex(requireString(obj, "unframedHex"));
            byte[] framed = LOWER_HEX.parseHex(requireString(obj, "framedHex"));
            verifyByteIntegrity(obj, unframed, framed, caseId + ":" + variant);

            // Strictly validate framing invariant (0x1E separator for JSON, exact minimal varint for MessagePack)
            if ("json".equals(variant)) {
                verifyTextFraming(unframed, framed, caseId);
                jsonPrefixes += framed.length;
            } else if ("messagepack".equals(variant)) {
                verifyBinaryFraming(unframed, framed, caseId);
                binaryPrefixes += framed.length;
            } else {
                throw new IllegalStateException("Unknown wire-f variant: " + variant);
            }

            long recordedPrefixes = requireLong(obj, "properPrefixCount");
            if (recordedPrefixes != framed.length) {
                throw new IllegalStateException("properPrefixCount mismatch for " + caseId + ":" + variant);
            }
        }

        if (jsonPrefixes != 666 || binaryPrefixes != 141) {
            throw new IllegalStateException("Proper prefix count mismatch: json=" + jsonPrefixes + ", binary=" + binaryPrefixes);
        }

        List<Object> type99 = requireList(root, "type99Probes");
        if (type99.size() != 2) {
            throw new IllegalStateException("Expected 2 type99Probes, got " + type99.size());
        }
        List<Object> hsProbes = requireList(root, "handshakeProbes");
        if (hsProbes.size() != 11) {
            throw new IllegalStateException("Expected 11 handshakeProbes, got " + hsProbes.size());
        }
        boolean foundSuccessHs = false;
        for (Object item : hsProbes) {
            Map<String, Object> obj = asObject(item, "handshakeProbe");
            requireValidDisposition(requireString(obj, "disposition"), requireString(obj, "probeId"));
            if ("HS_SUCCESS_RESPONSE".equals(obj.get("probeId")) && "7b7d1e".equals(obj.get("framedHex"))) {
                foundSuccessHs = true;
            }
        }
        if (!foundSuccessHs) {
            throw new IllegalStateException("Missing HS_SUCCESS_RESPONSE (7b7d1e) in handshakeProbes");
        }

        List<Object> edgeProbes = requireList(root, "edgeProbes");
        if (edgeProbes.size() != 14) {
            throw new IllegalStateException("Expected 14 edgeProbes, got " + edgeProbes.size());
        }
        for (Object item : edgeProbes) {
            Map<String, Object> obj = asObject(item, "edgeProbe");
            requireValidDisposition(requireString(obj, "disposition"), requireString(obj, "probeId"));
        }

        return new WireCounts(cases.size(), jsonPrefixes, binaryPrefixes, type99.size(), hsProbes.size(), edgeProbes.size());
    }

    /**
     * Validates {@code sr-wire-gates.json} contains all twelve gates W01 through W12 with valid blob bindings.
     *
     * @param gatesFile path to {@code sr-wire-gates.json}
     * @param sourceBlobs pinned source blob map
     * @return verified gate count
     * @throws IOException if reading the file fails
     */
    private static int verifySrWireGates(Path gatesFile, Map<String, String> sourceBlobs) throws IOException {
        Map<String, Object> root = JsonStrict.parseObject(Files.readString(gatesFile, StandardCharsets.UTF_8));
        List<Object> gates = requireList(root, "gates");
        if (gates.size() != 12) {
            throw new IllegalStateException("Expected 12 SR-WIRE gates (W01-W12), got " + gates.size());
        }
        for (int i = 1; i <= 12; i++) {
            Map<String, Object> gate = asObject(gates.get(i - 1), "gate");
            String expectedId = String.format("W%02d", i);
            if (!expectedId.equals(requireString(gate, "gateId"))) {
                throw new IllegalStateException("Expected gate " + expectedId + " at index " + (i - 1));
            }
            requireValidDisposition(requireString(gate, "disposition"), expectedId);
            for (Object ref : requireList(gate, "sourceRefs")) {
                verifyBlobRef(asObject(ref, "sourceRef"), "sourcePath", "blobId", sourceBlobs, expectedId);
            }
        }
        return gates.size();
    }

    /**
     * Validates {@code fixture-deviations.json} including the required {@code /testhub} stateful reconnect entry.
     *
     * @param devFile path to {@code fixture-deviations.json}
     * @param sourceBlobs pinned source blob map
     * @return verified deviation count
     * @throws IOException if reading the file fails
     */
    private static int verifyFixtureDeviations(Path devFile, Map<String, String> sourceBlobs) throws IOException {
        Map<String, Object> root = JsonStrict.parseObject(Files.readString(devFile, StandardCharsets.UTF_8));
        List<Object> devs = requireList(root, "deviations");
        if (devs.size() < 6) {
            throw new IllegalStateException("Expected at least 6 SR-I01 fixture deviations, got " + devs.size());
        }
        boolean hasTestHubStateful = false;
        for (Object item : devs) {
            Map<String, Object> obj = asObject(item, "deviation");
            String id = requireString(obj, "id");
            requireValidDisposition(requireString(obj, "disposition"), id);
            verifyBlobRef(obj, "upstreamSource", "upstreamBlobId", sourceBlobs, id);
            if ("/testhub".equals(obj.get("route"))
                    && requireString(obj, "labBehavior").toLowerCase().contains("stateful reconnect")) {
                hasTestHubStateful = true;
            }
        }
        if (!hasTestHubStateful) {
            throw new IllegalStateException("fixture-deviations.json missing /testhub stateful reconnect deviation");
        }
        return devs.size();
    }

    /**
     * Validates every JSONL record in {@code upstream-roster.jsonl} for unique source keys, valid dispositions,
     * blob bindings, byte/SHA-256 consistency, and required SR-P01 provider counts.
     *
     * @param rosterFile path to {@code upstream-roster.jsonl}
     * @param sourceBlobs pinned source blob map
     * @return observed counts per family including {@code upstream_roster_total}
     * @throws IOException if reading the file fails
     */
    private static Map<String, Integer> verifyUpstreamRoster(Path rosterFile, Map<String, String> sourceBlobs)
            throws IOException {
        List<String> lines = Files.readAllLines(rosterFile, StandardCharsets.UTF_8);
        Set<String> seenKeys = new HashSet<>();
        Map<String, Integer> familyCounts = new HashMap<>();
        Map<String, Integer> providerCounts = new HashMap<>();

        for (int idx = 0; idx < lines.size(); idx++) {
            String line = lines.get(idx);
            if (line.isBlank()) {
                throw new IllegalStateException("Blank line forbidden in upstream-roster.jsonl at line " + (idx + 1));
            }
            Map<String, Object> row = JsonStrict.parseObject(line);
            String key = requireString(row, "sourceKey");
            if (!seenKeys.add(key)) {
                throw new IllegalStateException("Duplicate sourceKey in upstream-roster.jsonl: " + key);
            }
            if (!RunManifest.EXPECTED_UPSTREAM_SHA.equals(row.get("sourceCommit"))) {
                throw new IllegalStateException("Unexpected sourceCommit on " + key);
            }
            requireValidDisposition(requireString(row, "disposition"), key);
            verifyBlobRef(row, "sourcePath", "blobId", sourceBlobs, key);

            String family = requireString(row, "family");
            familyCounts.merge(family, 1, Integer::sum);

            String providerKey = requireString(row, "containingType") + "." + requireString(row, "dataProvider");
            providerCounts.merge(providerKey, 1, Integer::sum);

            byte[] unframed = decodeOptionalBytes(row, "unframedHex", "unframedBase64");
            byte[] framed = decodeOptionalBytes(row, "framedHex", "framedBase64");
            if (unframed != null && framed != null) {
                verifyByteIntegrity(row, unframed, framed, key);
                String protocol = requireString(row, "protocol");
                if ("json".equals(protocol)) {
                    verifyTextFraming(unframed, framed, key);
                } else if ("messagepack".equals(protocol) && unframed.length > 0) {
                    verifyBinaryFraming(unframed, framed, key);
                }
            }
        }

        for (Map.Entry<String, Integer> req : REQUIRED_PROVIDER_COUNTS.entrySet()) {
            int actual = providerCounts.getOrDefault(req.getKey(), 0);
            if (actual != req.getValue()) {
                throw new IllegalStateException(
                    "Provider count mismatch for " + req.getKey() + ": expected " + req.getValue() + ", got " + actual);
            }
        }
        familyCounts.put("upstream_roster_total", seenKeys.size());
        return familyCounts;
    }

    /**
     * Asserts that {@code familyCounts} in {@code manifest.json} matches observed counts exactly with no missing
     * or extra keys.
     *
     * @param manifest parsed manifest object
     * @param observed observed counts by family
     */
    private static void verifyFamilyCounts(Map<String, Object> manifest, Map<String, Integer> observed) {
        Map<String, Object> expected = requireObject(manifest, "familyCounts");
        if (expected.size() != observed.size()) {
            throw new IllegalStateException(
                "familyCounts key count mismatch: manifest=" + expected.size() + ", observed=" + observed.size());
        }
        for (Map.Entry<String, Object> entry : expected.entrySet()) {
            long expVal = requireLongValue(entry.getValue(), "familyCounts." + entry.getKey());
            Integer actVal = observed.get(entry.getKey());
            if (actVal == null || actVal.longValue() != expVal) {
                throw new IllegalStateException(
                    "familyCounts mismatch for '" + entry.getKey() + "': manifest=" + expVal + ", observed=" + actVal);
            }
        }
    }

    /**
     * Verifies text record-separator framing ({@code unframed + 0x1E == framed}).
     *
     * @param unframed unframed UTF-8 payload bytes
     * @param framed framed wire bytes
     * @param label diagnostic case label
     */
    private static void verifyTextFraming(byte[] unframed, byte[] framed, String label) {
        if (framed.length != unframed.length + 1 || framed[framed.length - 1] != 0x1E) {
            throw new IllegalStateException("Invalid 0x1E text framing on " + label);
        }
        for (int i = 0; i < unframed.length; i++) {
            if (framed[i] != unframed[i]) {
                throw new IllegalStateException("Framed text body diverges from unframed bytes on " + label);
            }
        }
    }

    /**
     * Verifies minimal unsigned base-128 length-prefix binary framing.
     *
     * @param unframed unframed binary body bytes
     * @param framed framed wire bytes
     * @param label diagnostic case label
     */
    private static void verifyBinaryFraming(byte[] unframed, byte[] framed, String label) {
        byte[] prefix = encodeVarint(unframed.length);
        if (framed.length != prefix.length + unframed.length) {
            throw new IllegalStateException("Invalid binary framed length on " + label);
        }
        for (int i = 0; i < prefix.length; i++) {
            if (framed[i] != prefix[i]) {
                throw new IllegalStateException("Invalid binary varint length prefix on " + label);
            }
        }
        for (int i = 0; i < unframed.length; i++) {
            if (framed[prefix.length + i] != unframed[i]) {
                throw new IllegalStateException("Framed binary body diverges from unframed bytes on " + label);
            }
        }
    }

    /**
     * Encodes a non-negative integer length as a minimal unsigned base-128 varint.
     *
     * @param length payload byte count
     * @return minimal varint prefix bytes
     */
    private static byte[] encodeVarint(int length) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(5);
        int n = length;
        do {
            int b = n & 0x7F;
            n >>>= 7;
            if (n != 0) {
                b |= 0x80;
            }
            out.write(b);
        } while (n != 0);
        return out.toByteArray();
    }

    /**
     * Verifies recorded lengths, base64 representations, and SHA-256 digests against decoded bytes.
     *
     * @param obj JSON record containing byte metadata
     * @param unframed decoded unframed bytes
     * @param framed decoded framed bytes
     * @param label diagnostic label
     */
    private static void verifyByteIntegrity(Map<String, Object> obj, byte[] unframed, byte[] framed, String label) {
        if (requireLong(obj, "unframedLength") != unframed.length) {
            throw new IllegalStateException("unframedLength mismatch on " + label);
        }
        if (!requireString(obj, "unframedSha256").equals(DigestSets.sha256Hex(unframed))) {
            throw new IllegalStateException("unframedSha256 mismatch on " + label);
        }
        if (requireLong(obj, "framedLength") != framed.length) {
            throw new IllegalStateException("framedLength mismatch on " + label);
        }
        if (!requireString(obj, "framedSha256").equals(DigestSets.sha256Hex(framed))) {
            throw new IllegalStateException("framedSha256 mismatch on " + label);
        }
        if (obj.get("framedBase64") instanceof String b64) {
            byte[] decoded = Base64.getDecoder().decode(b64);
            if (!java.util.Arrays.equals(decoded, framed)) {
                throw new IllegalStateException("framedBase64 mismatch on " + label);
            }
        }
    }

    /**
     * Decodes optional hex or base64 byte fields from a roster row.
     *
     * @param row JSON row object
     * @param hexKey property name for hexadecimal bytes
     * @param b64Key property name for base64 bytes
     * @return decoded byte array, or {@code null} if neither representation is present
     */
    private static byte[] decodeOptionalBytes(Map<String, Object> row, String hexKey, String b64Key) {
        if (row.get(hexKey) instanceof String hex) {
            return LOWER_HEX.parseHex(hex);
        }
        if (row.get(b64Key) instanceof String b64) {
            return Base64.getDecoder().decode(b64);
        }
        return null;
    }

    /**
     * Verifies that a row's source path and Git blob OID match the manifest's pinned {@code sourceBlobs}.
     *
     * @param obj JSON object containing path and blob ID fields
     * @param pathKey property name holding the relative source path
     * @param blobKey property name holding the Git blob OID
     * @param sourceBlobs pinned blob map
     * @param label diagnostic label
     */
    private static void verifyBlobRef(
            Map<String, Object> obj,
            String pathKey,
            String blobKey,
            Map<String, String> sourceBlobs,
            String label) {
        String path = requireString(obj, pathKey);
        String blob = requireString(obj, blobKey);
        String expected = sourceBlobs.get(path);
        if (expected == null || !expected.equals(blob)) {
            throw new IllegalStateException("Blob mismatch on " + label + " for " + path);
        }
    }

    /**
     * Enforces that a disposition value belongs to the closed SR-LAB disposition set.
     *
     * @param disposition candidate disposition string
     * @param label diagnostic label
     */
    private static void requireValidDisposition(String disposition, String label) {
        if (!VALID_DISPOSITIONS.contains(disposition)) {
            throw new IllegalStateException("Invalid disposition '" + disposition + "' on " + label);
        }
    }

    /**
     * Extracts a required string field from a JSON object.
     *
     * @param obj JSON object
     * @param key field name
     * @return string value
     */
    private static String requireString(Map<String, Object> obj, String key) {
        return requireStringValue(obj.get(key), key);
    }

    /**
     * Asserts that a parsed JSON value is a non-null string.
     *
     * @param val candidate value
     * @param label diagnostic label
     * @return string value
     */
    private static String requireStringValue(Object val, String label) {
        if (!(val instanceof String s)) {
            throw new IllegalStateException("Expected string for " + label);
        }
        return s;
    }

    /**
     * Extracts a required integer field from a JSON object.
     *
     * @param obj JSON object
     * @param key field name
     * @return long value
     */
    private static long requireLong(Map<String, Object> obj, String key) {
        return requireLongValue(obj.get(key), key);
    }

    /**
     * Asserts that a parsed JSON value is an integer.
     *
     * @param val candidate value
     * @param label diagnostic label
     * @return long value
     */
    private static long requireLongValue(Object val, String label) {
        if (!(val instanceof Long l)) {
            throw new IllegalStateException("Expected integer for " + label);
        }
        return l;
    }

    /**
     * Extracts a required JSON object field.
     *
     * @param obj parent JSON object
     * @param key field name
     * @return nested JSON object map
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> requireObject(Map<String, Object> obj, String key) {
        return asObject(obj.get(key), key);
    }

    /**
     * Casts a parsed JSON value to a string-keyed map.
     *
     * @param val candidate JSON value
     * @param label diagnostic label
     * @return JSON object map
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> asObject(Object val, String label) {
        if (!(val instanceof Map<?, ?> map)) {
            throw new IllegalStateException("Expected JSON object for " + label);
        }
        return (Map<String, Object>) map;
    }

    /**
     * Extracts a required JSON array field.
     *
     * @param obj parent JSON object
     * @param key field name
     * @return JSON array list
     */
    @SuppressWarnings("unchecked")
    private static List<Object> requireList(Map<String, Object> obj, String key) {
        Object val = obj.get(key);
        if (!(val instanceof List<?> list)) {
            throw new IllegalStateException("Expected JSON array for " + key);
        }
        return (List<Object>) list;
    }
}
