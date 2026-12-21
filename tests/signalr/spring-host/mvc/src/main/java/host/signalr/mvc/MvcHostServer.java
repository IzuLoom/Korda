package host.signalr.mvc;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.FilterRegistration;
import jakarta.servlet.ServletContainerInitializer;
import jakarta.servlet.ServletRegistration;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.EnumSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.apache.catalina.Context;
import org.apache.catalina.LifecycleException;
import org.apache.catalina.connector.Connector;
import org.apache.catalina.startup.Tomcat;
import org.apache.coyote.http11.Http11NioProtocol;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.filter.DelegatingFilterProxy;
import org.springframework.web.servlet.DispatcherServlet;

/**
 * Embedded Tomcat 11.0.27 server running plain Spring MVC 7.1.0 with optional {@code WsSci} and optional
 * Spring Security 7.2.0 filter chain on loopback {@code 127.0.0.1:0}.
 */
public final class MvcHostServer implements AutoCloseable {
    /** Host CLI configuration. */
    private final HostConfig config;
    /** Shared observation and barrier state. */
    private final LabState state;
    /** Ephemeral token authority. */
    private final LabTokenService tokens;
    /** Verified startup provenance report. */
    private final HostProvenance.Report provenance;
    /** Bound loopback listener URIs populated once Tomcat starts. */
    private final AtomicReference<LabControlController.BoundAddresses> addresses = new AtomicReference<>();
    /** Latch signalled when orderly shutdown completes. */
    private final CountDownLatch shutdownLatch = new CountDownLatch(1);
    /** Once-only stop guard. */
    private final AtomicBoolean stopped = new AtomicBoolean();
    /** Temporary Tomcat base directory deleted on close. */
    private Path baseDir;
    /** Embedded Tomcat instance. */
    private Tomcat tomcat;
    /** Root Spring MVC web application context. */
    private AnnotationConfigWebApplicationContext appContext;

    /**
     * Constructs an unstarted embedded Tomcat plain MVC host server.
     *
     * @param config host configuration
     * @param state observation and barrier state
     * @param tokens lab token authority
     * @param provenance verified startup provenance report
     */
    public MvcHostServer(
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
     * Starts embedded Tomcat on ephemeral loopback port(s), boots the plain MVC context, and resolves bound URIs.
     *
     * @return bound loopback addresses
     * @throws IOException if temporary directory creation or TLS file loading fails
     * @throws GeneralSecurityException if TLS initialization fails
     * @throws LifecycleException if Tomcat fails to start
     */
    public LabControlController.BoundAddresses start() throws IOException, GeneralSecurityException, LifecycleException {
        baseDir = Files.createTempDirectory("korda-mvc-tomcat-");
        Path docBase = Files.createDirectory(baseDir.resolve("docbase"));

        tomcat = new Tomcat();
        tomcat.setBaseDir(baseDir.toString());
        tomcat.setHostname("127.0.0.1");

        Connector httpConnector = null;
        Connector httpsConnector = null;
        if (!config.httpsOnly()) {
            httpConnector = new Connector(Http11NioProtocol.class.getName());
            httpConnector.setPort(0);
            httpConnector.setProperty("address", "127.0.0.1");
            tomcat.setConnector(httpConnector);
        }
        if (config.tlsCertPath() != null) {
            httpsConnector = HostTls.createHttpsConnector(
                config.tlsCertPath(), config.tlsKeyPath(), config.tlsPassword());
            if (httpConnector == null) {
                tomcat.setConnector(httpsConnector);
            } else {
                tomcat.getService().addConnector(httpsConnector);
            }
        }

        Context ctx = tomcat.addContext(config.contextPath(), docBase.toString());
        ctx.setCreateUploadTargets(false);
        registerWsSciIfAvailable(ctx);

        appContext = new AnnotationConfigWebApplicationContext();
        appContext.setAllowBeanDefinitionOverriding(false);
        appContext.addBeanFactoryPostProcessor(bf -> {
            bf.registerSingleton("hostConfig", config);
            bf.registerSingleton("labState", state);
            bf.registerSingleton("labTokenService", tokens);
            bf.registerSingleton("hostProvenance", provenance);
            Supplier<LabControlController.BoundAddresses> addrSupplier = addresses::get;
            bf.registerSingleton("boundAddressesSupplier", addrSupplier);
            Runnable shutdownHook = this::close;
            bf.registerSingleton("shutdownAction", shutdownHook);
        });
        appContext.register(MvcApplicationConfiguration.class);

        if (config.securityEnabled()) {
            try {
                Class<?> secConfig = Class.forName("host.signalr.mvc.MvcSecurityConfiguration");
                appContext.register(secConfig);
            } catch (ClassNotFoundException ex) {
                throw new IllegalStateException("Spring Security requested but MvcSecurityConfiguration unavailable", ex);
            }
        }

        ctx.addServletContainerInitializer((classes, servletContext) -> {
            appContext.setServletContext(servletContext);
            appContext.refresh();

            EnumSet<DispatcherType> dispatchers = EnumSet.of(
                DispatcherType.REQUEST, DispatcherType.ASYNC, DispatcherType.ERROR);
            if (config.securityEnabled()) {
                DelegatingFilterProxy securityFilter = new DelegatingFilterProxy("springSecurityFilterChain", appContext);
                FilterRegistration.Dynamic reg = servletContext.addFilter("springSecurityFilterChain", securityFilter);
                reg.setAsyncSupported(true);
                reg.addMappingForUrlPatterns(dispatchers, false, "/*");
            } else {
                FilterRegistration.Dynamic reg = servletContext.addFilter("labAuthFilter", new LabAuthFilter(tokens));
                reg.setAsyncSupported(true);
                reg.addMappingForUrlPatterns(dispatchers, false, "/*");
            }

            DispatcherServlet dispatcher = new DispatcherServlet(appContext);
            ServletRegistration.Dynamic servletReg = servletContext.addServlet("dispatcher", dispatcher);
            servletReg.setAsyncSupported(true);
            servletReg.setLoadOnStartup(1);
            servletReg.addMapping("/");
        }, null);

        tomcat.start();

        String suffix = config.contextPath();
        String httpUri = httpConnector != null
            ? "http://127.0.0.1:" + httpConnector.getLocalPort() + suffix : null;
        String httpsUri = httpsConnector != null
            ? "https://127.0.0.1:" + httpsConnector.getLocalPort() + suffix : null;
        String primaryUri = httpsUri != null ? httpsUri : httpUri;
        if (primaryUri == null) {
            throw new IllegalStateException("No loopback Tomcat connector bound");
        }
        LabControlController.BoundAddresses bound = new LabControlController.BoundAddresses(primaryUri, httpUri, httpsUri);
        addresses.set(bound);
        return bound;
    }

    /**
     * Returns the active Spring {@link AnnotationConfigWebApplicationContext} for in-process verification tests.
     *
     * @return started web application context
     */
    public AnnotationConfigWebApplicationContext applicationContext() {
        return appContext;
    }

    /**
     * Blocks until {@link #close()} completes or the calling thread is interrupted.
     *
     * @throws InterruptedException if interrupted while waiting for shutdown
     */
    public void awaitShutdown() throws InterruptedException {
        shutdownLatch.await();
    }

    /**
     * Stops embedded Tomcat, closes the Spring context cleanly, deletes temporary directories, and releases waiters.
     */
    @Override
    public void close() {
        if (!stopped.compareAndSet(false, true)) {
            return;
        }
        try {
            if (tomcat != null) {
                try {
                    tomcat.stop();
                } catch (LifecycleException ignored) {
                    // Continue destroying container and context.
                }
                try {
                    tomcat.destroy();
                } catch (LifecycleException ignored) {
                    // Best-effort cleanup.
                }
            }
            if (appContext != null) {
                appContext.close();
            }
            if (baseDir != null && Files.exists(baseDir)) {
                deleteRecursively(baseDir);
            }
        } finally {
            shutdownLatch.countDown();
        }
    }

    /**
     * Registers Tomcat's {@code WsSci} initializer when {@code tomcat-embed-websocket} is present on the classpath.
     * Leaves WebSocket container support absent when omitted so SR-S01 HTTP-only fallback is exercised cleanly.
     *
     * @param ctx Tomcat servlet context
     */
    private static void registerWsSciIfAvailable(Context ctx) {
        try {
            Class<?> wsSciClass = Class.forName("org.apache.tomcat.websocket.server.WsSci");
            ServletContainerInitializer sci = (ServletContainerInitializer) wsSciClass.getDeclaredConstructor().newInstance();
            ctx.addServletContainerInitializer(sci, null);
        } catch (ClassNotFoundException absent) {
            // Expected on the no-WebSocket classpath variant.
        } catch (ReflectiveOperationException ex) {
            throw new IllegalStateException("Failed to initialize Tomcat WsSci", ex);
        }
    }

    /**
     * Recursively deletes the temporary embedded Tomcat working directory.
     *
     * @param root directory to remove
     */
    private static void deleteRecursively(Path root) {
        try (var walk = Files.walk(root)) {
            walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // Best-effort temp cleanup.
                }
            });
        } catch (IOException ignored) {
            // Best-effort temp cleanup.
        }
    }
}
