package io.github.izuloom.korda.signalr.spring.internal;

import io.github.izuloom.korda.signalr.HubEndpoint;
import io.github.izuloom.korda.signalr.ServerOptions;
import io.github.izuloom.korda.signalr.SignalRServer;
import io.github.izuloom.korda.signalr.spring.SignalRIdentityResolver;
import io.github.izuloom.korda.signalr.spring.SignalRSecurity;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.context.SmartLifecycle;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.function.RequestPredicate;
import org.springframework.web.servlet.function.RequestPredicates;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.RouterFunctions;
import org.springframework.web.servlet.function.support.RouterFunctionMapping;
import org.springframework.web.servlet.handler.AbstractUrlHandlerMapping;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * Private lifecycle owner for the Spring SignalR adapter. Validates endpoints, optional beans, bean names, and
 * exact MVC mapping collisions; owns the three bounded {@code AbortPolicy} executors; manages
 * {@link SignalRServer} and {@link SignalRHandlerMapping}; opens admissions only after validation; and performs
 * idempotent bounded shutdown with reverse-order cleanup on partial initialization.
 */
public final class SignalRRuntime implements SmartInitializingSingleton, SmartLifecycle, DisposableBean {

    private static final Logger LOGGER = Logger.getLogger(SignalRRuntime.class.getName());

    /** Bounded task queue capacity for the application worker pool. */
    public static final int APP_QUEUE_CAPACITY = 1_024;

    /** Fixed thread count for the dedicated SignalR scheduler. */
    public static final int SCHEDULER_THREADS = 2;

    /** Fixed thread count for the blocking container I/O pool (flush and socket close). */
    public static final int IO_THREADS = 8;

    /** Bounded task queue capacity for the blocking container I/O pool. */
    public static final int IO_QUEUE_CAPACITY = 256;

    /** Default maximum wait for {@link SignalRServer#shutdown()} (30 seconds). */
    public static final Duration DEFAULT_SERVER_SHUTDOWN_TIMEOUT = Duration.ofSeconds(30);

    /** Default total termination budget shared across all three owned pools (5 seconds). */
    public static final Duration DEFAULT_POOL_TERMINATION_TIMEOUT = Duration.ofSeconds(5);

    private static final SignalRIdentityResolver DEFAULT_FAIL_CLOSED_RESOLVER =
            (request, queryAccessToken) -> Optional.empty();

    private final ListableBeanFactory beanFactory;
    private final List<HubEndpoint> sortedEndpoints;
    private final ServerOptions options;
    private final SignalRSecurity security;
    private final SignalRIdentityResolver identityResolver;
    private final ThreadPoolExecutor appExecutor;
    private final ScheduledThreadPoolExecutor scheduler;
    private final ThreadPoolExecutor ioExecutor;
    private final SignalRServer server;
    private final SignalRHandlerMapping handlerMapping;
    private final Duration serverShutdownTimeout;
    private final Duration poolTerminationTimeout;

    private final Set<Runnable> activeAbortables = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean admissionsOpen = new AtomicBoolean(false);
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean shutdownOnce = new AtomicBoolean(false);
    private final AtomicInteger serverShutdownCalls = new AtomicInteger(0);
    private final AtomicReference<Throwable> cleanupFailure = new AtomicReference<>();

    /**
     * Creates and validates a Spring SignalR runtime from the active {@link ListableBeanFactory} using default
     * 30-second server shutdown and 5-second total pool termination timeouts.
     *
     * @param beanFactory owning Spring bean factory
     */
    public SignalRRuntime(ListableBeanFactory beanFactory) {
        this(beanFactory, DEFAULT_SERVER_SHUTDOWN_TIMEOUT, DEFAULT_POOL_TERMINATION_TIMEOUT);
    }

    /**
     * Creates and validates a Spring SignalR runtime with explicit shutdown budgets (used by controlled module tests).
     *
     * @param beanFactory owning Spring bean factory
     * @param serverShutdownTimeout maximum wait for {@link SignalRServer#shutdown()}
     * @param poolTerminationTimeout total termination budget shared across all three owned executors
     */
    SignalRRuntime(
            ListableBeanFactory beanFactory,
            Duration serverShutdownTimeout,
            Duration poolTerminationTimeout) {
        this.beanFactory = Objects.requireNonNull(beanFactory, "beanFactory");
        this.serverShutdownTimeout = Objects.requireNonNull(serverShutdownTimeout, "serverShutdownTimeout");
        this.poolTerminationTimeout = Objects.requireNonNull(poolTerminationTimeout, "poolTerminationTimeout");

        this.sortedEndpoints = collectAndValidateEndpoints(beanFactory);
        this.options = resolveSingleOptionalBean(beanFactory, ServerOptions.class, ServerOptions.defaults());
        this.security = resolveSingleOptionalBean(
                beanFactory, SignalRSecurity.class, new SignalRSecurity(Set.of(), false, false));

        Optional<SignalRIdentityResolver> customResolver =
                resolveOptionalBeanPresence(beanFactory, SignalRIdentityResolver.class);
        if (security.allowQueryAccessToken() && customResolver.isEmpty()) {
            throw new IllegalStateException(
                    "SignalRSecurity.allowQueryAccessToken=true requires a custom SignalRIdentityResolver bean");
        }
        this.identityResolver = customResolver.orElse(DEFAULT_FAIL_CLOSED_RESOLVER);

        ThreadPoolExecutor createdApp = null;
        ScheduledThreadPoolExecutor createdScheduler = null;
        ThreadPoolExecutor createdIo = null;
        SignalRServer createdServer = null;
        try {
            int appThreads = computeApplicationThreadCount(Runtime.getRuntime().availableProcessors());
            createdApp = createBoundedExecutor("korda-signalr-app-", appThreads, APP_QUEUE_CAPACITY);
            createdScheduler = createScheduler("korda-signalr-sched-", SCHEDULER_THREADS);
            createdIo = createBoundedExecutor("korda-signalr-io-", IO_THREADS, IO_QUEUE_CAPACITY);
            createdServer = SignalRServer.create(sortedEndpoints, options, createdApp, createdScheduler);
            SignalRHandlerMapping mapping = new SignalRHandlerMapping(
                    sortedEndpoints,
                    createdServer,
                    security,
                    identityResolver,
                    createdIo,
                    createdScheduler,
                    admissionsOpen::get,
                    activeAbortables::add,
                    activeAbortables::remove);

            this.appExecutor = createdApp;
            this.scheduler = createdScheduler;
            this.ioExecutor = createdIo;
            this.server = createdServer;
            this.handlerMapping = mapping;
        } catch (Throwable failure) {
            rollbackPartialInit(createdServer, createdIo, createdScheduler, createdApp);
            throw failure;
        }
    }

    /**
     * Computes the SR-SPRING fixed application worker count {@code max(2, min(32, availableProcessors))}.
     *
     * @param availableProcessors detected processor count
     * @return fixed application worker thread count
     */
    public static int computeApplicationThreadCount(int availableProcessors) {
        return Math.max(2, Math.min(32, availableProcessors));
    }

    /**
     * Returns the owned {@link SignalRServer} instance exposed as the {@code signalRServer} bean.
     *
     * @return owned server instance
     */
    public SignalRServer server() {
        return server;
    }

    /**
     * Returns the owned exact {@link SignalRHandlerMapping} exposed as the {@code signalRHandlerMapping} bean.
     *
     * @return owned handler mapping
     */
    public SignalRHandlerMapping handlerMapping() {
        return handlerMapping;
    }

    /**
     * Returns the sorted immutable list of registered {@link HubEndpoint} beans.
     *
     * @return sorted endpoints
     */
    public List<HubEndpoint> sortedEndpoints() {
        return sortedEndpoints;
    }

    /**
     * Returns the owned application worker pool for diagnostics and bounded-capacity tests.
     *
     * @return application worker executor
     */
    public ThreadPoolExecutor applicationExecutor() {
        return appExecutor;
    }

    /**
     * Returns the owned scheduler for diagnostics and lifecycle tests.
     *
     * @return dedicated scheduler
     */
    public ScheduledThreadPoolExecutor scheduler() {
        return scheduler;
    }

    /**
     * Returns the owned blocking I/O executor for diagnostics and bounded-capacity tests.
     *
     * @return blocking I/O executor
     */
    public ThreadPoolExecutor ioExecutor() {
        return ioExecutor;
    }

    /**
     * Returns the number of times {@link SignalRServer#shutdown()} has been invoked by this runtime owner.
     *
     * @return shutdown call count (0 or 1)
     */
    public int serverShutdownCalls() {
        return serverShutdownCalls.get();
    }

    /**
     * Returns any incomplete-cleanup failure recorded during shutdown, or empty when cleanup finished cleanly.
     *
     * @return optional cleanup failure
     */
    public Optional<Throwable> cleanupFailure() {
        return Optional.ofNullable(cleanupFailure.get());
    }

    /**
     * Validates bean-name ownership and checks all other Spring MVC {@link HandlerMapping} beans for exact path
     * collisions on reserved routes after all singletons exist, opening admissions only once every check succeeds.
     */
    @Override
    public void afterSingletonsInstantiated() {
        validateBeanNameOwnership();
        validateNoExactMvcHandlerCollisions();
        admissionsOpen.set(true);
    }

    /**
     * Marks this lifecycle running once startup validation has completed.
     */
    @Override
    public void start() {
        if (!shutdownOnce.get()) {
            running.set(true);
            admissionsOpen.set(true);
        }
    }

    /**
     * Stops admissions before context destruction and executes the idempotent bounded shutdown sequence.
     */
    @Override
    public void stop() {
        running.set(false);
        shutdownRuntime(false);
    }

    /**
     * Returns whether this runtime lifecycle is currently running.
     *
     * @return {@code true} while active
     */
    @Override
    public boolean isRunning() {
        return running.get();
    }

    /**
     * Returns a late shutdown phase so SignalR stops admissions early during context close before container teardown.
     *
     * @return lifecycle phase
     */
    @Override
    public int getPhase() {
        return Integer.MAX_VALUE - 1024;
    }

    /**
     * Executes idempotent runtime shutdown during Spring bean destruction (including reverse-order cleanup on
     * partial context initialization failure).
     */
    @Override
    public void destroy() {
        running.set(false);
        shutdownRuntime(true);
    }

    /**
     * Executes the idempotent bounded shutdown sequence directly, throwing {@link IllegalStateException} if owned
     * pools fail to terminate within the configured termination grace and require forced interruption.
     */
    public void shutdown() {
        running.set(false);
        shutdownRuntime(true);
    }

    /**
     * Performs the exact SR-SPRING shutdown sequence at most once: stop admissions, call {@code server.shutdown()}
     * once, wait up to 30 seconds, abort surviving exchanges/sockets, shut down all three owned pools sharing a
     * 5-second total budget, then call {@code shutdownNow()} and report incomplete cleanup if any pool remains live.
     *
     * @param rethrowIncompleteCleanup whether to throw {@link IllegalStateException} if cleanup was incomplete
     */
    private void shutdownRuntime(boolean rethrowIncompleteCleanup) {
        admissionsOpen.set(false);
        if (!shutdownOnce.compareAndSet(false, true)) {
            return;
        }

        boolean serverTimedOut = false;
        Throwable serverErr = null;
        try {
            serverShutdownCalls.incrementAndGet();
            CompletableFuture<Void> stage = server.shutdown().toCompletableFuture();
            stage.get(Math.max(1L, serverShutdownTimeout.toMillis()), TimeUnit.MILLISECONDS);
        } catch (TimeoutException timeout) {
            serverTimedOut = true;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            serverErr = interrupted;
        } catch (Throwable failure) {
            if (failure instanceof VirtualMachineError vmError) {
                throw vmError;
            }
            serverErr = failure;
        }

        // Abort any surviving HTTP exchanges or upgraded WebSockets.
        List<Runnable> survivors = new ArrayList<>(activeAbortables);
        activeAbortables.clear();
        for (Runnable abortable : survivors) {
            try {
                abortable.run();
            } catch (Throwable ignored) {
                // Best-effort abort of surviving transport
            }
        }

        // Shut down all three pools in reverse creation order sharing one 5-second total termination grace.
        ioExecutor.shutdown();
        scheduler.shutdown();
        appExecutor.shutdown();

        long deadlineNanos = System.nanoTime() + Math.max(1_000_000L, poolTerminationTimeout.toNanos());
        boolean ioDone = awaitPoolUntil(ioExecutor, deadlineNanos);
        boolean schedDone = awaitPoolUntil(scheduler, deadlineNanos);
        boolean appDone = awaitPoolUntil(appExecutor, deadlineNanos);

        boolean forced = false;
        if (!ioDone || !schedDone || !appDone) {
            forced = true;
            if (!ioDone) {
                ioExecutor.shutdownNow();
            }
            if (!schedDone) {
                scheduler.shutdownNow();
            }
            if (!appDone) {
                appExecutor.shutdownNow();
            }
            long interruptGrace = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(250L);
            ioDone = awaitPoolUntil(ioExecutor, interruptGrace);
            schedDone = awaitPoolUntil(scheduler, interruptGrace);
            appDone = awaitPoolUntil(appExecutor, interruptGrace);
        }

        if (serverTimedOut || serverErr != null || forced || !ioDone || !schedDone || !appDone) {
            String message = "SignalR runtime shutdown did not complete cleanly"
                    + " (serverTimedOut=" + serverTimedOut
                    + ", forcedPoolInterrupt=" + forced
                    + ", terminated[io=" + ioDone + ",sched=" + schedDone + ",app=" + appDone + "])";
            IllegalStateException failure = serverErr != null
                    ? new IllegalStateException(message, serverErr)
                    : new IllegalStateException(message);
            cleanupFailure.compareAndSet(null, failure);
            LOGGER.log(Level.WARNING, message);
            if (rethrowIncompleteCleanup) {
                throw failure;
            }
        }
    }

    /**
     * Waits for an executor to terminate until {@code deadlineNanos}, preserving interrupt status if interrupted.
     *
     * @param pool target executor
     * @param deadlineNanos monotonic deadline
     * @return {@code true} if terminated
     */
    private static boolean awaitPoolUntil(ExecutorService pool, long deadlineNanos) {
        if (pool.isTerminated()) {
            return true;
        }
        long remaining = deadlineNanos - System.nanoTime();
        if (remaining <= 0L) {
            return pool.isTerminated();
        }
        try {
            return pool.awaitTermination(remaining, TimeUnit.NANOSECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return pool.isTerminated();
        }
    }

    /**
     * Cleans up partially initialized resources in strict reverse creation order if construction fails partway through.
     *
     * @param createdServer server if created
     * @param createdIo I/O executor if created
     * @param createdScheduler scheduler if created
     * @param createdApp application executor if created
     */
    private static void rollbackPartialInit(
            SignalRServer createdServer,
            ExecutorService createdIo,
            ExecutorService createdScheduler,
            ExecutorService createdApp) {
        if (createdServer != null) {
            try {
                createdServer.close();
            } catch (Throwable ignored) {
                // Best-effort rollback
            }
        }
        if (createdIo != null) {
            createdIo.shutdownNow();
        }
        if (createdScheduler != null) {
            createdScheduler.shutdownNow();
        }
        if (createdApp != null) {
            createdApp.shutdownNow();
        }
    }

    /**
     * Collects all {@link HubEndpoint} beans eagerly, sorts them deterministically by exact path, and rejects zero
     * endpoints, duplicate paths, and reserved child collisions ({@code /negotiate}, {@code /refresh}).
     *
     * @param beanFactory owning Spring bean factory
     * @return immutable path-sorted endpoint list
     */
    private static List<HubEndpoint> collectAndValidateEndpoints(ListableBeanFactory beanFactory) {
        Map<String, HubEndpoint> beans = beanFactory.getBeansOfType(HubEndpoint.class, false, true);
        if (beans.isEmpty()) {
            throw new IllegalStateException("At least one HubEndpoint bean is required for SignalRMvcConfiguration");
        }
        List<HubEndpoint> list = new ArrayList<>(beans.values());
        list.sort(Comparator.comparing(HubEndpoint::path));

        Set<String> seen = new LinkedHashSet<>(list.size());
        for (HubEndpoint endpoint : list) {
            if (!seen.add(endpoint.path())) {
                throw new IllegalStateException("Duplicate HubEndpoint path registered: " + endpoint.path());
            }
        }
        for (String path : seen) {
            if (seen.contains(path + "/negotiate") || seen.contains(path + "/refresh")) {
                throw new IllegalStateException("HubEndpoint path collides with reserved subroute under " + path);
            }
        }
        return Collections.unmodifiableList(list);
    }

    /**
     * Resolves zero or one bean of {@code type}, failing initialization if multiple candidates exist.
     *
     * @param beanFactory owning Spring bean factory
     * @param type optional bean type
     * @param defaultValue fallback value when zero beans exist
     * @param <T> bean type
     * @return resolved bean or default value
     */
    private static <T> T resolveSingleOptionalBean(
            ListableBeanFactory beanFactory, Class<T> type, T defaultValue) {
        return resolveOptionalBeanPresence(beanFactory, type).orElse(defaultValue);
    }

    /**
     * Resolves zero or one bean of {@code type} as an {@link Optional}, failing if more than one bean exists.
     *
     * @param beanFactory owning Spring bean factory
     * @param type optional bean type
     * @param <T> bean type
     * @return optional single bean
     */
    private static <T> Optional<T> resolveOptionalBeanPresence(ListableBeanFactory beanFactory, Class<T> type) {
        Map<String, T> beans = beanFactory.getBeansOfType(type, false, true);
        if (beans.isEmpty()) {
            return Optional.empty();
        }
        if (beans.size() > 1) {
            throw new IllegalStateException(
                    "Expected at most one bean of type " + type.getSimpleName() + ", found " + beans.size());
        }
        return Optional.of(beans.values().iterator().next());
    }

    /**
     * Verifies that the bean names {@code signalRServer} and {@code signalRHandlerMapping} resolve to the exact
     * instances owned by this runtime, rejecting any host bean-name collision.
     */
    private void validateBeanNameOwnership() {
        Object serverBean = beanFactory.containsBean("signalRServer") ? beanFactory.getBean("signalRServer") : null;
        if (serverBean != server) {
            throw new IllegalStateException("Conflicting bean definition for name 'signalRServer'");
        }
        Object mappingBean = beanFactory.containsBean("signalRHandlerMapping")
                ? beanFactory.getBean("signalRHandlerMapping")
                : null;
        if (mappingBean != handlerMapping) {
            throw new IllegalStateException("Conflicting bean definition for name 'signalRHandlerMapping'");
        }
    }

    /**
     * Inspects all other Spring MVC {@link HandlerMapping} beans and rejects exact path collisions against any
     * reserved SignalR path while preserving wildcard ({@code /**}) and static resource handlers.
     */
    private void validateNoExactMvcHandlerCollisions() {
        Set<String> reserved = handlerMapping.reservedPaths();
        Map<String, HandlerMapping> mappings = beanFactory.getBeansOfType(HandlerMapping.class, false, true);
        for (HandlerMapping mapping : mappings.values()) {
            if (mapping == handlerMapping) {
                continue;
            }
            if (mapping instanceof RequestMappingHandlerMapping rmhm) {
                for (RequestMappingInfo info : rmhm.getHandlerMethods().keySet()) {
                    for (String directPath : info.getDirectPaths()) {
                        if (reserved.contains(directPath)) {
                            throw new IllegalStateException(
                                    "Existing MVC controller mapping collides with reserved SignalR path: " + directPath);
                        }
                    }
                    for (String pattern : info.getPatternValues()) {
                        if (!isWildcardOrTemplatePattern(pattern) && reserved.contains(pattern)) {
                            throw new IllegalStateException(
                                    "Existing MVC pattern mapping collides with reserved SignalR path: " + pattern);
                        }
                    }
                }
            } else if (mapping instanceof AbstractUrlHandlerMapping urlMapping) {
                for (String url : urlMapping.getHandlerMap().keySet()) {
                    if (!isWildcardOrTemplatePattern(url) && reserved.contains(url)) {
                        throw new IllegalStateException(
                                "Existing MVC URL handler collides with reserved SignalR path: " + url);
                    }
                }
            } else if (mapping instanceof RouterFunctionMapping routerMapping) {
                RouterFunction<?> routerFunction = routerMapping.getRouterFunction();
                if (routerFunction != null) {
                    Set<String> routerPaths = collectExactRouterPaths(routerFunction);
                    for (String path : routerPaths) {
                        if (reserved.contains(path)) {
                            throw new IllegalStateException(
                                    "Existing MVC RouterFunction collides with reserved SignalR path: " + path);
                        }
                    }
                }
            }
        }
    }

    /**
     * Collects literal non-wildcard paths declared by a Spring MVC {@link RouterFunction}.
     *
     * @param routerFunction functional router to inspect
     * @return set of exact literal paths
     */
    private static Set<String> collectExactRouterPaths(RouterFunction<?> routerFunction) {
        Set<String> collected = new LinkedHashSet<>();
        routerFunction.accept(new ExactPathRouterVisitor(collected));
        return collected;
    }

    /**
     * Checks whether an MVC route pattern uses wildcards or URI template placeholders.
     *
     * @param pattern route pattern string
     * @return {@code true} if the pattern is wildcarded or templated
     */
    private static boolean isWildcardOrTemplatePattern(String pattern) {
        return pattern.indexOf('*') >= 0 || pattern.indexOf('?') >= 0 || pattern.indexOf('{') >= 0;
    }

    /**
     * Creates a fixed-size bounded {@link ThreadPoolExecutor} using {@link ThreadPoolExecutor.AbortPolicy},
     * non-inheriting clean worker threads, and thread-local SecurityContext clearing around every task.
     *
     * @param namePrefix thread name prefix
     * @param threads fixed worker thread count
     * @param queueCapacity bounded queue capacity
     * @return configured bounded executor
     */
    private static ThreadPoolExecutor createBoundedExecutor(String namePrefix, int threads, int queueCapacity) {
        ThreadPoolExecutor executor = new CleanThreadPoolExecutor(
                threads,
                threads,
                new ArrayBlockingQueue<>(queueCapacity),
                createCleanThreadFactory(namePrefix));
        executor.prestartAllCoreThreads();
        return executor;
    }

    /**
     * Creates a dedicated {@link ScheduledThreadPoolExecutor} with {@code removeOnCancelPolicy=true},
     * {@link ThreadPoolExecutor.AbortPolicy}, and clean non-inheriting threads.
     *
     * @param namePrefix thread name prefix
     * @param threads fixed scheduler thread count
     * @return configured scheduler
     */
    private static ScheduledThreadPoolExecutor createScheduler(String namePrefix, int threads) {
        ScheduledThreadPoolExecutor exec = new CleanScheduledThreadPoolExecutor(
                threads,
                createCleanThreadFactory(namePrefix));
        exec.setRemoveOnCancelPolicy(true);
        exec.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        exec.setContinueExistingPeriodicTasksAfterShutdownPolicy(false);
        exec.prestartAllCoreThreads();
        return exec;
    }

    /**
     * Creates a {@link ThreadFactory} producing named non-daemon threads with {@code inheritThreadLocals=false} so
     * caller thread-locals can never leak into owned SignalR worker pools.
     *
     * @param prefix thread name prefix
     * @return clean thread factory
     */
    private static ThreadFactory createCleanThreadFactory(String prefix) {
        AtomicInteger counter = new AtomicInteger(0);
        return runnable -> {
            Thread thread = new Thread(null, runnable, prefix + counter.incrementAndGet(), 0L, false);
            thread.setDaemon(false);
            return thread;
        };
    }

    /**
     * Bounded {@link ThreadPoolExecutor} with {@link ThreadPoolExecutor.AbortPolicy} that clears ambient Spring
     * Security thread-local context before and after every task execution.
     */
    private static final class CleanThreadPoolExecutor extends ThreadPoolExecutor {

        /**
         * Creates a fixed-size bounded executor with {@link AbortPolicy}.
         *
         * @param corePoolSize core thread count
         * @param maximumPoolSize maximum thread count
         * @param workQueue bounded task queue
         * @param threadFactory clean thread factory
         */
        private CleanThreadPoolExecutor(
                int corePoolSize,
                int maximumPoolSize,
                ArrayBlockingQueue<Runnable> workQueue,
                ThreadFactory threadFactory) {
            super(corePoolSize, maximumPoolSize, 0L, TimeUnit.MILLISECONDS, workQueue, threadFactory, new AbortPolicy());
        }

        /**
         * Clears any ambient security context before executing a worker task.
         *
         * @param t executing worker thread
         * @param r task about to execute
         */
        @Override
        protected void beforeExecute(Thread t, Runnable r) {
            RequestValidator.clearAmbientSecurityContext();
            super.beforeExecute(t, r);
        }

        /**
         * Clears any ambient security context after executing a worker task.
         *
         * @param r completed task
         * @param t uncaught throwable if any
         */
        @Override
        protected void afterExecute(Runnable r, Throwable t) {
            try {
                super.afterExecute(r, t);
            } finally {
                RequestValidator.clearAmbientSecurityContext();
            }
        }
    }

    /**
     * Dedicated {@link ScheduledThreadPoolExecutor} with {@link ThreadPoolExecutor.AbortPolicy} that clears ambient
     * Spring Security thread-local context around every scheduled task.
     */
    private static final class CleanScheduledThreadPoolExecutor extends ScheduledThreadPoolExecutor {

        /**
         * Creates a scheduled executor with {@link AbortPolicy}.
         *
         * @param corePoolSize fixed thread count
         * @param threadFactory clean thread factory
         */
        private CleanScheduledThreadPoolExecutor(int corePoolSize, ThreadFactory threadFactory) {
            super(corePoolSize, threadFactory, new AbortPolicy());
        }

        /**
         * Clears any ambient security context before executing a scheduled task.
         *
         * @param t executing scheduler thread
         * @param r task about to execute
         */
        @Override
        protected void beforeExecute(Thread t, Runnable r) {
            RequestValidator.clearAmbientSecurityContext();
            super.beforeExecute(t, r);
        }

        /**
         * Clears any ambient security context after executing a scheduled task.
         *
         * @param r completed task
         * @param t uncaught throwable if any
         */
        @Override
        protected void afterExecute(Runnable r, Throwable t) {
            try {
                super.afterExecute(r, t);
            } finally {
                RequestValidator.clearAmbientSecurityContext();
            }
        }
    }

    /**
     * {@link RouterFunctions.Visitor} collecting exact literal route paths from functional MVC endpoints.
     */
    private static final class ExactPathRouterVisitor implements RouterFunctions.Visitor {

        private final Set<String> paths;
        private final List<Set<String>> prefixStack = new ArrayList<>();

        /**
         * Creates a visitor writing discovered literal paths into {@code paths}.
         *
         * @param paths destination set of exact paths
         */
        private ExactPathRouterVisitor(Set<String> paths) {
            this.paths = paths;
        }

        /**
         * Visits a route predicate and records any exact literal path combinations.
         *
         * @param predicate route request predicate
         * @param handlerFunction route handler
         */
        @Override
        public void route(
                RequestPredicate predicate,
                org.springframework.web.servlet.function.HandlerFunction<?> handlerFunction) {
            paths.addAll(literalPaths(extractPaths(predicate)));
        }

        /**
         * Combines literal alternatives with their enclosing paths. An empty prefix set means that
         * every enclosing path was a pattern, so a child cannot become an exact root route.
         *
         * @param segments path alternatives from one predicate
         * @return complete literal paths at this depth
         */
        private Set<String> literalPaths(Set<String> segments) {
            Set<String> prefixes = prefixStack.isEmpty() ? Set.of("") : prefixStack.getLast();
            Set<String> result = new LinkedHashSet<>();
            for (String segment : segments) {
                if (!isWildcardOrTemplatePattern(segment)) {
                    for (String prefix : prefixes) {
                        result.add(prefix + segment);
                    }
                }
            }
            return result;
        }

        /**
         * Pushes nested path prefixes when entering a nested router block.
         *
         * @param predicate enclosing nest predicate
         */
        @Override
        public void startNested(RequestPredicate predicate) {
            Set<String> nested = extractPaths(predicate);
            // Only a predicate with no path (for example, a header check) leaves the prefix unchanged.
            prefixStack.add(literalPaths(nested.isEmpty() ? Set.of("") : nested));
        }

        /**
         * Pops the nested path prefix when leaving a nested router block.
         *
         * @param predicate enclosing nest predicate
         */
        @Override
        public void endNested(RequestPredicate predicate) {
            if (!prefixStack.isEmpty()) {
                prefixStack.removeLast();
            }
        }

        /**
         * Ignores static resource functions because resource handlers use wildcard prefixes.
         *
         * @param lookupFunction resource lookup function
         */
        @Override
        public void resources(
                java.util.function.Function<org.springframework.web.servlet.function.ServerRequest, Optional<org.springframework.core.io.Resource>> lookupFunction) {
            // Static resource lookup functions do not represent exact SignalR paths.
        }

        /**
         * Ignores route attributes.
         *
         * @param attributes route attributes map
         */
        @Override
        public void attributes(Map<String, Object> attributes) {
            // Not needed for path collision checks.
        }

        /**
         * Ignores unknown custom router function implementations.
         *
         * @param routerFunction custom router function
         */
        @Override
        public void unknown(RouterFunction<?> routerFunction) {
            // Custom router functions do not expose literal paths.
        }

        /**
         * Extracts all path patterns, including templates, from a {@link RequestPredicate}.
         *
         * @param predicate request predicate
         * @return discovered patterns, empty when the predicate has no path
         */
        private static Set<String> extractPaths(RequestPredicate predicate) {
            Set<String> found = new LinkedHashSet<>();
            predicate.accept(new RequestPredicates.Visitor() {
                /**
                 * Ignores HTTP method predicates.
                 *
                 * @param methods matched HTTP methods
                 */
                @Override
                public void method(Set<org.springframework.http.HttpMethod> methods) {
                }

                /**
                 * Records the path before resolving it against the enclosing router.
                 *
                 * @param pattern path pattern
                 */
                @Override
                public void path(String pattern) {
                    if (pattern != null) {
                        found.add(pattern);
                    }
                }

                /**
                 * Ignores path-extension predicates.
                 *
                 * @param extension file extension
                 */
                @Override
                @SuppressWarnings("removal")
                public void pathExtension(String extension) {
                }

                /**
                 * Ignores API version predicates introduced in Spring Framework 7.
                 *
                 * @param version API version string
                 */
                @Override
                public void version(String version) {
                }

                /**
                 * Ignores header predicates.
                 *
                 * @param name header name
                 * @param value header value
                 */
                @Override
                public void header(String name, String value) {
                }

                /**
                 * Ignores query parameter predicates.
                 *
                 * @param name parameter name
                 * @param value parameter value
                 */
                @Override
                public void param(String name, String value) {
                }

                /**
                 * Starts a logical AND predicate group.
                 */
                @Override
                public void startAnd() {
                }

                /**
                 * Continues a logical AND predicate group.
                 */
                @Override
                public void and() {
                }

                /**
                 * Ends a logical AND predicate group.
                 */
                @Override
                public void endAnd() {
                }

                /**
                 * Starts a logical OR predicate group.
                 */
                @Override
                public void startOr() {
                }

                /**
                 * Continues a logical OR predicate group.
                 */
                @Override
                public void or() {
                }

                /**
                 * Ends a logical OR predicate group.
                 */
                @Override
                public void endOr() {
                }

                /**
                 * Starts a logical NOT predicate group.
                 */
                @Override
                public void startNegate() {
                }

                /**
                 * Ends a logical NOT predicate group.
                 */
                @Override
                public void endNegate() {
                }

                /**
                 * Ignores unknown predicate types.
                 *
                 * @param predicate custom predicate
                 */
                @Override
                public void unknown(RequestPredicate predicate) {
                }
            });
            return found;
        }
    }
}
