package lab.suite;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lab.runner.AcceptanceMatrix;
import lab.runner.StressVerdictEvaluator;
import lab.runner.StressVerdictEvaluator.DefectCode;
import lab.runner.StressVerdictEvaluator.LatencyStats;
import lab.runner.StressVerdictEvaluator.RecipientObservation;
import lab.runner.StressVerdictEvaluator.StressReport;
import lab.runner.StressVerdictEvaluator.WindowSample;
import org.junit.jupiter.api.Test;

/** Independent SR-C06 regressions for incomplete workload and resource observations. */
final class StressEvidenceTest {
    /** Creates a stateless set of synthetic stress verdict checks. */
    StressEvidenceTest() {}

    /** A completed operation cannot disappear from either the time windows or the per-pair samples. */
    @Test
    void rejectsMissingScheduledOperation() {
        assertEquals(DefectCode.NONE, verdict(12_000L, 14_400L, 100_000L));
        assertEquals(DefectCode.MISSED_SCHEDULE_OR_TIMEOUT, verdict(11_999L, 14_400L, 100_000L));
        assertEquals(DefectCode.MISSING_LATENCY_PERCENTILES, verdict(12_000L, 14_399L, 100_000L));
    }

    /** A failed heap observation cannot count as a measured zero-byte heap. */
    @Test
    void rejectsUnavailableHeapMeasurement() {
        assertEquals(DefectCode.BOUNDED_RESOURCE_VIOLATION, verdict(12_000L, 14_400L, 0L));
    }

    /** Missing telemetry and wrong poll slots must fail even if the aggregate counts still match. */
    @Test
    void rechecksRawObservationsAndEachFault() {
        List<Map<String, Object>> samples = new ArrayList<>();
        for (int interval = 0; interval < 390; interval++) {
            Map<String, Object> sample = new LinkedHashMap<>();
            sample.put("elapsedSeconds", interval * 10L + 5L);
            sample.put("phase", interval < 30 ? "warmup" : "sustained");
            sample.put("window", interval < 30 ? "W0" : "W" + (1 + (interval - 30) / 60));
            sample.put("activeConnections", 20L);
            for (String key : List.of("inFlightPeak", "pendingGroupBytesPeak", "procFdCount", "procThreads",
                    "procVmRssBytes", "procCpuTicks", "outstandingGroupDeliveries", "heapBytes")) {
                sample.put(key, 10L);
            }
            samples.add(sample);
        }
        Map<String, Map<String, Object>> resources = StressQualificationSuiteTest.aggregateWindowResources(samples, false);
        assertThrows(IllegalArgumentException.class, () ->
                StressQualificationSuiteTest.aggregateWindowResources(samples.subList(1, 390), false));
        samples.set(50, samples.get(49));
        assertThrows(IllegalArgumentException.class, () ->
                StressQualificationSuiteTest.aggregateWindowResources(samples, false));

        List<Map<String, Long>> faults = new ArrayList<>();
        for (long i = 0; i < 60; i++) {
            faults.add(new LinkedHashMap<>(Map.of("minute", i + 1, "wsSlot", i % 8, "httpSlot", 12 + i % 8,
                    "wsHoldMs", 250L, "httpHoldMs", 500L, "completedAtMs", i * 60_000L + 20_000L)));
        }
        Map<String, Object> host = fullHost(resources, faults);
        StressVerdictEvaluator.verifyHostEvidence("mvc", host);
        faults.getFirst().put("httpSlot", 8L);
        assertThrows(IllegalArgumentException.class, () -> StressVerdictEvaluator.verifyHostEvidence("mvc", host));
        faults.getFirst().put("httpSlot", 12L);
        faults.getLast().put("httpHoldMs", 499L);
        assertThrows(IllegalArgumentException.class, () -> StressVerdictEvaluator.verifyHostEvidence("mvc", host));
        faults.getLast().put("httpHoldMs", 500L);
        resources.get("W3").put("heapSamples", 59L);
        assertThrows(IllegalArgumentException.class, () -> StressVerdictEvaluator.verifyHostEvidence("mvc", host));
    }

    /**
     * Creates one complete synthetic host with independently mutable measurement and injection records.
     *
     * @param resources six measured windows
     * @param faults one fault pair per minute
     * @return a host summary with exact schedule and delivery totals
     */
    private static Map<String, Object> fullHost(Map<String, Map<String, Object>> resources,
            List<Map<String, Long>> faults) {
        Map<String, Object> host = new LinkedHashMap<>();
        host.put("profile", "mvc");
        host.put("partial", false);
        host.put("failureSamples", List.of());
        host.put("warmupSeconds", 300L);
        host.put("sustainedSeconds", 3_600L);
        host.put("cyclesPerPair", 100L);
        host.put("cyclesTotal", 500L);
        host.put("telemetrySamples", 390L);
        host.put("opsBySlot", Collections.nCopies(20, 3_600L));
        host.put("deliveriesBySlot", Collections.nCopies(20, 3_900L));
        host.put("minWsHoldMs", 250L);
        host.put("minHttpStallMs", 500L);
        host.put("stopElapsedMs", 200L);
        for (String key : List.of("totalOpsAdmitted", "totalOpsCompleted", "groupExpected", "groupObserved")) {
            host.put(key, 78_000L);
        }
        for (String key : List.of("expectedWsCuts", "verifiedWsCuts", "relayFaultCuts", "expectedHttpStalls",
                "verifiedHttpStalls")) {
            host.put(key, 60L);
        }
        for (String key : List.of("groupMissing", "groupDuplicates", "groupCrossLeaks", "extraWsHandshakes",
                "pendingGroupBytes", "totalOpsFailed", "missedSchedules", "unexpectedReconnects",
                "wsLogicalIdMismatches", "finalActiveConnections")) {
            host.put(key, 0L);
        }
        Map<String, Object> pairs = new LinkedHashMap<>();
        for (String pair : AcceptanceMatrix.FORCED_PAIRS) {
            pairs.put(pair, Map.of("P50Ms", 1.0, "P95Ms", 2.0, "P99Ms", 3.0, "Count", 14_400L, "Failures", 0L));
        }
        Map<String, Object> windows = new LinkedHashMap<>();
        for (String key : resources.keySet()) {
            windows.put(key, Map.of("admitted", 12_000L, "completed", 12_000L, "failed", 0L));
        }
        host.put("injections", faults);
        host.put("pairLatencyStats", pairs);
        host.put("windows", windows);
        host.put("windowResources", resources);
        return host;
    }

    /**
     * Evaluates a full host workload with a single configurable window and transport.
     *
     * @param completed first window operation count
     * @param samples first pair latency count
     * @param heap first window heap bytes
     * @return the first rejected invariant or NONE
     */
    private static DefectCode verdict(long completed, long samples, long heap) {
        Map<String, Integer> cycles = new LinkedHashMap<>();
        Map<String, LatencyStats> latencies = new LinkedHashMap<>();
        for (String pair : AcceptanceMatrix.FORCED_PAIRS) {
            cycles.put(pair, 100);
            latencies.put(pair, new LatencyStats(1, 2, 3, latencies.isEmpty() ? samples : 14_400L, 0L));
        }
        List<WindowSample> windows = new ArrayList<>();
        for (int i = 1; i <= 6; i++) {
            long count = i == 1 ? completed : 12_000L;
            windows.add(new WindowSample(i, 10L, count, count, 12L, 640L, 20L, 50L,
                    i == 1 ? heap : 100_000L, 1_000_000L));
        }
        StressReport report = new StressReport(
                "mvc", false, 20, cycles, 5L, 60L, windows,
                60, 250L, true, 60, 500L, 0L, 0L, 0L,
                List.of(new RecipientObservation("pub", List.of("a", "b"), List.of("a", "b"))),
                latencies, 0L, 0L, 0, 500L, 0, true);
        return StressVerdictEvaluator.evaluate(report).defectCode();
    }
}
