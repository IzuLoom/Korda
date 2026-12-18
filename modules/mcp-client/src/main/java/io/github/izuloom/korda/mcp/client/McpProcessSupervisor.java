package io.github.izuloom.korda.mcp.client;

import io.github.izuloom.korda.mcp.Identity;
import java.time.Instant;
import java.util.concurrent.CompletionStage;

/**
 * Host-owned process supervisor that validates preapproved descriptor grants and launches exactly
 * one isolated MCP child process per attach.
 *
 * <p>Implementations verify executable digests, absolute argument vectors, working directory,
 * isolated environment, and separate stderr drainage before returning a {@link Child}. Any failure
 * must stop and reap partially launched children before completing exceptionally.
 */
public interface McpProcessSupervisor {

    /**
     * Verifies authorization and launches one supervised child process for {@code approvedSpecId}
     * before {@code deadline}.
     *
     * @param identity authenticated caller identity whose grant authorizes process launch
     * @param approvedSpecId opaque preapproved descriptor identifier from {@link ChildTarget}
     * @param deadline exclusive UTC deadline covering authorization and startup
     * @return completion stage yielding the exclusively owned {@link Child}, or failing
     *     exceptionally without leaving a live process behind
     */
    CompletionStage<Child> start(Identity identity, String approvedSpecId, Instant deadline);
}
