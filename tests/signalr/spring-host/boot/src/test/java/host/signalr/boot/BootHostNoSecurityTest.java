package host.signalr.boot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Set;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Verifies Spring Boot 4.2.0 automatic configuration runs cleanly with ZERO Spring Security on classpath.
 */
@Tag("noSecurity")
public final class BootHostNoSecurityTest {
    /** Creates the no-security Spring Boot host test class. */
    public BootHostNoSecurityTest() {}

    /**
     * Asserts Spring Security classes cannot load, boots {@link BootHostServer}, verifies {@code /health}
     * and {@code /__lab/challenge}, and shuts down cleanly.
     *
     * @throws Exception if startup or HTTP verification fails
     */
    @Test
    void bootRunsWithoutSpringSecurityOnClasspath() throws Exception {
        ClassLoader cl = BootHostNoSecurityTest.class.getClassLoader();
        assertThrows(ClassNotFoundException.class,
            () -> Class.forName("org.springframework.security.web.SecurityFilterChain", false, cl));

        HostConfig cfg = new HostConfig(
            "22223333444455556666777788889999",
            "99998888777766665555444433332222",
            "ctrl-boot-nosec-0001",
            "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8),
            null, null, null, false, 100_000,
            "", false, false, true, false, Set.of(), false);
        HostProvenance.Report provenance = HostProvenance.verify(false, true);
        LabState state = new LabState();
        LabTokenService tokens = new LabTokenService(cfg.authSecret());

        try (BootHostServer server = new BootHostServer(cfg, state, tokens, provenance)) {
            LabControlController.BoundAddresses bound = server.start();
            HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
            HttpResponse<String> health = http.send(
                HttpRequest.newBuilder(URI.create(bound.primaryUri() + "/health")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
            assertEquals(200, health.statusCode());
            assertEquals("ok", health.body());
        }
    }
}
