package io.github.izuloom.korda.mcp.server.internal;

import io.github.izuloom.korda.mcp.McpFailure;
import io.github.izuloom.korda.mcp.McpValidation;
import io.github.izuloom.korda.mcp.Profile;
import io.github.izuloom.korda.mcp.ToolDef;
import io.github.izuloom.korda.mcp.ToolHandler;
import io.github.izuloom.korda.mcp.ToolPolicy;
import io.github.izuloom.korda.mcp.server.PromptDef;
import io.github.izuloom.korda.mcp.server.PromptProvider;
import io.github.izuloom.korda.mcp.server.Registration;
import io.github.izuloom.korda.mcp.server.ResourceDef;
import io.github.izuloom.korda.mcp.server.ResourceReader;
import java.time.Clock;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Copy-on-write immutable catalog of registered tools, resources, and prompts with atomic entry
 * tokens, reference-counted handler leases, revision tracking, and legacy single-page / isolation
 * enforcement.
 */
public final class Registry {
    /** Maximum tool count allowed in a single legacy listing page. */
    public static final int MAX_PAGE_ENTRIES = 64;

    /** Listener notified synchronously under write-lock release when catalog entries change. */
    public interface ChangeListener {
        /** Called after a tool entry is added. */
        void onToolAdded(ToolEntry entry);

        /** Called after a tool entry is removed. */
        void onToolRemoved(ToolEntry entry);

        /** Called after a resource entry is added. */
        void onResourceAdded(ResourceEntry entry);

        /** Called after a resource entry is removed. */
        void onResourceRemoved(ResourceEntry entry);

        /** Called after a prompt entry is added. */
        void onPromptAdded(PromptEntry entry);

        /** Called after a prompt entry is removed. */
        void onPromptRemoved(PromptEntry entry);
    }

    /** Immutable tool catalog entry carrying a unique token and in-flight lease counter. */
    public static final class ToolEntry {
        private final String token = ServerChecks.randomToken192();
        private final ToolDef definition;
        private final ToolHandler handler;
        private final int serializedSizeBytes;
        private final AtomicBoolean active = new AtomicBoolean(true);
        private final AtomicInteger leases = new AtomicInteger();

        /** Creates an active tool entry. */
        private ToolEntry(ToolDef definition, ToolHandler handler, int serializedSizeBytes) {
            this.definition = definition;
            this.handler = handler;
            this.serializedSizeBytes = serializedSizeBytes;
        }

        /** Returns the unique opaque token identifying this registration instance. */
        public String token() {
            return token;
        }

        /** Returns the immutable validated tool definition. */
        public ToolDef definition() {
            return definition;
        }

        /** Returns the registered tool handler. */
        public ToolHandler handler() {
            return handler;
        }

        /** Returns the conservatively measured serialized JSON byte length of this tool entry. */
        public int serializedSizeBytes() {
            return serializedSizeBytes;
        }

        /** Returns whether this entry is still registered in the live catalog. */
        public boolean isActive() {
            return active.get();
        }

        /** Acquires an in-flight invocation lease if still active. */
        public boolean acquireLease() {
            if (!active.get()) {
                return false;
            }
            leases.incrementAndGet();
            if (!active.get()) {
                leases.decrementAndGet();
                return false;
            }
            return true;
        }

        /** Releases one previously acquired in-flight invocation lease. */
        public void releaseLease() {
            leases.decrementAndGet();
        }

        /** Returns the current in-flight lease count (for diagnostics and testing). */
        public int activeLeases() {
            return leases.get();
        }

        /** Marks this entry inactive upon unregistration. */
        private void deactivate() {
            active.set(false);
        }
    }

    /** Immutable resource catalog entry carrying a unique token and in-flight lease counter. */
    public static final class ResourceEntry {
        private final String token = ServerChecks.randomToken192();
        private final ResourceDef definition;
        private final ResourceReader reader;
        private final int serializedSizeBytes;
        private final AtomicBoolean active = new AtomicBoolean(true);
        private final AtomicInteger leases = new AtomicInteger();

        /** Creates an active resource entry. */
        private ResourceEntry(ResourceDef definition, ResourceReader reader, int serializedSizeBytes) {
            this.definition = definition;
            this.reader = reader;
            this.serializedSizeBytes = serializedSizeBytes;
        }

        /** Returns the unique entry token. */
        public String token() {
            return token;
        }

        /** Returns the resource descriptor. */
        public ResourceDef definition() {
            return definition;
        }

        /** Returns the resource reader callback. */
        public ResourceReader reader() {
            return reader;
        }

        /** Returns serialized byte length for paging budget accounting. */
        public int serializedSizeBytes() {
            return serializedSizeBytes;
        }

        /** Returns whether this entry is still registered. */
        public boolean isActive() {
            return active.get();
        }

        /** Acquires a read lease if still active. */
        public boolean acquireLease() {
            if (!active.get()) {
                return false;
            }
            leases.incrementAndGet();
            if (!active.get()) {
                leases.decrementAndGet();
                return false;
            }
            return true;
        }

        /** Releases one previously acquired read lease. */
        public void releaseLease() {
            leases.decrementAndGet();
        }

        /** Marks this resource entry inactive. */
        private void deactivate() {
            active.set(false);
        }
    }

    /** Immutable prompt catalog entry carrying a unique token and in-flight lease counter. */
    public static final class PromptEntry {
        private final String token = ServerChecks.randomToken192();
        private final PromptDef definition;
        private final PromptProvider provider;
        private final int serializedSizeBytes;
        private final AtomicBoolean active = new AtomicBoolean(true);
        private final AtomicInteger leases = new AtomicInteger();

        /** Creates an active prompt entry. */
        private PromptEntry(PromptDef definition, PromptProvider provider, int serializedSizeBytes) {
            this.definition = definition;
            this.provider = provider;
            this.serializedSizeBytes = serializedSizeBytes;
        }

        /** Returns the unique entry token. */
        public String token() {
            return token;
        }

        /** Returns the prompt descriptor. */
        public PromptDef definition() {
            return definition;
        }

        /** Returns the prompt provider callback. */
        public PromptProvider provider() {
            return provider;
        }

        /** Returns serialized byte length for paging budget accounting. */
        public int serializedSizeBytes() {
            return serializedSizeBytes;
        }

        /** Returns whether this entry is still registered. */
        public boolean isActive() {
            return active.get();
        }

        /** Acquires a prompt lease if still active. */
        public boolean acquireLease() {
            if (!active.get()) {
                return false;
            }
            leases.incrementAndGet();
            if (!active.get()) {
                leases.decrementAndGet();
                return false;
            }
            return true;
        }

        /** Releases one previously acquired prompt lease. */
        public void releaseLease() {
            leases.decrementAndGet();
        }

        /** Marks this prompt entry inactive. */
        private void deactivate() {
            active.set(false);
        }
    }

    /**
     * Immutable copy-on-write catalog snapshot published atomically on every registration change.
     *
     * @param revision monotonically increasing catalog revision
     * @param tools unmodifiable map from tool name to entry
     * @param resources unmodifiable map from exact URI string to entry
     * @param prompts unmodifiable map from prompt name to entry
     */
    public record Snapshot(
            long revision,
            Map<String, ToolEntry> tools,
            Map<String, ResourceEntry> resources,
            Map<String, PromptEntry> prompts) {}

    private final ToolPolicy policy;
    private final Executor executor;
    private final Clock clock;
    private final Object writeLock = new Object();
    private final AtomicReference<Snapshot> current = new AtomicReference<>(
            new Snapshot(0L, Map.of(), Map.of(), Map.of()));
    private final AtomicReference<ChangeListener> changeListener = new AtomicReference<>();
    private final DirectoryPage directory;
    private final Dispatch dispatch;

    private volatile boolean closed;
    private volatile Profile endpointProfile;
    private volatile boolean sharedHttp;

    /**
     * Creates a new empty copy-on-write registry with its paired {@link DirectoryPage} and
     * {@link Dispatch} coordinator.
     *
     * @param policy host visibility and authorization policy
     * @param executor host worker executor
     * @param clock UTC clock
     */
    public Registry(ToolPolicy policy, Executor executor, Clock clock) {
        this.policy = Objects.requireNonNull(policy, "policy");
        this.executor = Objects.requireNonNull(executor, "executor");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.directory = new DirectoryPage(this, policy, clock);
        this.dispatch = new Dispatch(this, policy, executor, clock);
    }

    /** Returns the read-only identity-filtered {@link DirectoryPage} backed by this registry. */
    public DirectoryPage directory() {
        return directory;
    }

    /** Returns the quota-enforcing {@link Dispatch} engine bound to this registry. */
    public Dispatch dispatch() {
        return dispatch;
    }

    /** Returns the current immutable catalog snapshot without locking. */
    public Snapshot snapshot() {
        return current.get();
    }

    /** Returns whether this registry has been sealed/closed. */
    public boolean isClosed() {
        return closed;
    }

    /** Installs a change listener used by legacy SDK servers to keep registrations synchronized. */
    public void setChangeListener(ChangeListener listener) {
        changeListener.set(listener);
    }

    /**
     * Fixes the endpoint profile and transport isolation mode prior to serving, enforcing legacy
     * single-page bounds (<=64 tools, <=256 KiB) and shared-HTTP legacy resource/prompt prohibition.
     *
     * @param profile selected MCP protocol profile
     * @param sharedHttpMount {@code true} for Servlet HTTP mounts without per-partition isolation
     * @param traceId trace identifier for failure reporting
     */
    public void configureEndpointMode(Profile profile, boolean sharedHttpMount, String traceId) {
        synchronized (writeLock) {
            if (closed) {
                throw new McpFailure("CLOSED", traceId);
            }
            Snapshot snap = current.get();
            if (profile == Profile.LEGACY_20251125) {
                if (sharedHttpMount && (!snap.resources().isEmpty() || !snap.prompts().isEmpty())) {
                    throw new McpFailure("UNAVAILABLE", traceId);
                }
                checkLegacyToolsFit(snap.tools(), traceId);
                checkLegacyResourcesFit(snap.resources(), traceId);
                checkLegacyPromptsFit(snap.prompts(), traceId);
            }
            this.endpointProfile = profile;
            this.sharedHttp = sharedHttpMount;
        }
    }

    /** Seals this registry against further registrations and clears all active cursors. */
    public void markClosed() {
        synchronized (writeLock) {
            if (closed) {
                return;
            }
            closed = true;
            directory.clearCursors();
            Snapshot snap = current.get();
            current.set(new Snapshot(snap.revision() + 1L, snap.tools(), snap.resources(), snap.prompts()));
        }
    }

    /** Validates and atomically registers a unique tool definition and handler. */
    public Registration registerTool(ToolDef definition, ToolHandler handler) {
        McpValidation.definition(definition);
        int encodedBytes = estimateToolJsonBytes(definition);
        // Must fit in at least one page including JSON envelope overhead.
        if (encodedBytes + 128 > ServerChecks.MAX_PAGE_OR_RESULT_BYTES) {
            throw new McpFailure("LIMIT", "local");
        }
        ToolEntry entry = new ToolEntry(definition, handler, encodedBytes);
        String name = definition.key().name();
        synchronized (writeLock) {
            if (closed) {
                throw new McpFailure("CLOSED", "local");
            }
            Snapshot snap = current.get();
            if (snap.tools().containsKey(name)) {
                throw new IllegalArgumentException("Duplicate tool registration");
            }
            Map<String, ToolEntry> next = new LinkedHashMap<>(snap.tools());
            next.put(name, entry);
            if (endpointProfile == Profile.LEGACY_20251125) {
                checkLegacyToolsFit(next, "local");
            }
            current.set(new Snapshot(
                    snap.revision() + 1L,
                    Collections.unmodifiableMap(next),
                    snap.resources(),
                    snap.prompts()));
            directory.clearCursors();
        }
        ChangeListener listener = changeListener.get();
        if (listener != null) {
            listener.onToolAdded(entry);
        }
        return new TokenRegistration(() -> unregisterTool(name, entry.token()));
    }

    /** Validates and atomically registers a unique {@code korda:} resource and reader. */
    public Registration registerResource(ResourceDef definition, ResourceReader reader) {
        int encodedBytes = estimateResourceJsonBytes(definition);
        if (encodedBytes + 128 > ServerChecks.MAX_PAGE_OR_RESULT_BYTES) {
            throw new McpFailure("LIMIT", "local");
        }
        ResourceEntry entry = new ResourceEntry(definition, reader, encodedBytes);
        String key = definition.uri().toString();
        synchronized (writeLock) {
            if (closed) {
                throw new McpFailure("CLOSED", "local");
            }
            if (endpointProfile == Profile.LEGACY_20251125 && sharedHttp) {
                throw new McpFailure("UNAVAILABLE", "local");
            }
            Snapshot snap = current.get();
            if (snap.resources().containsKey(key)) {
                throw new IllegalArgumentException("Duplicate resource registration");
            }
            Map<String, ResourceEntry> next = new LinkedHashMap<>(snap.resources());
            next.put(key, entry);
            if (endpointProfile == Profile.LEGACY_20251125) {
                checkLegacyResourcesFit(next, "local");
            }
            current.set(new Snapshot(
                    snap.revision() + 1L,
                    snap.tools(),
                    Collections.unmodifiableMap(next),
                    snap.prompts()));
            directory.clearCursors();
        }
        ChangeListener listener = changeListener.get();
        if (listener != null) {
            listener.onResourceAdded(entry);
        }
        return new TokenRegistration(() -> unregisterResource(key, entry.token()));
    }

    /** Validates and atomically registers a unique prompt definition and provider. */
    public Registration registerPrompt(PromptDef definition, PromptProvider provider) {
        int encodedBytes = estimatePromptJsonBytes(definition);
        if (encodedBytes + 128 > ServerChecks.MAX_PAGE_OR_RESULT_BYTES) {
            throw new McpFailure("LIMIT", "local");
        }
        PromptEntry entry = new PromptEntry(definition, provider, encodedBytes);
        String name = definition.name();
        synchronized (writeLock) {
            if (closed) {
                throw new McpFailure("CLOSED", "local");
            }
            if (endpointProfile == Profile.LEGACY_20251125 && sharedHttp) {
                throw new McpFailure("UNAVAILABLE", "local");
            }
            Snapshot snap = current.get();
            if (snap.prompts().containsKey(name)) {
                throw new IllegalArgumentException("Duplicate prompt registration");
            }
            Map<String, PromptEntry> next = new LinkedHashMap<>(snap.prompts());
            next.put(name, entry);
            if (endpointProfile == Profile.LEGACY_20251125) {
                checkLegacyPromptsFit(next, "local");
            }
            current.set(new Snapshot(
                    snap.revision() + 1L,
                    snap.tools(),
                    snap.resources(),
                    Collections.unmodifiableMap(next)));
            directory.clearCursors();
        }
        ChangeListener listener = changeListener.get();
        if (listener != null) {
            listener.onPromptAdded(entry);
        }
        return new TokenRegistration(() -> unregisterPrompt(name, entry.token()));
    }

    /** Removes a tool entry only if its captured token still occupies {@code name}. */
    private boolean unregisterTool(String name, String expectedToken) {
        ToolEntry removed = null;
        synchronized (writeLock) {
            Snapshot snap = current.get();
            ToolEntry existing = snap.tools().get(name);
            if (existing == null || !existing.token().equals(expectedToken)) {
                return false;
            }
            existing.deactivate();
            removed = existing;
            Map<String, ToolEntry> next = new LinkedHashMap<>(snap.tools());
            next.remove(name);
            current.set(new Snapshot(
                    snap.revision() + 1L,
                    Collections.unmodifiableMap(next),
                    snap.resources(),
                    snap.prompts()));
            directory.clearCursors();
        }
        ChangeListener listener = changeListener.get();
        if (listener != null && removed != null) {
            listener.onToolRemoved(removed);
        }
        return true;
    }

    /** Removes a resource entry only if its captured token still occupies {@code uri}. */
    private boolean unregisterResource(String uri, String expectedToken) {
        ResourceEntry removed = null;
        synchronized (writeLock) {
            Snapshot snap = current.get();
            ResourceEntry existing = snap.resources().get(uri);
            if (existing == null || !existing.token().equals(expectedToken)) {
                return false;
            }
            existing.deactivate();
            removed = existing;
            Map<String, ResourceEntry> next = new LinkedHashMap<>(snap.resources());
            next.remove(uri);
            current.set(new Snapshot(
                    snap.revision() + 1L,
                    snap.tools(),
                    Collections.unmodifiableMap(next),
                    snap.prompts()));
            directory.clearCursors();
        }
        ChangeListener listener = changeListener.get();
        if (listener != null && removed != null) {
            listener.onResourceRemoved(removed);
        }
        return true;
    }

    /** Removes a prompt entry only if its captured token still occupies {@code name}. */
    private boolean unregisterPrompt(String name, String expectedToken) {
        PromptEntry removed = null;
        synchronized (writeLock) {
            Snapshot snap = current.get();
            PromptEntry existing = snap.prompts().get(name);
            if (existing == null || !existing.token().equals(expectedToken)) {
                return false;
            }
            existing.deactivate();
            removed = existing;
            Map<String, PromptEntry> next = new LinkedHashMap<>(snap.prompts());
            next.remove(name);
            current.set(new Snapshot(
                    snap.revision() + 1L,
                    snap.tools(),
                    snap.resources(),
                    Collections.unmodifiableMap(next)));
            directory.clearCursors();
        }
        ChangeListener listener = changeListener.get();
        if (listener != null && removed != null) {
            listener.onPromptRemoved(removed);
        }
        return true;
    }

    /** Enforces the legacy single-page cap (<=64 tools and <=256 KiB serialized). */
    private static void checkLegacyToolsFit(Map<String, ToolEntry> tools, String traceId) {
        if (tools.size() > MAX_PAGE_ENTRIES) {
            throw new McpFailure("LIMIT", traceId);
        }
        long bytes = 24;
        for (ToolEntry e : tools.values()) {
            bytes += e.serializedSizeBytes() + 1L;
            if (bytes > ServerChecks.MAX_PAGE_OR_RESULT_BYTES) {
                throw new McpFailure("LIMIT", traceId);
            }
        }
    }

    /** Enforces the legacy single-page cap for resources. */
    private static void checkLegacyResourcesFit(Map<String, ResourceEntry> resources, String traceId) {
        if (resources.size() > MAX_PAGE_ENTRIES) {
            throw new McpFailure("LIMIT", traceId);
        }
        long bytes = 24;
        for (ResourceEntry e : resources.values()) {
            bytes += e.serializedSizeBytes() + 1L;
            if (bytes > ServerChecks.MAX_PAGE_OR_RESULT_BYTES) {
                throw new McpFailure("LIMIT", traceId);
            }
        }
    }

    /** Enforces the legacy single-page cap for prompts. */
    private static void checkLegacyPromptsFit(Map<String, PromptEntry> prompts, String traceId) {
        if (prompts.size() > MAX_PAGE_ENTRIES) {
            throw new McpFailure("LIMIT", traceId);
        }
        long bytes = 24;
        for (PromptEntry e : prompts.values()) {
            bytes += e.serializedSizeBytes() + 1L;
            if (bytes > ServerChecks.MAX_PAGE_OR_RESULT_BYTES) {
                throw new McpFailure("LIMIT", traceId);
            }
        }
    }

    /** Measures serialized UTF-8 byte length of a wire tool JSON object. */
    public static int estimateToolJsonBytes(ToolDef def) {
        StringBuilder sb = new StringBuilder(256);
        sb.append("{\"name\":");
        ServerChecks.appendJsonString(sb, def.key().name());
        sb.append(",\"description\":");
        ServerChecks.appendJsonString(sb, def.description());
        sb.append(",\"inputSchema\":");
        sb.append(def.inputSchemaJson());
        if (def.outputSchemaJson().isPresent()) {
            sb.append(",\"outputSchema\":");
            sb.append(def.outputSchemaJson().get());
        }
        if (def.readOnlyHint()) {
            sb.append(",\"annotations\":{\"readOnlyHint\":true}");
        }
        sb.append('}');
        return ServerChecks.utf8ByteLength(sb.toString());
    }

    /** Measures serialized UTF-8 byte length of a wire resource JSON object. */
    public static int estimateResourceJsonBytes(ResourceDef def) {
        StringBuilder sb = new StringBuilder(128);
        sb.append("{\"uri\":");
        ServerChecks.appendJsonString(sb, def.uri().toString());
        sb.append(",\"name\":");
        ServerChecks.appendJsonString(sb, def.name());
        sb.append(",\"mimeType\":");
        ServerChecks.appendJsonString(sb, def.mediaType());
        sb.append('}');
        return ServerChecks.utf8ByteLength(sb.toString());
    }

    /** Measures serialized UTF-8 byte length of a wire prompt JSON object. */
    public static int estimatePromptJsonBytes(PromptDef def) {
        StringBuilder sb = new StringBuilder(128);
        sb.append("{\"name\":");
        ServerChecks.appendJsonString(sb, def.name());
        sb.append(",\"description\":");
        ServerChecks.appendJsonString(sb, def.description());
        sb.append(",\"arguments\":[");
        boolean first = true;
        for (String arg : def.requiredArguments().stream().sorted(ServerChecks::compareUnsignedUtf8).toList()) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            sb.append("{\"name\":");
            ServerChecks.appendJsonString(sb, arg);
            sb.append(",\"required\":true}");
        }
        sb.append("]}");
        return ServerChecks.utf8ByteLength(sb.toString());
    }

    /** Lease-like {@link Registration} executing an atomic token-bound unregistration callback once. */
    private static final class TokenRegistration implements Registration {
        private final java.util.function.BooleanSupplier remover;

        /** Wraps {@code remover}. */
        private TokenRegistration(java.util.function.BooleanSupplier remover) {
            this.remover = remover;
        }

        /** Atomically removes the captured entry token once. */
        @Override
        public boolean unregister() {
            return remover.getAsBoolean();
        }

        /** Idempotently unregisters ignoring the boolean outcome. */
        @Override
        public void close() {
            remover.getAsBoolean();
        }
    }
}
