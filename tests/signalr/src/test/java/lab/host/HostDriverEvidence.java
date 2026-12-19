package lab.host;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lab.bootstrap.DigestSets;
import lab.bootstrap.JsonStrict;
import lab.bootstrap.RunManifest;

/** Independent SR-HOST inventory for the two pinned official client suites. */
enum HostDriverEvidence {
    DOTNET("dotnet-driver", 48, 8),
    TYPESCRIPT("ts-driver", 30, 9);

    private final String role;
    private final long baseline;
    private final long controls;

    /**
     * Identifies the expected client and separates interop cases from deliberate failures.
     *
     * @param role emitting driver
     * @param baseline ordinary case count
     * @param controls negative control count
     */
    HostDriverEvidence(String role, long baseline, long controls) {
        this.role = role;
        this.baseline = baseline;
        this.controls = controls;
    }

    /**
     * One required observation within a client case.
     *
     * @param scenario stable case ID
     * @param variant case input or transport and encoding
     * @param name step within the variant
     */
    record Step(String scenario, String variant, String name) {}

    /**
     * Expands the pinned scenario matrix independently of the driver output.
     *
     * @return fresh set of required observations for one host
     */
    Set<Step> expected() {
        var steps = new HashSet<Step>();
        steps.add(new Step("SR-I01", "pre-connection-integrity", "integrity-check"));
        steps.add(new Step(this == DOTNET ? "SR-I02-negative-sse-msgpack" : "SR-I11-negative-sse-msgpack",
            "ServerSentEvents-messagepack", "connect"));
        for (String pair : List.of("WebSockets-json", "WebSockets-messagepack", "LongPolling-json",
                "LongPolling-messagepack", "ServerSentEvents-json")) {
            if (this == DOTNET) {
                for (String id : List.of("SR-I02-forced", "SR-I03", "SR-I04", "SR-I05", "SR-I06", "SR-I07", "SR-I10")) {
                    steps.add(new Step(id, pair, "complete"));
                }
                steps.add(new Step("SR-I08", pair, "reconnected"));
            } else {
                for (String name : List.of("connect", "echo-0", "echo-1", "echo-2", "echo-3", "echo-4", "echo-5",
                        "echo-6", "notification", "push-message", "custom-object", "stream-abc", "stream-empty",
                        "stream-infinite-cancel", "upload-concat", "upload-error", "unary-error", "stream-error", "stop-start")) {
                    steps.add(new Step("SR-I11-testhub-core", pair, name));
                }
                steps.add(new Step("SR-I11-default-common-duplex", pair, "complete"));
                steps.add(new Step("SR-I11-lab-clientresult-groups", pair, "complete"));
                for (String name : List.of("manual-refresh", "auto-refresh", "expiry-blocked")) {
                    steps.add(new Step("SR-I11-auth-refresh", pair, name));
                }
                steps.add(new Step("SR-I11-ordinary-reconnect", pair, "reconnected"));
            }
        }
        for (String codec : List.of("json", "messagepack")) {
            if (this == DOTNET) {
                steps.add(new Step("SR-I02-direct-ws", "DirectWebSockets-" + codec, "complete"));
                steps.add(new Step("SR-I02-fallback", "Auto-" + codec, "fallback"));
                steps.add(new Step("SR-I09", "WebSockets-" + codec, "complete"));
            } else {
                steps.add(new Step("SR-I11-stateful-ws-testhub", "WebSockets-" + codec, "resumed"));
                steps.add(new Step("SR-I11-stateful-ws-lab", "WebSockets-" + codec, "resumed"));
            }
        }
        if (this == DOTNET) {
            steps.add(new Step("SR-I08-edges", "edges", "complete"));
        } else {
            steps.add(new Step("SR-I12", "wrong-custom-object-casing", "negative-control"));
        }
        for (String fault : List.of("wrong-host-challenge", "missed-relay-barrier", "corrupt-response",
                "lost-completion", "repeated-stream-item", "wrong-id-continuity", "wrong-codec", "silently-downgraded-transport")) {
            steps.add(new Step("SR-I12", fault, "negative-control"));
        }
        return steps;
    }

    /**
     * Reconciles a complete driver invocation with its own observation file and the pinned roster.
     *
     * @param result completed process
     * @param observations fresh JSON Lines output
     * @param manifest verified run identity and fixture digest
     * @param attempt driver invocation identifier
     * @param profile challenged host profile
     * @throws IOException if evidence cannot be read
     * @throws AssertionError if the driver failed or its evidence is incomplete
     */
    void verify(ExternalDriverRunner.DriverOutcome result, Path observations, RunManifest manifest,
            String attempt, String profile) throws IOException {
        assertEquals(0, result.exitCode(), result.stderr());
        var summary = JsonStrict.parseObject(result.stderr().strip());
        assertEquals(manifest.runId(), summary.get("runId"));
        var integrity = (Map<?, ?>) summary.get("integrity");
        assertEquals(manifest.fixtures(), integrity.get(this == DOTNET ? "VectorsDigest" : "vectorsDigest"));
        assertEquals(579L, integrity.get(this == DOTNET ? "VectorCaseCount" : "vectorCaseCount"));
        assertEquals(attempt, summary.get("attempt"));
        assertEquals(profile, summary.get("profile"));
        assertEquals(baseline, summary.get("baselineTotal"));
        assertEquals(baseline, summary.get("baselinePassed"));
        assertEquals(controls, summary.get("negativeControlsTotal"));
        assertEquals(controls, summary.get("negativeControlsPassed"));
        assertEquals(baseline + controls, summary.get("totalCases"));
        assertEquals(baseline + controls, summary.get("passedCases"));
        assertEquals(0L, summary.get("failedCases"));
        assertEquals(List.of(), summary.get("failures"));
        assertEquals(DigestSets.sha256Hex(observations), summary.get("observationSha256"));
        var rows = Files.readAllLines(observations);
        assertEquals((long) rows.size(), summary.get("observationCount"));
        verifyRows(rows, manifest.runId(), attempt, profile);
    }

    /**
     * Consumes each expected step once and rejects foreign, duplicate, failed or missing observations.
     *
     * @param rows individual JSON Lines records
     * @param runId sealed run identity
     * @param attempt driver invocation identifier
     * @param profile challenged host profile
     * @throws AssertionError on the first mismatched record or incomplete coverage
     */
    void verifyRows(List<String> rows, String runId, String attempt, String profile) {
        var remaining = expected();
        for (String line : rows) {
            var row = JsonStrict.parseObject(line);
            assertEquals(runId, row.get("runId"));
            assertEquals(attempt, row.get("attempt"));
            assertEquals(profile, row.get("profile"));
            assertEquals(role, row.get("processRole"));
            assertEquals("pass", row.get("outcome"));
            var step = new Step((String) row.get("case"), (String) row.get("variant"), (String) row.get("step"));
            assertTrue(remaining.remove(step), () -> "Unexpected or duplicate " + role + " observation " + step);
        }
        assertTrue(remaining.isEmpty(), () -> "Missing " + role + " observations " + remaining);
    }
}
