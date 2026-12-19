package host.signalr.boot;

import java.io.PrintStream;
import java.util.Map;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Standalone Spring Boot 4.2.0 acceptance host entrypoint.
 * Redirects all diagnostic output to stderr at WARN level so stdout emits solely the single SR-LAB readiness JSON line.
 */
public final class BootHostMain {
    /** Prevents instantiation of this CLI entrypoint class. */
    private BootHostMain() {}

    /**
     * Verifies provenance (including {@code AutoConfiguration.imports}), launches Spring Boot on loopback,
     * prints the single readiness JSON line, and blocks until orderly shutdown via {@code POST /__lab/shutdown}.
     *
     * @param args CLI flags compatible with {@code ReferenceHost} plus Java host options
     * @throws Exception if provenance verification or startup fails
     */
    public static void main(String[] args) throws Exception {
        PrintStream readinessOut = System.out;
        System.setOut(System.err);
        configureStderrWarnLogging();

        HostConfig config = HostConfig.parseArgs(args);
        HostProvenance.Report provenance = HostProvenance.verify(config.securityEnabled(), config.assertNoSecurity());
        LabState state = new LabState();
        LabTokenService tokens = new LabTokenService(config.authSecret());

        try (BootHostServer server = new BootHostServer(config, state, tokens, provenance)) {
            Runtime.getRuntime().addShutdownHook(new Thread(server::close, "boot-host-shutdown"));
            LabControlController.BoundAddresses bound = server.start();
            Map<String, Object> readiness = LabControlController.buildReadinessMap(config, provenance, bound.primaryUri());
            readinessOut.println(HostJson.stringify(readiness));
            readinessOut.flush();
            server.awaitShutdown();
        }
    }

    /** Configures {@code java.util.logging} to emit only {@code WARNING} and above to stderr. */
    private static void configureStderrWarnLogging() {
        Logger root = Logger.getLogger("");
        root.setLevel(Level.WARNING);
        for (Handler handler : root.getHandlers()) {
            handler.setLevel(Level.WARNING);
        }
    }
}
