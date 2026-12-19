package host.signalr.boot;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.apache.catalina.connector.Connector;
import org.springframework.boot.Banner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.tomcat.TomcatWebServer;
import org.springframework.boot.web.server.WebServer;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.support.GenericApplicationContext;

/**
 * Embedded Spring Boot 4.2.0 server lifecycle wrapper booting {@link BootApplicationConfiguration}
 * strictly on loopback {@code 127.0.0.1:0} without explicit {@code SignalRMvcConfiguration} import.
 */
public final class BootHostServer implements AutoCloseable {
    /** Host CLI configuration. */
    private final HostConfig config;
    /** Shared observation and barrier state. */
    private final LabState state;
    /** Ephemeral lab token authority. */
    private final LabTokenService tokens;
    /** Verified startup provenance report. */
    private final HostProvenance.Report provenance;
    /** Bound loopback addresses populated once Tomcat connectors start. */
    private final AtomicReference<LabControlController.BoundAddresses> addresses = new AtomicReference<>();
    /** Latch signalled when shutdown completes. */
    private final CountDownLatch shutdownLatch = new CountDownLatch(1);
    /** Once-only close guard. */
    private final AtomicBoolean stopped = new AtomicBoolean();
    /** Started Boot application context. */
    private ConfigurableApplicationContext appContext;

    /**
     * Creates an unstarted Spring Boot host server.
     *
     * @param config host configuration
     * @param state observation and barrier state
     * @param tokens lab token authority
     * @param provenance startup provenance report
     */
    public BootHostServer(
            HostConfig config,
            LabState state,
            LabTokenService tokens,
            HostProvenance.Report provenance) {
        this.config = config;
        this.state = state;
        this.tokens = tokens;
        this.provenance = provenance;
    }

    /**
     * Starts Spring Boot on ephemeral loopback port(s) and resolves actual HTTP/HTTPS bound URIs.
     *
     * @return bound loopback addresses
     */
    public LabControlController.BoundAddresses start() {
        List<Class<?>> sources = new ArrayList<>();
        sources.add(BootApplicationConfiguration.class);
        if (config.securityEnabled()) {
            try {
                sources.add(Class.forName("host.signalr.boot.BootSecurityConfiguration"));
            } catch (ClassNotFoundException ex) {
                throw new IllegalStateException("Spring Security requested but BootSecurityConfiguration unavailable", ex);
            }
        }

        SpringApplication app = new SpringApplication(sources.toArray(Class<?>[]::new));
        app.setBannerMode(Banner.Mode.OFF);
        app.setWebApplicationType(WebApplicationType.SERVLET);
        app.setAllowBeanDefinitionOverriding(false);
        app.setRegisterShutdownHook(false);

        Map<String, Object> props = new LinkedHashMap<>();
        props.put("server.address", "127.0.0.1");
        props.put("server.port", "0");
        if (!config.contextPath().isEmpty()) {
            props.put("server.servlet.context-path", config.contextPath());
        }
        props.put("logging.level.root", "WARN");
        props.put("spring.main.log-startup-info", "false");
        app.setDefaultProperties(props);

        app.addInitializers((ApplicationContextInitializer<ConfigurableApplicationContext>) ctx -> {
            if (ctx instanceof GenericApplicationContext gac) {
                gac.registerBean(HostConfig.class, () -> config);
                gac.registerBean(LabState.class, () -> state);
                gac.registerBean(LabTokenService.class, () -> tokens);
                gac.registerBean(HostProvenance.Report.class, () -> provenance);
                gac.registerBean("boundAddressesSupplier", Supplier.class,
                    () -> (Supplier<LabControlController.BoundAddresses>) addresses::get);
                gac.registerBean("shutdownAction", Runnable.class, () -> (Runnable) this::close);
            }
        });

        appContext = app.run();
        LabControlController.BoundAddresses bound = resolveBoundAddresses(appContext, config.contextPath());
        addresses.set(bound);
        return bound;
    }

    /**
     * Returns the started Boot application context for in-process verification tests.
     *
     * @return started Boot application context
     */
    public ConfigurableApplicationContext applicationContext() {
        return appContext;
    }

    /**
     * Blocks until {@link #close()} completes or the calling thread is interrupted.
     *
     * @throws InterruptedException if interrupted while awaiting shutdown
     */
    public void awaitShutdown() throws InterruptedException {
        shutdownLatch.await();
    }

    /** Closes the Spring Boot context once and releases shutdown waiters. */
    @Override
    public void close() {
        if (!stopped.compareAndSet(false, true)) {
            return;
        }
        try {
            if (appContext != null) {
                appContext.close();
            }
        } finally {
            shutdownLatch.countDown();
        }
    }

    /**
     * Inspects the started embedded Tomcat connectors to obtain exact OS-assigned loopback HTTP and HTTPS URIs.
     *
     * @param context started Boot servlet web application context
     * @param contextPath normalized context path suffix
     * @return resolved bound addresses
     */
    private static LabControlController.BoundAddresses resolveBoundAddresses(
            ConfigurableApplicationContext context,
            String contextPath) {
        if (!(context instanceof WebServerApplicationContext webCtx)) {
            throw new IllegalStateException("Expected WebServerApplicationContext");
        }
        WebServer ws = webCtx.getWebServer();
        String httpUri = null;
        String httpsUri = null;
        if (ws instanceof TomcatWebServer tomcatWebServer) {
            for (Connector connector : tomcatWebServer.getTomcat().getService().findConnectors()) {
                int localPort = connector.getLocalPort();
                if (localPort <= 0) {
                    continue;
                }
                if ("https".equalsIgnoreCase(connector.getScheme())) {
                    httpsUri = "https://127.0.0.1:" + localPort + contextPath;
                } else if ("http".equalsIgnoreCase(connector.getScheme())) {
                    httpUri = "http://127.0.0.1:" + localPort + contextPath;
                }
            }
        } else {
            httpUri = "http://127.0.0.1:" + ws.getPort() + contextPath;
        }
        String primaryUri = httpsUri != null ? httpsUri : httpUri;
        if (primaryUri == null) {
            throw new IllegalStateException("No loopback Tomcat connector bound");
        }
        return new LabControlController.BoundAddresses(primaryUri, httpUri, httpsUri);
    }
}
