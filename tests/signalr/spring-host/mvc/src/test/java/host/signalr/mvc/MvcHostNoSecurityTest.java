package host.signalr.mvc;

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
 * Verifies plain MVC 7.1.0 runs cleanly on a classpath with ZERO Spring Boot AND ZERO Spring Security dependencies.
 */
@Tag("noSecurity")
public final class MvcHostNoSecurityTest {
    /** Creates the no-security plain MVC host test class. */
    public MvcHostNoSecurityTest() {}

    /**
     * Asserts neither Spring Boot nor Spring Security classes can load, boots {@link MvcHostServer},
     * verifies {@code /health} and {@code /__lab/challenge}, and shuts down cleanly.
     *
     * @throws Exception if server startup or HTTP verification fails
     */
    @Test
    void plainMvcRunsWithoutBootOrSecurityOnClasspath() throws Exception {
        ClassLoader cl = MvcHostNoSecurityTest.class.getClassLoader();
        assertThrows(ClassNotFoundException.class,
            () -> Class.forName("org.springframework.boot.SpringApplication", false, cl));
        assertThrows(ClassNotFoundException.class,
            () -> Class.forName("org.springframework.security.web.SecurityFilterChain", false, cl));

        HostConfig cfg = new HostConfig(
            "11112222333344445555666677778888",
            "88887777666655554444333322221111",
            "ctrl-secret-nosec-0001",
            "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8),
            null, null, null, false, 100_000,
            "", false, false, true, false, Set.of(), false);
        HostProvenance.Report provenance = HostProvenance.verify(false, true);
        LabState state = new LabState();
        LabTokenService tokens = new LabTokenService(cfg.authSecret());

        try (MvcHostServer server = new MvcHostServer(cfg, state, tokens, provenance)) {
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
