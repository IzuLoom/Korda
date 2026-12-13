package io.github.izuloom.korda.mxc.tests;

import static acceptance.parity.Observations.require;

import acceptance.parity.Observations;
import acceptance.parity.PolicyCorpus;
import acceptance.performance.PerformanceProbe;
import io.github.izuloom.korda.mxc.*;
import io.github.izuloom.korda.mxc.internal.async.HandlelessCall;
import io.github.izuloom.korda.mxc.internal.lifetime.ClientLifetime;
import io.github.izuloom.korda.mxc.internal.lifetime.ResourceCounters;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.LinkedHashMap;
import java.util.function.BooleanSupplier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Separately classified native fixture and genuinely isolated cleanup experiments. */
public final class RetentionProbe {
    private static final Duration LIMIT = Duration.ofSeconds(30);
    /** Prevents construction of the standalone resource retention probe. */
    private RetentionProbe() {}

    private static final byte[] INPUT = new byte[64 * 1024];

    /** Tracks native fixture allocation and cleanup across repeated cancellation tests. */
    private static final class FixtureCounts {
        long allocations;
        long destructions;
    }

    /** Polls the specified condition within the test's thirty second resource recovery budget. */
    private static void awaitCondition(BooleanSupplier ready, String message) throws InterruptedException {
        long deadline = System.nanoTime() + LIMIT.toNanos();
        while (!ready.getAsBoolean()) {
            if (System.nanoTime() >= deadline) throw new AssertionError(message);
            Thread.sleep(1);
        }
    }

    /**
     * Races observation cancellation or client close against a controlled blocked native call and measures
     * its release.
     */
    private static long[] fixture(boolean cancel, FixtureCounts counts) throws Exception {
        ClientLifetime lifetime = new ClientLifetime(1);
        var borrow = new AtomicReference<MemorySegment>();
        long start = System.nanoTime();
        long observation;
        try (NativeLifetimeFixture nativeCall = new NativeLifetimeFixture()) {
            counts.allocations++;
            var owner = new HandlelessCall<Integer>(lifetime, arena -> {
                var borrowed = arena.allocate(ValueLayout.JAVA_INT);
                borrowed.set(ValueLayout.JAVA_INT, 0, 42);
                borrow.set(borrowed);
                return nativeCall.block(borrowed);
            });
            if (!cancel) nativeCall.release();
            owner.start();
            try {
                if (cancel) {
                    awaitCondition(() -> nativeCall.calls() == 1, "Native fixture did not enter its blocked downcall");
                    start = System.nanoTime();
                    require(owner.operation().cancel() == CancellationDisposition.ACCEPTED, "Fixture cancellation lost");
                    try { owner.operation().await(LIMIT); throw new AssertionError("Expected cancelled observation"); }
                    catch (CancellationException expected) { /* Native owner remains blocked. */ }
                    observation = System.nanoTime() - start;
                    require(lifetime.activeAdmissions() == 1 && borrow.get().scope().isAlive()
                            && nativeCall.observed() == 0, "Cancellation released or completed a live native borrow");
                } else {
                    require(owner.operation().await(LIMIT) == 42, "Native fixture result was not delivered");
                    observation = System.nanoTime() - start;
                }
            } finally {
                nativeCall.release();
                require(owner.operation().cleanup().toCompletableFuture().get(30, TimeUnit.SECONDS).succeeded(),
                        "Actual native-fixture cleanup failed");
            }
            require(nativeCall.calls() == 1 && nativeCall.observed() == 42 && !borrow.get().scope().isAlive(),
                    "Native fixture or confined Arena did not complete its lifecycle");
            require(lifetime.closeAsync().toCompletableFuture().get(30, TimeUnit.SECONDS).succeeded()
                    && lifetime.activeAdmissions() == 0, "Fixture retained an admission");
        }
        // NativeLifetimeFixture.close() has now returned from the checked native destroy call.
        counts.destructions++;
        return new long[]{observation, System.nanoTime() - start};
    }

    /**
     * Exercises the selected close and IO ordering against a real workload and measures observation and
     * cleanup.
     */
    private static long[] race(Mxc client, PolicyCorpus policy, String placement, int capacity) throws Exception {
        var request = switch (placement) {
            case "blocked-input" -> policy.workload("sleep 30000");
            case "blocked-output" -> policy.workload("emit 16777216 stderr");
            // The descendant signals through the inherited endpoint. Its parent then
            // keeps the sandbox alive with its own stdout/stderr copies closed.
            case "descendant" -> policy.request("/bin/sh -c " + PolicyCorpus.quote(
                    "(printf 'descendant\\n'; exec /bin/sleep 30) & exec 1>&- 2>&-; wait"));
            default -> throw new IllegalArgumentException("Unknown race " + placement);
        };
        var streamFailure = new AtomicReference<Throwable>();
        Thread participant = null;
        try (MxcProcess child = client.spawn(request)) {
            if (placement.equals("blocked-input")) {
                var input = child.stdin().orElseThrow();
                participant = Thread.ofVirtual().start(() -> {
                    try {
                        while (!Thread.currentThread().isInterrupted()) input.write(INPUT);
                    } catch (IOException closed) { /* Expected when the child closes. */ }
                    catch (Throwable unknown) { streamFailure.set(unknown); }
                });
                Thread writer = participant;
                awaitCondition(() -> writer.getState() == Thread.State.WAITING
                        && ResourceCounters.snapshot().queuedBytes() == capacity,
                        "Stdin writer did not block with its complete endpoint queue full");
            } else {
                var stdout = child.stdout().orElseThrow();
                var stderr = child.stderr().orElseThrow();
                if (placement.equals("descendant")) {
                    var marker = stdout.readNBytes(11);
                    require(new String(marker, java.nio.charset.StandardCharsets.US_ASCII).equals("descendant\n"),
                            "The direct child did not create the endpoint-holding descendant");
                }
                participant = Thread.ofVirtual().start(() -> {
                    try { require(stdout.read() == -1, "Unexpected byte in the empty stdout stream"); }
                    catch (IOException closed) { /* Expected when the child closes. */ }
                    catch (Throwable unknown) { streamFailure.set(unknown); }
                });
                Thread reader = participant;
                if (placement.equals("blocked-output")) {
                    awaitCondition(() -> reader.getState() == Thread.State.WAITING
                            && ResourceCounters.snapshot().queuedBytes() == capacity,
                            "Stdout reader did not block while the child's stderr queue was full");
                    require(stderr.available() == capacity, "Queued bytes did not belong to child stderr");
                } else {
                    awaitCondition(() -> reader.getState() == Thread.State.WAITING,
                            "Descendant did not hold the inherited stdout endpoint open");
                }
            }
            if (!placement.equals("descendant")) {
                require(child.poll().isEmpty(), "The blocked workload exited before the cancellation placement");
            }
            var observer = child.waitForAsync();
            long start = System.nanoTime();
            CancellationDisposition disposition = observer.cancel();
            if (disposition == CancellationDisposition.ACCEPTED) {
                try { observer.await(LIMIT); throw new AssertionError("Expected cancelled wait"); }
                catch (CancellationException expected) { /* Stream owner remains separate. */ }
            } else {
                require(placement.equals("descendant") && observer.await(LIMIT).succeeded(), "Unexpected losing cancellation");
            }
            long observation = System.nanoTime() - start;
            var cleanup = child.closeAsync().toCompletableFuture().get(30, TimeUnit.SECONDS);
            require(cleanup.succeeded(), "Physical cleanup failed for " + placement + ": "
                    + cleanup.failures().stream().map(failure -> failure.code() + " " + failure.message()).toList());
            long physical = System.nanoTime() - start;
            participant.join(LIMIT);
            require(!participant.isAlive() && streamFailure.get() == null, "IO participant survived cleanup or failed");
            return new long[]{observation, physical};
        } finally {
            if (participant != null && participant.isAlive()) {
                participant.interrupt();
                participant.join(LIMIT);
                require(!participant.isAlive(), "IO participant retained after cleanup");
            }
        }
    }

    /** Collects OS and SDK resource counts used to detect retention after repeated workloads. */
    private static Map<String, Long> resources() throws Exception {
        Map<String, Long> result = new LinkedHashMap<>(PerformanceProbe.snapshot());
        var sdk = ResourceCounters.snapshot();
        result.put("liveHandles", sdk.liveHandles());
        result.put("liveDescriptors", sdk.liveDescriptors());
        result.put("controlOwners", sdk.controlOwners());
        result.put("ioOwners", sdk.ioOwners());
        result.put("queuedBytes", sdk.queuedBytes());
        result.put("endpointBufferBytes", sdk.endpointBufferBytes());
        result.put("handlesAcquired", sdk.handlesAcquired());
        result.put("handlesReleased", sdk.handlesReleased());
        return result;
    }

    /** Waits for owners, handles and descriptors to return to the expected limits. */
    private static Map<String, Long> quiescent(long descriptorLimit) throws Exception {
        // A successful close may publish just before its owner thread returns. Sample
        // the actual OS threads and process descriptors after that return.
        long deadline = System.nanoTime() + LIMIT.toNanos();
        Map<String, Long> now;
        do {
            now = resources();
            if (now.get("owners") == 0 && now.get("ptyBridges") == 0 && now.get("fds") <= descriptorLimit
                    && now.get("liveHandles") == 0 && now.get("liveDescriptors") == 0
                    && now.get("controlOwners") == 0 && now.get("ioOwners") == 0
                    && now.get("queuedBytes") == 0 && now.get("endpointBufferBytes") == 0) return now;
            Thread.sleep(10);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("Resources remained after physical cleanup and quiescence: " + now);
    }

    /** Runs repeated resource retention scenarios and records their timings and observed counts. */
    public static void run(String[] args) throws Exception {
        var policy = new PolicyCorpus(Path.of(args[1]), Path.of(args[2]), args[3]);
        String placement = args[4];
        int iterations = Integer.parseInt(args[5]);
        var options = ClientOptions.defaults();
        try (Mxc client = Mxc.create(options)) {
            Map<String, Long> before = null;
            var counts = new FixtureCounts();
            for (int i = -1; i < iterations; i++) {
                if (i == 0) { System.gc(); before = quiescent(Long.MAX_VALUE); counts = new FixtureCounts(); }
                long[] times = placement.startsWith("fixture") ? fixture(placement.equals("fixture-cancel"), counts)
                        : race(client, policy, placement, options.streamBufferBytes());
                if (i >= 0) System.out.println("SAMPLE " + Observations.value(Map.of(
                        "observationNanos", times[0], "latencyNanos", times[1])).toJson());
                else System.out.println("VERIFIED_WARMUP");
            }
            require(client.closeAsync().toCompletableFuture().get(30, TimeUnit.SECONDS).succeeded(), "Retained client");
            System.gc();
            var after = quiescent(before.get("fds"));
            require(counts.allocations == counts.destructions
                    && (!placement.startsWith("fixture") || counts.destructions == iterations),
                    "Created and confirmed destroyed C fixtures differ");
            after.put("fixtureAllocations", counts.allocations);
            after.put("fixtureDestructions", counts.destructions);
            require(after.get("handlesReleased") - before.get("handlesReleased")
                        == after.get("handlesAcquired") - before.get("handlesAcquired"), "SDK retention: " + after);
            System.out.println("QUIESCENT " + Observations.value(Map.of("before", before, "after", after)).toJson());
        }
    }
}
