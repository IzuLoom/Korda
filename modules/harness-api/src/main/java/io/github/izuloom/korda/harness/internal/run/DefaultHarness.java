package io.github.izuloom.korda.harness.internal.run;

import io.github.izuloom.korda.harness.AgentDriver;
import io.github.izuloom.korda.harness.Approvals;
import io.github.izuloom.korda.harness.Artifacts;
import io.github.izuloom.korda.harness.Branches;
import io.github.izuloom.korda.harness.Checkpoints;
import io.github.izuloom.korda.harness.ContextService;
import io.github.izuloom.korda.harness.DrainReport;
import io.github.izuloom.korda.harness.EnginePorts;
import io.github.izuloom.korda.harness.Harness;
import io.github.izuloom.korda.harness.HarnessState;
import io.github.izuloom.korda.harness.Memories;
import io.github.izuloom.korda.harness.Messages;
import io.github.izuloom.korda.harness.ModelCatalog;
import io.github.izuloom.korda.harness.ReadyReport;
import io.github.izuloom.korda.harness.Retrieval;
import io.github.izuloom.korda.harness.Runs;
import io.github.izuloom.korda.harness.Sessions;
import io.github.izuloom.korda.harness.Skills;
import io.github.izuloom.korda.harness.ToolRegistry;
import io.github.izuloom.korda.harness.Traces;
import io.github.izuloom.korda.harness.internal.Validation;
import io.github.izuloom.korda.harness.internal.approval.ApprovalCoordinator;
import io.github.izuloom.korda.harness.internal.context.ContextComposer;
import io.github.izuloom.korda.harness.internal.context.ModelCatalogService;
import io.github.izuloom.korda.harness.internal.data.ArtifactService;
import io.github.izuloom.korda.harness.internal.data.MemoryService;
import io.github.izuloom.korda.harness.internal.data.RetrievalPipeline;
import io.github.izuloom.korda.harness.internal.data.SkillProjection;
import io.github.izuloom.korda.harness.internal.event.TraceProjection;
import io.github.izuloom.korda.harness.internal.history.BranchService;
import io.github.izuloom.korda.harness.internal.history.MessageService;
import io.github.izuloom.korda.harness.internal.history.SessionService;
import io.github.izuloom.korda.harness.internal.store.CheckpointService;
import io.github.izuloom.korda.harness.internal.store.ScopeChecks;
import io.github.izuloom.korda.harness.internal.tool.FrozenRegistry;
import io.github.izuloom.korda.harness.internal.tool.ToolDispatcher;
import io.github.izuloom.korda.harness.usage.UsageService;
import java.time.Duration;
import java.util.concurrent.CompletionStage;

/**
 * Default standalone {@link Harness} implementation assembled from {@link EnginePorts} and
 * {@link AgentDriver} by {@link io.github.izuloom.korda.harness.Harnesses#open}.
 *
 * <p>Performs zero I/O in its constructor, returns stable scoped service views, wraps optional
 * ports with authorization and {@code UNSUPPORTED} semantics, and exposes only the restricted
 * {@link ToolRegistry} user facade via {@link #tools()}.</p>
 */
public final class DefaultHarness implements Harness {
    private final HarnessLifecycle lifecycle;
    private final ModelCatalogService models;
    private final SessionService sessions;
    private final BranchService branches;
    private final MessageService messages;
    private final ContextComposer contexts;
    private final MemoryService memories;
    private final RetrievalPipeline retrieval;
    private final SkillProjection skills;
    private final ToolRegistry publicTools;
    private final ApprovalCoordinator approvals;
    private final RunCoordinator runs;
    private final UsageService usage;
    private final ArtifactService artifacts;
    private final CheckpointService checkpoints;
    private final TraceProjection traces;

    /**
     * Assembles a {@link DefaultHarness} without performing I/O or touching borrowed connections.
     *
     * @param ports borrowed engine ports
     * @param driver trusted agent driver
     */
    public DefaultHarness(EnginePorts ports, AgentDriver driver) {
        Validation.requireNonNull(ports, "ports");
        Validation.requireNonNull(driver, "driver");

        if (ports.tools() instanceof FrozenRegistry fr) {
            fr.attachAuthorizer(driver, ports.clock(), ports.app());
        }
        ScopeChecks.CursorRegistry cursors = new ScopeChecks.CursorRegistry(ports.clock());

        this.sessions = new SessionService(ports.store(), driver, ports.clock(), ports.app(), cursors);
        this.branches = new BranchService(ports.store(), sessions, driver, ports.clock(), ports.app(), cursors);
        this.messages = new MessageService(ports.store(), sessions, branches, driver, ports.clock(), ports.app(), cursors);
        this.models = new ModelCatalogService(ports.models(), branches, driver, ports.clock(), ports.app());
        this.memories = new MemoryService(ports.memories(), driver, ports.clock(), ports.app());
        this.retrieval = new RetrievalPipeline(ports.retrieval(), driver, ports.clock(), ports.app());
        this.skills = new SkillProjection(ports.skills(), driver, ports.clock(), ports.app());
        this.artifacts = new ArtifactService(ports.artifacts(), driver, ports.clock(), ports.app());
        this.checkpoints = new CheckpointService(ports.checkpoints(), driver, ports.clock(), ports.app());
        this.traces = new TraceProjection(ports.traces(), driver, ports.clock(), ports.worker(), ports.app(), cursors);
        this.approvals = new ApprovalCoordinator(ports.store(), driver, ports.clock(), ports.app(), ports.tools());
        this.publicTools = FrozenRegistry.restrict(ports.tools());
        this.usage = ports.usage();

        ToolDispatcher toolDispatcher = new ToolDispatcher(
                ports.store(), ports.tools(), approvals, driver, retrieval, artifacts, ports.clock(), ports.app());
        this.contexts = new ContextComposer(
                sessions, branches, models, ports.tools(), skills, memories, retrieval, artifacts,
                driver, ports.clock(), ports.app());
        RecoveryCoordinator recovery = new RecoveryCoordinator(
                ports.store(), branches, approvals, checkpoints, driver, ports.clock(), ports.app());
        this.runs = new RunCoordinator(
                ports.store(), sessions, branches, contexts, skills, memories, checkpoints,
                toolDispatcher, recovery, traces, driver, ports.clock(), ports.worker(), ports.app(), cursors);
        this.lifecycle = new HarnessLifecycle(ports, driver, runs::drainSnapshot);
        this.runs.attachLifecycle(lifecycle);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<ReadyReport> start() {
        return lifecycle.start();
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public HarnessState state() {
        return lifecycle.state();
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public ModelCatalog models() {
        return models;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public Sessions sessions() {
        return sessions;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public Messages messages() {
        return messages;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public Branches branches() {
        return branches;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public ContextService contexts() {
        return contexts;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public Memories memories() {
        return memories;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public Retrieval retrieval() {
        return retrieval;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public Skills skills() {
        return skills;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public ToolRegistry tools() {
        return publicTools;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public Approvals approvals() {
        return approvals;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public Runs runs() {
        return runs;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public UsageService usage() {
        return usage;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public Artifacts artifacts() {
        return artifacts;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public Checkpoints checkpoints() {
        return checkpoints;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public Traces traces() {
        return traces;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<DrainReport> drain(Duration grace) {
        return lifecycle.drain(grace);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void close() {
        lifecycle.close();
    }
}
