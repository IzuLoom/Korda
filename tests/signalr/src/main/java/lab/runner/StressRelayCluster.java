package lab.runner;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import lab.bootstrap.JsonStrict;
import lab.bootstrap.ProcessLauncher;
import lab.bootstrap.RoleChallenge;

/**
 * Manages a cluster of isolated {@code LoopbackRelayCli} processes fronting one loopback host during SR-C06
 * sustained stress execution so every connection slot owns independent fault rules, barriers, and event queues.
 */
public final class StressRelayCluster implements AutoCloseable {
    /** HTTP header authenticating private relay control requests. */
    private static final String CONTROL_TOKEN_HEADER = "X-Relay-Control-Token";
    /** Cryptographic source for per-relay nonces and control tokens. */
    private static final SecureRandom RANDOM = new SecureRandom();
    /** Lowercase hexadecimal encoder. */
    private static final HexFormat LOWER_HEX = HexFormat.of();
    /** Maximum concurrent relay launches during cluster startup to avoid CPU spikes on small runners. */
    private static final int LAUNCH_PARALLELISM = 4;

    /** Shared HTTP client used for control-plane status checks and graceful shutdowns. */
    private final HttpClient http;
    /** Immutable ordered list of managed relay slots. */
    private final List<ManagedSlot> managedSlots;
    /** Guard ensuring shutdown runs at most once. */
    private boolean closed;

    /**
     * Stores already-verified running relay slots.
     *
     * @param http shared HTTP client for loopback control calls
     * @param managedSlots started relay slots indexed {@code 0 .. slotCount - 1}
     */
    private StressRelayCluster(HttpClient http, List<ManagedSlot> managedSlots) {
        this.http = http;
        this.managedSlots = List.copyOf(managedSlots);
    }

    /**
     * Public metadata describing one isolated loopback relay slot without exposing its raw secret token.
     *
     * @param slot zero-based slot index
     * @param pid operating system PID of the relay process
     * @param relayUri loopback data-plane relay URI ({@code http://127.0.0.1:<port>})
     * @param controlUri loopback control-plane URI ({@code http://127.0.0.1:<port>})
     * @param controlTokenFile path to the private token file holding {@code X-Relay-Control-Token}
     */
    public record SlotDescriptor(
            int slot,
            long pid,
            String relayUri,
            String controlUri,
            Path controlTokenFile) {}

    /**
     * Aggregated point-in-time control status across all slots in this cluster.
     *
     * @param slotCount number of slots in the cluster
     * @param activeEpochs summed active TCP epochs across all relays
     * @param totalEpochs summed historical TCP epochs across all relays
     * @param totalWsEpochs summed WebSocket upgrade epochs across all relays
     * @param ruleCount summed currently armed rules across all relays
     * @param eventCount summed retained relay events across all relays
     */
    public record ClusterStatus(
            int slotCount,
            long activeEpochs,
            long totalEpochs,
            long totalWsEpochs,
            long ruleCount,
            long eventCount) {}

    /**
     * Internal pairing of one spawned relay process, its public descriptor, and its in-memory control secret.
     *
     * @param descriptor public slot descriptor
     * @param process managed OS process handle
     * @param controlToken secret header value matching {@code descriptor.controlTokenFile()}
     */
    private record ManagedSlot(
            SlotDescriptor descriptor,
            ProcessLauncher.ManagedProcess process,
            String controlToken) {}

    /**
     * Launches {@code slotCount} isolated {@code LoopbackRelayCli} processes bound to {@code 127.0.0.1:0},
     * verifies each readiness JSON payload against its spawned PID, nonce, role, profile, challenge, and loopback
     * URIs, and returns the live cluster handle.
     *
     * @param rawClassesDir directory containing compiled {@code lab.raw.LoopbackRelayCli} classes
     * @param upstreamUri validated loopback upstream HTTP URI
     * @param clusterDir private writable directory holding per-slot logs and secret files
     * @param slotCount positive number of isolated relay slots to spawn
     * @param baseEnv isolated process environment passed to each relay JVM
     * @return verified running relay cluster
     * @throws IOException if directory creation, spawning, or readiness verification fails
     */
    public static StressRelayCluster start(
            Path rawClassesDir,
            URI upstreamUri,
            Path clusterDir,
            int slotCount,
            Map<String, String> baseEnv) throws IOException {
        Objects.requireNonNull(rawClassesDir, "rawClassesDir");
        Objects.requireNonNull(upstreamUri, "upstreamUri");
        Objects.requireNonNull(clusterDir, "clusterDir");
        Objects.requireNonNull(baseEnv, "baseEnv");
        if (slotCount < 1) {
            throw new IllegalArgumentException("slotCount must be positive: " + slotCount);
        }
        requireLoopbackHttpUri(upstreamUri);
        Files.createDirectories(clusterDir);

        HttpClient http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
        ManagedSlot[] slots = new ManagedSlot[slotCount];
        ExecutorService starter = Executors.newFixedThreadPool(Math.min(LAUNCH_PARALLELISM, slotCount));
        List<CompletableFuture<Void>> futures = new ArrayList<>(slotCount);
        try {
            for (int i = 0; i < slotCount; i++) {
                final int slotIndex = i;
                futures.add(CompletableFuture.runAsync(() -> {
                    try {
                        slots[slotIndex] = startSingleSlot(rawClassesDir, upstreamUri, clusterDir, slotIndex, baseEnv);
                    } catch (Exception ex) {
                        throw new IllegalStateException("Failed to start relay slot " + slotIndex, ex);
                    }
                }, starter));
            }
            CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).join();
            List<ManagedSlot> ordered = new ArrayList<>(slotCount);
            for (ManagedSlot slot : slots) {
                ordered.add(Objects.requireNonNull(slot, "missing relay slot"));
            }
            return new StressRelayCluster(http, ordered);
        } catch (RuntimeException ex) {
            for (ManagedSlot slot : slots) {
                if (slot != null) {
                    slot.process().close();
                }
            }
            http.close();
            throw ex;
        } finally {
            starter.shutdownNow();
        }
    }

    /**
     * Returns immutable public metadata for every relay slot in index order.
     *
     * @return ordered slot descriptors
     */
    public List<SlotDescriptor> slots() {
        return managedSlots.stream().map(ManagedSlot::descriptor).toList();
    }

    /**
     * Writes the slot configuration JSON array consumed by the external .NET stress driver.
     * Each entry carries {@code slot}, {@code pid}, {@code relayUri}, {@code controlUri}, and
     * {@code controlTokenFile}, never embedding secret token contents.
     *
     * @param outputFile destination JSON file path
     * @throws IOException if writing the configuration fails
     */
    public void writeSlotConfig(Path outputFile) throws IOException {
        Objects.requireNonNull(outputFile, "outputFile");
        if (outputFile.getParent() != null) {
            Files.createDirectories(outputFile.getParent());
        }
        List<Map<String, Object>> entries = new ArrayList<>(managedSlots.size());
        for (ManagedSlot ms : managedSlots) {
            SlotDescriptor d = ms.descriptor();
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("slot", d.slot());
            item.put("pid", d.pid());
            item.put("relayUri", d.relayUri());
            item.put("controlUri", d.controlUri());
            item.put("controlTokenFile", d.controlTokenFile().toString());
            entries.add(item);
        }
        Files.writeString(outputFile, JsonStrict.stringify(entries) + "\n", StandardCharsets.UTF_8);
    }

    /**
     * Queries {@code GET /__relay/status} for one slot.
     *
     * @param slot zero-based slot index
     * @return parsed status JSON map
     * @throws IOException if the HTTP control request fails
     * @throws InterruptedException if interrupted while awaiting the response
     */
    public Map<String, Object> slotStatus(int slot) throws IOException, InterruptedException {
        ManagedSlot ms = managedSlots.get(slot);
        return getControlJson(ms, "/__relay/status");
    }

    /**
     * Aggregates live {@code /__relay/status} counters across every slot in the cluster without clearing events
     * or disturbing active rules.
     *
     * @return aggregated cluster status snapshot
     * @throws IOException if any slot status call fails
     * @throws InterruptedException if interrupted while querying slots
     */
    public ClusterStatus sampleStatus() throws IOException, InterruptedException {
        long active = 0L;
        long total = 0L;
        long wsTotal = 0L;
        long rules = 0L;
        long events = 0L;
        for (ManagedSlot ms : managedSlots) {
            Map<String, Object> status = getControlJson(ms, "/__relay/status");
            active += readLong(status, "activeEpochs");
            total += readLong(status, "totalEpochs");
            wsTotal += readLong(status, "totalWsEpochs");
            rules += readLong(status, "ruleCount");
            events += readLong(status, "eventCount");
        }
        return new ClusterStatus(managedSlots.size(), active, total, wsTotal, rules, events);
    }

    /**
     * Verifies fail-closed rule hit accounting on every slot via {@code POST /__relay/verify}.
     *
     * @throws IOException if any HTTP call fails
     * @throws InterruptedException if interrupted while verifying slots
     */
    public void verifyAllRulesHit() throws IOException, InterruptedException {
        for (ManagedSlot ms : managedSlots) {
            HttpResponse<String> resp = http.send(
                    HttpRequest.newBuilder(URI.create(ms.descriptor().controlUri() + "/__relay/verify"))
                            .timeout(Duration.ofSeconds(10))
                            .header(CONTROL_TOKEN_HEADER, ms.controlToken())
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString("{}", StandardCharsets.UTF_8))
                            .build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() != 200) {
                throw new IllegalStateException(
                        "Relay slot " + ms.descriptor().slot() + " failed rule verification (HTTP "
                                + resp.statusCode() + "): " + resp.body());
            }
        }
    }

    /**
     * Gracefully shuts down every relay via {@code POST /__relay/shutdown} and asserts every child process exits
     * with status 0 within {@link ProcessLauncher#STOP_DEADLINE} (10 seconds).
     *
     * @throws IOException if shutdown signaling fails
     * @throws InterruptedException if interrupted while waiting for exit
     */
    public void shutdownAllAndVerifyExit() throws IOException, InterruptedException {
        if (closed) {
            return;
        }
        closed = true;
        List<String> failures = new ArrayList<>();
        try {
            List<CompletableFuture<Void>> stops = new ArrayList<>(managedSlots.size());
            ExecutorService stopPool = Executors.newVirtualThreadPerTaskExecutor();
            try {
                for (ManagedSlot ms : managedSlots) {
                    stops.add(CompletableFuture.runAsync(() -> {
                        try {
                            requestGracefulShutdown(ms);
                            int rc = ms.process().awaitExitOrKill(ProcessLauncher.STOP_DEADLINE);
                            if (rc != 0) {
                                synchronized (failures) {
                                    failures.add("slot " + ms.descriptor().slot() + " exited with code " + rc);
                                }
                            }
                        } catch (Exception ex) {
                            synchronized (failures) {
                                failures.add("slot " + ms.descriptor().slot() + " shutdown error: " + ex.getMessage());
                            }
                        } finally {
                            ms.process().close();
                        }
                    }, stopPool));
                }
                CompletableFuture.allOf(stops.toArray(CompletableFuture[]::new)).join();
            } finally {
                stopPool.shutdownNow();
            }
        } finally {
            http.close();
        }
        if (!failures.isEmpty()) {
            throw new IllegalStateException("One or more stress relays failed clean shutdown: " + failures);
        }
    }

    /** Best-effort graceful shutdown and guaranteed process-tree reaping for try-with-resources cleanup. */
    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        try {
            for (ManagedSlot ms : managedSlots) {
                try {
                    requestGracefulShutdown(ms);
                    ms.process().awaitExitOrKill(ProcessLauncher.STOP_DEADLINE);
                } catch (Exception ignored) {
                    // Fall back to forced tree cleanup in finally.
                } finally {
                    ms.process().close();
                }
            }
        } finally {
            http.close();
        }
    }

    /**
     * Spawns one bounded-heap {@code LoopbackRelayCli} process and verifies its readiness JSON payload.
     *
     * @param rawClassesDir compiled {@code lab.raw} classes directory
     * @param upstreamUri loopback upstream target URI
     * @param clusterDir cluster root directory
     * @param slotIndex zero-based slot index
     * @param baseEnv isolated process environment
     * @return verified running slot handle
     * @throws IOException if spawning or reading logs fails
     * @throws InterruptedException if interrupted while awaiting readiness
     */
    private static ManagedSlot startSingleSlot(
            Path rawClassesDir,
            URI upstreamUri,
            Path clusterDir,
            int slotIndex,
            Map<String, String> baseEnv) throws IOException, InterruptedException {
        Path slotDir = clusterDir.resolve(String.format("slot-%02d", slotIndex));
        Files.createDirectories(slotDir);
        String runNonce = randomHex(16);
        String challenge = RoleChallenge.generateChallengeHex();
        String controlToken = randomHex(32);
        Path tokenFile = slotDir.resolve("relay.secret");
        Files.writeString(tokenFile, controlToken, StandardCharsets.UTF_8);

        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        List<String> cmd = List.of(
                javaBin,
                "-Xmx128m",
                "-XX:+UseSerialGC",
                "-XX:TieredStopAtLevel=1",
                "-cp", rawClassesDir.toString(),
                "lab.raw.LoopbackRelayCli",
                "--upstream", upstreamUri.toString(),
                "--control-token-file", tokenFile.toString(),
                "--run-nonce", runNonce,
                "--challenge", challenge);
        Map<String, String> env = new LinkedHashMap<>(baseEnv);
        env.put("TMPDIR", slotDir.toString());
        env.put("HOME", slotDir.toString());
        Path stdoutLog = slotDir.resolve("stdout.log");
        Path stderrLog = slotDir.resolve("stderr.log");
        ProcessLauncher.ManagedProcess proc = ProcessLauncher.launch(
                new ProcessLauncher.LaunchSpec(cmd, slotDir, env, false, stdoutLog, stderrLog));
        try {
            String line = awaitReadinessLine(proc, stdoutLog, ProcessLauncher.READINESS_DEADLINE);
            Map<String, Object> obj = JsonStrict.parseObject(line);
            verifyRelayReadiness(obj, runNonce, proc.pid(), challenge);
            String relayUri = requireLoopbackHttpUri(URI.create((String) obj.get("uri"))).toString();
            String controlUri = requireLoopbackHttpUri(URI.create((String) obj.get("controlUri"))).toString();
            SlotDescriptor descriptor = new SlotDescriptor(slotIndex, proc.pid(), relayUri, controlUri, tokenFile);
            return new ManagedSlot(descriptor, proc, controlToken);
        } catch (Exception ex) {
            proc.close();
            throw ex;
        }
    }

    /**
     * Verifies the parsed readiness JSON emitted by {@code LoopbackRelayCli}.
     *
     * @param obj parsed readiness JSON object
     * @param expectedNonce expected run nonce
     * @param expectedPid actual spawned OS PID
     * @param expectedChallenge expected 128-bit hex challenge
     */
    private static void verifyRelayReadiness(
            Map<String, Object> obj,
            String expectedNonce,
            long expectedPid,
            String expectedChallenge) {
        if (!expectedNonce.equals(obj.get("runNonce"))) {
            throw new IllegalStateException("Relay readiness runNonce mismatch");
        }
        if (!Long.valueOf(expectedPid).equals(obj.get("pid"))) {
            throw new IllegalStateException("Relay readiness PID mismatch");
        }
        if (!"loopback-relay".equals(obj.get("role"))) {
            throw new IllegalStateException("Relay readiness role mismatch");
        }
        if (!"tcp-http-ws".equals(obj.get("profile"))) {
            throw new IllegalStateException("Relay readiness profile mismatch");
        }
        if (!expectedChallenge.equals(obj.get("challenge"))) {
            throw new IllegalStateException("Relay readiness challenge mismatch");
        }
        if (!(obj.get("uri") instanceof String) || !(obj.get("controlUri") instanceof String)) {
            throw new IllegalStateException("Relay readiness missing uri or controlUri");
        }
    }

    /**
     * Polls {@code stdoutLog} until the single readiness JSON line appears or the process exits prematurely.
     *
     * @param proc running relay process
     * @param stdoutLog stdout log file path
     * @param deadline monotonic readiness deadline
     * @return first non-empty stdout line
     * @throws IOException if reading the log file fails
     * @throws InterruptedException if interrupted while polling
     */
    private static String awaitReadinessLine(
            ProcessLauncher.ManagedProcess proc,
            Path stdoutLog,
            Duration deadline) throws IOException, InterruptedException {
        long endNanos = System.nanoTime() + deadline.toNanos();
        while (System.nanoTime() < endNanos) {
            if (Files.exists(stdoutLog)) {
                String content = Files.readString(stdoutLog, StandardCharsets.UTF_8);
                int nl = content.indexOf('\n');
                if (nl >= 0) {
                    return content.substring(0, nl).trim();
                }
            }
            if (!proc.handle().isAlive()) {
                throw new IllegalStateException("LoopbackRelayCli exited before readiness:\n" + proc.readStderr());
            }
            TimeUnit.MILLISECONDS.sleep(25);
        }
        throw new IllegalStateException("Timed out waiting for LoopbackRelayCli readiness:\n" + proc.readStderr());
    }

    /**
     * Sends an authenticated GET request to a relay control route and parses the JSON object response.
     *
     * @param ms managed relay slot
     * @param path control path starting with {@code /__relay/}
     * @return parsed JSON object map
     * @throws IOException if HTTP communication fails
     * @throws InterruptedException if interrupted while waiting
     */
    private Map<String, Object> getControlJson(ManagedSlot ms, String path) throws IOException, InterruptedException {
        HttpResponse<String> resp = http.send(
                HttpRequest.newBuilder(URI.create(ms.descriptor().controlUri() + path))
                        .timeout(Duration.ofSeconds(10))
                        .header(CONTROL_TOKEN_HEADER, ms.controlToken())
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() != 200) {
            throw new IllegalStateException("GET " + path + " on relay slot " + ms.descriptor().slot()
                    + " failed with HTTP " + resp.statusCode());
        }
        return JsonStrict.parseObject(resp.body());
    }

    /**
     * Posts {@code /__relay/shutdown} to one relay slot without failing on races if it is already closing.
     *
     * @param ms managed relay slot
     * @throws IOException if sending the request fails
     * @throws InterruptedException if interrupted while sending
     */
    private void requestGracefulShutdown(ManagedSlot ms) throws IOException, InterruptedException {
        HttpResponse<String> resp = http.send(
                HttpRequest.newBuilder(URI.create(ms.descriptor().controlUri() + "/__relay/shutdown"))
                        .timeout(Duration.ofSeconds(5))
                        .header(CONTROL_TOKEN_HEADER, ms.controlToken())
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{}", StandardCharsets.UTF_8))
                        .build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() != 200) {
            throw new IllegalStateException("POST /__relay/shutdown on slot " + ms.descriptor().slot()
                    + " returned HTTP " + resp.statusCode());
        }
    }

    /**
     * Validates that a URI uses {@code http} or {@code https} and targets a loopback literal.
     *
     * @param uri URI to check
     * @return the validated URI
     */
    private static URI requireLoopbackHttpUri(URI uri) {
        String scheme = uri.getScheme();
        String host = uri.getHost();
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new IllegalArgumentException("Expected http/https loopback URI, got scheme: " + scheme);
        }
        if (!"127.0.0.1".equals(host) && !"localhost".equals(host) && !"::1".equals(host) && !"[::1]".equals(host)) {
            throw new IllegalArgumentException("Refusing non-loopback relay URI host: " + host);
        }
        return uri;
    }

    /**
     * Extracts a non-negative integer JSON value as a {@code long}.
     *
     * @param map parsed JSON map
     * @param key field name
     * @return integer value
     */
    private static long readLong(Map<String, Object> map, String key) {
        Object value = map.get(key);
        if (value instanceof Number n) {
            return n.longValue();
        }
        throw new IllegalStateException("Missing numeric field '" + key + "' in relay status");
    }

    /**
     * Encodes {@code byteCount} cryptographically random bytes as lowercase hexadecimal.
     *
     * @param byteCount random byte count
     * @return lowercase hex string
     */
    private static String randomHex(int byteCount) {
        byte[] bytes = new byte[byteCount];
        RANDOM.nextBytes(bytes);
        return LOWER_HEX.formatHex(bytes);
    }
}
