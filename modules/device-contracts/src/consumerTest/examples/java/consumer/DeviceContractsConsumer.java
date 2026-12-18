package consumer;

import io.github.izuloom.korda.device.CallOptions;
import io.github.izuloom.korda.device.Codec;
import io.github.izuloom.korda.device.DeviceException;
import io.github.izuloom.korda.device.Endpoint;
import io.github.izuloom.korda.device.InvocationContext;
import io.github.izuloom.korda.device.Manifest;
import io.github.izuloom.korda.device.Method;
import io.github.izuloom.korda.device.Principal;
import io.github.izuloom.korda.device.Services;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.regex.Pattern;

/**
 * Standalone runnable example demonstrating the DEV-C01 echo service registration, manifest freeze
 * and typed invocation sequence from an external Gradle consumer classpath.
 */
public final class DeviceContractsConsumer {
    /** Prevents instantiation of this example entry point. */
    private DeviceContractsConsumer() {}

    /**
     * Registers {@code demo/echo} v1 and invokes it with two synthetic, already consumed requests.
     * A real receiver must authenticate, authorize and consume each request before this bridge.
     *
     * @param args unused CLI arguments
     * @throws AssertionError if the service fails to echo a valid token or accepts an extra field
     */
    public static void main(String[] args) {
        Endpoint endpoint = new Endpoint("pc-2", "worker", "i-4");
        Codec<String> inputCodec = new EchoJsonCodec("demo.input", "text");
        Codec<String> outputCodec = new EchoJsonCodec("demo.output", "echo");
        Method<String, String> echoMethod = new Method<>(
                "demo", "echo", 1, "demo.read", 4, false, false, inputCodec, outputCodec);

        Services services = new Services();
        services.register(echoMethod, (ctx, text) -> CompletableFuture.completedFuture(text));
        Manifest manifest = services.manifest(endpoint, 1L);

        Principal caller = new Principal("tenant1", "s1", 1_800_000_060_000L, 0L);
        CallOptions options = new CallOptions("r9", "k9", 1_800_000_010_000L, "t9", "g9");
        InvocationContext context = new InvocationContext(
                endpoint, caller, options, 7L, () -> false, progress -> false);

        var capability = manifest.methods().get(0);
        String echoed = services.invoke(capability, context, inputCodec.encode("ok"))
                .thenApply(outputCodec::decode).toCompletableFuture().join();
        if (!"ok".equals(echoed)) {
            throw new AssertionError("Unexpected echo response");
        }

        var second = new InvocationContext(endpoint, caller,
                new CallOptions("r10", "k10", 1_800_000_010_000L, "t10", "g10"), 7L,
                () -> false, progress -> false);
        byte[] invalid = "{\"text\":\"ok\",\"extra\":\"x\"}".getBytes(StandardCharsets.UTF_8);
        try {
            services.invoke(capability, second, invalid).toCompletableFuture().join();
            throw new AssertionError("Unexpected extra field accepted");
        } catch (CompletionException failure) {
            if (!(failure.getCause() instanceof DeviceException error)
                    || !"INVALID_ARGUMENT".equals(error.problem().code())) {
                throw failure;
            }
        }
        System.out.println("DEVICE_CONTRACTS_EXAMPLE_OK:" + echoed);
    }

    /**
     * Canonical single-field codec for a small ASCII token. This schema deliberately excludes
     * free text, escapes and unknown fields so it can be implemented with the JDK alone.
     */
    private static final class EchoJsonCodec implements Codec<String> {
        private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{1,64}");
        private final String schemaId;
        private final String prefix;

        /**
         * Creates an example codec.
         *
         * @param schemaId opaque dotted schema identifier
         * @param field fixed JSON property name
         * @throws IllegalArgumentException if the property name is outside the token alphabet
         */
        EchoJsonCodec(String schemaId, String field) {
            this.schemaId = schemaId;
            if (!TOKEN.matcher(field).matches()) {
                throw new IllegalArgumentException("Invalid property name");
            }
            this.prefix = "{\"" + field + "\":\"";
        }

        /**
         * Returns the opaque schema identifier.
         *
         * @return dotted schema identifier
         */
        @Override
        public String schemaId() {
            return schemaId;
        }

        /**
         * Encodes a simple string value into compact UTF-8 JSON.
         *
         * @param value non-null token
         * @return compact UTF-8 JSON bytes
         * @throws IllegalArgumentException if the token violates the schema
         */
        @Override
        public byte[] encode(String value) {
            if (!TOKEN.matcher(value).matches()) {
                throw new IllegalArgumentException("Expected a short ASCII token");
            }
            return (prefix + value + "\"}").getBytes(StandardCharsets.UTF_8);
        }

        /**
         * Decodes a simple single-field JSON object.
         *
         * @param payload UTF-8 JSON bytes
         * @return the single ASCII token
         * @throws IllegalArgumentException if the bytes are outside the canonical token schema
         */
        @Override
        public String decode(byte[] payload) {
            if (payload.length > prefix.length() + 64 + 2) {
                throw new IllegalArgumentException("Oversized echo token");
            }
            String raw = new String(payload, StandardCharsets.UTF_8);
            if (raw.length() < prefix.length() + 3 || !raw.startsWith(prefix) || !raw.endsWith("\"}")) {
                throw new IllegalArgumentException("Unexpected JSON shape");
            }
            String token = raw.substring(prefix.length(), raw.length() - 2);
            if (!TOKEN.matcher(token).matches()) {
                throw new IllegalArgumentException("Expected a short ASCII token");
            }
            return token;
        }
    }
}
