package io.github.izuloom.korda.device;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.device.fixture.EchoCodecs;
import io.github.izuloom.korda.device.internal.ControlRules;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Contract tests for {@code DEV-D02} and {@code DEV-W01}: {@link Services} registration, duplicate
 * rejection, permanent freeze on {@link Services#manifest}, 64 vs 65 method limit, exact capability
 * matching, malformed payload rejection before handler and safe {@code INTERNAL} error translation.
 */
final class DevD02Test {
    /**
     * Verifies duplicate registration rejection, invoke-before-freeze rejection, register-after-freeze
     * rejection and exact typed echo dispatch producing {@code {"echo":"ok"}}.
     */
    @Test
    void freezesTableAndDispatchesExactCapabilityOnce() {
        Endpoint ep = new Endpoint("pc-2", "worker", "i-4");
        Method<String, String> echo = EchoCodecs.echoMethod(false, false);
        AtomicInteger calls = new AtomicInteger();

        Services services = new Services();
        assertThrows(NullPointerException.class, () -> services.register(echo, null));
        assertThrows(NullPointerException.class, () -> services.register(null, (ctx, in) -> CompletableFuture.completedFuture(in)));

        services.register(echo, (ctx, in) -> {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture(in);
        });
        // Duplicate tuple rejected regardless of codec instance
        Method<String, String> dup = new Method<>(
                "demo", "echo", 1, "demo.other", 8, true, true, EchoCodecs.inputCodec(), EchoCodecs.outputCodec());
        assertThrows(IllegalArgumentException.class,
                () -> services.register(dup, (ctx, in) -> CompletableFuture.completedFuture(in)));

        InvocationContext ctx = newContext(ep);
        byte[] okInput = "{\"text\":\"ok\"}".getBytes(StandardCharsets.UTF_8);
        assertThrows(IllegalStateException.class, () -> services.invoke(echo.capability(), ctx, okInput));

        Manifest m1 = services.manifest(ep, 1L);
        assertEquals(1, m1.methods().size());
        assertEquals(echo.capability(), m1.methods().get(0));
        // Repeated manifest calls reuse the same frozen table
        Manifest m2 = services.manifest(ep, 2L);
        assertEquals(m1.methods(), m2.methods());
        assertEquals(2L, m2.revision());

        // Registration after freeze fails and leaves manifest unchanged
        Method<String, String> another = new Method<>(
                "demo", "ping", 1, "demo.read", 1, false, false, EchoCodecs.inputCodec(), EchoCodecs.outputCodec());
        assertThrows(IllegalStateException.class,
                () -> services.register(another, (c, in) -> CompletableFuture.completedFuture(in)));
        assertEquals(1, services.manifest(ep, 3L).methods().size());

        byte[] output = services.invoke(echo.capability(), ctx, okInput).toCompletableFuture().join();
        assertEquals("{\"echo\":\"ok\"}", new String(output, StandardCharsets.UTF_8));
        assertEquals(1, calls.get());
    }

    /**
     * Verifies every individual capability field mismatch returns {@code UNSUPPORTED} before input
     * codec or handler invocation, malformed inputs return {@code INVALID_ARGUMENT} before handler,
     * and handler failures or null outputs return sanitized {@code INTERNAL}.
     */
    @Test
    void rejectsCapabilityMismatchesMalformedInputsAndTranslatesHandlerFaults() {
        Endpoint ep = new Endpoint("pc-2", "worker", "i-4");
        AtomicInteger decodeCalls = new AtomicInteger();
        AtomicInteger handlerCalls = new AtomicInteger();

        Codec<String> trackingInput = new Codec<>() {
            private final Codec<String> delegate = EchoCodecs.inputCodec();

            /** Returns schema identifier. */
            @Override
            public String schemaId() {
                return delegate.schemaId();
            }

            /** Encodes string value. */
            @Override
            public byte[] encode(String value) {
                return delegate.encode(value);
            }

            /** Tracks decode calls and delegates validation. */
            @Override
            public String decode(byte[] payload) {
                decodeCalls.incrementAndGet();
                return delegate.decode(payload);
            }
        };

        Method<String, String> echo = new Method<>(
                "demo", "echo", 1, "demo.read", 4, false, false, trackingInput, EchoCodecs.outputCodec());
        Services services = new Services();
        services.register(echo, (ctx, in) -> {
            handlerCalls.incrementAndGet();
            if ("boom".equals(in)) {
                throw new RuntimeException("sensitive internal stack details");
            }
            if ("null-stage".equals(in)) {
                return null;
            }
            if ("null-val".equals(in)) {
                return CompletableFuture.completedFuture(null);
            }
            if ("async-boom".equals(in)) {
                return CompletableFuture.failedFuture(new IllegalStateException("secret failure"));
            }
            return CompletableFuture.completedFuture(in);
        });
        services.manifest(ep, 1L);
        InvocationContext ctx = newContext(ep);
        byte[] okInput = "{\"text\":\"ok\"}".getBytes(StandardCharsets.UTF_8);

        // Mutate each of the 9 capability fields independently -> UNSUPPORTED with zero decode/handler calls
        Capability[] mismatches = new Capability[] {
                new Capability("demo2", "echo", 1, "demo.read", 4, false, false, "demo.input", "demo.output"),
                new Capability("demo", "echo2", 1, "demo.read", 4, false, false, "demo.input", "demo.output"),
                new Capability("demo", "echo", 2, "demo.read", 4, false, false, "demo.input", "demo.output"),
                new Capability("demo", "echo", 1, "demo.write", 4, false, false, "demo.input", "demo.output"),
                new Capability("demo", "echo", 1, "demo.read", 5, false, false, "demo.input", "demo.output"),
                new Capability("demo", "echo", 1, "demo.read", 4, true, false, "demo.input", "demo.output"),
                new Capability("demo", "echo", 1, "demo.read", 4, false, true, "demo.input", "demo.output"),
                new Capability("demo", "echo", 1, "demo.read", 4, false, false, "demo.in2", "demo.output"),
                new Capability("demo", "echo", 1, "demo.read", 4, false, false, "demo.input", "demo.out2")
        };
        for (Capability bad : mismatches) {
            DeviceException ex = expectDeviceException(services.invoke(bad, ctx, okInput));
            assertEquals("UNSUPPORTED", ex.problem().code());
        }
        assertEquals(0, decodeCalls.get());
        assertEquals(0, handlerCalls.get());

        // A Unicode escape must contain exactly four ASCII hex digits. Fullwidth digits are invalid.
        byte[] nonAsciiHex = "{\"text\":\"\\u００６１\"}".getBytes(StandardCharsets.UTF_8);
        for (byte[] malformed : new byte[][] {nonAsciiHex, new byte[32_769]}) {
            DeviceException ex = expectDeviceException(services.invoke(echo.capability(), ctx, malformed));
            assertEquals("INVALID_ARGUMENT", ex.problem().code());
        }
        assertEquals(0, decodeCalls.get());

        // Malformed inputs: two roots, missing required field, JSON null -> INVALID_ARGUMENT before handler
        for (String badJson : new String[] {"{\"text\":\"ok\"}{}", "{}", "{\"text\":null}"}) {
            DeviceException ex = expectDeviceException(
                    services.invoke(echo.capability(), ctx, badJson.getBytes(StandardCharsets.UTF_8)));
            assertEquals("INVALID_ARGUMENT", ex.problem().code());
        }
        assertEquals(0, handlerCalls.get());

        // Handler synchronous throw, null stage, null value, async failure -> safe INTERNAL
        for (String trigger : new String[] {"boom", "null-stage", "null-val", "async-boom"}) {
            byte[] payload = EchoCodecs.inputCodec().encode(trigger);
            DeviceException ex = expectDeviceException(services.invoke(echo.capability(), ctx, payload));
            assertEquals("INTERNAL", ex.problem().code());
            assertTrue(!ex.problem().message().contains("sensitive"));
            assertTrue(!ex.problem().message().contains("secret"));
        }
        assertEquals(4, handlerCalls.get());
    }

    /** Confirms that neither a synchronous nor an asynchronous handler can authorize a replay. */
    @Test
    void deniesRetriesAndDropsExceptionChainsAfterHandlerEntry() {
        Endpoint ep = new Endpoint("pc-2", "worker", "i-4");
        Method<String, String> echo = EchoCodecs.echoMethod(false, false);
        Services services = new Services();
        AtomicInteger effects = new AtomicInteger();
        services.register(echo, (ctx, input) -> {
            effects.incrementAndGet();
            DeviceException busy = new DeviceException(new Problem("BUSY", "Overloaded", true, 1000L, "dependency"));
            busy.addSuppressed(new IllegalStateException("private detail"));
            if (input.equals("sync")) {
                throw busy;
            }
            return CompletableFuture.failedFuture(new CompletionException(busy));
        });
        services.manifest(ep, 1L);
        for (String mode : new String[] {"sync", "async"}) {
            DeviceException failure = expectDeviceException(
                    services.invoke(echo.capability(), newContext(ep), echo.inputCodec().encode(mode)));
            assertEquals("UNKNOWN", failure.problem().code());
            assertFalse(failure.problem().retryable());
            assertEquals(0L, failure.problem().retryAfterMs());
            assertEquals("t9", failure.problem().traceId());
            assertNull(failure.getCause());
            assertEquals(0, failure.getSuppressed().length);
        }
        assertEquals(2, effects.get());
    }

    /**
     * Races the first manifest readers and dispatches from each returned snapshot immediately.
     *
     * @throws Exception if a worker cannot publish the manifest or dispatch its advertised handler
     */
    @Test
    void publishesBindingsTogetherWithTheFirstManifest() throws Exception {
        Endpoint ep = new Endpoint("pc-2", "worker", "i-4");
        Method<String, String> echo = EchoCodecs.echoMethod(false, false);
        var workers = Executors.newFixedThreadPool(4);
        try {
            for (int round = 0; round < 32; round++) {
                Services services = new Services();
                services.register(echo, (ctx, input) -> CompletableFuture.completedFuture(input));
                CountDownLatch ready = new CountDownLatch(4);
                var results = new ArrayList<Future<String>>();
                for (int reader = 0; reader < 4; reader++) {
                    results.add(workers.submit(() -> {
                        ready.countDown();
                        assertTrue(ready.await(10, TimeUnit.SECONDS));
                        Capability advertised = services.manifest(ep, 1L).methods().get(0);
                        byte[] output = services.invoke(advertised, newContext(ep), echo.inputCodec().encode("ok"))
                                .toCompletableFuture().join();
                        return echo.outputCodec().decode(output);
                    }));
                }
                for (var result : results) {
                    assertEquals("ok", result.get(10, TimeUnit.SECONDS));
                }
            }
        } finally {
            workers.shutdownNow();
        }
    }

    /**
     * Verifies 64 distinct methods register cleanly while the 65th fails with
     * {@link IllegalArgumentException}.
     */
    @Test
    void enforces64CapabilityLimit() {
        Services services = new Services();
        for (int i = 1; i <= 64; i++) {
            Method<String, String> m = new Method<>(
                    "demo", "m" + i, 1, "demo.read", 1, false, false,
                    EchoCodecs.inputCodec(), EchoCodecs.outputCodec());
            services.register(m, (ctx, in) -> CompletableFuture.completedFuture(in));
        }
        Method<String, String> m65 = new Method<>(
                "demo", "m65", 1, "demo.read", 1, false, false,
                EchoCodecs.inputCodec(), EchoCodecs.outputCodec());
        assertThrows(IllegalArgumentException.class,
                () -> services.register(m65, (ctx, in) -> CompletableFuture.completedFuture(in)));
        Manifest manifest = services.manifest(new Endpoint("pc-2", "worker", "i-4"), 1L);
        assertEquals(64, manifest.methods().size());
    }

    /**
     * Creates a valid synthetic {@link InvocationContext} for service invocation tests.
     *
     * @param ep target endpoint
     * @return valid invocation context
     */
    private static InvocationContext newContext(Endpoint ep) {
        Principal p = new Principal("tenant1", "s1", 1_800_000_060_000L, 0L);
        CallOptions opts = new CallOptions("r9", "k9", 1_800_000_010_000L, "t9", "g9");
        return new InvocationContext(
                ep, p, opts, 7L, ControlRules.newCancellation(), ControlRules.newProgressChannel(false, null));
    }

    /**
     * Joins a stage expected to fail with {@link DeviceException} and returns that exception.
     *
     * @param stage failed stage
     * @return unwrapped {@link DeviceException}
     */
    private static DeviceException expectDeviceException(java.util.concurrent.CompletionStage<?> stage) {
        CompletionException ce = assertThrows(CompletionException.class, () -> stage.toCompletableFuture().join());
        assertTrue(ce.getCause() instanceof DeviceException, "Expected DeviceException, saw " + ce.getCause());
        return (DeviceException) ce.getCause();
    }
}
