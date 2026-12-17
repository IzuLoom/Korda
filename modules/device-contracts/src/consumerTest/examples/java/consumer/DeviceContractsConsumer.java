package consumer;

import io.github.izuloom.korda.device.CallOptions;
import io.github.izuloom.korda.device.Codec;
import io.github.izuloom.korda.device.Endpoint;
import io.github.izuloom.korda.device.InvocationContext;
import io.github.izuloom.korda.device.Manifest;
import io.github.izuloom.korda.device.Method;
import io.github.izuloom.korda.device.Principal;
import io.github.izuloom.korda.device.Services;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;

/**
 * Standalone runnable example demonstrating the DEV-C01 echo service registration, manifest freeze
 * and typed invocation sequence from an external Gradle consumer classpath.
 */
public final class DeviceContractsConsumer {
    /** Prevents instantiation of this example entry point. */
    private DeviceContractsConsumer() {}

    /**
     * Registers {@code demo/echo} v1, freezes its manifest and executes one typed invocation.
     *
     * @param args unused CLI arguments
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

        byte[] input = inputCodec.encode("ok");
        byte[] output = services.invoke(manifest.methods().get(0), context, input)
                .toCompletableFuture()
                .join();
        String echoed = outputCodec.decode(output);
        if (!"ok".equals(echoed)) {
            throw new AssertionError("Expected ok, saw " + echoed);
        }
        System.out.println("DEVICE_CONTRACTS_EXAMPLE_OK:" + echoed);
    }

    /**
     * Example single-field UTF-8 JSON object codec for the DEV-C01 echo service.
     */
    private static final class EchoJsonCodec implements Codec<String> {
        private final String schemaId;
        private final String field;

        /**
         * Creates an example codec.
         *
         * @param schemaId opaque dotted schema identifier
         * @param field single JSON property name
         */
        EchoJsonCodec(String schemaId, String field) {
            this.schemaId = schemaId;
            this.field = field;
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
         * @param value non-null string value
         * @return compact UTF-8 JSON bytes
         */
        @Override
        public byte[] encode(String value) {
            return ("{\"" + field + "\":\"" + value + "\"}").getBytes(StandardCharsets.UTF_8);
        }

        /**
         * Decodes a simple single-field JSON object.
         *
         * @param payload UTF-8 JSON bytes
         * @return decoded string value
         */
        @Override
        public String decode(byte[] payload) {
            String raw = new String(payload, StandardCharsets.UTF_8).trim();
            String prefix = "{\"" + field + "\":\"";
            if (!raw.startsWith(prefix) || !raw.endsWith("\"}")) {
                throw new IllegalArgumentException("Unexpected JSON shape");
            }
            return raw.substring(prefix.length(), raw.length() - 2);
        }
    }
}
