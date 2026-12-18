package io.github.izuloom.korda.mcp.client.internal;

import io.github.izuloom.korda.mcp.Block;
import io.github.izuloom.korda.mcp.ToolDef;
import io.github.izuloom.korda.mcp.ToolRequest;
import io.github.izuloom.korda.mcp.ToolResult;
import io.github.izuloom.korda.mcp.client.Capabilities;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionStage;

/**
 * Package-private transport adapter contract separating {@code PeerState} orchestration from the
 * modern ({@code 2026-07-28}) and legacy ({@code 2025-11-25}) MCP SDK implementations.
 */
public interface ClientTransportAdapter {

    /**
     * One raw page returned by a remote listing endpoint before local cursor wrapping.
     *
     * @param items validated domain items from this page
     * @param upstreamNextCursor optional remote continuation cursor
     * @param <T> item type
     */
    record RawPage<T>(List<T> items, Optional<String> upstreamNextCursor) {}

    /**
     * Normalized remote resource descriptor used for double-pass snapshot comparison.
     *
     * @param uri exact resource URI
     * @param name remote resource name
     * @param mimeType optional MIME type
     */
    record RemoteResource(URI uri, String name, String mimeType) {}

    /**
     * Normalized remote prompt descriptor used for double-pass snapshot comparison and exact
     * argument set validation.
     *
     * @param name exact prompt name
     * @param description prompt description
     * @param requiredArguments exact set of declared argument names
     */
    record RemotePrompt(String name, String description, Set<String> requiredArguments) {}

    /**
     * Performs protocol-specific handshake ({@code discover} for modern, {@code initialize} for
     * legacy) and verifies exact profile compatibility.
     *
     * @param deadline monotonic setup deadline
     * @param traceId trace identifier
     * @return negotiated {@link Capabilities}
     */
    CompletionStage<Capabilities> handshake(Deadline deadline, String traceId);

    /**
     * Fetches one remote page of tool definitions.
     *
     * @param upstreamCursor optional remote cursor
     * @param deadline monotonic operation deadline
     * @param traceId trace identifier
     * @return raw tool page
     */
    CompletionStage<RawPage<ToolDef>> listToolsPage(
            Optional<String> upstreamCursor, Deadline deadline, String traceId);

    /**
     * Fetches one remote page of resource descriptors.
     *
     * @param upstreamCursor optional remote cursor
     * @param deadline monotonic operation deadline
     * @param traceId trace identifier
     * @return raw resource page
     */
    CompletionStage<RawPage<RemoteResource>> listResourcesPage(
            Optional<String> upstreamCursor, Deadline deadline, String traceId);

    /**
     * Reads one remote resource URI and returns validated text blocks.
     *
     * @param uri exact resource URI
     * @param deadline monotonic operation deadline
     * @param traceId trace identifier
     * @return validated text blocks
     */
    CompletionStage<List<Block>> readResource(URI uri, Deadline deadline, String traceId);

    /**
     * Fetches one remote page of prompt descriptors.
     *
     * @param upstreamCursor optional remote cursor
     * @param deadline monotonic operation deadline
     * @param traceId trace identifier
     * @return raw prompt page
     */
    CompletionStage<RawPage<RemotePrompt>> listPromptsPage(
            Optional<String> upstreamCursor, Deadline deadline, String traceId);

    /**
     * Fetches one remote prompt with exact arguments and returns validated role-and-text JSON
     * wrapped in text blocks.
     *
     * @param name exact prompt name
     * @param arguments immutable exact argument map
     * @param deadline monotonic operation deadline
     * @param traceId trace identifier
     * @return validated prompt text blocks
     */
    CompletionStage<List<Block>> getPrompt(
            String name, Map<String, String> arguments, Deadline deadline, String traceId);

    /**
     * Executes one validated tool invocation against the transport, honoring {@code call}'s
     * atomic handoff boundary, forwarding typed progress samples, and populating cancellation hooks.
     *
     * @param definition pinned remote tool definition
     * @param request validated tool request
     * @param call active single-call state machine
     * @param deadline monotonic operation deadline
     * @param traceId trace identifier
     * @return completion stage resolving to the validated {@link ToolResult}
     */
    CompletionStage<ToolResult> callTool(
            ToolDef definition, ToolRequest request, SingleCall call, Deadline deadline, String traceId);

    /**
     * Gracefully closes transport-owned subscriptions and streams within {@code deadline}.
     *
     * @param deadline exclusive UTC cleanup deadline
     * @return completion stage resolving once transport cleanup completes
     */
    CompletionStage<Void> closeGracefully(Instant deadline);
}
