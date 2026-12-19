package io.github.izuloom.korda.signalr.spring;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.signalr.HubAccess;
import io.github.izuloom.korda.signalr.HubCall;
import io.github.izuloom.korda.signalr.HubEndpoint;
import io.github.izuloom.korda.signalr.HubIdentity;
import io.github.izuloom.korda.signalr.ServerOptions;
import io.github.izuloom.korda.signalr.SignalRServer;
import io.github.izuloom.korda.signalr.spring.internal.SignalRRuntime;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.BeanCreationException;
import org.springframework.beans.factory.support.BeanDefinitionOverrideException;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.Ordered;
import org.springframework.core.env.MapPropertySource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.springframework.web.servlet.function.RequestPredicates;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.RouterFunctions;
import org.springframework.web.servlet.function.ServerResponse;
import org.springframework.web.servlet.function.support.RouterFunctionMapping;
import org.springframework.web.servlet.handler.SimpleUrlHandlerMapping;

/**
 * Verifies SPR-01 and SR-S01 plain Spring MVC and Spring Boot wiring, filtered classloader isolation without Boot
 * or Jakarta WebSocket, collision detection, pool bounds, ThreadLocal hygiene, and bounded shutdown semantics.
 */
final class SignalRSpringWiringTest {

    /**
     * Verifies the Boot auto-configuration imports resource contains solely {@link SignalRAutoConfiguration}.
     *
     * @throws Exception if the resource cannot be read
     */
    @Test
    void autoConfigurationImportsContainsOnlySignalRAutoConfiguration() throws Exception {
        String resource = "META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports";
        try (InputStream in = SignalRAutoConfiguration.class.getClassLoader().getResourceAsStream(resource)) {
            assertNotNull(in, "Missing AutoConfiguration.imports resource");
            List<String> lines = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))
                    .lines()
                    .map(String::trim)
                    .filter(s -> !s.isEmpty() && !s.startsWith("#"))
                    .toList();
            assertEquals(List.of(SignalRAutoConfiguration.class.getName()), lines);
        }
    }

    /**
     * Verifies plain Spring MVC with {@code @EnableWebMvc} and {@code @Import(SignalRMvcConfiguration.class)} starts
     * cleanly in a filtered classloader where {@code org.springframework.boot.*} cannot be loaded.
     *
     * @throws Exception if reflective invocation fails
     */
    @Test
    void plainMvcStartsWithoutBootClassesInFilteredClassLoader() throws Exception {
        URL[] urls = collectCurrentClasspathUrlsExcluding("spring-boot");
        ClassLoader prevTccl = Thread.currentThread().getContextClassLoader();
        try (FilteringClassLoader noBoot = new FilteringClassLoader(urls, Set.of("org.springframework.boot."))) {
            Thread.currentThread().setContextClassLoader(noBoot);
            assertThrows(
                    ClassNotFoundException.class,
                    () -> noBoot.loadClass("org.springframework.boot.SpringApplication"));

            Class<?> probe = noBoot.loadClass(NoBootMvcProbe.class.getName());
            Method run = probe.getDeclaredMethod("verifyPlainMvcStartup");
            run.setAccessible(true);
            Object result = run.invoke(null);
            assertEquals("OK:/alpha,/omega", result);
        } finally {
            Thread.currentThread().setContextClassLoader(prevTccl);
        }
    }

    /**
     * Verifies multiple endpoints registered in reverse order are sorted by path, share one {@code signalRServer}
     * and one order {@code -1} {@code signalRHandlerMapping}, and preserve wildcard {@code /**} and unrelated MVC
     * handlers.
     */
    @Test
    void multipleEndpointsSortedAndWildcardHandlersPreserved() {
        try (AnnotationConfigWebApplicationContext ctx = new AnnotationConfigWebApplicationContext()) {
            ctx.setServletContext(stubServletContext());
            ctx.setAllowBeanDefinitionOverriding(false);
            ctx.register(MultiHubWithWildcardMvcConfig.class);
            ctx.refresh();

            SignalRServer server = ctx.getBean("signalRServer", SignalRServer.class);
            HandlerMapping mapping = ctx.getBean("signalRHandlerMapping", HandlerMapping.class);
            SignalRRuntime runtime = ctx.getBean("kordaSignalRRuntime", SignalRRuntime.class);

            assertNotNull(server);
            assertTrue(mapping instanceof Ordered);
            assertEquals(-1, ((Ordered) mapping).getOrder());
            assertEquals(1, ctx.getBeansOfType(SignalRServer.class).size());
            assertEquals(
                    List.of("/alpha", "/middle", "/zeta"),
                    runtime.sortedEndpoints().stream().map(HubEndpoint::path).toList());
            assertEquals(
                    Set.of("/alpha", "/alpha/negotiate", "/middle", "/middle/negotiate", "/middle/refresh", "/zeta", "/zeta/negotiate"),
                    runtime.handlerMapping().reservedPaths());
            assertNotNull(server.clients("/alpha"));
            assertNotNull(server.groups("/zeta"));
        }
    }

    /**
     * Verifies explicit MVC import fails startup when zero {@link HubEndpoint} beans exist.
     */
    @Test
    void explicitMvcImportFailsWithoutEndpoints() {
        try (AnnotationConfigWebApplicationContext ctx = new AnnotationConfigWebApplicationContext()) {
            ctx.setAllowBeanDefinitionOverriding(false);
            ctx.register(EmptyMvcConfig.class);
            assertThrows(BeanCreationException.class, ctx::refresh);
        }
    }

    /**
     * Verifies Boot auto-configuration activates for servlet contexts with endpoints and backs off for empty,
     * disabled, non-servlet, manual-import, user-supplied server, and missing-class contexts.
     *
     * @throws Exception if classloader filtering fails
     */
    @Test
    void bootAutoConfigurationConditionsBackOffAndPreserveUserServer() throws Exception {
        // 1. Zero endpoints -> backs off
        try (AnnotationConfigWebApplicationContext emptyCtx = new AnnotationConfigWebApplicationContext()) {
            emptyCtx.setAllowBeanDefinitionOverriding(false);
            emptyCtx.register(BootOnlyAutoConfig.class);
            emptyCtx.refresh();
            assertFalse(emptyCtx.containsBean("signalRServer"));
            assertFalse(emptyCtx.containsBean("signalRHandlerMapping"));
        }

        // 2. Active Boot servlet context -> activates
        try (AnnotationConfigWebApplicationContext activeCtx = new AnnotationConfigWebApplicationContext()) {
            activeCtx.setAllowBeanDefinitionOverriding(false);
            activeCtx.register(SingleHubOnlyConfig.class, BootOnlyAutoConfig.class);
            activeCtx.refresh();
            assertTrue(activeCtx.containsBean("signalRServer"));
            assertTrue(activeCtx.containsBean("signalRHandlerMapping"));
        }

        // 3. Disabled via korda.signalr.enabled=false -> Boot backs off
        try (AnnotationConfigWebApplicationContext disabledCtx = new AnnotationConfigWebApplicationContext()) {
            disabledCtx.setAllowBeanDefinitionOverriding(false);
            disabledCtx.getEnvironment()
                    .getPropertySources()
                    .addFirst(new MapPropertySource("test", Map.of("korda.signalr.enabled", "false")));
            disabledCtx.register(SingleHubOnlyConfig.class, BootOnlyAutoConfig.class);
            disabledCtx.refresh();
            assertFalse(disabledCtx.containsBean("signalRServer"));
            assertFalse(disabledCtx.containsBean("signalRHandlerMapping"));
        }

        // 4. Explicit import with korda.signalr.enabled=false -> independent opt-in still activates
        try (AnnotationConfigWebApplicationContext explicitDisabled = new AnnotationConfigWebApplicationContext()) {
            explicitDisabled.setAllowBeanDefinitionOverriding(false);
            explicitDisabled.getEnvironment()
                    .getPropertySources()
                    .addFirst(new MapPropertySource("test", Map.of("korda.signalr.enabled", "false")));
            explicitDisabled.register(SingleHubMvcConfig.class, BootOnlyAutoConfig.class);
            explicitDisabled.refresh();
            assertTrue(explicitDisabled.containsBean("signalRServer"));
            assertEquals(1, explicitDisabled.getBeansOfType(SignalRServer.class).size());
        }

        // 5. Manual SignalRMvcConfiguration alongside Boot -> no duplicates
        try (AnnotationConfigWebApplicationContext manualPlusBoot = new AnnotationConfigWebApplicationContext()) {
            manualPlusBoot.setAllowBeanDefinitionOverriding(false);
            manualPlusBoot.register(SingleHubMvcConfig.class, BootOnlyAutoConfig.class);
            manualPlusBoot.refresh();
            assertEquals(1, manualPlusBoot.getBeansOfType(SignalRServer.class).size());
            assertEquals(1, manualPlusBoot.getBeansOfType(SignalRRuntime.class).size());
        }

        // 6. Non-servlet context -> Boot backs off
        try (AnnotationConfigApplicationContext nonServlet = new AnnotationConfigApplicationContext()) {
            nonServlet.setAllowBeanDefinitionOverriding(false);
            nonServlet.register(SingleHubOnlyConfig.class, BootOnlyAutoConfig.class);
            nonServlet.refresh();
            assertFalse(nonServlet.containsBean("signalRServer"));
            assertFalse(nonServlet.containsBean("signalRHandlerMapping"));
        }

        // 7. User-supplied SignalRServer -> Boot backs off and user server survives context destruction untouched
        var userAppExec = Executors.newSingleThreadExecutor();
        ScheduledExecutorService userSched = Executors.newSingleThreadScheduledExecutor();
        SignalRServer userServer = SignalRServer.create(
                List.of(sampleEndpoint("/userhub")), ServerOptions.defaults(), userAppExec, userSched);
        UserSuppliedServerConfig.USER_SERVER.set(userServer);
        try {
            try (AnnotationConfigWebApplicationContext ctx = new AnnotationConfigWebApplicationContext()) {
                ctx.setAllowBeanDefinitionOverriding(false);
                ctx.register(UserSuppliedServerConfig.class, SingleHubOnlyConfig.class, BootOnlyAutoConfig.class);
                ctx.refresh();
                assertSame(userServer, ctx.getBean(SignalRServer.class));
                assertFalse(ctx.containsBean("kordaSignalRRuntime"));
                assertFalse(ctx.containsBean("signalRHandlerMapping"));
            }
            // User server and its executors must remain alive after context close.
            assertFalse(userAppExec.isShutdown());
            assertFalse(userSched.isShutdown());
            assertNotNull(userServer.clients("/userhub"));
        } finally {
            UserSuppliedServerConfig.USER_SERVER.set(null);
            userServer.shutdown().toCompletableFuture().get(5, TimeUnit.SECONDS);
            userSched.shutdownNow();
            userAppExec.shutdownNow();
        }

        // 8. Missing DispatcherServlet in filtered classloader -> Boot backs off cleanly
        URL[] urls = collectCurrentClasspathUrls();
        ClassLoader prevTccl = Thread.currentThread().getContextClassLoader();
        try (FilteringClassLoader noDispatcher = new FilteringClassLoader(
                urls, Set.of("org.springframework.web.servlet.DispatcherServlet"))) {
            Thread.currentThread().setContextClassLoader(noDispatcher);
            Class<?> probe = noDispatcher.loadClass(MissingClassBootProbe.class.getName());
            Method verify = probe.getDeclaredMethod("verifyBootBacksOff");
            verify.setAccessible(true);
            assertEquals(Boolean.TRUE, verify.invoke(null));
        } finally {
            Thread.currentThread().setContextClassLoader(prevTccl);
        }

        // 9. Missing jakarta.websocket.* classes in filtered classloader -> HTTP startup succeeds without linking JakartaUpgrade
        URL[] noWsUrls = collectCurrentClasspathUrlsExcluding("tomcat-embed-websocket");
        try (FilteringClassLoader noWs = new FilteringClassLoader(noWsUrls, Set.of("jakarta.websocket."))) {
            Thread.currentThread().setContextClassLoader(noWs);
            assertThrows(
                    ClassNotFoundException.class,
                    () -> noWs.loadClass("jakarta.websocket.server.ServerContainer"));
            Class<?> probe = noWs.loadClass(NoJakartaWebSocketProbe.class.getName());
            Method verify = probe.getDeclaredMethod("verifyHttpOnlyStartup");
            verify.setAccessible(true);
            assertEquals("OK", verify.invoke(null));
        } finally {
            Thread.currentThread().setContextClassLoader(prevTccl);
        }
    }

    /** A child named like the hub is unrelated when its enclosing router consumes a variable or wildcard. */
    @Test
    void nestedRouterPatternsDoNotReserveRootChat() {
        var router = RouterFunctions.route()
                .path("/tenant/{tenant}", nested -> nested.GET("/chat", request -> ServerResponse.ok().build()))
                .path("/site/*", nested -> nested.GET("/chat", request -> ServerResponse.ok().build()))
                .build();
        try (var ctx = contextWithRouter(router)) {
            ctx.refresh();
            var runtime = ctx.getBean(SignalRRuntime.class);
            assertTrue(runtime.isRunning());
            assertTrue(runtime.handlerMapping().reservedPaths().contains("/chat"));
        }
    }

    /** A literal alternative to a templated router prefix still reserves the exact negotiation route. */
    @Test
    void nestedRouterLiteralAlternativeStillCollidesWithNegotiate() {
        var router = RouterFunctions.route()
                .nest(RequestPredicates.path("/tenant/{tenant}").or(RequestPredicates.path("/chat")),
                        nested -> nested.POST("/negotiate", request -> ServerResponse.ok().build()))
                .build();
        try (var ctx = contextWithRouter(router)) {
            var failure = assertThrows(IllegalStateException.class, ctx::refresh);
            assertTrue(failure.getMessage().contains("RouterFunction collides with reserved SignalR path: /chat/negotiate"));
        }
    }

    /**
     * Prepares a plain MVC context containing the chat hub and an independent functional mapping.
     *
     * @param router host routes inspected at startup
     * @return unrefreshed context owned by the caller
     */
    private static AnnotationConfigWebApplicationContext contextWithRouter(RouterFunction<ServerResponse> router) {
        var ctx = new AnnotationConfigWebApplicationContext();
        ctx.setServletContext(stubServletContext());
        ctx.register(SingleHubMvcConfig.class);
        ctx.addBeanFactoryPostProcessor(factory ->
                factory.registerSingleton("hostRoutes", new RouterFunctionMapping(router)));
        return ctx;
    }

    /**
     * Verifies duplicate paths, reserved child collisions ({@code /negotiate}, {@code /refresh}), exact MVC
     * controller/URL/router collisions, conflicting bean names, duplicate optional beans, and query token mode
     * without custom resolver all fail startup cleanly and clean up any partially initialized pools.
     */
    @Test
    void startupRejectsCollisionsDuplicateOptionalBeansAndCleansUpPartiallyInitializedPools() {
        assertStartupFails(DuplicatePathConfig.class);
        assertStartupFails(ReservedNegotiateChildConfig.class);
        assertStartupFails(ReservedRefreshChildConfig.class);
        assertStartupFails(ExactControllerCollisionConfig.class);
        assertStartupFails(ExactNegotiateControllerCollisionConfig.class);
        assertStartupFails(ExactRefreshControllerCollisionConfig.class);
        assertStartupFails(ExactUrlHandlerCollisionConfig.class);
        assertStartupFails(ExactRouterFunctionCollisionConfig.class);
        assertStartupFails(MultipleServerOptionsConfig.class);
        assertStartupFails(MultipleSecurityConfig.class);
        assertStartupFails(MultipleResolverConfig.class);
        assertStartupFails(QueryTokenWithoutResolverConfig.class);

        // Bean-name collision with overriding disabled
        try (AnnotationConfigWebApplicationContext ctx = new AnnotationConfigWebApplicationContext()) {
            ctx.setAllowBeanDefinitionOverriding(false);
            ctx.register(ConflictingServerBeanNameConfig.class);
            assertThrows(BeanDefinitionOverrideException.class, ctx::refresh);
        }
        try (AnnotationConfigWebApplicationContext ctx = new AnnotationConfigWebApplicationContext()) {
            ctx.setAllowBeanDefinitionOverriding(false);
            ctx.register(ConflictingMappingBeanNameConfig.class);
            assertThrows(BeanDefinitionOverrideException.class, ctx::refresh);
        }

        // Bean-name collision even if overriding was left enabled
        try (AnnotationConfigWebApplicationContext ctx = new AnnotationConfigWebApplicationContext()) {
            ctx.setAllowBeanDefinitionOverriding(true);
            ctx.register(ConflictingServerBeanNameConfig.class);
            assertThrows(Exception.class, ctx::refresh);
        }

        // Verify partial initialization failure (MVC collision after pools started) leaves zero lingering SignalR threads
        Set<Thread> before = Set.copyOf(Thread.getAllStackTraces().keySet());
        assertStartupFails(ExactControllerCollisionConfig.class);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (System.nanoTime() < deadline) {
            boolean anyLeaked = Thread.getAllStackTraces().keySet().stream()
                    .filter(t -> !before.contains(t) && t.isAlive())
                    .anyMatch(t -> t.getName().startsWith("korda-signalr-"));
            if (!anyLeaked) {
                break;
            }
            Thread.onSpinWait();
        }
        List<String> leaked = Thread.getAllStackTraces().keySet().stream()
                .filter(t -> !before.contains(t) && t.isAlive() && t.getName().startsWith("korda-signalr-"))
                .map(Thread::getName)
                .toList();
        assertEquals(List.of(), leaked, "Partially initialized SignalR threads leaked after startup failure");
    }

    /**
     * Verifies owned pool dimensions, {@code AbortPolicy} saturation without caller-runs, ThreadLocal/SecurityContext
     * hygiene, idempotent double context close, and forced cleanup failure reporting on an unresponsive worker.
     *
     * @throws Exception if synchronization fails
     */
    @Test
    void poolDimensionsSaturationHygieneDoubleCloseAndUnresponsiveWorkerCleanup() throws Exception {
        AnnotationConfigWebApplicationContext ctx = new AnnotationConfigWebApplicationContext();
        try {
            ctx.setAllowBeanDefinitionOverriding(false);
            ctx.register(SingleHubMvcConfig.class);
            ctx.refresh();

            SignalRRuntime runtime = ctx.getBean("kordaSignalRRuntime", SignalRRuntime.class);
            int expectedAppThreads = SignalRRuntime.computeApplicationThreadCount(
                    Runtime.getRuntime().availableProcessors());
            assertEquals(expectedAppThreads, runtime.applicationExecutor().getCorePoolSize());
            assertEquals(expectedAppThreads, runtime.applicationExecutor().getMaximumPoolSize());
            assertEquals(SignalRRuntime.APP_QUEUE_CAPACITY, runtime.applicationExecutor().getQueue().remainingCapacity());
            assertTrue(runtime.applicationExecutor().getRejectedExecutionHandler() instanceof ThreadPoolExecutor.AbortPolicy);

            assertEquals(SignalRRuntime.SCHEDULER_THREADS, runtime.scheduler().getCorePoolSize());
            assertTrue(runtime.scheduler().getRemoveOnCancelPolicy());

            assertEquals(SignalRRuntime.IO_THREADS, runtime.ioExecutor().getCorePoolSize());
            assertEquals(SignalRRuntime.IO_QUEUE_CAPACITY, runtime.ioExecutor().getQueue().remainingCapacity());
            assertTrue(runtime.ioExecutor().getRejectedExecutionHandler() instanceof ThreadPoolExecutor.AbortPolicy);

            // Verify ThreadLocal and SecurityContextHolder hygiene on worker threads
            InheritableThreadLocal<String> canaryLocal = new InheritableThreadLocal<>();
            canaryLocal.set("caller-secret-threadlocal");
            SecurityContextHolder.getContext().setAuthentication(
                    new UsernamePasswordAuthenticationToken("alice", "secret"));
            try {
                AtomicReference<String> observedLocal = new AtomicReference<>("unset");
                AtomicReference<Object> observedAuth = new AtomicReference<>("unset");
                CountDownLatch hygieneLatch = new CountDownLatch(1);
                runtime.applicationExecutor().execute(() -> {
                    observedLocal.set(canaryLocal.get());
                    observedAuth.set(SecurityContextHolder.getContext().getAuthentication());
                    hygieneLatch.countDown();
                });
                assertTrue(hygieneLatch.await(5, TimeUnit.SECONDS));
                assertNull(observedLocal.get());
                assertNull(observedAuth.get());
            } finally {
                canaryLocal.remove();
                SecurityContextHolder.clearContext();
            }

            // Saturate I/O pool behind barriers: 8 workers + 256 queued = 264 accepted, 265th rejected (no caller-runs)
            CountDownLatch ioBlock = new CountDownLatch(1);
            CountDownLatch ioStarted = new CountDownLatch(SignalRRuntime.IO_THREADS);
            Thread testThread = Thread.currentThread();
            try {
                for (int i = 0; i < SignalRRuntime.IO_THREADS; i++) {
                    runtime.ioExecutor().execute(() -> {
                        ioStarted.countDown();
                        try {
                            ioBlock.await(10, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    });
                }
                assertTrue(ioStarted.await(5, TimeUnit.SECONDS));
                for (int i = 0; i < SignalRRuntime.IO_QUEUE_CAPACITY; i++) {
                    runtime.ioExecutor().execute(() -> assertFalse(Thread.currentThread() == testThread));
                }
                assertThrows(
                        RejectedExecutionException.class,
                        () -> runtime.ioExecutor().execute(() -> {}));
            } finally {
                ioBlock.countDown();
            }

            // Double close -> server.shutdown() called exactly once, all pools terminated cleanly
            ctx.close();
            ctx.close();
            assertEquals(1, runtime.serverShutdownCalls());
            assertTrue(runtime.applicationExecutor().isTerminated());
            assertTrue(runtime.scheduler().isTerminated());
            assertTrue(runtime.ioExecutor().isTerminated());
            assertTrue(runtime.cleanupFailure().isEmpty());
        } finally {
            if (ctx.isActive()) {
                ctx.close();
            }
        }

        // Controlled unresponsive worker test with short grace window: require forced interrupt and reported failure
        CountDownLatch workerStarted = new CountDownLatch(1);
        CountDownLatch releaseWorker = new CountDownLatch(1);
        try (AnnotationConfigWebApplicationContext unresponsiveCtx = new AnnotationConfigWebApplicationContext()) {
            unresponsiveCtx.setAllowBeanDefinitionOverriding(false);
            unresponsiveCtx.register(SingleHubOnlyConfig.class);
            unresponsiveCtx.refresh();

            SignalRRuntime shortGrace = TestRuntimeFactory.createWithShortTimeouts(
                    unresponsiveCtx.getBeanFactory(), Duration.ofMillis(300), Duration.ofMillis(150));
            try {
                shortGrace.applicationExecutor().execute(() -> {
                    workerStarted.countDown();
                    // Deliberately ignore interrupts until test cleanup releases the latch
                    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    while (releaseWorker.getCount() > 0 && System.nanoTime() < end) {
                        try {
                            releaseWorker.await(50, TimeUnit.MILLISECONDS);
                        } catch (InterruptedException ignored) {
                            // Unresponsive worker ignores interrupts
                        }
                    }
                });
                assertTrue(workerStarted.await(5, TimeUnit.SECONDS));

                IllegalStateException reported = assertThrows(IllegalStateException.class, shortGrace::shutdown);
                assertTrue(reported.getMessage().contains("did not complete cleanly"));
                assertTrue(shortGrace.cleanupFailure().isPresent());
                assertEquals(1, shortGrace.serverShutdownCalls());
            } finally {
                releaseWorker.countDown();
            }
        }
    }

    /**
     * Asserts that refreshing a servlet context with {@code configClass} fails startup.
     *
     * @param configClass invalid Spring configuration class
     */
    private static void assertStartupFails(Class<?> configClass) {
        try (AnnotationConfigWebApplicationContext ctx = new AnnotationConfigWebApplicationContext()) {
            ctx.setServletContext(stubServletContext());
            ctx.setAllowBeanDefinitionOverriding(false);
            ctx.register(configClass);
            assertThrows(Exception.class, ctx::refresh, "Expected startup failure for " + configClass.getSimpleName());
        }
    }

    /**
     * Creates a minimal {@link jakarta.servlet.ServletContext} proxy sufficient for {@code @EnableWebMvc}
     * initialization in standalone context tests.
     *
     * @return minimal ServletContext proxy
     */
    static jakarta.servlet.ServletContext stubServletContext() {
        return (jakarta.servlet.ServletContext) java.lang.reflect.Proxy.newProxyInstance(
                jakarta.servlet.ServletContext.class.getClassLoader(),
                new Class<?>[] {jakarta.servlet.ServletContext.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getContextPath" -> "";
                    case "getMinorVersion" -> 1;
                    case "getMajorVersion" -> 6;
                    case "getEffectiveMajorVersion" -> 6;
                    case "getEffectiveMinorVersion" -> 1;
                    case "getServletContextName" -> "test";
                    case "getInitParameterNames", "getAttributeNames" -> java.util.Collections.emptyEnumeration();
                    case "getResourcePaths" -> Set.of();
                    case "getClassLoader" -> SignalRSpringWiringTest.class.getClassLoader();
                    default -> null;
                });
    }

    /**
     * Collects all classpath URLs excluding any entry whose path contains {@code excludeSubstring}.
     *
     * @param excludeSubstring optional jar/path substring to omit
     * @return filtered classpath URL array
     * @throws Exception if a classpath entry cannot be converted to a URL
     */
    static URL[] collectCurrentClasspathUrlsExcluding(String excludeSubstring) throws Exception {
        String cp = System.getProperty("java.class.path");
        String[] entries = cp.split(java.io.File.pathSeparator);
        List<URL> urls = new ArrayList<>(entries.length);
        for (String entry : entries) {
            if (!entry.isEmpty() && (excludeSubstring == null || !entry.contains(excludeSubstring))) {
                urls.add(java.nio.file.Path.of(entry).toUri().toURL());
            }
        }
        return urls.toArray(URL[]::new);
    }

    /**
     * Collects all classpath URLs from the current JVM classloader for building isolated filtering classloaders.
     *
     * @return classpath URL array
     * @throws Exception if a classpath entry cannot be converted to a URL
     */
    static URL[] collectCurrentClasspathUrls() throws Exception {
        return collectCurrentClasspathUrlsExcluding(null);
    }

    /**
     * Creates a sample hub endpoint at {@code path} with optional authentication refresh.
     *
     * @param path canonical hub path
     * @param refresh whether authentication refresh is enabled
     * @return built hub endpoint
     */
    static HubEndpoint sampleEndpoint(String path, boolean refresh) {
        return HubEndpoint.builder(path, new HubAccess() {
            /**
             * Permits authenticated callers only.
             *
             * @param p hub path
             * @param identity caller identity
             * @return {@code true} if authenticated
             */
            @Override
            public boolean allowConnection(String p, HubIdentity identity) {
                return identity.authenticated();
            }

            /**
             * Permits all invocations for admitted connections.
             *
             * @param call hub call context
             * @param target canonical target name
             * @return {@code true}
             */
            @Override
            public boolean allowInvocation(HubCall call, String target) {
                return true;
            }
        }).authenticationRefresh(refresh).build();
    }

    /**
     * Creates a sample hub endpoint at {@code path} with refresh disabled.
     *
     * @param path canonical hub path
     * @return built hub endpoint
     */
    static HubEndpoint sampleEndpoint(String path) {
        return sampleEndpoint(path, false);
    }

    /**
     * Child-first URLClassLoader hiding configured package or class name prefixes to simulate classpaths without
     * Spring Boot, DispatcherServlet, or Jakarta WebSocket.
     */
    static final class FilteringClassLoader extends URLClassLoader {

        private final Set<String> hiddenPrefixes;

        /**
         * Creates a filtering classloader blocking classes matching any prefix in {@code hiddenPrefixes}.
         *
         * @param urls classpath entries
         * @param hiddenPrefixes blocked class or package prefixes
         */
        FilteringClassLoader(URL[] urls, Set<String> hiddenPrefixes) {
            super(urls, ClassLoader.getPlatformClassLoader());
            this.hiddenPrefixes = hiddenPrefixes;
        }

        /**
         * Blocks hidden prefixes with {@link ClassNotFoundException} and loads remaining classes child-first.
         *
         * @param name binary class name
         * @param resolve whether to resolve the class
         * @return loaded class
         * @throws ClassNotFoundException if blocked or not found
         */
        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            for (String prefix : hiddenPrefixes) {
                if (name.equals(prefix) || name.startsWith(prefix)) {
                    throw new ClassNotFoundException("Filtered out by test classloader: " + name);
                }
            }
            return super.loadClass(name, resolve);
        }
    }

    /**
     * Helper class executed inside a Boot-free classloader to verify plain MVC startup without Spring Boot.
     */
    public static final class NoBootMvcProbe {

        /** Prevents external instantiation. */
        private NoBootMvcProbe() {
        }

        /**
         * Starts a plain {@code @EnableWebMvc} + {@code @Import(SignalRMvcConfiguration.class)} context without Boot.
         *
         * @return summary of sorted registered endpoint paths
         */
        public static String verifyPlainMvcStartup() {
            try (AnnotationConfigWebApplicationContext ctx = new AnnotationConfigWebApplicationContext()) {
                ctx.setServletContext(stubServletContext());
                ctx.setAllowBeanDefinitionOverriding(false);
                ctx.register(NoBootMvcConfig.class);
                ctx.refresh();
                SignalRServer server = ctx.getBean("signalRServer", SignalRServer.class);
                HandlerMapping mapping = ctx.getBean("signalRHandlerMapping", HandlerMapping.class);
                SignalRRuntime runtime = ctx.getBean("kordaSignalRRuntime", SignalRRuntime.class);
                if (server == null || mapping == null || ((Ordered) mapping).getOrder() != -1) {
                    throw new IllegalStateException("Unexpected beans in Boot-free MVC context");
                }
                List<String> paths = runtime.sortedEndpoints().stream().map(HubEndpoint::path).toList();
                return "OK:" + String.join(",", paths);
            }
        }

        /** Plain MVC configuration used inside the Boot-free classloader probe. */
        @Configuration(proxyBeanMethods = false)
        @EnableWebMvc
        @Import(SignalRMvcConfiguration.class)
        static class NoBootMvcConfig {

            /**
             * Registers {@code /omega} first to verify path sorting.
             *
             * @return omega endpoint
             */
            @Bean
            HubEndpoint omega() {
                return sampleEndpoint("/omega");
            }

            /**
             * Registers {@code /alpha} second to verify path sorting.
             *
             * @return alpha endpoint
             */
            @Bean
            HubEndpoint alpha() {
                return sampleEndpoint("/alpha");
            }
        }
    }

    /**
     * Helper executed inside a classloader missing {@code DispatcherServlet} to verify Boot condition backoff.
     */
    public static final class MissingClassBootProbe {

        /** Prevents external instantiation. */
        private MissingClassBootProbe() {
        }

        /**
         * Refreshes a Boot auto-configuration context without {@code DispatcherServlet} on the classpath.
         *
         * @return {@code true} if {@link SignalRAutoConfiguration} backed off cleanly
         */
        public static boolean verifyBootBacksOff() {
            try (AnnotationConfigWebApplicationContext ctx = new AnnotationConfigWebApplicationContext()) {
                ctx.setClassLoader(MissingClassBootProbe.class.getClassLoader());
                ctx.setAllowBeanDefinitionOverriding(false);
                ctx.register(SingleHubOnlyConfig.class, BootOnlyAutoConfig.class);
                ctx.refresh();
                return !ctx.containsBean("signalRServer") && !ctx.containsBean("signalRHandlerMapping");
            }
        }
    }

    /**
     * Helper executed inside a classloader missing {@code jakarta.websocket.*} to verify HTTP-only adapter startup
     * succeeds without eagerly linking {@code JakartaUpgrade}.
     */
    public static final class NoJakartaWebSocketProbe {

        /** Prevents external instantiation. */
        private NoJakartaWebSocketProbe() {
        }

        /**
         * Starts a plain MVC SignalR context without Jakarta WebSocket classes on the classpath.
         *
         * @return {@code "OK"} when HTTP-only startup succeeds
         */
        public static String verifyHttpOnlyStartup() {
            try (AnnotationConfigWebApplicationContext ctx = new AnnotationConfigWebApplicationContext()) {
                ctx.setClassLoader(NoJakartaWebSocketProbe.class.getClassLoader());
                ctx.setServletContext(stubServletContext());
                ctx.setAllowBeanDefinitionOverriding(false);
                ctx.register(SingleHubMvcConfig.class);
                ctx.refresh();
                SignalRServer server = ctx.getBean("signalRServer", SignalRServer.class);
                HandlerMapping mapping = ctx.getBean("signalRHandlerMapping", HandlerMapping.class);
                if (server == null || mapping == null) {
                    throw new IllegalStateException("Missing SignalR beans without Jakarta WebSocket");
                }
                return "OK";
            }
        }
    }

    /** User configuration supplying a preexisting {@link SignalRServer} bean untouched by Boot auto-configuration. */
    @Configuration(proxyBeanMethods = false)
    static class UserSuppliedServerConfig {

        static final AtomicReference<SignalRServer> USER_SERVER = new AtomicReference<>();

        /**
         * Supplies a user-managed {@link SignalRServer} without container-managed close.
         *
         * @return preexisting server instance
         */
        @Bean(destroyMethod = "")
        SignalRServer customUserServer() {
            return USER_SERVER.get();
        }
    }

    /** Boot configuration importing solely {@link SignalRAutoConfiguration}. */
    @Configuration(proxyBeanMethods = false)
    @ImportAutoConfiguration(SignalRAutoConfiguration.class)
    static class BootOnlyAutoConfig {

        /** Creates a Boot auto-configuration holder. */
        BootOnlyAutoConfig() {
        }
    }

    /** Plain MVC configuration importing {@link SignalRMvcConfiguration} with one hub endpoint. */
    @Configuration(proxyBeanMethods = false)
    @Import(SignalRMvcConfiguration.class)
    static class SingleHubMvcConfig {

        /**
         * Registers a sample {@code /chat} endpoint.
         *
         * @return hub endpoint
         */
        @Bean
        HubEndpoint chatEndpoint() {
            return sampleEndpoint("/chat");
        }
    }

    /** Plain MVC configuration with multiple endpoints in reverse order plus wildcard and unrelated controller. */
    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @Import(SignalRMvcConfiguration.class)
    static class MultiHubWithWildcardMvcConfig {

        /**
         * Registers {@code /zeta}.
         *
         * @return zeta endpoint
         */
        @Bean
        HubEndpoint zeta() {
            return sampleEndpoint("/zeta", false);
        }

        /**
         * Registers {@code /middle} with authentication refresh enabled.
         *
         * @return middle endpoint
         */
        @Bean
        HubEndpoint middle() {
            return sampleEndpoint("/middle", true);
        }

        /**
         * Registers {@code /alpha}.
         *
         * @return alpha endpoint
         */
        @Bean
        HubEndpoint alpha() {
            return sampleEndpoint("/alpha", false);
        }

        /**
         * Registers a wildcard fallback URL handler that must not collide with exact SignalR paths.
         *
         * @return wildcard handler mapping
         */
        @Bean
        SimpleUrlHandlerMapping wildcardMapping() {
            SimpleUrlHandlerMapping mapping = new SimpleUrlHandlerMapping();
            mapping.setOrder(100);
            mapping.setUrlMap(Map.of("/**", (org.springframework.web.HttpRequestHandler) (req, resp) -> resp.setStatus(200)));
            return mapping;
        }

        /**
         * Registers an unrelated MVC controller.
         *
         * @return unrelated controller
         */
        @Bean
        UnrelatedController unrelatedController() {
            return new UnrelatedController();
        }
    }

    /** Unrelated MVC controller whose route must coexist cleanly with SignalR. */
    @RestController
    static class UnrelatedController {

        /**
         * Serves an unrelated health check path.
         *
         * @return status string
         */
        @GetMapping("/health")
        String health() {
            return "ok";
        }
    }

    /** Plain MVC configuration importing {@link SignalRMvcConfiguration} with zero endpoints. */
    @Configuration(proxyBeanMethods = false)
    @Import(SignalRMvcConfiguration.class)
    static class EmptyMvcConfig {

        /** Creates an empty configuration. */
        EmptyMvcConfig() {
        }
    }

    /** User configuration registering one endpoint without explicit MVC import. */
    @Configuration(proxyBeanMethods = false)
    @Import({})
    static class SingleHubOnlyConfig {

        /**
         * Registers a sample {@code /chat} endpoint.
         *
         * @return hub endpoint
         */
        @Bean
        HubEndpoint chatEndpoint() {
            return sampleEndpoint("/chat");
        }
    }

    /** Configuration with duplicate hub paths. */
    @Configuration(proxyBeanMethods = false)
    @Import(SignalRMvcConfiguration.class)
    static class DuplicatePathConfig {

        /**
         * Registers first {@code /chat} endpoint.
         *
         * @return endpoint
         */
        @Bean
        HubEndpoint first() {
            return sampleEndpoint("/chat");
        }

        /**
         * Registers duplicate {@code /chat} endpoint.
         *
         * @return duplicate endpoint
         */
        @Bean
        HubEndpoint second() {
            return sampleEndpoint("/chat");
        }
    }

    /** Configuration colliding with reserved {@code /negotiate} child path. */
    @Configuration(proxyBeanMethods = false)
    @Import(SignalRMvcConfiguration.class)
    static class ReservedNegotiateChildConfig {

        /**
         * Registers parent {@code /chat}.
         *
         * @return parent endpoint
         */
        @Bean
        HubEndpoint parent() {
            return sampleEndpoint("/chat");
        }

        /**
         * Registers colliding child {@code /chat/negotiate}.
         *
         * @return colliding endpoint
         */
        @Bean
        HubEndpoint child() {
            return sampleEndpoint("/chat/negotiate");
        }
    }

    /** Configuration colliding with reserved {@code /refresh} child path. */
    @Configuration(proxyBeanMethods = false)
    @Import(SignalRMvcConfiguration.class)
    static class ReservedRefreshChildConfig {

        /**
         * Registers parent {@code /chat}.
         *
         * @return parent endpoint
         */
        @Bean
        HubEndpoint parent() {
            return sampleEndpoint("/chat");
        }

        /**
         * Registers colliding child {@code /chat/refresh}.
         *
         * @return colliding endpoint
         */
        @Bean
        HubEndpoint child() {
            return sampleEndpoint("/chat/refresh");
        }
    }

    /** Configuration with an exact MVC controller colliding on {@code /chat}. */
    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @Import(SignalRMvcConfiguration.class)
    static class ExactControllerCollisionConfig {

        /**
         * Registers {@code /chat} hub.
         *
         * @return endpoint
         */
        @Bean
        HubEndpoint chat() {
            return sampleEndpoint("/chat");
        }

        /**
         * Registers colliding controller on {@code /chat}.
         *
         * @return controller
         */
        @Bean
        CollidingHubController controller() {
            return new CollidingHubController();
        }
    }

    /** Controller colliding with {@code /chat}. */
    @RestController
    static class CollidingHubController {

        /**
         * Collides with {@code /chat}.
         *
         * @return text
         */
        @GetMapping("/chat")
        String collide() {
            return "collision";
        }
    }

    /** Configuration with an exact MVC controller colliding on {@code /chat/negotiate}. */
    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @Import(SignalRMvcConfiguration.class)
    static class ExactNegotiateControllerCollisionConfig {

        /**
         * Registers {@code /chat} hub.
         *
         * @return endpoint
         */
        @Bean
        HubEndpoint chat() {
            return sampleEndpoint("/chat");
        }

        /**
         * Registers colliding controller on {@code /chat/negotiate}.
         *
         * @return controller
         */
        @Bean
        CollidingNegotiateController controller() {
            return new CollidingNegotiateController();
        }
    }

    /** Controller colliding with {@code /chat/negotiate}. */
    @RestController
    static class CollidingNegotiateController {

        /**
         * Collides with {@code /chat/negotiate}.
         *
         * @return text
         */
        @GetMapping("/chat/negotiate")
        String collide() {
            return "collision";
        }
    }

    /** Configuration with an exact MVC controller colliding on enabled {@code /chat/refresh}. */
    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @Import(SignalRMvcConfiguration.class)
    static class ExactRefreshControllerCollisionConfig {

        /**
         * Registers {@code /chat} hub with refresh enabled.
         *
         * @return endpoint
         */
        @Bean
        HubEndpoint chat() {
            return sampleEndpoint("/chat", true);
        }

        /**
         * Registers colliding controller on {@code /chat/refresh}.
         *
         * @return controller
         */
        @Bean
        CollidingRefreshController controller() {
            return new CollidingRefreshController();
        }
    }

    /** Controller colliding with {@code /chat/refresh}. */
    @RestController
    static class CollidingRefreshController {

        /**
         * Collides with {@code /chat/refresh}.
         *
         * @return text
         */
        @GetMapping("/chat/refresh")
        String collide() {
            return "collision";
        }
    }

    /** Configuration with an exact {@link SimpleUrlHandlerMapping} colliding on {@code /chat}. */
    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @Import(SignalRMvcConfiguration.class)
    static class ExactUrlHandlerCollisionConfig {

        /**
         * Registers {@code /chat} hub.
         *
         * @return endpoint
         */
        @Bean
        HubEndpoint chat() {
            return sampleEndpoint("/chat");
        }

        /**
         * Registers exact URL handler on {@code /chat}.
         *
         * @return colliding handler mapping
         */
        @Bean
        SimpleUrlHandlerMapping collidingUrlMapping() {
            SimpleUrlHandlerMapping mapping = new SimpleUrlHandlerMapping();
            mapping.setUrlMap(Map.of("/chat", (org.springframework.web.HttpRequestHandler) (req, resp) -> {}));
            return mapping;
        }
    }

    /** Configuration with an exact {@link RouterFunction} colliding on {@code /chat}. */
    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @Import(SignalRMvcConfiguration.class)
    static class ExactRouterFunctionCollisionConfig {

        /**
         * Registers {@code /chat} hub.
         *
         * @return endpoint
         */
        @Bean
        HubEndpoint chat() {
            return sampleEndpoint("/chat");
        }

        /**
         * Registers a functional route colliding on {@code /chat}.
         *
         * @return router function
         */
        @Bean
        RouterFunction<ServerResponse> collidingRouter() {
            return RouterFunctions.route()
                    .GET("/chat", request -> ServerResponse.ok().body("collision"))
                    .build();
        }
    }

    /** Configuration with conflicting {@code signalRServer} bean name. */
    @Configuration(proxyBeanMethods = false)
    @Import(SignalRMvcConfiguration.class)
    static class ConflictingServerBeanNameConfig {

        /**
         * Registers {@code /chat} hub.
         *
         * @return endpoint
         */
        @Bean
        HubEndpoint chat() {
            return sampleEndpoint("/chat");
        }

        /**
         * Declares a conflicting bean named {@code signalRServer}.
         *
         * @return conflicting object
         */
        @Bean
        Object signalRServer() {
            return "conflict";
        }
    }

    /** Configuration with conflicting {@code signalRHandlerMapping} bean name. */
    @Configuration(proxyBeanMethods = false)
    @Import(SignalRMvcConfiguration.class)
    static class ConflictingMappingBeanNameConfig {

        /**
         * Registers {@code /chat} hub.
         *
         * @return endpoint
         */
        @Bean
        HubEndpoint chat() {
            return sampleEndpoint("/chat");
        }

        /**
         * Declares a conflicting bean named {@code signalRHandlerMapping}.
         *
         * @return conflicting object
         */
        @Bean
        Object signalRHandlerMapping() {
            return "conflict";
        }
    }

    /** Configuration with duplicate {@link ServerOptions} beans. */
    @Configuration(proxyBeanMethods = false)
    @Import(SignalRMvcConfiguration.class)
    static class MultipleServerOptionsConfig {

        /**
         * Registers {@code /chat} hub.
         *
         * @return endpoint
         */
        @Bean
        HubEndpoint chat() {
            return sampleEndpoint("/chat");
        }

        /**
         * Registers first options bean.
         *
         * @return server options
         */
        @Bean
        ServerOptions opt1() {
            return ServerOptions.defaults();
        }

        /**
         * Registers second options bean.
         *
         * @return server options
         */
        @Bean
        ServerOptions opt2() {
            return ServerOptions.defaults();
        }
    }

    /** Configuration with duplicate {@link SignalRSecurity} beans. */
    @Configuration(proxyBeanMethods = false)
    @Import(SignalRMvcConfiguration.class)
    static class MultipleSecurityConfig {

        /**
         * Registers {@code /chat} hub.
         *
         * @return endpoint
         */
        @Bean
        HubEndpoint chat() {
            return sampleEndpoint("/chat");
        }

        /**
         * Registers first security bean.
         *
         * @return security policy
         */
        @Bean
        SignalRSecurity sec1() {
            return new SignalRSecurity(Set.of(), false, false);
        }

        /**
         * Registers second security bean.
         *
         * @return security policy
         */
        @Bean
        SignalRSecurity sec2() {
            return new SignalRSecurity(Set.of(), false, false);
        }
    }

    /** Configuration with duplicate {@link SignalRIdentityResolver} beans. */
    @Configuration(proxyBeanMethods = false)
    @Import(SignalRMvcConfiguration.class)
    static class MultipleResolverConfig {

        /**
         * Registers {@code /chat} hub.
         *
         * @return endpoint
         */
        @Bean
        HubEndpoint chat() {
            return sampleEndpoint("/chat");
        }

        /**
         * Registers first resolver bean.
         *
         * @return identity resolver
         */
        @Bean
        SignalRIdentityResolver res1() {
            return (req, tok) -> Optional.empty();
        }

        /**
         * Registers second resolver bean.
         *
         * @return identity resolver
         */
        @Bean
        SignalRIdentityResolver res2() {
            return (req, tok) -> Optional.empty();
        }
    }

    /** Configuration enabling query tokens without supplying a custom identity resolver. */
    @Configuration(proxyBeanMethods = false)
    @Import(SignalRMvcConfiguration.class)
    static class QueryTokenWithoutResolverConfig {

        /**
         * Registers a sample {@code /chat} endpoint.
         *
         * @return hub endpoint
         */
        @Bean
        HubEndpoint chatEndpoint() {
            return sampleEndpoint("/chat");
        }

        /**
         * Registers security settings enabling query access tokens.
         *
         * @return security configuration
         */
        @Bean
        SignalRSecurity security() {
            return new SignalRSecurity(Set.of(), false, true);
        }
    }
}
