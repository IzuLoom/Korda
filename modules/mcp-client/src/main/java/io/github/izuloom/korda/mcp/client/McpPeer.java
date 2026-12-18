package io.github.izuloom.korda.mcp.client;

import io.github.izuloom.korda.mcp.Block;
import io.github.izuloom.korda.mcp.Page;
import io.github.izuloom.korda.mcp.ToolCall;
import io.github.izuloom.korda.mcp.ToolDef;
import io.github.izuloom.korda.mcp.ToolRequest;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletionStage;

/**
 * Thread-safe authenticated MCP client session owner bound to a single security partition.
 *
 * <p>Hosts must never share an {@code McpPeer} across identities or partitions. Discovery and read
 * stages complete exceptionally with {@link io.github.izuloom.korda.mcp.McpFailure} carrying safe
 * codes ({@code AUTH}, {@code DEADLINE}, {@code CLOSED}, {@code UNAVAILABLE}, {@code BAD_CURSOR},
 * {@code PROTOCOL}, {@code LIMIT}, or validation codes), while tool invocations preserve
 * operational outcomes via {@link ToolCall}.
 */
public interface McpPeer extends AutoCloseable {

    /**
     * Returns the immutable verified capability snapshot negotiated at connect without performing
     * I/O; legal after close for diagnostics.
     *
     * @return non-null capability snapshot
     */
    Capabilities capabilities();

    /**
     * Atomically reads the opaque 192-bit random unpadded base64url directory revision token for
     * the peer's current observed catalog state.
     *
     * @return non-null case-sensitive revision token
     */
    String directoryRevision();

    /**
     * Retrieves one bounded, policy-filtered page of remote tool definitions using either a fresh
     * traversal ({@link Optional#empty()}) or an active peer-local opaque cursor.
     *
     * @param cursor optional local opaque continuation cursor returned by a previous call
     * @return completion stage yielding the immutable page, or failing with {@code BAD_CURSOR} or
     *     another safe {@link io.github.izuloom.korda.mcp.McpFailure} code
     */
    CompletionStage<Page<ToolDef>> listTools(Optional<String> cursor);

    /**
     * Retrieves one bounded, policy-filtered page of visible resource URIs.
     *
     * @param cursor optional local opaque continuation cursor
     * @return completion stage yielding the immutable page of allowed resource URIs
     */
    CompletionStage<Page<URI>> listResources(Optional<String> cursor);

    /**
     * Reads one explicitly visible and policy-authorized text resource without following redirects
     * or secondary URLs.
     *
     * @param uri exact visible resource URI to read
     * @return completion stage yielding validated text content blocks
     */
    CompletionStage<List<Block>> readResource(URI uri);

    /**
     * Retrieves one bounded, policy-filtered page of visible prompt names.
     *
     * @param cursor optional local opaque continuation cursor
     * @return completion stage yielding the immutable page of prompt names
     */
    CompletionStage<Page<String>> listPrompts(Optional<String> cursor);

    /**
     * Resolves one explicitly visible and policy-authorized prompt using an exact snapshot of its
     * declared argument set, returning validated role-and-text JSON wrapped inside text blocks.
     *
     * @param name exact prompt name
     * @param arguments immutable-snapshotted map of exact required argument names to values
     * @return completion stage yielding ordered text blocks representing the prompt messages
     */
    CompletionStage<List<Block>> getPrompt(String name, Map<String, String> arguments);

    /**
     * Snapshots {@link #directoryRevision()} at entry and delegates once to
     * {@link #call(ToolRequest, String)}.
     *
     * @param request non-null tool invocation request
     * @return independent {@link ToolCall} handle
     */
    ToolCall call(ToolRequest request);

    /**
     * Invokes a tool pinned to {@code expectedDirectoryRevision} after validating key, schema,
     * capabilities, deadline, concurrency permit, and authorization without hidden retries.
     *
     * @param request non-null tool invocation request
     * @param expectedDirectoryRevision expected opaque directory revision token
     * @return independent {@link ToolCall} handle resolving {@code REFUSED} before write on stale
     *     revision, closed peer, denied policy, or saturated permits, and {@code UNKNOWN} if a
     *     response is lost after a possible write
     */
    ToolCall call(ToolRequest request, String expectedDirectoryRevision);

    /**
     * Seals admission of new work, allows in-flight calls to settle up to {@code deadline},
     * requests stops, classifies ambiguous work as {@code UNKNOWN}, and releases all peer-owned
     * resources.
     *
     * <p>The first call creates a shared completion stage observed by subsequent calls. Missing
     * cleanup proof completes exceptionally with {@code UNAVAILABLE}.
     *
     * @param deadline exclusive UTC ceiling for graceful drain and cleanup
     * @return shared completion stage resolving on verified cleanup or failing with
     *     {@link io.github.izuloom.korda.mcp.McpFailure}
     */
    CompletionStage<Void> drain(Instant deadline);

    /**
     * Initiates one idempotent nonblocking drain capped at five seconds without blocking the caller
     * or shutting down host-owned executors and services.
     */
    @Override
    void close();
}
