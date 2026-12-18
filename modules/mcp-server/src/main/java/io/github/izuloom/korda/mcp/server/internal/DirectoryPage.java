package io.github.izuloom.korda.mcp.server.internal;

import io.github.izuloom.korda.mcp.Identity;
import io.github.izuloom.korda.mcp.McpFailure;
import io.github.izuloom.korda.mcp.Page;
import io.github.izuloom.korda.mcp.ToolDef;
import io.github.izuloom.korda.mcp.ToolDirectory;
import io.github.izuloom.korda.mcp.ToolKey;
import io.github.izuloom.korda.mcp.ToolPolicy;
import io.github.izuloom.korda.mcp.server.PromptDef;
import io.github.izuloom.korda.mcp.server.ResourceDef;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Identity-filtered, ASCII-sorted, post-filter-paginated {@link ToolDirectory} and resource/prompt
 * listing engine backed by a 1024-entry LRU table of 192-bit partition-bound opaque cursors.
 */
public final class DirectoryPage implements ToolDirectory {
    /** Maximum active cursors retained per server endpoint. */
    public static final int MAX_CURSORS = 1_024;

    /** Maximum entries returned in a single page. */
    public static final int MAX_PAGE_ENTRIES = 64;

    /** Maximum cursor lifetime in seconds. */
    public static final Duration MAX_CURSOR_LIFETIME = Duration.ofSeconds(60);

    /** Operation kinds isolated inside the cursor registry. */
    public enum Kind {
        /** Tool listing cursor. */
        TOOLS,
        /** Resource listing cursor. */
        RESOURCES,
        /** Prompt listing cursor. */
        PROMPTS
    }

    /** Partition-bound opaque cursor state. */
    private record CursorRecord(
            Kind kind,
            String domain,
            String subjectRef,
            Set<String> scopes,
            long policyEpoch,
            long catalogRevision,
            int nextIndex,
            Instant expiresAt) {}

    private final Registry registry;
    private final ToolPolicy policy;
    private final Clock clock;
    private final Map<String, CursorRecord> cursors = new LinkedHashMap<>(64, 0.75f, true);

    /**
     * Creates a directory view over {@code registry} filtered by {@code policy}.
     *
     * @param registry owning copy-on-write catalog
     * @param policy host visibility policy
     * @param clock UTC clock
     */
    public DirectoryPage(Registry registry, ToolPolicy policy, Clock clock) {
        this.registry = Objects.requireNonNull(registry, "registry");
        this.policy = Objects.requireNonNull(policy, "policy");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** Lists one authorized, ASCII-sorted page of tools visible to {@code identity}. */
    @Override
    public Page<ToolDef> listFor(Identity identity, Optional<String> cursor) {
        Objects.requireNonNull(identity, "identity");
        Objects.requireNonNull(cursor, "cursor");
        String traceId = ServerChecks.randomHex128();
        requireOpenAndLive(identity, traceId);

        Registry.Snapshot snap = registry.snapshot();
        int startIndex = resolveStartIndex(Kind.TOOLS, identity, snap.revision(), cursor, traceId);

        List<Registry.ToolEntry> visible = new ArrayList<>();
        for (Registry.ToolEntry entry : snap.tools().values()) {
            if (isVisibleSafe(identity, entry.definition().key())) {
                visible.add(entry);
            }
        }
        visible.sort((a, b) -> ServerChecks.compareUnsignedUtf8(
                a.definition().key().name(), b.definition().key().name()));

        return paginate(
                Kind.TOOLS,
                identity,
                snap.revision(),
                startIndex,
                visible,
                Registry.ToolEntry::definition,
                Registry.ToolEntry::serializedSizeBytes,
                "tools",
                traceId);
    }

    /** Resolves one exact tool definition only if registered and currently visible to {@code identity}. */
    @Override
    public Optional<ToolDef> resolve(Identity identity, ToolKey key) {
        Objects.requireNonNull(identity, "identity");
        Objects.requireNonNull(key, "key");
        String traceId = ServerChecks.randomHex128();
        requireOpenAndLive(identity, traceId);
        Registry.ToolEntry entry = registry.snapshot().tools().get(key.name());
        if (entry == null || !entry.definition().key().equals(key)) {
            return Optional.empty();
        }
        return isVisibleSafe(identity, key) ? Optional.of(entry.definition()) : Optional.empty();
    }

    /** Lists one authorized, ASCII-sorted page of resources visible to {@code identity}. */
    public Page<ResourceDef> listResources(Identity identity, Optional<String> cursor) {
        Objects.requireNonNull(identity, "identity");
        Objects.requireNonNull(cursor, "cursor");
        String traceId = ServerChecks.randomHex128();
        requireOpenAndLive(identity, traceId);

        Registry.Snapshot snap = registry.snapshot();
        int startIndex = resolveStartIndex(Kind.RESOURCES, identity, snap.revision(), cursor, traceId);

        List<Registry.ResourceEntry> visible = new ArrayList<>();
        for (Registry.ResourceEntry entry : snap.resources().values()) {
            ToolKey synthetic = ServerChecks.syntheticKey(
                    ServerChecks.RESOURCE_READ_OP, entry.definition().uri().toString());
            if (isVisibleSafe(identity, synthetic)) {
                visible.add(entry);
            }
        }
        visible.sort((a, b) -> ServerChecks.compareUnsignedUtf8(
                a.definition().uri().toString(), b.definition().uri().toString()));

        return paginate(
                Kind.RESOURCES,
                identity,
                snap.revision(),
                startIndex,
                visible,
                Registry.ResourceEntry::definition,
                Registry.ResourceEntry::serializedSizeBytes,
                "resources",
                traceId);
    }

    /** Lists one authorized, ASCII-sorted page of prompts visible to {@code identity}. */
    public Page<PromptDef> listPrompts(Identity identity, Optional<String> cursor) {
        Objects.requireNonNull(identity, "identity");
        Objects.requireNonNull(cursor, "cursor");
        String traceId = ServerChecks.randomHex128();
        requireOpenAndLive(identity, traceId);

        Registry.Snapshot snap = registry.snapshot();
        int startIndex = resolveStartIndex(Kind.PROMPTS, identity, snap.revision(), cursor, traceId);

        List<Registry.PromptEntry> visible = new ArrayList<>();
        for (Registry.PromptEntry entry : snap.prompts().values()) {
            ToolKey synthetic = ServerChecks.syntheticKey(
                    ServerChecks.PROMPT_GET_OP, entry.definition().name());
            if (isVisibleSafe(identity, synthetic)) {
                visible.add(entry);
            }
        }
        visible.sort((a, b) -> ServerChecks.compareUnsignedUtf8(
                a.definition().name(), b.definition().name()));

        return paginate(
                Kind.PROMPTS,
                identity,
                snap.revision(),
                startIndex,
                visible,
                Registry.PromptEntry::definition,
                Registry.PromptEntry::serializedSizeBytes,
                "prompts",
                traceId);
    }

    /** Clears all active cursors atomically on registration change or shutdown. */
    public synchronized void clearCursors() {
        cursors.clear();
    }

    /** Returns the current number of active cursors (for diagnostics and MS08 testing). */
    public synchronized int cursorCount() {
        return cursors.size();
    }

    /** Slices a sorted visible list enforcing both 64-entry and 256 KiB budgets including candidate cursor. */
    private <E, T> Page<T> paginate(
            Kind kind,
            Identity identity,
            long startRevision,
            int startIndex,
            List<E> visible,
            java.util.function.Function<E, T> mapper,
            java.util.function.ToIntFunction<E> sizeFn,
            String arrayFieldName,
            String traceId) {
        if (startIndex > visible.size()) {
            throw new McpFailure("BAD_CURSOR", traceId);
        }
        int baseEnvelope = 4 + arrayFieldName.length() + 4; // {"<field>":[]}
        int cursorEnvelope = 17 + 32; // ,"nextCursor":"<32 chars>"
        List<E> chosen = new ArrayList<>();
        int totalBytes = baseEnvelope;
        int end = Math.min(visible.size(), startIndex + MAX_PAGE_ENTRIES);
        for (int i = startIndex; i < end; i++) {
            E item = visible.get(i);
            int itemBytes = sizeFn.applyAsInt(item) + (chosen.isEmpty() ? 0 : 1);
            if (totalBytes + itemBytes > ServerChecks.MAX_PAGE_OR_RESULT_BYTES) {
                break;
            }
            chosen.add(item);
            totalBytes += itemBytes;
        }

        boolean hasMore = startIndex + chosen.size() < visible.size();
        if (hasMore) {
            // Retreat one entry at a time if adding the nextCursor pushes serialized size over 256 KiB.
            while (!chosen.isEmpty() && totalBytes + cursorEnvelope > ServerChecks.MAX_PAGE_OR_RESULT_BYTES) {
                E removed = chosen.removeLast();
                totalBytes -= sizeFn.applyAsInt(removed) + (chosen.isEmpty() ? 0 : 1);
            }
            if (chosen.isEmpty()) {
                throw new McpFailure("LIMIT", traceId);
            }
        }

        // Recheck liveness and catalog revision before issuing cursor or returning page.
        if (registry.isClosed()) {
            throw new McpFailure("CLOSED", traceId);
        }
        if (!identity.expiresAt().isAfter(clock.instant())) {
            throw new McpFailure("AUTH", traceId);
        }
        if (registry.snapshot().revision() != startRevision) {
            throw new McpFailure("BAD_CURSOR", traceId);
        }

        Optional<String> nextCursor = Optional.empty();
        if (hasMore) {
            nextCursor = Optional.of(issueCursor(
                    kind, identity, startRevision, startIndex + chosen.size(), traceId));
        }
        List<T> items = new ArrayList<>(chosen.size());
        for (E e : chosen) {
            items.add(mapper.apply(e));
        }
        return new Page<>(List.copyOf(items), nextCursor);
    }

    /** Validates and atomically consumes a cursor token, rejecting mismatches without refreshing LRU order. */
    private synchronized int resolveStartIndex(
            Kind kind, Identity identity, long currentRevision, Optional<String> cursor, String traceId) {
        if (cursor.isEmpty()) {
            return 0;
        }
        String token = cursor.get();
        if (token.isEmpty() || token.length() > ServerChecks.MAX_IDENTIFIER_LENGTH) {
            throw new McpFailure("BAD_CURSOR", traceId);
        }
        CursorRecord rec = peekWithoutLruUpdate(token);
        if (rec == null) {
            throw new McpFailure("BAD_CURSOR", traceId);
        }
        Instant now = clock.instant();
        if (!rec.expiresAt().isAfter(now)) {
            cursors.remove(token);
            throw new McpFailure("BAD_CURSOR", traceId);
        }
        if (rec.kind() != kind
                || !rec.domain().equals(identity.domain())
                || !rec.subjectRef().equals(identity.subjectRef())
                || !rec.scopes().equals(identity.scopes())
                || rec.policyEpoch() != identity.policyEpoch()
                || rec.catalogRevision() != currentRevision) {
            throw new McpFailure("BAD_CURSOR", traceId);
        }
        cursors.remove(token);
        return rec.nextIndex();
    }

    /** Issues a 192-bit random opaque cursor evicting the eldest entry when the 1024 cap is reached. */
    private synchronized String issueCursor(
            Kind kind, Identity identity, long revision, int nextIndex, String traceId) {
        Instant now = clock.instant();
        Instant sixty = now.plus(MAX_CURSOR_LIFETIME);
        Instant expiresAt = sixty.isBefore(identity.expiresAt()) ? sixty : identity.expiresAt();
        if (!expiresAt.isAfter(now)) {
            throw new McpFailure("AUTH", traceId);
        }
        cursors.entrySet().removeIf(e -> !e.getValue().expiresAt().isAfter(now));
        while (cursors.size() >= MAX_CURSORS) {
            String eldest = cursors.keySet().iterator().next();
            cursors.remove(eldest);
        }
        String token = ServerChecks.randomToken192();
        cursors.put(token, new CursorRecord(
                kind,
                identity.domain(),
                identity.subjectRef(),
                identity.scopes(),
                identity.policyEpoch(),
                revision,
                nextIndex,
                expiresAt));
        return token;
    }

    /** Looks up a cursor record without mutating LRU order on an unauthorized probe. */
    private CursorRecord peekWithoutLruUpdate(String token) {
        for (Map.Entry<String, CursorRecord> e : cursors.entrySet()) {
            if (e.getKey().equals(token)) {
                return e.getValue();
            }
        }
        return null;
    }

    /** Rejects closed endpoints and expired identities before listing or resolution. */
    private void requireOpenAndLive(Identity identity, String traceId) {
        if (registry.isClosed()) {
            throw new McpFailure("CLOSED", traceId);
        }
        if (!identity.expiresAt().isAfter(clock.instant())) {
            throw new McpFailure("AUTH", traceId);
        }
    }

    /** Evaluates {@link ToolPolicy#visible} safely, failing closed on any exception. */
    private boolean isVisibleSafe(Identity identity, ToolKey key) {
        try {
            return policy.visible(identity, key);
        } catch (Throwable t) {
            return false;
        }
    }
}
