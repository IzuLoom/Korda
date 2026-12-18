package lab.raw;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import javax.net.ssl.SSLContext;

/**
 * Standalone command-line entrypoint launching {@link LoopbackRelay} for external drivers (.NET, TypeScript, Java).
 * Emits a single SR-LAB readiness JSON line on stdout with its bound loopback relay URI and control API URI,
 * then blocks until {@code POST /__relay/shutdown} or process termination.
 */
public final class LoopbackRelayCli {
    /** Prevents instantiation of this CLI utility class. */
    private LoopbackRelayCli() {}

    /**
     * Parses command-line options, starts {@link LoopbackRelay}, prints its readiness JSON line, and waits for shutdown.
     *
     * @param args CLI flags ({@code --upstream}, {@code --control-token}, {@code --control-token-file},
     *             {@code --run-nonce}, {@code --challenge}, {@code --tls-cert}, {@code --tls-key}, {@code --upstream-ca-cert})
     * @throws Exception if argument validation, TLS setup, or socket binding fails
     */
    public static void main(String[] args) throws Exception {
        URI upstream = null;
        String controlToken = null;
        String runNonce = UUID.randomUUID().toString();
        String challenge = "00000000000000000000000000000000";
        Path tlsCert = null;
        Path tlsKey = null;
        Path upstreamCaCert = null;

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--upstream" -> upstream = URI.create(requireValue(args, ++i, "--upstream"));
                case "--control-token" -> controlToken = requireValue(args, ++i, "--control-token");
                case "--control-token-file" ->
                    controlToken = Files.readString(Path.of(requireValue(args, ++i, "--control-token-file")), StandardCharsets.UTF_8).trim();
                case "--run-nonce" -> runNonce = requireValue(args, ++i, "--run-nonce");
                case "--challenge" -> challenge = requireValue(args, ++i, "--challenge");
                case "--tls-cert" -> tlsCert = Path.of(requireValue(args, ++i, "--tls-cert"));
                case "--tls-key" -> tlsKey = Path.of(requireValue(args, ++i, "--tls-key"));
                case "--upstream-ca-cert" -> upstreamCaCert = Path.of(requireValue(args, ++i, "--upstream-ca-cert"));
                default -> throw new IllegalArgumentException("Unknown CLI flag: " + args[i]);
            }
        }
        if (upstream == null) {
            throw new IllegalArgumentException("Missing required --upstream <http|https://127.0.0.1:port>");
        }
        SSLContext serverSsl = null;
        if (tlsCert != null || tlsKey != null) {
            if (tlsCert == null || tlsKey == null) {
                throw new IllegalArgumentException("Both --tls-cert and --tls-key are required for TLS termination");
            }
            serverSsl = LoopbackTls.createServerSslContext(tlsCert, tlsKey);
        }
        SSLContext clientSsl = LoopbackTls.createClientSslContext(upstreamCaCert);

        try (LoopbackRelay relay = new LoopbackRelay(upstream, controlToken, serverSsl, clientSsl)) {
            Runtime.getRuntime().addShutdownHook(new Thread(relay::close));
            Map<String, Object> readiness = buildReadinessMap(runNonce, challenge, relay);
            System.out.println(RawJson.stringify(readiness));
            System.out.flush();
            relay.awaitShutdown();
        }
    }

    /**
     * Constructs the readiness JSON payload describing the started relay instance.
     *
     * @param runNonce run nonce
     * @param challenge 32-hex challenge token
     * @param relay started relay instance
     * @return ordered readiness JSON map
     */
    private static Map<String, Object> buildReadinessMap(String runNonce, String challenge, LoopbackRelay relay) {
        Map<String, Object> readiness = new LinkedHashMap<>();
        readiness.put("runNonce", runNonce);
        readiness.put("pid", ProcessHandle.current().pid());
        readiness.put("role", "loopback-relay");
        readiness.put("profile", "tcp-http-ws");
        readiness.put("uri", relay.relayUri().toString());
        readiness.put("controlUri", relay.controlUri().toString());
        readiness.put("challenge", challenge);
        readiness.put("runtimeVersions", Map.of(
            "java", System.getProperty("java.vendor") + " " + Runtime.version()));
        readiness.put("libraryHashes", Map.of());
        return readiness;
    }

    /**
     * Extracts the value following a CLI option flag.
     *
     * @param args CLI argument array
     * @param index index of the expected value
     * @param flag flag name for diagnostics
     * @return argument value
     */
    private static String requireValue(String[] args, int index, String flag) {
        if (index >= args.length) {
            throw new IllegalArgumentException("Missing value for " + flag);
        }
        return args[index];
    }
}
