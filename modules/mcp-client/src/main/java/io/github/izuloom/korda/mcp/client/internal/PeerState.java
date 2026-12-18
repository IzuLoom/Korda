package io.github.izuloom.korda.mcp.client.internal;

import io.github.izuloom.korda.mcp.Block;
import io.github.izuloom.korda.mcp.Decision;
import io.github.izuloom.korda.mcp.Identity;
import io.github.izuloom.korda.mcp.Invocation;
import io.github.izuloom.korda.mcp.McpFailure;
import io.github.izuloom.korda.mcp.McpValidation;
import io.github.izuloom.korda.mcp.Outcome;
import io.github.izuloom.korda.mcp.Page;
import io.github.izuloom.korda.mcp.ToolCall;
import io.github.izuloom.korda.mcp.ToolDef;
import io.github.izuloom.korda.mcp.ToolKey;
import io.github.izuloom.korda.mcp.ToolPolicy;
import io.github.izuloom.korda.mcp.ToolRequest;
import io.github.izuloom.korda.mcp.ToolResult;
import io.github.izuloom.korda.mcp.client.Capabilities;
import io.github.izuloom.korda.mcp.client.McpPeer;
import io.github.izuloom.korda.mcp.client.ServerSpec;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Thread-safe authenticated {@link McpPeer} implementation enforcing the {@code READY -> DRAINING
 * -> CLOSED} lifecycle, 16-call per-peer admission semaphore, 192-bit directory revision fencing,
 * double-pass uncached snapshot commitment, pre-dispatch catalog verification, and clean drain.
 */
public final class PeerState implements McpPeer {
    /** Maximum concurrent in-flight tool invocations per peer. */
    public static final int MAX_CONCURRENT_CALLS = 16;

    /** Lifecycle phase of this peer. */
    private enum Lifecycle {
        READY,
        DRAINING,
        CLOSED
    }

    /** Accumulated traversal state carried across paginated public listing calls. */
    private record TraversalAccum<T>(List<T> allItems) {}

    private final ServerSpec spec;
    private final Partition partition;
    private final Capabilities capabilities;
    private final ClientTransportAdapter adapter;
    private final ChildLease childLease;
    private final InvocationPolicy invocationPolicy;
    private final Executor executor;
    private final Clock clock;
    private final CursorTable cursorTable;
    private final Semaphore callPermits = new Semaphore(MAX_CONCURRENT_CALLS);
    private final Set<SingleCall> activeCalls = ConcurrentHashMap.newKeySet();
    private final Map<String, TraversalAccum<ToolDef>> toolTraversals = new ConcurrentHashMap<>();
    private final Map<String, TraversalAccum<ClientTransportAdapter.RemoteResource>> resourceTraversals =
            new ConcurrentHashMap<>();
    private final Map<String, TraversalAccum<ClientTransportAdapter.RemotePrompt>> promptTraversals =
            new ConcurrentHashMap<>();

    private final Object revisionFence = new Object();
    private volatile Lifecycle lifecycle = Lifecycle.READY;
    private volatile String directoryRevision = ClientChecks.randomToken192();
    private volatile Map<String, ToolDef> committedTools;
    private volatile Map<String, ClientTransportAdapter.RemoteResource> committedResources;
    private volatile Map<String, ClientTransportAdapter.RemotePrompt> committedPrompts;
    private final AtomicReference<CompletableFuture<Void>> drainFuture = new AtomicReference<>();

    /**
     * Creates a new {@code READY} peer bound to an already-handshaked transport adapter.
     *
     * @param spec caller server specification
     * @param partition unique peer security partition
     * @param capabilities negotiated capabilities snapshot
     * @param adapter active transport adapter
     * @param childLease optional supervised child lease (null for HTTPS)
     * @param policy host visibility and authorization policy
     * @param executor host-owned executor
     * @param clock UTC clock
     */
    public PeerState(
            ServerSpec spec,
            Partition partition,
            Capabilities capabilities,
            ClientTransportAdapter adapter,
            ChildLease childLease,
            ToolPolicy policy,
            Executor executor,
            Clock clock) {
        this.spec = Objects.requireNonNull(spec, "spec");
        this.partition = Objects.requireNonNull(partition, "partition");
        this.capabilities = Objects.requireNonNull(capabilities, "capabilities");
        this.adapter = Objects.requireNonNull(adapter, "adapter");
        this.childLease = childLease;
        this.invocationPolicy = new InvocationPolicy(policy, spec.origin(), executor);
        this.executor = Objects.requireNonNull(executor, "executor");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.cursorTable = new CursorTable(partition, spec.identity().expiresAt(), clock);
    }

    /** Returns the immutable capability snapshot without I/O, legal even after closure. */
    @Override
    public Capabilities capabilities() {
        return capabilities;
    }

    /** Atomically reads the current opaque 192-bit base64url directory revision token. */
    @Override
    public String directoryRevision() {
        return directoryRevision;
    }

    /**
     * Rotates the directory revision token atomically if {@code expectedCurrent} still matches the
     * active revision, clearing all cursors and committed snapshots.
     *
     * @param expectedCurrent revision observed when an invalidation or drift was detected
     * @return {@code true} if this call rotated the revision
     */
    public boolean invalidateDirectory(String expectedCurrent) {
        synchronized (revisionFence) {
            if (expectedCurrent != null && !directoryRevision.equals(expectedCurrent)) {
                return false;
            }
            directoryRevision = ClientChecks.randomToken192();
            committedTools = null;
            committedResources = null;
            committedPrompts = null;
            cursorTable.clearAll();
            toolTraversals.clear();
            resourceTraversals.clear();
            promptTraversals.clear();
            return true;
        }
    }

    /** Lists one bounded, policy-filtered page of remote tool definitions. */
    @Override
    public CompletionStage<Page<ToolDef>> listTools(Optional<String> cursor) {
        Objects.requireNonNull(cursor, "cursor");
        String traceId = ClientChecks.randomHex128();
        McpFailure pre = checkReadyAndMethod("tools/list", traceId);
        if (pre != null) {
            return CompletableFuture.<Page<ToolDef>>failedFuture(pre).minimalCompletionStage();
        }
        Deadline deadline = Deadline.start(clock, spec.timeout(), spec.identity().expiresAt());
        if (deadline.isExpired()) {
            return CompletableFuture.<Page<ToolDef>>failedFuture(new McpFailure("DEADLINE", traceId))
                    .minimalCompletionStage();
        }

        String startRev;
        Optional<String> upstreamCursor;
        Set<String> seenCursors;
        Set<String> seenNames;
        int pagesSoFar;
        int entriesSoFar;
        List<ToolDef> accumulated;
        try {
            if (cursor.isPresent()) {
                startRev = directoryRevision;
                CursorTable.Entry entry = cursorTable.consume(
                        cursor.get(), CursorTable.Kind.TOOLS, startRev, traceId);
                upstreamCursor = Optional.of(entry.upstreamCursor());
                seenCursors = new HashSet<>(entry.seenUpstreamCursors());
                seenNames = new HashSet<>(entry.seenNames());
                pagesSoFar = entry.pagesSoFar();
                entriesSoFar = entry.entriesSoFar();
                TraversalAccum<ToolDef> prev = toolTraversals.remove(cursor.get());
                accumulated = prev != null ? new ArrayList<>(prev.allItems()) : new ArrayList<>();
            } else {
                startRev = directoryRevision;
                upstreamCursor = Optional.empty();
                seenCursors = new HashSet<>();
                seenNames = new HashSet<>();
                pagesSoFar = 0;
                entriesSoFar = 0;
                accumulated = new ArrayList<>();
            }
        } catch (McpFailure failure) {
            return CompletableFuture.<Page<ToolDef>>failedFuture(failure).minimalCompletionStage();
        }

        CompletableFuture<Page<ToolDef>> out = new CompletableFuture<>();
        adapter.listToolsPage(upstreamCursor, deadline, traceId).whenCompleteAsync((rawPage, err) -> {
            if (err != null) {
                out.completeExceptionally(ClientChecks.classifyFailure(err, "PROTOCOL", traceId));
                return;
            }
            if (!checkRevisionAndLive(startRev, deadline, traceId, out)) {
                return;
            }
            int nextPageCount = pagesSoFar + 1;
            int nextEntryCount = entriesSoFar + rawPage.items().size();
            if (nextPageCount > CursorTable.MAX_PAGES || nextEntryCount > CursorTable.MAX_TRAVERSAL_ENTRIES) {
                out.completeExceptionally(new McpFailure("LIMIT", traceId));
                return;
            }
            if (rawPage.upstreamNextCursor().isPresent() && rawPage.items().isEmpty()) {
                out.completeExceptionally(new McpFailure("PROTOCOL", traceId));
                return;
            }

            List<ToolDef> visibleItems = new ArrayList<>();
            for (ToolDef def : rawPage.items()) {
                if (!seenNames.add(def.key().name())) {
                    invalidateDirectory(startRev);
                    out.completeExceptionally(new McpFailure("PROTOCOL", traceId));
                    return;
                }
                accumulated.add(def);
                if (invocationPolicy.isVisible(spec.identity(), def.key())) {
                    visibleItems.add(def);
                }
            }

            if (rawPage.upstreamNextCursor().isPresent()) {
                try {
                    String localNext = cursorTable.issue(
                            CursorTable.Kind.TOOLS,
                            startRev,
                            rawPage.upstreamNextCursor().get(),
                            seenCursors,
                            seenNames,
                            nextPageCount,
                            nextEntryCount,
                            traceId);
                    toolTraversals.put(localNext, new TraversalAccum<>(List.copyOf(accumulated)));
                    if (!checkRevisionAndLive(startRev, deadline, traceId, out)) {
                        toolTraversals.remove(localNext);
                        return;
                    }
                    out.complete(new Page<>(List.copyOf(visibleItems), Optional.of(localNext)));
                } catch (McpFailure failure) {
                    out.completeExceptionally(failure);
                }
                return;
            }

            // Final page: perform bounded uncached verification traversal before committing snapshot.
            traverseAllTools(deadline, traceId).whenCompleteAsync((secondPass, verifyErr) -> {
                if (verifyErr != null) {
                    out.completeExceptionally(ClientChecks.classifyFailure(verifyErr, "PROTOCOL", traceId));
                    return;
                }
                if (!checkRevisionAndLive(startRev, deadline, traceId, out)) {
                    return;
                }
                Map<String, ToolDef> firstMap = indexTools(accumulated);
                Map<String, ToolDef> secondMap = indexTools(secondPass);
                if (!toolsEqual(firstMap, secondMap)) {
                    invalidateDirectory(startRev);
                    out.completeExceptionally(new McpFailure("BAD_CURSOR", traceId));
                    return;
                }
                synchronized (revisionFence) {
                    if (lifecycle != Lifecycle.READY) {
                        out.completeExceptionally(new McpFailure("CLOSED", traceId));
                        return;
                    }
                    if (!directoryRevision.equals(startRev)) {
                        out.completeExceptionally(new McpFailure("BAD_CURSOR", traceId));
                        return;
                    }
                    if (committedTools != null && !toolsEqual(committedTools, firstMap)) {
                        invalidateDirectory(startRev);
                        out.completeExceptionally(new McpFailure("BAD_CURSOR", traceId));
                        return;
                    }
                    committedTools = firstMap;
                }
                out.complete(new Page<>(List.copyOf(visibleItems), Optional.empty()));
            }, executor);
        }, executor);
        return out.minimalCompletionStage();
    }

    /** Lists one bounded, policy-filtered page of visible resource URIs. */
    @Override
    public CompletionStage<Page<URI>> listResources(Optional<String> cursor) {
        Objects.requireNonNull(cursor, "cursor");
        String traceId = ClientChecks.randomHex128();
        McpFailure pre = checkReadyAndMethod("resources/list", traceId);
        if (pre != null) {
            return CompletableFuture.<Page<URI>>failedFuture(pre).minimalCompletionStage();
        }
        Deadline deadline = Deadline.start(clock, spec.timeout(), spec.identity().expiresAt());
        if (deadline.isExpired()) {
            return CompletableFuture.<Page<URI>>failedFuture(new McpFailure("DEADLINE", traceId))
                    .minimalCompletionStage();
        }

        String startRev;
        Optional<String> upstreamCursor;
        Set<String> seenCursors;
        Set<String> seenUris;
        int pagesSoFar;
        int entriesSoFar;
        List<ClientTransportAdapter.RemoteResource> accumulated;
        try {
            if (cursor.isPresent()) {
                startRev = directoryRevision;
                CursorTable.Entry entry = cursorTable.consume(
                        cursor.get(), CursorTable.Kind.RESOURCES, startRev, traceId);
                upstreamCursor = Optional.of(entry.upstreamCursor());
                seenCursors = new HashSet<>(entry.seenUpstreamCursors());
                seenUris = new HashSet<>(entry.seenNames());
                pagesSoFar = entry.pagesSoFar();
                entriesSoFar = entry.entriesSoFar();
                TraversalAccum<ClientTransportAdapter.RemoteResource> prev = resourceTraversals.remove(cursor.get());
                accumulated = prev != null ? new ArrayList<>(prev.allItems()) : new ArrayList<>();
            } else {
                startRev = directoryRevision;
                upstreamCursor = Optional.empty();
                seenCursors = new HashSet<>();
                seenUris = new HashSet<>();
                pagesSoFar = 0;
                entriesSoFar = 0;
                accumulated = new ArrayList<>();
            }
        } catch (McpFailure failure) {
            return CompletableFuture.<Page<URI>>failedFuture(failure).minimalCompletionStage();
        }

        CompletableFuture<Page<URI>> out = new CompletableFuture<>();
        adapter.listResourcesPage(upstreamCursor, deadline, traceId).whenCompleteAsync((rawPage, err) -> {
            if (err != null) {
                out.completeExceptionally(ClientChecks.classifyFailure(err, "PROTOCOL", traceId));
                return;
            }
            if (!checkRevisionAndLive(startRev, deadline, traceId, out)) {
                return;
            }
            int nextPageCount = pagesSoFar + 1;
            int nextEntryCount = entriesSoFar + rawPage.items().size();
            if (nextPageCount > CursorTable.MAX_PAGES || nextEntryCount > CursorTable.MAX_TRAVERSAL_ENTRIES) {
                out.completeExceptionally(new McpFailure("LIMIT", traceId));
                return;
            }
            if (rawPage.upstreamNextCursor().isPresent() && rawPage.items().isEmpty()) {
                out.completeExceptionally(new McpFailure("PROTOCOL", traceId));
                return;
            }

            List<URI> visibleItems = new ArrayList<>();
            for (ClientTransportAdapter.RemoteResource res : rawPage.items()) {
                String rawUri = res.uri().toString();
                if (!seenUris.add(rawUri)) {
                    invalidateDirectory(startRev);
                    out.completeExceptionally(new McpFailure("PROTOCOL", traceId));
                    return;
                }
                accumulated.add(res);
                if (invocationPolicy.isResourceVisible(spec.identity(), res.uri())) {
                    visibleItems.add(res.uri());
                }
            }

            if (rawPage.upstreamNextCursor().isPresent()) {
                try {
                    String localNext = cursorTable.issue(
                            CursorTable.Kind.RESOURCES,
                            startRev,
                            rawPage.upstreamNextCursor().get(),
                            seenCursors,
                            seenUris,
                            nextPageCount,
                            nextEntryCount,
                            traceId);
                    resourceTraversals.put(localNext, new TraversalAccum<>(List.copyOf(accumulated)));
                    if (!checkRevisionAndLive(startRev, deadline, traceId, out)) {
                        resourceTraversals.remove(localNext);
                        return;
                    }
                    out.complete(new Page<>(List.copyOf(visibleItems), Optional.of(localNext)));
                } catch (McpFailure failure) {
                    out.completeExceptionally(failure);
                }
                return;
            }

            traverseAllResources(deadline, traceId).whenCompleteAsync((secondPass, verifyErr) -> {
                if (verifyErr != null) {
                    out.completeExceptionally(ClientChecks.classifyFailure(verifyErr, "PROTOCOL", traceId));
                    return;
                }
                if (!checkRevisionAndLive(startRev, deadline, traceId, out)) {
                    return;
                }
                Map<String, ClientTransportAdapter.RemoteResource> firstMap = indexResources(accumulated);
                Map<String, ClientTransportAdapter.RemoteResource> secondMap = indexResources(secondPass);
                if (!firstMap.equals(secondMap)) {
                    invalidateDirectory(startRev);
                    out.completeExceptionally(new McpFailure("BAD_CURSOR", traceId));
                    return;
                }
                synchronized (revisionFence) {
                    if (lifecycle != Lifecycle.READY) {
                        out.completeExceptionally(new McpFailure("CLOSED", traceId));
                        return;
                    }
                    if (!directoryRevision.equals(startRev)) {
                        out.completeExceptionally(new McpFailure("BAD_CURSOR", traceId));
                        return;
                    }
                    if (committedResources != null && !committedResources.equals(firstMap)) {
                        invalidateDirectory(startRev);
                        out.completeExceptionally(new McpFailure("BAD_CURSOR", traceId));
                        return;
                    }
                    committedResources = firstMap;
                }
                out.complete(new Page<>(List.copyOf(visibleItems), Optional.empty()));
            }, executor);
        }, executor);
        return out.minimalCompletionStage();
    }

    /** Reads one explicitly visible and policy-authorized resource without following redirects. */
    @Override
    public CompletionStage<List<Block>> readResource(URI uri) {
        ClientChecks.requireSafeResourceUri(uri);
        String traceId = ClientChecks.randomHex128();
        McpFailure pre = checkReadyAndMethod("resources/read", traceId);
        if (pre != null) {
            return CompletableFuture.<List<Block>>failedFuture(pre).minimalCompletionStage();
        }
        Deadline deadline = Deadline.start(clock, spec.timeout(), spec.identity().expiresAt());
        if (deadline.isExpired()) {
            return CompletableFuture.<List<Block>>failedFuture(new McpFailure("DEADLINE", traceId))
                    .minimalCompletionStage();
        }
        String rawUri = uri.toString();
        Map<String, ClientTransportAdapter.RemoteResource> snapshot = committedResources;
        if (snapshot == null || !snapshot.containsKey(rawUri)) {
            return CompletableFuture.<List<Block>>failedFuture(new McpFailure("AUTH", traceId))
                    .minimalCompletionStage();
        }
        if (!invocationPolicy.isResourceVisible(spec.identity(), uri)) {
            return CompletableFuture.<List<Block>>failedFuture(new McpFailure("AUTH", traceId))
                    .minimalCompletionStage();
        }
        String startRev = directoryRevision;
        Invocation inv = invocationPolicy.resourceReadInvocation(
                spec.identity(), uri, deadline.utcInstant(), traceId);
        CompletableFuture<List<Block>> out = new CompletableFuture<>();
        invocationPolicy.authorize(inv).whenCompleteAsync((decision, authErr) -> {
            if (authErr != null || decision != Decision.ALLOW) {
                out.completeExceptionally(new McpFailure("AUTH", traceId));
                return;
            }
            if (!checkReadyLiveAndSameRev(startRev, deadline, traceId, out)) {
                return;
            }
            adapter.readResource(uri, deadline, traceId).whenCompleteAsync((blocks, readErr) -> {
                if (readErr != null) {
                    out.completeExceptionally(ClientChecks.classifyFailure(readErr, "PROTOCOL", traceId));
                    return;
                }
                if (!invocationPolicy.isResourceVisible(spec.identity(), uri)
                        || !spec.identity().expiresAt().isAfter(clock.instant())) {
                    out.completeExceptionally(new McpFailure("AUTH", traceId));
                    return;
                }
                if (lifecycle != Lifecycle.READY) {
                    out.completeExceptionally(new McpFailure("CLOSED", traceId));
                    return;
                }
                try {
                    validateBlocksBudget(blocks, traceId);
                    out.complete(List.copyOf(blocks));
                } catch (McpFailure failure) {
                    out.completeExceptionally(failure);
                }
            }, executor);
        }, executor);
        return out.minimalCompletionStage();
    }

    /** Lists one bounded, policy-filtered page of visible prompt names. */
    @Override
    public CompletionStage<Page<String>> listPrompts(Optional<String> cursor) {
        Objects.requireNonNull(cursor, "cursor");
        String traceId = ClientChecks.randomHex128();
        McpFailure pre = checkReadyAndMethod("prompts/list", traceId);
        if (pre != null) {
            return CompletableFuture.<Page<String>>failedFuture(pre).minimalCompletionStage();
        }
        Deadline deadline = Deadline.start(clock, spec.timeout(), spec.identity().expiresAt());
        if (deadline.isExpired()) {
            return CompletableFuture.<Page<String>>failedFuture(new McpFailure("DEADLINE", traceId))
                    .minimalCompletionStage();
        }

        String startRev;
        Optional<String> upstreamCursor;
        Set<String> seenCursors;
        Set<String> seenNames;
        int pagesSoFar;
        int entriesSoFar;
        List<ClientTransportAdapter.RemotePrompt> accumulated;
        try {
            if (cursor.isPresent()) {
                startRev = directoryRevision;
                CursorTable.Entry entry = cursorTable.consume(
                        cursor.get(), CursorTable.Kind.PROMPTS, startRev, traceId);
                upstreamCursor = Optional.of(entry.upstreamCursor());
                seenCursors = new HashSet<>(entry.seenUpstreamCursors());
                seenNames = new HashSet<>(entry.seenNames());
                pagesSoFar = entry.pagesSoFar();
                entriesSoFar = entry.entriesSoFar();
                TraversalAccum<ClientTransportAdapter.RemotePrompt> prev = promptTraversals.remove(cursor.get());
                accumulated = prev != null ? new ArrayList<>(prev.allItems()) : new ArrayList<>();
            } else {
                startRev = directoryRevision;
                upstreamCursor = Optional.empty();
                seenCursors = new HashSet<>();
                seenNames = new HashSet<>();
                pagesSoFar = 0;
                entriesSoFar = 0;
                accumulated = new ArrayList<>();
            }
        } catch (McpFailure failure) {
            return CompletableFuture.<Page<String>>failedFuture(failure).minimalCompletionStage();
        }

        CompletableFuture<Page<String>> out = new CompletableFuture<>();
        adapter.listPromptsPage(upstreamCursor, deadline, traceId).whenCompleteAsync((rawPage, err) -> {
            if (err != null) {
                out.completeExceptionally(ClientChecks.classifyFailure(err, "PROTOCOL", traceId));
                return;
            }
            if (!checkRevisionAndLive(startRev, deadline, traceId, out)) {
                return;
            }
            int nextPageCount = pagesSoFar + 1;
            int nextEntryCount = entriesSoFar + rawPage.items().size();
            if (nextPageCount > CursorTable.MAX_PAGES || nextEntryCount > CursorTable.MAX_TRAVERSAL_ENTRIES) {
                out.completeExceptionally(new McpFailure("LIMIT", traceId));
                return;
            }
            if (rawPage.upstreamNextCursor().isPresent() && rawPage.items().isEmpty()) {
                out.completeExceptionally(new McpFailure("PROTOCOL", traceId));
                return;
            }

            List<String> visibleNames = new ArrayList<>();
            for (ClientTransportAdapter.RemotePrompt prompt : rawPage.items()) {
                if (!seenNames.add(prompt.name())) {
                    invalidateDirectory(startRev);
                    out.completeExceptionally(new McpFailure("PROTOCOL", traceId));
                    return;
                }
                accumulated.add(prompt);
                if (invocationPolicy.isPromptVisible(spec.identity(), prompt.name())) {
                    visibleNames.add(prompt.name());
                }
            }

            if (rawPage.upstreamNextCursor().isPresent()) {
                try {
                    String localNext = cursorTable.issue(
                            CursorTable.Kind.PROMPTS,
                            startRev,
                            rawPage.upstreamNextCursor().get(),
                            seenCursors,
                            seenNames,
                            nextPageCount,
                            nextEntryCount,
                            traceId);
                    promptTraversals.put(localNext, new TraversalAccum<>(List.copyOf(accumulated)));
                    if (!checkRevisionAndLive(startRev, deadline, traceId, out)) {
                        promptTraversals.remove(localNext);
                        return;
                    }
                    out.complete(new Page<>(List.copyOf(visibleNames), Optional.of(localNext)));
                } catch (McpFailure failure) {
                    out.completeExceptionally(failure);
                }
                return;
            }

            traverseAllPrompts(deadline, traceId).whenCompleteAsync((secondPass, verifyErr) -> {
                if (verifyErr != null) {
                    out.completeExceptionally(ClientChecks.classifyFailure(verifyErr, "PROTOCOL", traceId));
                    return;
                }
                if (!checkRevisionAndLive(startRev, deadline, traceId, out)) {
                    return;
                }
                Map<String, ClientTransportAdapter.RemotePrompt> firstMap = indexPrompts(accumulated);
                Map<String, ClientTransportAdapter.RemotePrompt> secondMap = indexPrompts(secondPass);
                if (!firstMap.equals(secondMap)) {
                    invalidateDirectory(startRev);
                    out.completeExceptionally(new McpFailure("BAD_CURSOR", traceId));
                    return;
                }
                synchronized (revisionFence) {
                    if (lifecycle != Lifecycle.READY) {
                        out.completeExceptionally(new McpFailure("CLOSED", traceId));
                        return;
                    }
                    if (!directoryRevision.equals(startRev)) {
                        out.completeExceptionally(new McpFailure("BAD_CURSOR", traceId));
                        return;
                    }
                    if (committedPrompts != null && !committedPrompts.equals(firstMap)) {
                        invalidateDirectory(startRev);
                        out.completeExceptionally(new McpFailure("BAD_CURSOR", traceId));
                        return;
                    }
                    committedPrompts = firstMap;
                }
                out.complete(new Page<>(List.copyOf(visibleNames), Optional.empty()));
            }, executor);
        }, executor);
        return out.minimalCompletionStage();
    }

    /** Retrieves one explicitly visible and policy-authorized prompt with exact declared arguments. */
    @Override
    public CompletionStage<List<Block>> getPrompt(String name, Map<String, String> arguments) {
        ClientChecks.requireMcpName(name, "name");
        Map<String, String> snapshotArgs = InvocationPolicy.validateAndSnapshotPromptArgs(arguments);
        String traceId = ClientChecks.randomHex128();
        McpFailure pre = checkReadyAndMethod("prompts/get", traceId);
        if (pre != null) {
            return CompletableFuture.<List<Block>>failedFuture(pre).minimalCompletionStage();
        }
        Deadline deadline = Deadline.start(clock, spec.timeout(), spec.identity().expiresAt());
        if (deadline.isExpired()) {
            return CompletableFuture.<List<Block>>failedFuture(new McpFailure("DEADLINE", traceId))
                    .minimalCompletionStage();
        }
        Map<String, ClientTransportAdapter.RemotePrompt> snapshot = committedPrompts;
        if (snapshot == null || !snapshot.containsKey(name)) {
            return CompletableFuture.<List<Block>>failedFuture(new McpFailure("AUTH", traceId))
                    .minimalCompletionStage();
        }
        ClientTransportAdapter.RemotePrompt promptDef = snapshot.get(name);
        if (!snapshotArgs.keySet().equals(promptDef.requiredArguments())) {
            return CompletableFuture.<List<Block>>failedFuture(new McpFailure("BAD_INPUT", traceId))
                    .minimalCompletionStage();
        }
        if (!invocationPolicy.isPromptVisible(spec.identity(), name)) {
            return CompletableFuture.<List<Block>>failedFuture(new McpFailure("AUTH", traceId))
                    .minimalCompletionStage();
        }
        String startRev = directoryRevision;
        Invocation inv = invocationPolicy.promptGetInvocation(
                spec.identity(), name, snapshotArgs, deadline.utcInstant(), traceId);
        CompletableFuture<List<Block>> out = new CompletableFuture<>();
        invocationPolicy.authorize(inv).whenCompleteAsync((decision, authErr) -> {
            if (authErr != null || decision != Decision.ALLOW) {
                out.completeExceptionally(new McpFailure("AUTH", traceId));
                return;
            }
            if (!checkReadyLiveAndSameRev(startRev, deadline, traceId, out)) {
                return;
            }
            adapter.getPrompt(name, snapshotArgs, deadline, traceId).whenCompleteAsync((blocks, getErr) -> {
                if (getErr != null) {
                    out.completeExceptionally(ClientChecks.classifyFailure(getErr, "PROTOCOL", traceId));
                    return;
                }
                if (!invocationPolicy.isPromptVisible(spec.identity(), name)
                        || !spec.identity().expiresAt().isAfter(clock.instant())) {
                    out.completeExceptionally(new McpFailure("AUTH", traceId));
                    return;
                }
                if (lifecycle != Lifecycle.READY) {
                    out.completeExceptionally(new McpFailure("CLOSED", traceId));
                    return;
                }
                try {
                    validateBlocksBudget(blocks, traceId);
                    out.complete(List.copyOf(blocks));
                } catch (McpFailure failure) {
                    out.completeExceptionally(failure);
                }
            }, executor);
        }, executor);
        return out.minimalCompletionStage();
    }

    /** Snapshots the current directory revision token and delegates once to the guarded overload. */
    @Override
    public ToolCall call(ToolRequest request) {
        Objects.requireNonNull(request, "request");
        return call(request, directoryRevision);
    }

    /**
     * Validates request, permit capacity, committed snapshot, uncached pre-dispatch snapshot
     * equality, policy authorization, and directory revision fence before executing once.
     */
    @Override
    public ToolCall call(ToolRequest request, String expectedDirectoryRevision) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(expectedDirectoryRevision, "expectedDirectoryRevision");
        if (expectedDirectoryRevision.isEmpty()) {
            throw new IllegalArgumentException("expectedDirectoryRevision must not be empty");
        }
        if (lifecycle != Lifecycle.READY
                || !capabilities.methods().contains("tools/call")
                || !directoryRevision.equals(expectedDirectoryRevision)
                || !spec.identity().expiresAt().isAfter(clock.instant())) {
            return SingleCall.refused(executor);
        }
        Deadline deadline = Deadline.start(
                clock, spec.timeout(), spec.identity().expiresAt(), request.deadline());
        if (deadline.isExpired()) {
            return SingleCall.refused(executor);
        }

        Map<String, ToolDef> baseline = committedTools;
        if (baseline == null) {
            return SingleCall.refused(executor);
        }
        ToolDef def = baseline.get(request.key().name());
        if (def == null || !def.key().equals(request.key())) {
            return SingleCall.refused(executor);
        }
        try {
            McpValidation.arguments(def, request);
        } catch (McpFailure failure) {
            return SingleCall.refused(executor);
        }

        if (!callPermits.tryAcquire()) {
            return SingleCall.refused(executor);
        }

        AtomicReference<SingleCall> selfRef = new AtomicReference<>();
        SingleCall call = new SingleCall(executor, () -> {
            SingleCall self = selfRef.get();
            if (self != null) {
                activeCalls.remove(self);
            }
            callPermits.release();
        });
        selfRef.set(call);
        activeCalls.add(call);

        if (lifecycle != Lifecycle.READY) {
            call.finish(new ToolResult(Outcome.REFUSED, List.of(), Optional.empty(), Optional.empty()));
            return call;
        }

        String traceId = ClientChecks.randomHex128();
        executor.execute(() -> runGuardedCall(def, baseline, request, expectedDirectoryRevision, call, deadline, traceId));
        return call;
    }

    /**
     * Seals admission, lets active calls settle until {@code deadline}, requests cancellation,
     * classifies ambiguous work as {@code UNKNOWN}, closes transport and child lease, and proves
     * cleanup.
     */
    @Override
    public CompletionStage<Void> drain(Instant deadline) {
        Objects.requireNonNull(deadline, "deadline");
        CompletableFuture<Void> existing = drainFuture.get();
        if (existing != null) {
            return existing.minimalCompletionStage();
        }
        CompletableFuture<Void> created = new CompletableFuture<>();
        if (!drainFuture.compareAndSet(null, created)) {
            return drainFuture.get().minimalCompletionStage();
        }
        synchronized (revisionFence) {
            lifecycle = Lifecycle.DRAINING;
            directoryRevision = ClientChecks.randomToken192();
            committedTools = null;
            committedResources = null;
            committedPrompts = null;
            cursorTable.clearAll();
            toolTraversals.clear();
            resourceTraversals.clear();
            promptTraversals.clear();
        }
        String traceId = ClientChecks.randomHex128();
        executor.execute(() -> performDrain(deadline, traceId, created));
        return created.minimalCompletionStage();
    }

    /** Initiates one idempotent nonblocking drain capped at five seconds. */
    @Override
    public void close() {
        drain(clock.instant().plusSeconds(5));
    }

    /** Returns the owning security partition (for internal verification tests). */
    public Partition partition() {
        return partition;
    }

    /** Executes pre-dispatch uncached catalog comparison, authorization, revision fence, and transport send. */
    private void runGuardedCall(
            ToolDef def,
            Map<String, ToolDef> baseline,
            ToolRequest request,
            String expectedDirectoryRevision,
            SingleCall call,
            Deadline deadline,
            String traceId) {
        if (call.isTerminal() || lifecycle != Lifecycle.READY || deadline.isExpired()) {
            call.finishByWriteBoundary();
            return;
        }

        // Pre-dispatch uncached traversal verifying remote snapshot stability before any write.
        traverseAllTools(deadline, traceId).whenCompleteAsync((freshTools, scanErr) -> {
            if (call.isTerminal()) {
                return;
            }
            if (scanErr != null || lifecycle != Lifecycle.READY || deadline.isExpired()) {
                call.finishByWriteBoundary();
                return;
            }
            Map<String, ToolDef> freshMap = indexTools(freshTools);
            if (!toolsEqual(baseline, freshMap)) {
                invalidateDirectory(expectedDirectoryRevision);
                call.finish(new ToolResult(Outcome.REFUSED, List.of(), Optional.empty(), Optional.empty()));
                return;
            }
            if (!invocationPolicy.isVisible(spec.identity(), def.key())) {
                call.finish(new ToolResult(Outcome.REFUSED, List.of(), Optional.empty(), Optional.empty()));
                return;
            }
            Invocation inv = new Invocation(spec.identity(), ClientChecks.randomHex128(), traceId, request);
            invocationPolicy.authorize(inv).whenCompleteAsync((decision, authErr) -> {
                if (call.isTerminal()) {
                    return;
                }
                if (authErr != null || decision != Decision.ALLOW) {
                    call.finish(new ToolResult(Outcome.REFUSED, List.of(), Optional.empty(), Optional.empty()));
                    return;
                }

                // Serialize final revision check, deadline/expiry check, and write handoff with invalidation.
                synchronized (revisionFence) {
                    if (call.isTerminal()
                            || lifecycle != Lifecycle.READY
                            || deadline.isExpired()
                            || !spec.identity().expiresAt().isAfter(clock.instant())
                            || !directoryRevision.equals(expectedDirectoryRevision)) {
                        call.finish(new ToolResult(Outcome.REFUSED, List.of(), Optional.empty(), Optional.empty()));
                        return;
                    }
                    if (!call.markHandedOff(null)) {
                        return;
                    }
                }

                // Arm monotonic deadline timer for handed-off call.
                long remNanos = deadline.remainingNanos();
                if (remNanos <= 0L) {
                    call.cancel();
                    call.finishByWriteBoundary();
                    return;
                }
                CompletableFuture.delayedExecutor(remNanos, TimeUnit.NANOSECONDS, executor).execute(() -> {
                    if (!call.isTerminal()) {
                        call.cancel();
                        call.finishByWriteBoundary();
                    }
                });

                adapter.callTool(def, request, call, deadline, traceId).whenCompleteAsync((result, callErr) -> {
                    if (call.isTerminal()) {
                        return;
                    }
                    if (callErr != null || result == null) {
                        call.finishByWriteBoundary();
                        return;
                    }
                    try {
                        McpValidation.result(def, result);
                    } catch (McpFailure invalidOutput) {
                        call.finish(new ToolResult(Outcome.UNKNOWN, List.of(), Optional.empty(), Optional.empty()));
                        return;
                    }
                    call.finish(result);
                }, executor);
            }, executor);
        }, executor);
    }

    /** Executes graceful active-call settlement, transport close, and child-lease stop proof. */
    private void performDrain(Instant deadline, String traceId, CompletableFuture<Void> target) {
        List<SingleCall> snapshot = new ArrayList<>(activeCalls);
        for (SingleCall call : snapshot) {
            if (!call.isHandedOff()) {
                call.finish(new ToolResult(Outcome.REFUSED, List.of(), Optional.empty(), Optional.empty()));
            }
        }
        List<CompletableFuture<ToolResult>> waiting = new ArrayList<>();
        for (SingleCall call : snapshot) {
            if (!call.isTerminal()) {
                waiting.add(call.result().toCompletableFuture());
            }
        }

        Duration waitBudget = Duration.between(clock.instant(), deadline);
        if (waitBudget.isNegative()) {
            waitBudget = Duration.ZERO;
        }
        CompletableFuture<Void> settled = waiting.isEmpty()
                ? CompletableFuture.completedFuture(null)
                : CompletableFuture.allOf(waiting.toArray(new CompletableFuture<?>[0]));

        if (!waiting.isEmpty() && !waitBudget.isZero()) {
            CompletableFuture<Void> timeoutSignal = new CompletableFuture<>();
            CompletableFuture.delayedExecutor(
                    Math.max(1L, waitBudget.toMillis()), TimeUnit.MILLISECONDS, executor)
                    .execute(() -> timeoutSignal.complete(null));
            settled = CompletableFuture.anyOf(settled, timeoutSignal).thenApply(ignored -> null);
        } else if (!waiting.isEmpty()) {
            settled = CompletableFuture.completedFuture(null);
        }

        settled.whenCompleteAsync((ignored, err) -> {
            for (SingleCall call : new ArrayList<>(activeCalls)) {
                if (!call.isTerminal()) {
                    call.cancel();
                    call.finishByWriteBoundary();
                }
            }
            adapter.closeGracefully(deadline).whenCompleteAsync((v, adapterErr) -> {
                if (childLease != null) {
                    childLease.stop(deadline, traceId).whenCompleteAsync((v2, childErr) -> {
                        lifecycle = Lifecycle.CLOSED;
                        if (childErr != null) {
                            target.completeExceptionally(ClientChecks.classifyFailure(childErr, "UNAVAILABLE", traceId));
                        } else if (adapterErr != null) {
                            target.completeExceptionally(ClientChecks.classifyFailure(adapterErr, "UNAVAILABLE", traceId));
                        } else {
                            target.complete(null);
                        }
                    }, executor);
                } else {
                    lifecycle = Lifecycle.CLOSED;
                    if (adapterErr != null) {
                        target.completeExceptionally(ClientChecks.classifyFailure(adapterErr, "UNAVAILABLE", traceId));
                    } else {
                        target.complete(null);
                    }
                }
            }, executor);
        }, executor);
    }

    /** Performs an internal bounded uncached traversal of all remote tool pages. */
    private CompletionStage<List<ToolDef>> traverseAllTools(Deadline deadline, String traceId) {
        CompletableFuture<List<ToolDef>> out = new CompletableFuture<>();
        traverseToolsStep(Optional.empty(), new HashSet<>(), new HashSet<>(), 0, 0, new ArrayList<>(), deadline, traceId, out);
        return out;
    }

    /** Recursively advances one uncached tool page during internal verification. */
    private void traverseToolsStep(
            Optional<String> upstreamCursor,
            Set<String> seenCursors,
            Set<String> seenNames,
            int pages,
            int entries,
            List<ToolDef> acc,
            Deadline deadline,
            String traceId,
            CompletableFuture<List<ToolDef>> out) {
        if (deadline.isExpired()) {
            out.completeExceptionally(new McpFailure("DEADLINE", traceId));
            return;
        }
        adapter.listToolsPage(upstreamCursor, deadline, traceId).whenCompleteAsync((page, err) -> {
            if (err != null) {
                out.completeExceptionally(ClientChecks.classifyFailure(err, "PROTOCOL", traceId));
                return;
            }
            int nextPages = pages + 1;
            int nextEntries = entries + page.items().size();
            if (nextPages > CursorTable.MAX_PAGES || nextEntries > CursorTable.MAX_TRAVERSAL_ENTRIES) {
                out.completeExceptionally(new McpFailure("LIMIT", traceId));
                return;
            }
            if (page.upstreamNextCursor().isPresent() && page.items().isEmpty()) {
                out.completeExceptionally(new McpFailure("PROTOCOL", traceId));
                return;
            }
            for (ToolDef def : page.items()) {
                if (!seenNames.add(def.key().name())) {
                    out.completeExceptionally(new McpFailure("PROTOCOL", traceId));
                    return;
                }
                acc.add(def);
            }
            if (page.upstreamNextCursor().isEmpty()) {
                out.complete(List.copyOf(acc));
                return;
            }
            String nextCursor = page.upstreamNextCursor().get();
            if (!seenCursors.add(nextCursor)) {
                out.completeExceptionally(new McpFailure("BAD_CURSOR", traceId));
                return;
            }
            traverseToolsStep(
                    Optional.of(nextCursor), seenCursors, seenNames, nextPages, nextEntries, acc, deadline, traceId, out);
        }, executor);
    }

    /** Performs an internal bounded uncached traversal of all remote resource pages. */
    private CompletionStage<List<ClientTransportAdapter.RemoteResource>> traverseAllResources(
            Deadline deadline, String traceId) {
        CompletableFuture<List<ClientTransportAdapter.RemoteResource>> out = new CompletableFuture<>();
        traverseResourcesStep(Optional.empty(), new HashSet<>(), new HashSet<>(), 0, 0, new ArrayList<>(), deadline, traceId, out);
        return out;
    }

    /** Recursively advances one uncached resource page during internal verification. */
    private void traverseResourcesStep(
            Optional<String> upstreamCursor,
            Set<String> seenCursors,
            Set<String> seenUris,
            int pages,
            int entries,
            List<ClientTransportAdapter.RemoteResource> acc,
            Deadline deadline,
            String traceId,
            CompletableFuture<List<ClientTransportAdapter.RemoteResource>> out) {
        if (deadline.isExpired()) {
            out.completeExceptionally(new McpFailure("DEADLINE", traceId));
            return;
        }
        adapter.listResourcesPage(upstreamCursor, deadline, traceId).whenCompleteAsync((page, err) -> {
            if (err != null) {
                out.completeExceptionally(ClientChecks.classifyFailure(err, "PROTOCOL", traceId));
                return;
            }
            int nextPages = pages + 1;
            int nextEntries = entries + page.items().size();
            if (nextPages > CursorTable.MAX_PAGES || nextEntries > CursorTable.MAX_TRAVERSAL_ENTRIES) {
                out.completeExceptionally(new McpFailure("LIMIT", traceId));
                return;
            }
            if (page.upstreamNextCursor().isPresent() && page.items().isEmpty()) {
                out.completeExceptionally(new McpFailure("PROTOCOL", traceId));
                return;
            }
            for (ClientTransportAdapter.RemoteResource res : page.items()) {
                if (!seenUris.add(res.uri().toString())) {
                    out.completeExceptionally(new McpFailure("PROTOCOL", traceId));
                    return;
                }
                acc.add(res);
            }
            if (page.upstreamNextCursor().isEmpty()) {
                out.complete(List.copyOf(acc));
                return;
            }
            String nextCursor = page.upstreamNextCursor().get();
            if (!seenCursors.add(nextCursor)) {
                out.completeExceptionally(new McpFailure("BAD_CURSOR", traceId));
                return;
            }
            traverseResourcesStep(
                    Optional.of(nextCursor), seenCursors, seenUris, nextPages, nextEntries, acc, deadline, traceId, out);
        }, executor);
    }

    /** Performs an internal bounded uncached traversal of all remote prompt pages. */
    private CompletionStage<List<ClientTransportAdapter.RemotePrompt>> traverseAllPrompts(
            Deadline deadline, String traceId) {
        CompletableFuture<List<ClientTransportAdapter.RemotePrompt>> out = new CompletableFuture<>();
        traversePromptsStep(Optional.empty(), new HashSet<>(), new HashSet<>(), 0, 0, new ArrayList<>(), deadline, traceId, out);
        return out;
    }

    /** Recursively advances one uncached prompt page during internal verification. */
    private void traversePromptsStep(
            Optional<String> upstreamCursor,
            Set<String> seenCursors,
            Set<String> seenNames,
            int pages,
            int entries,
            List<ClientTransportAdapter.RemotePrompt> acc,
            Deadline deadline,
            String traceId,
            CompletableFuture<List<ClientTransportAdapter.RemotePrompt>> out) {
        if (deadline.isExpired()) {
            out.completeExceptionally(new McpFailure("DEADLINE", traceId));
            return;
        }
        adapter.listPromptsPage(upstreamCursor, deadline, traceId).whenCompleteAsync((page, err) -> {
            if (err != null) {
                out.completeExceptionally(ClientChecks.classifyFailure(err, "PROTOCOL", traceId));
                return;
            }
            int nextPages = pages + 1;
            int nextEntries = entries + page.items().size();
            if (nextPages > CursorTable.MAX_PAGES || nextEntries > CursorTable.MAX_TRAVERSAL_ENTRIES) {
                out.completeExceptionally(new McpFailure("LIMIT", traceId));
                return;
            }
            if (page.upstreamNextCursor().isPresent() && page.items().isEmpty()) {
                out.completeExceptionally(new McpFailure("PROTOCOL", traceId));
                return;
            }
            for (ClientTransportAdapter.RemotePrompt p : page.items()) {
                if (!seenNames.add(p.name())) {
                    out.completeExceptionally(new McpFailure("PROTOCOL", traceId));
                    return;
                }
                acc.add(p);
            }
            if (page.upstreamNextCursor().isEmpty()) {
                out.complete(List.copyOf(acc));
                return;
            }
            String nextCursor = page.upstreamNextCursor().get();
            if (!seenCursors.add(nextCursor)) {
                out.completeExceptionally(new McpFailure("BAD_CURSOR", traceId));
                return;
            }
            traversePromptsStep(
                    Optional.of(nextCursor), seenCursors, seenNames, nextPages, nextEntries, acc, deadline, traceId, out);
        }, executor);
    }

    /** Checks peer lifecycle, identity expiry, and advertised capability method before I/O. */
    private McpFailure checkReadyAndMethod(String requiredMethod, String traceId) {
        if (lifecycle != Lifecycle.READY) {
            return new McpFailure("CLOSED", traceId);
        }
        if (!spec.identity().expiresAt().isAfter(clock.instant())) {
            return new McpFailure("AUTH", traceId);
        }
        if (!capabilities.methods().contains(requiredMethod)) {
            return new McpFailure("UNAVAILABLE", traceId);
        }
        return null;
    }

    /** Checks lifecycle, identity expiry, deadline, and unchanged directory revision for listings. */
    private boolean checkRevisionAndLive(
            String startRev, Deadline deadline, String traceId, CompletableFuture<?> out) {
        if (lifecycle != Lifecycle.READY) {
            out.completeExceptionally(new McpFailure("CLOSED", traceId));
            return false;
        }
        if (!spec.identity().expiresAt().isAfter(clock.instant())) {
            out.completeExceptionally(new McpFailure("AUTH", traceId));
            return false;
        }
        if (deadline.isExpired()) {
            out.completeExceptionally(new McpFailure("DEADLINE", traceId));
            return false;
        }
        if (!directoryRevision.equals(startRev)) {
            out.completeExceptionally(new McpFailure("BAD_CURSOR", traceId));
            return false;
        }
        return true;
    }

    /** Checks lifecycle, identity expiry, deadline, and unchanged directory revision for reads. */
    private boolean checkReadyLiveAndSameRev(
            String startRev, Deadline deadline, String traceId, CompletableFuture<?> out) {
        if (lifecycle != Lifecycle.READY) {
            out.completeExceptionally(new McpFailure("CLOSED", traceId));
            return false;
        }
        if (!spec.identity().expiresAt().isAfter(clock.instant())) {
            out.completeExceptionally(new McpFailure("AUTH", traceId));
            return false;
        }
        if (deadline.isExpired()) {
            out.completeExceptionally(new McpFailure("DEADLINE", traceId));
            return false;
        }
        if (!directoryRevision.equals(startRev)) {
            out.completeExceptionally(new McpFailure("AUTH", traceId));
            return false;
        }
        return true;
    }

    /** Indexes tools deterministically by sorted tool name. */
    private static Map<String, ToolDef> indexTools(List<ToolDef> defs) {
        List<ToolDef> sorted = new ArrayList<>(defs);
        sorted.sort(Comparator.comparing(d -> d.key().name()));
        Map<String, ToolDef> map = new LinkedHashMap<>();
        for (ToolDef d : sorted) {
            map.put(d.key().name(), d);
        }
        return Map.copyOf(map);
    }

    /** Compares two tool snapshots by exact keys, raw schemas, descriptions, and readOnlyHint. */
    private static boolean toolsEqual(Map<String, ToolDef> a, Map<String, ToolDef> b) {
        return a.equals(b);
    }

    /** Indexes remote resources deterministically by raw URI string. */
    private static Map<String, ClientTransportAdapter.RemoteResource> indexResources(
            List<ClientTransportAdapter.RemoteResource> resources) {
        List<ClientTransportAdapter.RemoteResource> sorted = new ArrayList<>(resources);
        sorted.sort(Comparator.comparing(r -> r.uri().toString()));
        Map<String, ClientTransportAdapter.RemoteResource> map = new LinkedHashMap<>();
        for (ClientTransportAdapter.RemoteResource r : sorted) {
            map.put(r.uri().toString(), r);
        }
        return Map.copyOf(map);
    }

    /** Indexes remote prompts deterministically by exact name. */
    private static Map<String, ClientTransportAdapter.RemotePrompt> indexPrompts(
            List<ClientTransportAdapter.RemotePrompt> prompts) {
        List<ClientTransportAdapter.RemotePrompt> sorted = new ArrayList<>(prompts);
        sorted.sort(Comparator.comparing(ClientTransportAdapter.RemotePrompt::name));
        Map<String, ClientTransportAdapter.RemotePrompt> map = new LinkedHashMap<>();
        for (ClientTransportAdapter.RemotePrompt p : sorted) {
            map.put(p.name(), p);
        }
        return Map.copyOf(map);
    }

    /** Validates combined block count (<=64) and UTF-8 byte budget (<=256 KiB) for reads. */
    private static void validateBlocksBudget(List<Block> blocks, String traceId) {
        if (blocks == null || blocks.size() > 64) {
            throw new McpFailure("LIMIT", traceId);
        }
        long total = 2; // []
        for (int i = 0; i < blocks.size(); i++) {
            Block b = blocks.get(i);
            if (b == null) {
                throw new McpFailure("PROTOCOL", traceId);
            }
            if (i > 0) {
                total++;
            }
            total += ClientChecks.utf8ByteLength(b.json());
            if (total > ClientChecks.MAX_RESULT_BYTES) {
                throw new McpFailure("LIMIT", traceId);
            }
        }
    }
}
