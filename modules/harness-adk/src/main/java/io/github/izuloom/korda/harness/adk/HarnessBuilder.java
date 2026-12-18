package io.github.izuloom.korda.harness.adk;

import io.github.izuloom.korda.harness.EnginePorts;
import io.github.izuloom.korda.harness.Harness;
import io.github.izuloom.korda.harness.HarnessState;
import io.github.izuloom.korda.harness.Harnesses;
import io.github.izuloom.korda.harness.RunStore;
import io.github.izuloom.korda.harness.Skills;
import io.github.izuloom.korda.harness.ToolRegistry;
import io.github.izuloom.korda.harness.adk.internal.AdkChecks;
import io.github.izuloom.korda.harness.adk.internal.catalog.GoogleModelCatalog;
import io.github.izuloom.korda.harness.adk.internal.cloud.CloudIdentity;
import io.github.izuloom.korda.harness.adk.internal.cloud.InstructionResolver;
import io.github.izuloom.korda.harness.adk.internal.cloud.PolicyCheck;
import io.github.izuloom.korda.harness.adk.internal.context.ContextAdapter;
import io.github.izuloom.korda.harness.adk.internal.runtime.GoogleDriver;
import io.github.izuloom.korda.harness.adk.internal.runtime.OwnedWorkerHarness;
import io.github.izuloom.korda.harness.adk.internal.session.EphemeralSessionJournal;
import io.github.izuloom.korda.harness.adk.internal.skill.SkillBridge;
import io.github.izuloom.korda.harness.adk.internal.usage.EphemeralUsageStore;
import io.github.izuloom.korda.harness.adk.internal.usage.UsageRouter;
import io.github.izuloom.korda.harness.usage.UsageStore;
import io.github.izuloom.korda.skills.SkillCatalog;
import java.time.Clock;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Thread-confined, single-use builder assembling a standalone Google Cloud ADK {@link Harness}.
 *
 * <p>Requires one explicit {@link CloudProfile} and {@link IdentitySource}, one
 * {@link InstructionSource}, one {@link AgentDefinition}, one {@link PolicyService}, and exactly
 * one storage mode ({@link #durable(RunStore, SessionJournal, UsageStore)} or
 * {@link #ephemeral()}). Duplicate settings or contradictory modes fail synchronously with
 * {@link IllegalArgumentException}. Missing required fields or reusing a built builder fail with
 * {@link IllegalStateException}. Null inputs raise {@link NullPointerException}.</p>
 *
 * <p>{@link #build()} validates and snapshots all inputs without performing I/O and returns a
 * {@link HarnessState#NEW} harness. Borrowed stores, registries, skill catalogs, services, clocks,
 * and executors are never closed on shutdown. When {@link #runtime(Clock, ExecutorService)} is
 * omitted, the builder creates a UTC system clock and an owned bounded worker (4 active threads,
 * 128 queued operations, failing overflow with {@code CAPACITY}) closed last during harness
 * shutdown.</p>
 */
public final class HarnessBuilder {
    private static final int OWNED_WORKER_THREADS = 4;
    private static final int OWNED_WORKER_QUEUE = 128;

    private final Thread ownerThread;
    private boolean built;

    private CloudProfile cloudProfile;
    private IdentitySource identitySource;
    private InstructionSource instructionSource;
    private AgentDefinition agentDefinition;
    private Boolean durableMode;
    private RunStore runStore;
    private SessionJournal sessionJournal;
    private UsageStore usageStore;
    private PolicyService policyService;
    private ToolRegistry toolRegistry;
    private HostServices hostServices;
    private SkillCatalog skillCatalog;
    private Clock clock;
    private ExecutorService worker;

    /** Creates a thread-confined builder bound to the calling thread. */
    private HarnessBuilder() {
        this.ownerThread = Thread.currentThread();
    }

    /**
     * Creates a new thread-confined, single-use {@link HarnessBuilder}.
     *
     * @return a fresh builder instance
     */
    public static HarnessBuilder create() {
        return new HarnessBuilder();
    }

    /**
     * Supplies the required explicit Google Cloud profile and short-lived identity resolver.
     *
     * @param profile validated Google Cloud profile
     * @param identity trusted host identity resolver
     * @return this builder
     * @throws NullPointerException if {@code profile} or {@code identity} is null
     * @throws IllegalArgumentException if cloud settings were already supplied
     * @throws IllegalStateException if this builder was already built or called from another thread
     */
    public HarnessBuilder cloud(CloudProfile profile, IdentitySource identity) {
        checkMutable();
        AdkChecks.requireNonNull(profile, "profile");
        AdkChecks.requireNonNull(identity, "identity");
        if (this.cloudProfile != null) {
            throw new IllegalArgumentException("cloud(...) has already been configured");
        }
        this.cloudProfile = profile;
        this.identitySource = identity;
        return this;
    }

    /**
     * Supplies the required trusted {@link InstructionSource} for pinned instruction resolution.
     *
     * @param source borrowed trusted host instruction source
     * @return this builder
     * @throws NullPointerException if {@code source} is null
     * @throws IllegalArgumentException if an instruction source was already supplied
     * @throws IllegalStateException if this builder was already built or called from another thread
     */
    public HarnessBuilder instructions(InstructionSource source) {
        checkMutable();
        AdkChecks.requireNonNull(source, "source");
        if (this.instructionSource != null) {
            throw new IllegalArgumentException("instructions(...) has already been configured");
        }
        this.instructionSource = source;
        return this;
    }

    /**
     * Supplies the required immutable root {@link AgentDefinition} tree.
     *
     * @param definition validated root agent definition
     * @return this builder
     * @throws NullPointerException if {@code definition} is null
     * @throws IllegalArgumentException if an agent definition was already supplied
     * @throws IllegalStateException if this builder was already built or called from another thread
     */
    public HarnessBuilder agent(AgentDefinition definition) {
        checkMutable();
        AdkChecks.requireNonNull(definition, "definition");
        if (this.agentDefinition != null) {
            throw new IllegalArgumentException("agent(...) has already been configured");
        }
        this.agentDefinition = definition;
        return this;
    }

    /**
     * Selects {@link io.github.izuloom.korda.harness.Durability#DURABLE} storage backed by
     * borrowed host stores. Mutually exclusive with {@link #ephemeral()}.
     *
     * @param runs borrowed durable {@link RunStore}
     * @param history borrowed durable {@link SessionJournal}
     * @param usage borrowed durable {@link UsageStore}
     * @return this builder
     * @throws NullPointerException if any store is null
     * @throws IllegalArgumentException if a storage mode was already configured
     * @throws IllegalStateException if this builder was already built or called from another thread
     */
    public HarnessBuilder durable(RunStore runs, SessionJournal history, UsageStore usage) {
        checkMutable();
        AdkChecks.requireNonNull(runs, "runs");
        AdkChecks.requireNonNull(history, "history");
        AdkChecks.requireNonNull(usage, "usage");
        if (this.durableMode != null) {
            throw new IllegalArgumentException("Storage mode has already been configured");
        }
        this.durableMode = Boolean.TRUE;
        this.runStore = runs;
        this.sessionJournal = history;
        this.usageStore = usage;
        return this;
    }

    /**
     * Selects explicit {@link io.github.izuloom.korda.harness.Durability#EPHEMERAL} per-harness
     * in-memory storage. Mutually exclusive with {@link #durable(RunStore, SessionJournal, UsageStore)}.
     *
     * @return this builder
     * @throws IllegalArgumentException if a storage mode was already configured
     * @throws IllegalStateException if this builder was already built or called from another thread
     */
    public HarnessBuilder ephemeral() {
        checkMutable();
        if (this.durableMode != null) {
            throw new IllegalArgumentException("Storage mode has already been configured");
        }
        this.durableMode = Boolean.FALSE;
        return this;
    }

    /**
     * Supplies the required host {@link PolicyService}.
     *
     * @param policy borrowed fail-closed policy service
     * @return this builder
     * @throws NullPointerException if {@code policy} is null
     * @throws IllegalArgumentException if a policy service was already supplied
     * @throws IllegalStateException if this builder was already built or called from another thread
     */
    public HarnessBuilder policy(PolicyService policy) {
        checkMutable();
        AdkChecks.requireNonNull(policy, "policy");
        if (this.policyService != null) {
            throw new IllegalArgumentException("policy(...) has already been configured");
        }
        this.policyService = policy;
        return this;
    }

    /**
     * Supplies an optional borrowed {@link ToolRegistry}; when omitted, an empty frozen registry
     * is created automatically.
     *
     * @param registry borrowed host tool registry
     * @return this builder
     * @throws NullPointerException if {@code registry} is null
     * @throws IllegalArgumentException if a tool registry was already supplied
     * @throws IllegalStateException if this builder was already built or called from another thread
     */
    public HarnessBuilder tools(ToolRegistry registry) {
        checkMutable();
        AdkChecks.requireNonNull(registry, "registry");
        if (this.toolRegistry != null) {
            throw new IllegalArgumentException("tools(...) has already been configured");
        }
        this.toolRegistry = registry;
        return this;
    }

    /**
     * Supplies optional borrowed {@link HostServices} ports; absent ports report
     * {@code UNSUPPORTED}.
     *
     * @param services immutable optional host services bundle
     * @return this builder
     * @throws NullPointerException if {@code services} is null
     * @throws IllegalArgumentException if host services were already supplied
     * @throws IllegalStateException if this builder was already built or called from another thread
     */
    public HarnessBuilder services(HostServices services) {
        checkMutable();
        AdkChecks.requireNonNull(services, "services");
        if (this.hostServices != null) {
            throw new IllegalArgumentException("services(...) has already been configured");
        }
        this.hostServices = services;
        return this;
    }

    /**
     * Supplies an optional borrowed {@link SkillCatalog} projected into the harness {@link Skills}
     * port.
     *
     * @param catalog borrowed host skill catalog
     * @return this builder
     * @throws NullPointerException if {@code catalog} is null
     * @throws IllegalArgumentException if a skill catalog was already supplied
     * @throws IllegalStateException if this builder was already built or called from another thread
     */
    public HarnessBuilder skills(SkillCatalog catalog) {
        checkMutable();
        AdkChecks.requireNonNull(catalog, "catalog");
        if (this.skillCatalog != null) {
            throw new IllegalArgumentException("skills(...) has already been configured");
        }
        this.skillCatalog = catalog;
        return this;
    }

    /**
     * Supplies an optional borrowed UTC {@link Clock} and {@link ExecutorService}; when omitted,
     * the harness uses {@link Clock#systemUTC()} and an owned bounded worker (4 threads, 128 queue).
     *
     * @param clock borrowed UTC clock
     * @param worker borrowed host executor service
     * @return this builder
     * @throws NullPointerException if {@code clock} or {@code worker} is null
     * @throws IllegalArgumentException if runtime settings were already supplied
     * @throws IllegalStateException if this builder was already built or called from another thread
     */
    public HarnessBuilder runtime(Clock clock, ExecutorService worker) {
        checkMutable();
        AdkChecks.requireNonNull(clock, "clock");
        AdkChecks.requireNonNull(worker, "worker");
        if (this.clock != null) {
            throw new IllegalArgumentException("runtime(...) has already been configured");
        }
        this.clock = clock;
        this.worker = worker;
        return this;
    }

    /**
     * Validates and snapshots all configured components without performing any I/O and returns a
     * {@link HarnessState#NEW} standalone {@link Harness}.
     *
     * @return a new unstarted {@link Harness}
     * @throws IllegalStateException if any required field is missing, if this builder was already
     *     built, or if called from another thread
     */
    public Harness build() {
        checkMutable();
        if (cloudProfile == null || identitySource == null) {
            throw new IllegalStateException("cloud(CloudProfile, IdentitySource) is required");
        }
        if (instructionSource == null) {
            throw new IllegalStateException("instructions(InstructionSource) is required");
        }
        if (agentDefinition == null) {
            throw new IllegalStateException("agent(AgentDefinition) is required");
        }
        if (durableMode == null) {
            throw new IllegalStateException("Exactly one storage mode (durable(...) or ephemeral()) is required");
        }
        if (policyService == null) {
            throw new IllegalStateException("policy(PolicyService) is required");
        }
        this.built = true;

        Clock effectiveClock = this.clock != null ? this.clock : Clock.systemUTC();
        boolean ownsWorker = this.worker == null;
        ExecutorService effectiveWorker = ownsWorker ? createOwnedWorker() : this.worker;

        ToolRegistry effectiveTools = this.toolRegistry != null ? this.toolRegistry : Harnesses.registry();
        boolean isDurable = Boolean.TRUE.equals(this.durableMode);
        RunStore effectiveRunStore = isDurable
                ? this.runStore
                : Harnesses.memoryStore(effectiveClock, effectiveWorker);
        SessionJournal effectiveJournal = isDurable
                ? this.sessionJournal
                : new EphemeralSessionJournal(effectiveClock);
        UsageStore effectiveUsageStore = isDurable
                ? this.usageStore
                : new EphemeralUsageStore();

        GoogleModelCatalog modelCatalog = new GoogleModelCatalog(cloudProfile, agentDefinition, effectiveClock);
        PolicyCheck policyCheck = new PolicyCheck(policyService, agentDefinition.version(), effectiveClock);
        CloudIdentity cloudIdentity = new CloudIdentity(cloudProfile, identitySource, effectiveClock);
        InstructionResolver instructionResolver = new InstructionResolver(instructionSource);
        ContextAdapter contextAdapter = new ContextAdapter(modelCatalog, effectiveClock);
        UsageRouter usageRouter = new UsageRouter(
                agentDefinition.name(),
                cloudProfile,
                () -> effectiveUsageStore,
                policyCheck,
                (query, caller) -> java.util.concurrent.CompletableFuture.failedFuture(
                        AdkChecks.failure("UNSUPPORTED", "Direct query-only context measurement requires ContextService", false, caller.requestId())),
                effectiveClock,
                effectiveWorker);

        Optional<Skills> skillsPort = this.skillCatalog != null
                ? Optional.of(new SkillBridge(this.skillCatalog))
                : Optional.empty();
        HostServices services = this.hostServices != null
                ? this.hostServices
                : new HostServices(Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty());

        EnginePorts ports = new EnginePorts(
                agentDefinition.name(),
                effectiveRunStore,
                modelCatalog,
                usageRouter,
                effectiveTools,
                skillsPort,
                services.memories(),
                services.retrieval(),
                services.artifacts(),
                services.traces(),
                services.checkpoints(),
                effectiveClock,
                effectiveWorker);

        GoogleDriver driver = new GoogleDriver(
                cloudProfile,
                cloudIdentity,
                instructionResolver,
                agentDefinition,
                effectiveRunStore,
                effectiveJournal,
                isDurable,
                policyCheck,
                effectiveTools,
                contextAdapter,
                usageRouter,
                effectiveClock,
                effectiveWorker,
                null);

        Harness inner = Harnesses.open(ports, driver);
        return ownsWorker ? new OwnedWorkerHarness(inner, effectiveWorker) : inner;
    }

    /** Ensures thread confinement and single-use semantics on every builder mutation or build. */
    private void checkMutable() {
        if (Thread.currentThread() != ownerThread) {
            throw new IllegalStateException("HarnessBuilder is thread-confined to its creating thread");
        }
        if (built) {
            throw new IllegalStateException("HarnessBuilder cannot be reused after build()");
        }
    }

    /** Creates the owned default bounded worker (4 threads, 128 queue, rejecting with CAPACITY). */
    private static ExecutorService createOwnedWorker() {
        AtomicInteger seq = new AtomicInteger(1);
        ThreadPoolExecutor exec = new ThreadPoolExecutor(
                OWNED_WORKER_THREADS,
                OWNED_WORKER_THREADS,
                0L,
                TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(OWNED_WORKER_QUEUE),
                r -> {
                    Thread t = new Thread(r, "korda-adk-worker-" + seq.getAndIncrement());
                    t.setDaemon(true);
                    return t;
                },
                (r, pool) -> {
                    throw new RejectedExecutionException("CAPACITY: ADK bounded worker queue full");
                });
        return exec;
    }
}
