package consumer;

import io.github.izuloom.korda.device.spring.DeviceGateway;
import java.util.Map;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * Spring Boot 4.2 AOT Native Image disabled consumer for {@code DEV-NATIVE}.
 *
 * <p>Boots an independent AOT-compiled servlet application with
 * {@code korda.device.gateway.enabled=false} and verifies that zero {@link DeviceGateway} beans,
 * zero Korda routes, and zero gateway bindings are registered in the AOT context.
 */
@SpringBootConfiguration
@EnableAutoConfiguration
public class DeviceSpringStarterNativeDisabledConsumer {

    /** Default constructor for Spring AOT configuration instantiation. */
    public DeviceSpringStarterNativeDisabledConsumer() {}

    /**
     * Entry point executed both by {@code SpringApplicationAotProcessor} and inside the compiled
     * disabled GraalVM Native Image with {@code -Dspring.aot.enabled=true}.
     *
     * @param args CLI arguments forwarded to SpringApplication
     */
    public static void main(String[] args) {
        SpringApplication app = new SpringApplication(DeviceSpringStarterNativeDisabledConsumer.class);
        app.setDefaultProperties(Map.of(
                "server.port", "0",
                "korda.device.gateway.enabled", "false"));
        try (ConfigurableApplicationContext ctx = app.run(args)) {
            require(ctx.getBeansOfType(DeviceGateway.class).isEmpty(),
                    "Disabled AOT image must expose zero DeviceGateway beans");
            require(!ctx.containsBean("kordaDeviceRoutes"),
                    "Disabled AOT image must expose zero kordaDeviceRoutes beans");
            require(!ctx.containsBean("kordaDeviceBindings"),
                    "Disabled AOT image must expose zero kordaDeviceBindings beans");
            require(!ctx.containsBean("kordaDeviceLifecycle"),
                    "Disabled AOT image must expose zero kordaDeviceLifecycle beans");
            System.out.println("DEVICE_SPRING_STARTER_NATIVE_DISABLED_OK");
        }
    }

    /** Fails fast with AssertionError when an invariant is violated. */
    private static void require(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError(msg);
        }
    }
}
