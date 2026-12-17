package io.github.izuloom.korda.harness.internal.history;

import io.github.izuloom.korda.harness.AgentDriver;
import io.github.izuloom.korda.harness.Branch;
import io.github.izuloom.korda.harness.BranchId;
import io.github.izuloom.korda.harness.CallContext;
import io.github.izuloom.korda.harness.Cursor;
import io.github.izuloom.korda.harness.Head;
import io.github.izuloom.korda.harness.Mutation;
import io.github.izuloom.korda.harness.Page;
import io.github.izuloom.korda.harness.Row;
import io.github.izuloom.korda.harness.RowKey;
import io.github.izuloom.korda.harness.RunStore;
import io.github.izuloom.korda.harness.Selector;
import io.github.izuloom.korda.harness.Session;
import io.github.izuloom.korda.harness.SessionChange;
import io.github.izuloom.korda.harness.SessionFilter;
import io.github.izuloom.korda.harness.SessionId;
import io.github.izuloom.korda.harness.SessionSpec;
import io.github.izuloom.korda.harness.SessionState;
import io.github.izuloom.korda.harness.Sessions;
import io.github.izuloom.korda.harness.StoreScope;
import io.github.izuloom.korda.harness.Table;
import io.github.izuloom.korda.harness.internal.CanonicalJson;
import io.github.izuloom.korda.harness.internal.Validation;
import io.github.izuloom.korda.harness.internal.store.ScopeChecks;
import io.github.izuloom.korda.harness.internal.store.StoreCodec;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * {@link Sessions} implementation backed by {@link RunStore} enforcing partition isolation,
 * revision CAS, archive write fencing, soft-delete hiding, and irreversible retention purge.
 */
public final class SessionService implements Sessions {
    private final RunStore store;
    private final AgentDriver driver;
    private final Clock clock;
    private final String app;
    private final ScopeChecks.CursorRegistry cursors;

    /**
     * Creates a {@link SessionService} over {@code store}.
     *
     * @param store borrowed run store
     * @param driver trusted agent driver for authorization
     * @param clock borrowed UTC clock
     * @param app configured application identifier
     * @param cursors scoped cursor registry
     */
    public SessionService(
            RunStore store,
            AgentDriver driver,
            Clock clock,
            String app,
            ScopeChecks.CursorRegistry cursors) {
        this.store = Validation.requireNonNull(store, "store");
        this.driver = Validation.requireNonNull(driver, "driver");
        this.clock = Validation.requireNonNull(clock, "clock");
        this.app = Validation.requireNonBlank(app, "app");
        this.cursors = Validation.requireNonNull(cursors, "cursors");
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<Session> create(SessionSpec spec, CallContext caller) {
        Validation.requireNonNull(spec, "spec");
        Validation.requireNonNull(caller, "caller");
        if (!app.equals(spec.app())) {
            return ScopeChecks.failedStage("DENIED", "Session app does not match configured harness app", false, caller.traceId());
        }
        Map<String, Object> input = Map.of(
                "app", spec.app(),
                "title", spec.title(),
                "retention", Long.toString(spec.retention().toNanos()));
        return ScopeChecks.authorize(driver, clock, "Sessions.create", app, input, caller)
                .thenCompose(scope -> {
                    Instant now = clock.instant();
                    SessionId sessionId = new SessionId("ses_" + Validation.randomId128());
                    BranchId defaultBranchId = new BranchId("br_" + Validation.randomId128());
                    Session session = new Session(
                            sessionId,
                            spec.app(),
                            caller.subject(),
                            caller.namespace(),
                            spec.title(),
                            1L,
                            defaultBranchId,
                            defaultBranchId,
                            spec.retention(),
                            SessionState.ACTIVE,
                            now);
                    Branch defaultBranch = new Branch(
                            defaultBranchId,
                            sessionId,
                            Optional.empty(),
                            Optional.empty(),
                            new Head(Optional.empty(), 0L),
                            Optional.empty());
                    RowKey sesKey = new RowKey(Table.SESSION, sessionId.value());
                    RowKey brKey = new RowKey(Table.BRANCH, defaultBranchId.value());
                    Map<RowKey, Long> expected = new LinkedHashMap<>();
                    expected.put(sesKey, 0L);
                    expected.put(brKey, 0L);
                    List<Row> writes = List.of(
                            new Row(sesKey, 1L, StoreCodec.SCHEMA_VERSION,
                                    Optional.of(StoreCodec.encodeSessionRow(session, Optional.empty(), 0L))),
                            new Row(brKey, 1L, StoreCodec.SCHEMA_VERSION,
                                    Optional.of(StoreCodec.encodeBranchRow(
                                            defaultBranch, Optional.empty(), Validation.sha256Hex("empty")))));
                    String mutationId = "ses_c_" + Validation.randomId128();
                    String digest = StoreCodec.computeMutationDigest(expected, writes, List.of());
                    Mutation mutation = new Mutation(mutationId, digest, expected, Optional.empty(), writes, List.of());
                    return store.transact(scope, mutation).thenApply(commit -> session);
                });
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<Session> get(SessionId id, CallContext caller) {
        Validation.requireNonNull(id, "id");
        Validation.requireNonNull(caller, "caller");
        return ScopeChecks.authorize(driver, clock, "Sessions.get", app, Map.of("sessionId", id.value()), caller)
                .thenCompose(scope -> loadRawSession(scope, id, caller.traceId())
                        .thenCompose(loaded -> {
                            if (loaded.isEmpty()) {
                                return ScopeChecks.failedStage("NOT_FOUND", "Session not found", false, caller.traceId());
                            }
                            LoadedSession ls = loaded.get();
                            Session s = ls.stored().session();
                            if (s.state() == SessionState.PURGED) {
                                return ScopeChecks.failedStage("GONE", "Session has been purged", false, caller.traceId());
                            }
                            if (s.state() == SessionState.DELETED) {
                                if (isPastRetention(ls.stored(), clock.instant())) {
                                    return markPurged(scope, ls, caller.traceId())
                                            .thenCompose(v -> ScopeChecks.failedStage(
                                                    "GONE", "Session retention expired and was purged", false, caller.traceId()));
                                }
                                return ScopeChecks.failedStage("NOT_FOUND", "Session is deleted", false, caller.traceId());
                            }
                            return CompletableFuture.completedFuture(s);
                        }));
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<Page<Session>> list(SessionFilter filter, Cursor cursor, CallContext caller) {
        Validation.requireNonNull(filter, "filter");
        Validation.requireNonNull(cursor, "cursor");
        Validation.requireNonNull(caller, "caller");
        if (filter.app().isPresent() && !app.equals(filter.app().get())) {
            return ScopeChecks.failedStage("DENIED", "Filter app does not match configured harness app", false, caller.traceId());
        }
        String filterDigest = filterDigest(filter);
        Map<String, Object> input = Map.of("filterDigest", filterDigest, "cursor", cursor.value());
        return ScopeChecks.authorize(driver, clock, "Sessions.list", app, input, caller)
                .thenCompose(scope -> {
                    String p = ScopeChecks.partitionDigest(scope);
                    ScopeChecks.CursorResolution res =
                            cursors.resolve(cursor, p, "sessions", caller.grantRevision(), filterDigest);
                    if (res.status() == ScopeChecks.CursorStatus.DENIED) {
                        return ScopeChecks.failedStage("DENIED", "Invalid or foreign cursor", false, caller.traceId());
                    }
                    if (res.status() == ScopeChecks.CursorStatus.EXPIRED) {
                        return ScopeChecks.failedStage("INVALID_ARGUMENT", "Cursor has expired", false, caller.traceId());
                    }
                    long wm = res.entry().map(ScopeChecks.CursorEntry::watermark).orElse(0L);
                    Optional<String> afterKey = res.entry()
                            .map(ScopeChecks.CursorEntry::positionKey)
                            .filter(k -> !k.isEmpty());
                    return scanSessions(scope, filter, wm, afterKey, p, caller.grantRevision(), filterDigest, caller.traceId());
                });
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<Session> rename(SessionChange change, CallContext caller) {
        Validation.requireNonNull(change, "change");
        Validation.requireNonNull(caller, "caller");
        if (change.title().isEmpty() || change.title().get().isBlank()) {
            throw new IllegalArgumentException("Rename requires a nonblank title");
        }
        String newTitle = Validation.requireNonBlank(change.title().get(), "title");
        return mutateSession("Sessions.rename", change, caller, (scope, ls, now) -> {
            Session cur = ls.stored().session();
            if (cur.state() == SessionState.PURGED) {
                return ScopeChecks.failedStage("GONE", "Session has been purged", false, caller.traceId());
            }
            if (cur.state() == SessionState.DELETED) {
                return checkDeletedOrPurge(scope, ls, now, caller.traceId());
            }
            if (cur.state() == SessionState.ARCHIVED) {
                return ScopeChecks.failedStage("ARCHIVED", "Archived session is read-only", false, caller.traceId());
            }
            if (cur.revision() != change.expectedRevision()) {
                return ScopeChecks.failedStage("CONFLICT", "Expected session revision mismatch", false, caller.traceId());
            }
            Session updated = new Session(
                    cur.id(), cur.app(), cur.subject(), cur.namespace(), newTitle,
                    Math.addExact(cur.revision(), 1L),
                    cur.defaultBranch(), cur.selectedBranch(), cur.retention(), cur.state(), cur.createdAt());
            return commitSessionUpdate(scope, ls.rowRevision(), updated, ls.stored().retentionDeadline(), ls.stored().deletionEpoch());
        });
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<Session> archive(SessionChange change, CallContext caller) {
        Validation.requireNonNull(change, "change");
        Validation.requireNonNull(caller, "caller");
        if (change.title().isPresent()) {
            throw new IllegalArgumentException("Archive must omit title");
        }
        return mutateSession("Sessions.archive", change, caller, (scope, ls, now) -> {
            Session cur = ls.stored().session();
            if (cur.state() == SessionState.PURGED) {
                return ScopeChecks.failedStage("GONE", "Session has been purged", false, caller.traceId());
            }
            if (cur.state() == SessionState.DELETED) {
                return checkDeletedOrPurge(scope, ls, now, caller.traceId());
            }
            if (cur.revision() != change.expectedRevision()) {
                return ScopeChecks.failedStage("CONFLICT", "Expected session revision mismatch", false, caller.traceId());
            }
            Session updated = new Session(
                    cur.id(), cur.app(), cur.subject(), cur.namespace(), cur.title(),
                    Math.addExact(cur.revision(), 1L),
                    cur.defaultBranch(), cur.selectedBranch(), cur.retention(), SessionState.ARCHIVED, cur.createdAt());
            return commitSessionUpdate(scope, ls.rowRevision(), updated, ls.stored().retentionDeadline(), ls.stored().deletionEpoch());
        });
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<Session> delete(SessionChange change, CallContext caller) {
        Validation.requireNonNull(change, "change");
        Validation.requireNonNull(caller, "caller");
        if (change.title().isPresent()) {
            throw new IllegalArgumentException("Delete must omit title");
        }
        return mutateSession("Sessions.delete", change, caller, (scope, ls, now) -> {
            Session cur = ls.stored().session();
            if (cur.state() == SessionState.PURGED) {
                return ScopeChecks.failedStage("GONE", "Session has been purged", false, caller.traceId());
            }
            if (cur.state() == SessionState.DELETED && isPastRetention(ls.stored(), now)) {
                return markPurged(scope, ls, caller.traceId())
                        .thenCompose(v -> ScopeChecks.failedStage("GONE", "Session has been purged", false, caller.traceId()));
            }
            if (cur.revision() != change.expectedRevision()) {
                return ScopeChecks.failedStage("CONFLICT", "Expected session revision mismatch", false, caller.traceId());
            }
            Instant deadline = now.plus(cur.retention());
            long nextDeletionEpoch = Math.addExact(ls.stored().deletionEpoch(), 1L);
            Session updated = new Session(
                    cur.id(), cur.app(), cur.subject(), cur.namespace(), cur.title(),
                    Math.addExact(cur.revision(), 1L),
                    cur.defaultBranch(), cur.selectedBranch(), cur.retention(), SessionState.DELETED, cur.createdAt());
            return commitSessionUpdate(scope, ls.rowRevision(), updated, Optional.of(deadline), nextDeletionEpoch);
        });
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<Session> restore(SessionChange change, CallContext caller) {
        Validation.requireNonNull(change, "change");
        Validation.requireNonNull(caller, "caller");
        if (change.title().isPresent()) {
            throw new IllegalArgumentException("Restore must omit title");
        }
        return mutateSession("Sessions.restore", change, caller, (scope, ls, now) -> {
            Session cur = ls.stored().session();
            if (cur.state() == SessionState.PURGED) {
                return ScopeChecks.failedStage("GONE", "Session has been purged and cannot be restored", false, caller.traceId());
            }
            if (cur.state() == SessionState.DELETED && isPastRetention(ls.stored(), now)) {
                return markPurged(scope, ls, caller.traceId())
                        .thenCompose(v -> ScopeChecks.failedStage(
                                "GONE", "Session retention elapsed; session is permanently purged", false, caller.traceId()));
            }
            if (cur.revision() != change.expectedRevision()) {
                return ScopeChecks.failedStage("CONFLICT", "Expected session revision mismatch", false, caller.traceId());
            }
            Session updated = new Session(
                    cur.id(), cur.app(), cur.subject(), cur.namespace(), cur.title(),
                    Math.addExact(cur.revision(), 1L),
                    cur.defaultBranch(), cur.selectedBranch(), cur.retention(), SessionState.ACTIVE, cur.createdAt());
            return commitSessionUpdate(scope, ls.rowRevision(), updated, Optional.empty(), ls.stored().deletionEpoch());
        });
    }

    /**
     * Loads the raw stored session row for internal coordination by history and run services.
     *
     * @param scope authenticated store scope
     * @param id session identifier
     * @param traceId safe correlation identifier
     * @return stage resolving to the loaded session or empty if absent
     */
    public CompletionStage<Optional<LoadedSession>> loadRawSession(StoreScope scope, SessionId id, String traceId) {
        Selector sel = new Selector(Table.SESSION, id.value(), Optional.empty(), 0L, 1);
        return store.snapshot(scope, sel).thenApply(snap -> {
            for (Row row : snap.rows()) {
                if (row.key().key().equals(id.value()) && row.canonicalJson().isPresent()) {
                    StoreCodec.StoredSession decoded = StoreCodec.decodeSessionRow(row.canonicalJson().get(), traceId);
                    return Optional.of(new LoadedSession(decoded, row.revision()));
                }
            }
            return Optional.empty();
        });
    }

    /**
     * Ensures the session exists and is currently {@link SessionState#ACTIVE} for write operations.
     *
     * @param scope authenticated store scope
     * @param id session identifier
     * @param traceId safe correlation identifier
     * @return stage resolving to the loaded active session or failing with {@code NOT_FOUND}, {@code ARCHIVED}, or {@code GONE}
     */
    public CompletionStage<LoadedSession> requireActiveSession(StoreScope scope, SessionId id, String traceId) {
        return loadRawSession(scope, id, traceId).thenCompose(opt -> {
            if (opt.isEmpty()) {
                return ScopeChecks.failedStage("NOT_FOUND", "Session not found", false, traceId);
            }
            LoadedSession ls = opt.get();
            SessionState state = ls.stored().session().state();
            if (state == SessionState.PURGED) {
                return ScopeChecks.failedStage("GONE", "Session has been purged", false, traceId);
            }
            if (state == SessionState.DELETED) {
                if (isPastRetention(ls.stored(), clock.instant())) {
                    return markPurged(scope, ls, traceId)
                            .thenCompose(v -> ScopeChecks.failedStage("GONE", "Session has been purged", false, traceId));
                }
                return ScopeChecks.failedStage("NOT_FOUND", "Session is deleted", false, traceId);
            }
            if (state == SessionState.ARCHIVED) {
                return ScopeChecks.failedStage("ARCHIVED", "Archived session rejects writes", false, traceId);
            }
            return CompletableFuture.completedFuture(ls);
        });
    }

    /**
     * Ensures the session exists and is readable ({@link SessionState#ACTIVE} or {@link SessionState#ARCHIVED}).
     *
     * @param scope authenticated store scope
     * @param id session identifier
     * @param traceId safe correlation identifier
     * @return stage resolving to the readable session or failing with {@code NOT_FOUND} or {@code GONE}
     */
    public CompletionStage<LoadedSession> requireReadableSession(StoreScope scope, SessionId id, String traceId) {
        return loadRawSession(scope, id, traceId).thenCompose(opt -> {
            if (opt.isEmpty()) {
                return ScopeChecks.failedStage("NOT_FOUND", "Session not found", false, traceId);
            }
            LoadedSession ls = opt.get();
            SessionState state = ls.stored().session().state();
            if (state == SessionState.PURGED) {
                return ScopeChecks.failedStage("GONE", "Session has been purged", false, traceId);
            }
            if (state == SessionState.DELETED) {
                if (isPastRetention(ls.stored(), clock.instant())) {
                    return markPurged(scope, ls, traceId)
                            .thenCompose(v -> ScopeChecks.failedStage("GONE", "Session has been purged", false, traceId));
                }
                return ScopeChecks.failedStage("NOT_FOUND", "Session is deleted", false, traceId);
            }
            return CompletableFuture.completedFuture(ls);
        });
    }

    /**
     * Updates the selected branch preference on a session with CAS against {@code expectedRevision}.
     *
     * @param scope authenticated store scope
     * @param id session identifier
     * @param branchId newly selected branch identifier
     * @param expectedRevision expected session revision
     * @param traceId safe correlation identifier
     * @return stage resolving to the updated session
     */
    public CompletionStage<Session> updateSelectedBranch(
            StoreScope scope,
            SessionId id,
            BranchId branchId,
            long expectedRevision,
            String traceId) {
        return requireActiveSession(scope, id, traceId).thenCompose(ls -> {
            Session cur = ls.stored().session();
            if (cur.revision() != expectedRevision) {
                return ScopeChecks.failedStage("CONFLICT", "Expected session revision mismatch", false, traceId);
            }
            Session updated = new Session(
                    cur.id(), cur.app(), cur.subject(), cur.namespace(), cur.title(),
                    Math.addExact(cur.revision(), 1L),
                    cur.defaultBranch(), branchId, cur.retention(), cur.state(), cur.createdAt());
            return commitSessionUpdate(
                    scope, ls.rowRevision(), updated, ls.stored().retentionDeadline(), ls.stored().deletionEpoch());
        });
    }

    /**
     * Shared authorization and load wrapper for session state transitions.
     *
     * @param operation public operation name
     * @param change change specification
     * @param caller authenticated caller
     * @param transition transition handler
     * @return stage resolving to the updated session
     */
    private CompletionStage<Session> mutateSession(
            String operation,
            SessionChange change,
            CallContext caller,
            SessionTransition transition) {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("sessionId", change.id().value());
        input.put("expectedRevision", Long.toString(change.expectedRevision()));
        change.title().ifPresent(t -> input.put("title", t));
        return ScopeChecks.authorize(driver, clock, operation, app, input, caller)
                .thenCompose(scope -> loadRawSession(scope, change.id(), caller.traceId())
                        .thenCompose(opt -> {
                            if (opt.isEmpty()) {
                                return ScopeChecks.failedStage("NOT_FOUND", "Session not found", false, caller.traceId());
                            }
                            return transition.apply(scope, opt.get(), clock.instant());
                        }));
    }

    /**
     * Checks whether a soft-deleted session has crossed its retention deadline and transitions it to PURGED if so.
     *
     * @param scope store scope
     * @param ls loaded session
     * @param now current UTC instant
     * @param traceId correlation identifier
     * @return failed stage with {@code GONE} if purged or {@code NOT_FOUND} if soft-deleted
     */
    private CompletionStage<Session> checkDeletedOrPurge(
            StoreScope scope,
            LoadedSession ls,
            Instant now,
            String traceId) {
        if (isPastRetention(ls.stored(), now)) {
            return markPurged(scope, ls, traceId)
                    .thenCompose(v -> ScopeChecks.failedStage("GONE", "Session has been purged", false, traceId));
        }
        return ScopeChecks.failedStage("NOT_FOUND", "Session is deleted", false, traceId);
    }

    /**
     * Persists an updated session row under CAS against {@code expectedRowRev}.
     *
     * @param scope store scope
     * @param expectedRowRev expected store row revision
     * @param updated updated session value
     * @param retentionDeadline optional retention deadline
     * @param deletionEpoch current deletion epoch
     * @return stage resolving to {@code updated}
     */
    private CompletionStage<Session> commitSessionUpdate(
            StoreScope scope,
            long expectedRowRev,
            Session updated,
            Optional<Instant> retentionDeadline,
            long deletionEpoch) {
        RowKey key = new RowKey(Table.SESSION, updated.id().value());
        Map<RowKey, Long> expected = Map.of(key, expectedRowRev);
        Row row = new Row(
                key,
                Math.addExact(expectedRowRev, 1L),
                StoreCodec.SCHEMA_VERSION,
                Optional.of(StoreCodec.encodeSessionRow(updated, retentionDeadline, deletionEpoch)));
        List<Row> writes = List.of(row);
        String mutId = "ses_u_" + Validation.randomId128();
        String digest = StoreCodec.computeMutationDigest(expected, writes, List.of());
        return store.transact(scope, new Mutation(mutId, digest, expected, Optional.empty(), writes, List.of()))
                .thenApply(c -> updated);
    }

    /**
     * Permanently marks a retention-expired session row as {@link SessionState#PURGED}.
     *
     * @param scope store scope
     * @param ls loaded session
     * @param traceId correlation identifier
     * @return stage completing after best-effort purge transition
     */
    private CompletionStage<Void> markPurged(StoreScope scope, LoadedSession ls, String traceId) {
        Session cur = ls.stored().session();
        Session purged = new Session(
                cur.id(), cur.app(), cur.subject(), cur.namespace(), "purged",
                Math.addExact(cur.revision(), 1L),
                cur.defaultBranch(), cur.selectedBranch(), cur.retention(), SessionState.PURGED, cur.createdAt());
        return commitSessionUpdate(scope, ls.rowRevision(), purged, Optional.empty(), ls.stored().deletionEpoch())
                .handle((s, err) -> null);
    }

    /**
     * Scans sessions matching {@code filter} at a consistent store watermark.
     *
     * @param scope store scope
     * @param filter session filter
     * @param watermark immutable snapshot watermark (0 to capture current)
     * @param afterKey optional exclusive key cursor
     * @param partitionDigest partition digest
     * @param grantRevision caller grant revision
     * @param filterDigest filter digest
     * @param traceId correlation identifier
     * @return stage resolving to a page of matching sessions
     */
    private CompletionStage<Page<Session>> scanSessions(
            StoreScope scope,
            SessionFilter filter,
            long watermark,
            Optional<String> afterKey,
            String partitionDigest,
            long grantRevision,
            String filterDigest,
            String traceId) {
        Selector sel = new Selector(Table.SESSION, "", afterKey, watermark, ScopeChecks.MAX_PAGE_LIMIT);
        return store.snapshot(scope, sel).thenApply(snap -> {
            Instant now = clock.instant();
            Set<SessionState> allowedStates = filter.states();
            List<Session> items = new ArrayList<>();
            String lastKey = null;
            boolean hasMore = false;
            for (Row row : snap.rows()) {
                if (row.canonicalJson().isEmpty()) {
                    continue;
                }
                StoreCodec.StoredSession decoded = StoreCodec.decodeSessionRow(row.canonicalJson().get(), traceId);
                Session s = decoded.session();
                if (s.state() == SessionState.PURGED) {
                    continue;
                }
                if (s.state() == SessionState.DELETED) {
                    if (isPastRetention(decoded, now)) {
                        continue;
                    }
                    if (!allowedStates.contains(SessionState.DELETED)) {
                        continue;
                    }
                } else if (!allowedStates.isEmpty() && !allowedStates.contains(s.state())) {
                    continue;
                }
                if (filter.app().isPresent() && !filter.app().get().equals(s.app())) {
                    continue;
                }
                if (items.size() < filter.limit()) {
                    items.add(s);
                    lastKey = row.key().key();
                } else {
                    hasMore = true;
                    break;
                }
            }
            if (!hasMore && snap.nextKey().isPresent() && items.size() >= filter.limit()) {
                hasMore = true;
            }
            Optional<Cursor> next = (hasMore && lastKey != null)
                    ? Optional.of(cursors.issue(
                            partitionDigest, "sessions", grantRevision, filterDigest, snap.watermark(), lastKey, 0L, null))
                    : Optional.empty();
            return new Page<>(items, next, snap.watermark());
        });
    }

    /**
     * Checks whether a soft-deleted session has reached or passed its retention deadline.
     *
     * @param stored stored session bundle
     * @param now current UTC instant
     * @return {@code true} if retention has expired
     */
    private static boolean isPastRetention(StoreCodec.StoredSession stored, Instant now) {
        return stored.retentionDeadline().isPresent() && !now.isBefore(stored.retentionDeadline().get());
    }

    /**
     * Computes a canonical SHA-256 digest for {@link SessionFilter} to bind pagination cursors.
     *
     * @param filter session filter
     * @return 64-character lowercase hex digest
     */
    private static String filterDigest(SessionFilter filter) {
        TreeSet<String> states = new TreeSet<>(ScopeChecks::compareUtf8Unsigned);
        for (SessionState s : filter.states()) {
            states.add(s.name());
        }
        Map<String, Object> m = new LinkedHashMap<>();
        filter.app().ifPresent(a -> m.put("app", a));
        m.put("states", List.copyOf(states));
        m.put("limit", filter.limit());
        return Validation.sha256Hex(CanonicalJson.encode(m));
    }

    /**
     * Loaded session with its underlying store row revision.
     *
     * @param stored decoded session row
     * @param rowRevision current store row revision
     */
    public record LoadedSession(StoreCodec.StoredSession stored, long rowRevision) {}

    /** Functional transition callback for session mutations. */
    @FunctionalInterface
    private interface SessionTransition {
        /**
         * Applies the state transition to a loaded session.
         *
         * @param scope authenticated store scope
         * @param loaded loaded session row
         * @param now current UTC instant
         * @return stage resolving to the updated session
         */
        CompletionStage<Session> apply(StoreScope scope, LoadedSession loaded, Instant now);
    }
}
