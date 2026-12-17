package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import io.github.izuloom.korda.harness.usage.UsageService;
import java.time.Clock;
import java.util.Optional;
import java.util.concurrent.Executor;

/**
 * Immutable borrowed-service binding injected into {@link Harnesses#open(EnginePorts, AgentDriver)}.
 *
 * <p>All referenced services, clocks, and executors are borrowed from the host and remain alive
 * after the harness is closed. Absent optional capabilities fail with {@code UNSUPPORTED} when
 * invoked through the harness facade.</p>
 *
 * @param app non-blank application identifier partitioning store state
 * @param store the trusted run store backing durable or ephemeral state
 * @param models the read-only model catalog service
 * @param usage the usage read service
 * @param tools the trusted host tool registry
 * @param skills optional skills service capability
 * @param memories optional memories service capability
 * @param retrieval optional retrieval service capability
 * @param artifacts optional artifacts service capability
 * @param traces optional nonblocking trace sink
 * @param checkpoints optional checkpoints service capability
 * @param clock UTC clock used for timing and deadline checks
 * @param worker executor used for asynchronous harness work
 */
public record EnginePorts(
        String app,
        RunStore store,
        ModelCatalog models,
        UsageService usage,
        ToolRegistry tools,
        Optional<Skills> skills,
        Optional<Memories> memories,
        Optional<Retrieval> retrieval,
        Optional<Artifacts> artifacts,
        Optional<TraceSink> traces,
        Optional<Checkpoints> checkpoints,
        Clock clock,
        Executor worker) {

    /** Validates all required and optional port references synchronously. */
    public EnginePorts {
        Validation.requireNonBlank(app, "app");
        Validation.requireNonNull(store, "store");
        Validation.requireNonNull(models, "models");
        Validation.requireNonNull(usage, "usage");
        Validation.requireNonNull(tools, "tools");
        Validation.requireOptional(skills, "skills");
        Validation.requireOptional(memories, "memories");
        Validation.requireOptional(retrieval, "retrieval");
        Validation.requireOptional(artifacts, "artifacts");
        Validation.requireOptional(traces, "traces");
        Validation.requireOptional(checkpoints, "checkpoints");
        Validation.requireNonNull(clock, "clock");
        Validation.requireNonNull(worker, "worker");
    }
}
