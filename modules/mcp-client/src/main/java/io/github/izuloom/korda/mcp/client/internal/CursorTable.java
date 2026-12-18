package io.github.izuloom.korda.mcp.client.internal;

import io.github.izuloom.korda.mcp.McpFailure;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Per-peer bounded LRU table of 192-bit random local opaque continuation cursors.
 *
 * <p>Never exposes upstream transport cursors to callers. Enforces single-use atomic consumption,
 * partition/kind/revision binding, 64-page and 4096-entry ceilings, upstream cursor loop
 * detection, and 60-second / identity-expiry bounds.
 */
public final class CursorTable {
    /** Maximum number of active cursor entries retained per peer. */
    public static final int MAX_ENTRIES = 1_024;

    /** Maximum number of pages permitted in a single traversal. */
    public static final int MAX_PAGES = 64;

    /** Maximum number of entries permitted across a single traversal. */
    public static final int MAX_TRAVERSAL_ENTRIES = 4_096;

    /** Maximum cursor lifetime in seconds. */
    public static final Duration MAX_LIFETIME = Duration.ofSeconds(60);

    /** Listing operation kinds isolated in the cursor table. */
    public enum Kind {
        /** Tool directory listing. */
        TOOLS,
        /** Resource URI listing. */
        RESOURCES,
        /** Prompt name listing. */
        PROMPTS
    }

    /**
     * Immutable state carried by a single-use local cursor token.
     *
     * @param kind listing kind
     * @param directoryRevision peer directory revision at traversal start
     * @param upstreamCursor opaque upstream continuation cursor
     * @param seenUpstreamCursors upstream cursors already visited in this traversal
     * @param seenNames item keys already observed in this traversal (for duplicate rejection)
     * @param pagesSoFar number of pages already fetched in this traversal
     * @param entriesSoFar total items already observed (including filtered items)
     * @param expiresAt exclusive UTC expiration instant
     */
    public record Entry(
            Kind kind,
            String directoryRevision,
            String upstreamCursor,
            Set<String> seenUpstreamCursors,
            Set<String> seenNames,
            int pagesSoFar,
            int entriesSoFar,
            Instant expiresAt) {}

    private final Partition partition;
    private final Instant identityExpiry;
    private final Clock clock;
    private final Map<String, Entry> table = new LinkedHashMap<>(64, 0.75f, true);

    /**
     * Creates a new cursor table bound to {@code partition} and {@code identityExpiry}.
     *
     * @param partition owning peer security partition
     * @param identityExpiry identity expiry ceiling
     * @param clock UTC clock
     */
    public CursorTable(Partition partition, Instant identityExpiry, Clock clock) {
        this.partition = Objects.requireNonNull(partition, "partition");
        this.identityExpiry = Objects.requireNonNull(identityExpiry, "identityExpiry");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * Atomically validates and consumes a single-use cursor token for the matching {@code kind}
     * and {@code expectedRevision}. A mismatched kind or revision fails with {@code BAD_CURSOR}
     * without refreshing or mutating unrelated entries; a valid owner consumes the token once even
     * if the subsequent remote read fails.
     *
     * @param token local opaque cursor string
     * @param kind expected listing kind
     * @param expectedRevision expected peer directory revision token
     * @param traceId trace identifier for failure reporting
     * @return consumed cursor entry
     * @throws McpFailure with code {@code BAD_CURSOR} if missing, expired, wrong kind, or stale revision
     */
    public synchronized Entry consume(String token, Kind kind, String expectedRevision, String traceId) {
        Objects.requireNonNull(token, "token");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(expectedRevision, "expectedRevision");
        if (token.isEmpty() || token.length() > ClientChecks.MAX_IDENTIFIER_LENGTH) {
            throw new McpFailure("BAD_CURSOR", traceId);
        }
        Entry entry = peekWithoutAccessOrder(token);
        if (entry == null) {
            throw new McpFailure("BAD_CURSOR", traceId);
        }
        Instant now = clock.instant();
        if (!entry.expiresAt().isAfter(now)) {
            table.remove(token);
            throw new McpFailure("BAD_CURSOR", traceId);
        }
        if (entry.kind() != kind || !entry.directoryRevision().equals(expectedRevision)) {
            throw new McpFailure("BAD_CURSOR", traceId);
        }
        table.remove(token);
        return entry;
    }

    /**
     * Issues and stores a fresh 192-bit random local continuation cursor bound to the traversal
     * state, rejecting cursor loops and page/entry limit breaches.
     *
     * @param kind listing kind
     * @param directoryRevision active directory revision
     * @param upstreamCursor non-empty upstream continuation cursor
     * @param previousSeenCursors previously visited upstream cursors in this traversal
     * @param previousSeenNames previously observed item names/URIs in this traversal
     * @param pagesSoFar completed page count
     * @param entriesSoFar total observed entries so far
     * @param traceId trace identifier for failure reporting
     * @return fresh 192-bit base64url local cursor token
     */
    public synchronized String issue(
            Kind kind,
            String directoryRevision,
            String upstreamCursor,
            Set<String> previousSeenCursors,
            Set<String> previousSeenNames,
            int pagesSoFar,
            int entriesSoFar,
            String traceId) {
        if (upstreamCursor == null || upstreamCursor.isEmpty()) {
            throw new McpFailure("PROTOCOL", traceId);
        }
        if (previousSeenCursors.contains(upstreamCursor)) {
            throw new McpFailure("BAD_CURSOR", traceId);
        }
        if (pagesSoFar >= MAX_PAGES || entriesSoFar > MAX_TRAVERSAL_ENTRIES) {
            throw new McpFailure("LIMIT", traceId);
        }
        Instant now = clock.instant();
        Instant sixtySeconds = now.plus(MAX_LIFETIME);
        Instant expiresAt = sixtySeconds.isBefore(identityExpiry) ? sixtySeconds : identityExpiry;
        if (!expiresAt.isAfter(now)) {
            throw new McpFailure("AUTH", traceId);
        }
        Set<String> nextCursors = new HashSet<>(previousSeenCursors);
        nextCursors.add(upstreamCursor);
        Set<String> nextNames = Set.copyOf(previousSeenNames);
        String localToken = ClientChecks.randomToken192();
        Entry entry = new Entry(
                kind,
                directoryRevision,
                upstreamCursor,
                Set.copyOf(nextCursors),
                nextNames,
                pagesSoFar,
                entriesSoFar,
                expiresAt);
        evictExpired(now);
        while (table.size() >= MAX_ENTRIES) {
            String eldest = table.keySet().iterator().next();
            table.remove(eldest);
        }
        table.put(localToken, entry);
        return localToken;
    }

    /** Clears all stored cursors atomically upon directory revision rotation, drain, or close. */
    public synchronized void clearAll() {
        table.clear();
    }

    /** Returns the current number of active entries (for testing and diagnostics). */
    public synchronized int size() {
        return table.size();
    }

    /** Returns the owning partition for diagnostic validation. */
    public Partition partition() {
        return partition;
    }

    /** Looks up {@code token} without updating access order on a mismatched caller probe. */
    private Entry peekWithoutAccessOrder(String token) {
        for (Map.Entry<String, Entry> e : table.entrySet()) {
            if (e.getKey().equals(token)) {
                return e.getValue();
            }
        }
        return null;
    }

    /** Evicts expired cursor entries prior to inserting a new entry. */
    private void evictExpired(Instant now) {
        table.entrySet().removeIf(e -> !e.getValue().expiresAt().isAfter(now));
    }
}
