package io.github.izuloom.korda.harness.internal.data;

import io.github.izuloom.korda.harness.AgentDriver;
import io.github.izuloom.korda.harness.CallContext;
import io.github.izuloom.korda.harness.Cursor;
import io.github.izuloom.korda.harness.Memories;
import io.github.izuloom.korda.harness.Memory;
import io.github.izuloom.korda.harness.MemoryDraft;
import io.github.izuloom.korda.harness.MemoryEdit;
import io.github.izuloom.korda.harness.MemoryId;
import io.github.izuloom.korda.harness.MemoryQuery;
import io.github.izuloom.korda.harness.MemoryScope;
import io.github.izuloom.korda.harness.Page;
import io.github.izuloom.korda.harness.PurgeReceipt;
import io.github.izuloom.korda.harness.StoreScope;
import io.github.izuloom.korda.harness.internal.Validation;
import io.github.izuloom.korda.harness.internal.store.ScopeChecks;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Policy-enforcing {@link Memories} wrapper around an optional host-supplied memory port.
 *
 * <p>Records immediate local tombstones on {@link #forget} and {@link #purgeExpired} so delayed
 * index hits or stale caches can never disclose a revoked or expired memory.</p>
 */
public final class MemoryService implements Memories {
    private final Optional<Memories> delegate;
    private final AgentDriver driver;
    private final Clock clock;
    private final String app;
    private final ConcurrentHashMap<String, Set<MemoryId>> tombstones = new ConcurrentHashMap<>();

    /**
     * Creates a policy-enforcing {@link MemoryService}.
     *
     * @param delegate optional host-provided memories service
     * @param driver trusted agent driver for authorization
     * @param clock borrowed UTC clock
     * @param app configured application identifier
     */
    public MemoryService(Optional<Memories> delegate, AgentDriver driver, Clock clock, String app) {
        this.delegate = Validation.requireOptional(delegate, "delegate");
        this.driver = Validation.requireNonNull(driver, "driver");
        this.clock = Validation.requireNonNull(clock, "clock");
        this.app = Validation.requireNonBlank(app, "app");
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<Memory> put(MemoryDraft draft, CallContext caller) {
        Validation.requireNonNull(draft, "draft");
        Validation.requireNonNull(caller, "caller");
        if (delegate.isEmpty()) {
            return ScopeChecks.failedStage("UNSUPPORTED", "Memories port is not configured", false, caller.traceId());
        }
        return ScopeChecks.authorize(
                        driver, clock, "Memories.put", app,
                        Map.of("collection", draft.scope().collection(), "consentRef", draft.consentRef()), caller)
                .thenCompose(scope -> {
                    requireScopeMatch(draft.scope(), caller);
                    return delegate.get().put(draft, caller);
                });
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<Memory> get(MemoryId id, CallContext caller) {
        Validation.requireNonNull(id, "id");
        Validation.requireNonNull(caller, "caller");
        if (delegate.isEmpty()) {
            return ScopeChecks.failedStage("UNSUPPORTED", "Memories port is not configured", false, caller.traceId());
        }
        return ScopeChecks.authorize(driver, clock, "Memories.get", app, Map.of("memoryId", id.value()), caller)
                .thenCompose(scope -> {
                    if (isTombstoned(scope, id)) {
                        return ScopeChecks.failedStage("GONE", "Memory has been forgotten or purged", false, caller.traceId());
                    }
                    return delegate.get().get(id, caller).thenApply(mem -> {
                        if (mem == null || isTombstoned(scope, mem.id())) {
                            throw ScopeChecks.exception("GONE", "Memory has been forgotten", false, caller.traceId());
                        }
                        if (!clock.instant().isBefore(mem.value().expiresAt())) {
                            recordTombstone(scope, mem.id());
                            throw ScopeChecks.exception("GONE", "Memory has expired", false, caller.traceId());
                        }
                        return mem;
                    });
                });
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<Page<Memory>> find(MemoryQuery query, CallContext caller) {
        Validation.requireNonNull(query, "query");
        Validation.requireNonNull(caller, "caller");
        if (delegate.isEmpty()) {
            return ScopeChecks.failedStage("UNSUPPORTED", "Memories port is not configured", false, caller.traceId());
        }
        return ScopeChecks.authorize(
                        driver, clock, "Memories.find", app,
                        Map.of("collection", query.scope().collection(), "limit", query.limit()), caller)
                .thenCompose(scope -> {
                    requireScopeMatch(query.scope(), caller);
                    return delegate.get().find(query, caller).thenApply(page -> filterLive(scope, page));
                });
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<Page<Memory>> list(MemoryScope scopeFilter, Cursor cursor, CallContext caller) {
        Validation.requireNonNull(scopeFilter, "scope");
        Validation.requireNonNull(cursor, "cursor");
        Validation.requireNonNull(caller, "caller");
        if (delegate.isEmpty()) {
            return ScopeChecks.failedStage("UNSUPPORTED", "Memories port is not configured", false, caller.traceId());
        }
        return ScopeChecks.authorize(
                        driver, clock, "Memories.list", app,
                        Map.of("collection", scopeFilter.collection(), "cursor", cursor.value()), caller)
                .thenCompose(scope -> {
                    requireScopeMatch(scopeFilter, caller);
                    return delegate.get().list(scopeFilter, cursor, caller).thenApply(page -> filterLive(scope, page));
                });
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<Memory> correct(MemoryEdit edit, CallContext caller) {
        Validation.requireNonNull(edit, "edit");
        Validation.requireNonNull(caller, "caller");
        if (delegate.isEmpty()) {
            return ScopeChecks.failedStage("UNSUPPORTED", "Memories port is not configured", false, caller.traceId());
        }
        return ScopeChecks.authorize(
                        driver, clock, "Memories.correct", app,
                        Map.of("memoryId", edit.id().value(), "expectedRevision", Long.toString(edit.expectedRevision())), caller)
                .thenCompose(scope -> {
                    if (isTombstoned(scope, edit.id())) {
                        return ScopeChecks.failedStage("GONE", "Cannot correct a forgotten memory", false, caller.traceId());
                    }
                    requireScopeMatch(edit.replacement().scope(), caller);
                    return delegate.get().correct(edit, caller);
                });
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<PurgeReceipt> forget(MemoryId id, long expectedRevision, CallContext caller) {
        Validation.requireNonNull(id, "id");
        Validation.requireNonNegative(expectedRevision, "expectedRevision");
        Validation.requireNonNull(caller, "caller");
        if (delegate.isEmpty()) {
            return ScopeChecks.failedStage("UNSUPPORTED", "Memories port is not configured", false, caller.traceId());
        }
        return ScopeChecks.authorize(
                        driver, clock, "Memories.forget", app,
                        Map.of("memoryId", id.value(), "expectedRevision", Long.toString(expectedRevision)), caller)
                .thenCompose(scope -> {
                    // Tombstone immediately before asynchronous cleanup so concurrent/delayed reads cannot disclose it.
                    recordTombstone(scope, id);
                    return delegate.get().forget(id, expectedRevision, caller).thenApply(receipt -> {
                        for (MemoryId revoked : receipt.revoked()) {
                            recordTombstone(scope, revoked);
                        }
                        return receipt;
                    });
                });
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<PurgeReceipt> purgeExpired(Instant through, CallContext caller) {
        Validation.requireNonNull(through, "through");
        Validation.requireNonNull(caller, "caller");
        if (delegate.isEmpty()) {
            return ScopeChecks.failedStage("UNSUPPORTED", "Memories port is not configured", false, caller.traceId());
        }
        return ScopeChecks.authorize(
                        driver, clock, "Memories.purgeExpired", app,
                        Map.of("through", Validation.formatInstant9(through)), caller)
                .thenCompose(scope -> delegate.get().purgeExpired(through, caller).thenApply(receipt -> {
                    for (MemoryId revoked : receipt.revoked()) {
                        recordTombstone(scope, revoked);
                    }
                    return receipt;
                }));
    }

    /**
     * Checks whether {@code id} has been tombstoned in {@code scope}.
     *
     * @param scope authenticated store scope
     * @param id memory identifier
     * @return {@code true} if tombstoned
     */
    public boolean isTombstoned(StoreScope scope, MemoryId id) {
        Set<MemoryId> set = tombstones.get(ScopeChecks.partitionDigest(scope));
        return set != null && set.contains(id);
    }

    /**
     * Returns whether an external {@link Memories} provider is configured.
     *
     * @return {@code true} if configured
     */
    public boolean isEnabled() {
        return delegate.isPresent();
    }

    /**
     * Records an irreversible local tombstone for {@code id} within {@code scope}.
     *
     * @param scope store scope
     * @param id memory identifier
     */
    private void recordTombstone(StoreScope scope, MemoryId id) {
        tombstones.computeIfAbsent(ScopeChecks.partitionDigest(scope), k -> ConcurrentHashMap.newKeySet()).add(id);
    }

    /**
     * Filters out tombstoned and expired memories from a returned page.
     *
     * @param scope store scope
     * @param page page returned by delegate
     * @return filtered page
     */
    private Page<Memory> filterLive(StoreScope scope, Page<Memory> page) {
        Instant now = clock.instant();
        List<Memory> live = new ArrayList<>(page.items().size());
        for (Memory m : page.items()) {
            if (isTombstoned(scope, m.id())) {
                continue;
            }
            if (!now.isBefore(m.value().expiresAt())) {
                recordTombstone(scope, m.id());
                continue;
            }
            live.add(m);
        }
        return new Page<>(live, page.next(), page.snapshotSeq());
    }

    /**
     * Ensures the requested {@link MemoryScope} matches the authenticated caller's namespace and subject.
     *
     * @param memoryScope requested memory scope
     * @param caller authenticated caller
     */
    private static void requireScopeMatch(MemoryScope memoryScope, CallContext caller) {
        if (!memoryScope.namespace().equals(caller.namespace())
                || !memoryScope.subject().equals(caller.subject())) {
            throw ScopeChecks.exception(
                    "DENIED", "MemoryScope does not match authenticated caller scope", false, caller.traceId());
        }
    }
}
