package lab.raw;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.net.ssl.SSLContext;

/**
 * Command-line entrypoint for executing standalone raw SignalR probes, SR-P10 deterministic replay verification,
 * and SR-P12 verdict-can-fail negative controls.
 */
public final class RawPeerCli {
    /** Prevents instantiation of this CLI utility class. */
    private RawPeerCli() {}

    /**
     * Runs the requested raw verification mode and prints a structured UTF-8 JSON summary to stdout.
     *
     * @param args CLI flags: {@code --mode <self-verify|sr-p10|sr-p12|live>}, {@code --base-url <url>},
     *             {@code --control-token <token>}, {@code --control-token-file <path>}, {@code --ca-cert <pem>},
     *             {@code --output <jsonl>}, {@code --run-id <id>}, {@code --attempt <id>}, {@code --profile <name>}
     * @throws Exception if argument parsing, connectivity, or any probe invariant fails
     */
    public static void main(String[] args) throws Exception {
        String mode = "self-verify";
        URI baseUrl = null;
        String controlToken = null;
        Path caCert = null;
        Path outputPath = null;
        String runId = UUID.randomUUID().toString();
        String attempt = UUID.randomUUID().toString();
        String profile = "kestrel";

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--mode" -> mode = requireValue(args, ++i, "--mode");
                case "--base-url" -> baseUrl = URI.create(requireValue(args, ++i, "--base-url"));
                case "--control-token" -> controlToken = requireValue(args, ++i, "--control-token");
                case "--control-token-file" ->
                    controlToken = Files.readString(Path.of(requireValue(args, ++i, "--control-token-file")), StandardCharsets.UTF_8).trim();
                case "--ca-cert" -> caCert = Path.of(requireValue(args, ++i, "--ca-cert"));
                case "--output" -> outputPath = Path.of(requireValue(args, ++i, "--output"));
                case "--run-id" -> runId = requireValue(args, ++i, "--run-id");
                case "--attempt" -> attempt = requireValue(args, ++i, "--attempt");
                case "--profile" -> profile = requireValue(args, ++i, "--profile");
                default -> throw new IllegalArgumentException("Unknown CLI flag: " + args[i]);
            }
        }

        ObservationRecord.Sink sink = new ObservationRecord.Sink(outputPath);
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("mode", mode);
        summary.put("runId", runId);
        summary.put("attempt", attempt);

        switch (mode) {
            case "sr-p10" -> {
                List<String> checks = ReplayStateMachine.runDeterministicVerification();
                emitSummaryObservation(sink, runId, attempt, "SR-P10", "deterministic", checks.size());
                summary.put("ok", true);
                summary.put("checks", checks);
            }
            case "sr-p12" -> {
                List<String> checks = NegativeControls.runAllNegativeControls();
                emitSummaryObservation(sink, runId, attempt, "SR-P12", "negative-controls", checks.size());
                summary.put("ok", true);
                summary.put("checks", checks);
            }
            case "self-verify" -> {
                List<String> p10 = ReplayStateMachine.runDeterministicVerification();
                List<String> p12 = NegativeControls.runAllNegativeControls();
                emitSummaryObservation(sink, runId, attempt, "SR-P10", "deterministic", p10.size());
                emitSummaryObservation(sink, runId, attempt, "SR-P12", "negative-controls", p12.size());
                summary.put("ok", true);
                summary.put("srP10Checks", p10.size());
                summary.put("srP12Checks", p12.size());
            }
            case "live" -> {
                if (baseUrl == null) {
                    throw new IllegalArgumentException("--base-url is required for --mode live");
                }
                SSLContext ssl = LoopbackTls.createClientSslContext(caCert);
                RawProbes probes = new RawProbes(baseUrl, ssl, controlToken, sink, runId, attempt, profile);
                List<RawProbes.ProbeReport> reports = probes.runAllLiveProbes();
                List<Map<String, Object>> reportMaps = new ArrayList<>();
                int totalChecks = 0;
                for (RawProbes.ProbeReport r : reports) {
                    totalChecks += r.checksExecuted();
                    reportMaps.add(Map.of(
                        "suite", r.suite(),
                        "passed", r.passed(),
                        "checksExecuted", r.checksExecuted(),
                        "details", r.details()));
                }
                summary.put("ok", true);
                summary.put("totalChecks", totalChecks);
                summary.put("suites", reportMaps);
            }
            default -> throw new IllegalArgumentException("Unsupported --mode: " + mode);
        }

        summary.put("observationCount", sink.records().size());
        summary.put("observationStreamSha256", sink.streamSha256Hex());
        System.out.println(RawJson.stringify(summary));
    }

    /**
     * Emits one summary observation record into the sink for deterministic self-verification runs.
     *
     * @param sink observation sink
     * @param runId run identifier
     * @param attempt attempt identifier
     * @param caseId case identifier
     * @param variant scenario variant
     * @param checkCount number of checks verified
     */
    private static void emitSummaryObservation(
            ObservationRecord.Sink sink,
            String runId,
            String attempt,
            String caseId,
            String variant,
            int checkCount) {
        sink.emit(ObservationRecord.builder(runId, attempt, caseId, variant)
            .source("raw-self-verify")
            .step("verify")
            .processRole("raw-peer")
            .profile("deterministic")
            .transport("local")
            .encoding("both")
            .direction("local")
            .event("self_verify_passed")
            .ordinal((long) checkCount)
            .outcome("pass")
            .dispatchCount(checkCount)
            .resourceDelta(0L)
            .elapsedNanos(sink.elapsedNanos())
            .build());
    }

    /**
     * Extracts the value following a CLI flag.
     *
     * @param args CLI arguments
     * @param index value index
     * @param flag option flag name
     * @return argument value
     */
    private static String requireValue(String[] args, int index, String flag) {
        if (index >= args.length) {
            throw new IllegalArgumentException("Missing value for " + flag);
        }
        return args[index];
    }
}
