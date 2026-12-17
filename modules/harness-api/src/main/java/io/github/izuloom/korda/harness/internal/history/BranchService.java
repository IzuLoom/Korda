package io.github.izuloom.korda.harness.internal.history;

import io.github.izuloom.korda.harness.AgentDriver;
import io.github.izuloom.korda.harness.Branch;
import io.github.izuloom.korda.harness.BranchDiff;
import io.github.izuloom.korda.harness.BranchId;
import io.github.izuloom.korda.harness.Branches;
import io.github.izuloom.korda.harness.CallContext;
import io.github.izuloom.korda.harness.Cursor;
import io.github.izuloom.korda.harness.Head;
import io.github.izuloom.korda.harness.Message;
import io.github.izuloom.korda.harness.MessageId;
import io.github.izuloom.korda.harness.ModelSelection;
import io.github.izuloom.korda.harness.Mutation;
import io.github.izuloom.korda.harness.Page;
import io.github.izuloom.korda.harness.Row;
import io.github.izuloom.korda.harness.RowKey;
import io.github.izuloom.korda.harness.RunStore;
import io.github.izuloom.korda.harness.Selector;
import io.github.izuloom.korda.harness.SessionId;
import io.github.izuloom.korda.harness.StoreScope;
import io.github.izuloom.korda.harness.Table;
import io.github.izuloom.korda.harness.internal.CanonicalJson;
import io.github.izuloom.korda.harness.internal.Validation;
import io.github.izuloom.korda.harness.internal.store.ScopeChecks;
import io.github.izuloom.korda.harness.internal.store.StoreCodec;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * {@link Branches} implementation backed by {@link RunStore}, supporting head-checked forks,
 * session branch preference selection, model selection CAS, and cycle-checked bounded ancestry diffing.
 */
public final class BranchService implements Branches {
    /** Maximum parent-pointer traversal depth before failing with {@code LIMIT}. */
    public static final int MAX_TRAVERSAL_NODES = 10_000;

    private final RunStore store;
    private final SessionService sessions;
    private final AgentDriver driver;
    private final Clock clock;
    private final String app;
    private final ScopeChecks.CursorRegistry cursors;

    /**
     * Creates a {@link BranchService}.
     *
     * @param store borrowed run store
     * @param sessions session service for lifecycle validation
     * @param driver trusted agent driver for authorization
     * @param clock borrowed UTC clock
     * @param app configured application identifier
     * @param cursors scoped cursor registry
     */
    public BranchService(
            RunStore store,
            SessionService sessions,
            AgentDriver driver,
            Clock clock,
            String app,
            ScopeChecks.CursorRegistry cursors) {
        this.store = Validation.requireNonNull(store, "store");
        this.sessions = Validation.requireNonNull(sessions, "sessions");
        this.driver = Validation.requireNonNull(driver, "driver");
        this.clock = Validation.requireNonNull(clock, "clock");
        this.app = Validation.requireNonBlank(app, "app");
        this.cursors = Validation.requireNonNull(cursors, "cursors");
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<Branch> fork(MessageId at, Head expectedHead, CallContext caller) {
        Validation.requireNonNull(at, "at");
        Validation.requireNonNull(expectedHead, "expectedHead");
        Validation.requireNonNull(caller, "caller");
        Map<String, Object> input = Map.of("at", at.value(), "expectedHead", StoreCodec.encodeHead(expectedHead));
        return ScopeChecks.authorize(driver, clock, "Branches.fork", app, input, caller)
                .thenCompose(scope -> loadMessage(scope, at, caller.traceId())
                        .thenCompose(optMsg -> {
                            if (optMsg.isEmpty()) {
                                return ScopeChecks.failedStage("NOT_FOUND", "Fork point message not found", false, caller.traceId());
                            }
                            StoreCodec.StoredMessage target = optMsg.get();
                            BranchId sourceBranchId = target.message().branchId();
                            return sessions.requireActiveSession(scope, target.sessionId(), caller.traceId())
                                    .thenCompose(ls -> loadBranch(scope, sourceBranchId, caller.traceId()))
                                    .thenCompose(optBr -> {
                                        if (optBr.isEmpty()) {
                                            return ScopeChecks.failedStage("NOT_FOUND", "Source branch not found", false, caller.traceId());
                                        }
                                        LoadedBranch source = optBr.get();
                                        Branch srcBranch = source.stored().branch();
                                        if (!srcBranch.head().equals(expectedHead)) {
                                            return ScopeChecks.failedStage("HEAD_CONFLICT", "Expected branch head mismatch", false, caller.traceId());
                                        }
                                        return loadAllMessagesMap(scope, caller.traceId()).thenCompose(msgMap -> {
                                            List<Message> chain = walkChain(srcBranch.head().messageId(), msgMap, caller.traceId());
                                            boolean onPrefix = false;
                                            for (Message m : chain) {
                                                if (m.id().equals(at)) {
                                                    onPrefix = true;
                                                    break;
                                                }
                                            }
                                            if (!onPrefix) {
                                                return ScopeChecks.failedStage(
                                                        "NOT_FOUND", "Fork point message is not on source branch prefix", false, caller.traceId());
                                            }
                                            BranchId newId = new BranchId("br_" + Validation.randomId128());
                                            Branch forked = new Branch(
                                                    newId,
                                                    srcBranch.sessionId(),
                                                    Optional.of(srcBranch.id()),
                                                    Optional.of(at),
                                                    new Head(Optional.of(at), 1L),
                                                    srcBranch.model());
                                            RowKey key = new RowKey(Table.BRANCH, newId.value());
                                            Map<RowKey, Long> expected = Map.of(key, 0L);
                                            Row row = new Row(
                                                    key,
                                                    1L,
                                                    StoreCodec.SCHEMA_VERSION,
                                                    Optional.of(StoreCodec.encodeBranchRow(
                                                            forked, Optional.empty(), Validation.sha256Hex(at.value()))));
                                            List<Row> writes = List.of(row);
                                            String mutId = "br_f_" + Validation.randomId128();
                                            String digest = StoreCodec.computeMutationDigest(expected, writes, List.of());
                                            return store.transact(
                                                            scope,
                                                            new Mutation(mutId, digest, expected, Optional.empty(), writes, List.of()))
                                                    .thenApply(c -> forked);
                                        });
                                    });
                        }));
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<Page<Branch>> list(SessionId sessionId, Cursor cursor, CallContext caller) {
        Validation.requireNonNull(sessionId, "sessionId");
        Validation.requireNonNull(cursor, "cursor");
        Validation.requireNonNull(caller, "caller");
        String filterDigest = Validation.sha256Hex(CanonicalJson.encodeStringArray("branches", sessionId.value()));
        Map<String, Object> input = Map.of("sessionId", sessionId.value(), "cursor", cursor.value());
        return ScopeChecks.authorize(driver, clock, "Branches.list", app, input, caller)
                .thenCompose(scope -> sessions.requireReadableSession(scope, sessionId, caller.traceId())
                        .thenCompose(ls -> {
                            String p = ScopeChecks.partitionDigest(scope);
                            ScopeChecks.CursorResolution res =
                                    cursors.resolve(cursor, p, "branches", caller.grantRevision(), filterDigest);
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
                            Selector sel = new Selector(Table.BRANCH, "", afterKey, wm, ScopeChecks.MAX_PAGE_LIMIT);
                            return store.snapshot(scope, sel).thenApply(snap -> {
                                List<Branch> items = new ArrayList<>();
                                String lastKey = null;
                                boolean hasMore = false;
                                for (Row row : snap.rows()) {
                                    if (row.canonicalJson().isEmpty()) {
                                        continue;
                                    }
                                    Branch b = StoreCodec.decodeBranchRow(row.canonicalJson().get(), caller.traceId()).branch();
                                    if (!b.sessionId().equals(sessionId)) {
                                        continue;
                                    }
                                    if (items.size() < ScopeChecks.DEFAULT_PAGE_LIMIT) {
                                        items.add(b);
                                        lastKey = row.key().key();
                                    } else {
                                        hasMore = true;
                                        break;
                                    }
                                }
                                if (!hasMore && snap.nextKey().isPresent() && items.size() >= ScopeChecks.DEFAULT_PAGE_LIMIT) {
                                    hasMore = true;
                                }
                                Optional<Cursor> next = (hasMore && lastKey != null)
                                        ? Optional.of(cursors.issue(
                                                p, "branches", caller.grantRevision(), filterDigest, snap.watermark(), lastKey, 0L, null))
                                        : Optional.empty();
                                return new Page<>(items, next, snap.watermark());
                            });
                        }));
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<Branch> select(BranchId branchId, long expectedRevision, CallContext caller) {
        Validation.requireNonNull(branchId, "branchId");
        Validation.requireNonNegative(expectedRevision, "expectedRevision");
        Validation.requireNonNull(caller, "caller");
        Map<String, Object> input = Map.of(
                "branchId", branchId.value(),
                "expectedRevision", Long.toString(expectedRevision));
        return ScopeChecks.authorize(driver, clock, "Branches.select", app, input, caller)
                .thenCompose(scope -> loadBranch(scope, branchId, caller.traceId())
                        .thenCompose(optBr -> {
                            if (optBr.isEmpty()) {
                                return ScopeChecks.failedStage("NOT_FOUND", "Branch not found", false, caller.traceId());
                            }
                            Branch branch = optBr.get().stored().branch();
                            return sessions.updateSelectedBranch(
                                            scope, branch.sessionId(), branch.id(), expectedRevision, caller.traceId())
                                    .thenApply(updatedSession -> branch);
                        }));
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<Head> head(BranchId branchId, CallContext caller) {
        Validation.requireNonNull(branchId, "branchId");
        Validation.requireNonNull(caller, "caller");
        return ScopeChecks.authorize(driver, clock, "Branches.head", app, Map.of("branchId", branchId.value()), caller)
                .thenCompose(scope -> loadBranch(scope, branchId, caller.traceId())
                        .thenCompose(optBr -> {
                            if (optBr.isEmpty()) {
                                return ScopeChecks.failedStage("NOT_FOUND", "Branch not found", false, caller.traceId());
                            }
                            Branch b = optBr.get().stored().branch();
                            return sessions.requireReadableSession(scope, b.sessionId(), caller.traceId())
                                    .thenApply(ls -> b.head());
                        }));
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<BranchDiff> compare(BranchId left, BranchId right, CallContext caller) {
        Validation.requireNonNull(left, "left");
        Validation.requireNonNull(right, "right");
        Validation.requireNonNull(caller, "caller");
        Map<String, Object> input = Map.of("left", left.value(), "right", right.value());
        return ScopeChecks.authorize(driver, clock, "Branches.compare", app, input, caller)
                .thenCompose(scope -> loadBranch(scope, left, caller.traceId())
                        .thenCompose(optLeft -> loadBranch(scope, right, caller.traceId())
                                .thenCompose(optRight -> {
                                    if (optLeft.isEmpty() || optRight.isEmpty()) {
                                        return ScopeChecks.failedStage("NOT_FOUND", "Branch not found", false, caller.traceId());
                                    }
                                    Branch lb = optLeft.get().stored().branch();
                                    Branch rb = optRight.get().stored().branch();
                                    if (!lb.sessionId().equals(rb.sessionId())) {
                                        return ScopeChecks.failedStage(
                                                "DENIED", "Cannot compare branches from different sessions", false, caller.traceId());
                                    }
                                    return sessions.requireReadableSession(scope, lb.sessionId(), caller.traceId())
                                            .thenCompose(ls -> loadAllMessagesMap(scope, caller.traceId()))
                                            .thenApply(msgMap -> computeDiff(lb, rb, msgMap, caller.traceId()));
                                })));
    }

    /**
     * Updates the model selection on {@code branchId} using branch head CAS, refusing changes while reserved.
     *
     * @param scope authenticated store scope
     * @param branchId target branch identifier
     * @param selection validated model selection
     * @param expectedHead expected branch head
     * @param traceId safe correlation identifier
     * @return stage resolving to the new branch {@link Head}
     */
    public CompletionStage<Head> selectModel(
            StoreScope scope,
            BranchId branchId,
            ModelSelection selection,
            Head expectedHead,
            String traceId) {
        return loadBranch(scope, branchId, traceId).thenCompose(optBr -> {
            if (optBr.isEmpty()) {
                return ScopeChecks.failedStage("NOT_FOUND", "Branch not found", false, traceId);
            }
            LoadedBranch loaded = optBr.get();
            Branch cur = loaded.stored().branch();
            return sessions.requireActiveSession(scope, cur.sessionId(), traceId).thenCompose(ls -> {
                if (loaded.stored().reservedRun().isPresent()) {
                    return ScopeChecks.failedStage("HEAD_CONFLICT", "Cannot switch model while branch is reserved", false, traceId);
                }
                if (!cur.head().equals(expectedHead)) {
                    return ScopeChecks.failedStage("HEAD_CONFLICT", "Expected branch head mismatch", false, traceId);
                }
                Head newHead = new Head(cur.head().messageId(), Math.addExact(cur.head().revision(), 1L));
                Branch updated = new Branch(
                        cur.id(), cur.sessionId(), cur.parent(), cur.forkPoint(), newHead, Optional.of(selection));
                RowKey key = new RowKey(Table.BRANCH, cur.id().value());
                Map<RowKey, Long> expected = Map.of(key, loaded.rowRevision());
                Row row = new Row(
                        key,
                        Math.addExact(loaded.rowRevision(), 1L),
                        StoreCodec.SCHEMA_VERSION,
                        Optional.of(StoreCodec.encodeBranchRow(updated, Optional.empty(), loaded.stored().prefixDigest())));
                List<Row> writes = List.of(row);
                String mutId = "br_m_" + Validation.randomId128();
                String digest = StoreCodec.computeMutationDigest(expected, writes, List.of());
                return store.transact(scope, new Mutation(mutId, digest, expected, Optional.empty(), writes, List.of()))
                        .thenApply(c -> newHead);
            });
        });
    }

    /**
     * Loads a branch row and its store revision.
     *
     * @param scope authenticated store scope
     * @param branchId branch identifier
     * @param traceId safe correlation identifier
     * @return stage resolving to the loaded branch or empty
     */
    public CompletionStage<Optional<LoadedBranch>> loadBranch(StoreScope scope, BranchId branchId, String traceId) {
        Selector sel = new Selector(Table.BRANCH, branchId.value(), Optional.empty(), 0L, 1);
        return store.snapshot(scope, sel).thenApply(snap -> {
            for (Row row : snap.rows()) {
                if (row.key().key().equals(branchId.value()) && row.canonicalJson().isPresent()) {
                    StoreCodec.StoredBranch decoded = StoreCodec.decodeBranchRow(row.canonicalJson().get(), traceId);
                    return Optional.of(new LoadedBranch(decoded, row.revision()));
                }
            }
            return Optional.empty();
        });
    }

    /**
     * Loads a single message row.
     *
     * @param scope authenticated store scope
     * @param messageId message identifier
     * @param traceId safe correlation identifier
     * @return stage resolving to the stored message or empty
     */
    public CompletionStage<Optional<StoreCodec.StoredMessage>> loadMessage(
            StoreScope scope,
            MessageId messageId,
            String traceId) {
        Selector sel = new Selector(Table.MESSAGE, messageId.value(), Optional.empty(), 0L, 1);
        return store.snapshot(scope, sel).thenApply(snap -> {
            for (Row row : snap.rows()) {
                if (row.key().key().equals(messageId.value()) && row.canonicalJson().isPresent()) {
                    return Optional.of(StoreCodec.decodeMessageRow(row.canonicalJson().get(), traceId));
                }
            }
            return Optional.empty();
        });
    }

    /**
     * Loads the chronological (oldest-to-newest) message history for {@code branchId}.
     *
     * @param scope authenticated store scope
     * @param branchId branch identifier
     * @param traceId safe correlation identifier
     * @return stage resolving to ordered messages
     */
    public CompletionStage<List<Message>> loadChronologicalHistory(
            StoreScope scope,
            BranchId branchId,
            String traceId) {
        return loadBranch(scope, branchId, traceId).thenCompose(optBr -> {
            if (optBr.isEmpty()) {
                return ScopeChecks.failedStage("NOT_FOUND", "Branch not found", false, traceId);
            }
            Branch branch = optBr.get().stored().branch();
            return loadAllMessagesMap(scope, traceId)
                    .thenApply(map -> walkChain(branch.head().messageId(), map, traceId));
        });
    }

    /**
     * Loads all committed messages in the partition into an ID-indexed map for bounded ancestry traversal.
     *
     * @param scope authenticated store scope
     * @param traceId safe correlation identifier
     * @return stage resolving to message map
     */
    public CompletionStage<Map<MessageId, StoreCodec.StoredMessage>> loadAllMessagesMap(
            StoreScope scope,
            String traceId) {
        Map<MessageId, StoreCodec.StoredMessage> acc = new HashMap<>();
        return loadMessagePageLoop(scope, 0L, Optional.empty(), acc, traceId);
    }

    /**
     * Recursively pages through {@link Table#MESSAGE} at a fixed watermark until exhausted.
     *
     * @param scope store scope
     * @param watermark fixed snapshot watermark (0 on initial call)
     * @param afterKey optional exclusive cursor key
     * @param acc accumulated message map
     * @param traceId safe correlation identifier
     * @return stage resolving to {@code acc}
     */
    private CompletionStage<Map<MessageId, StoreCodec.StoredMessage>> loadMessagePageLoop(
            StoreScope scope,
            long watermark,
            Optional<String> afterKey,
            Map<MessageId, StoreCodec.StoredMessage> acc,
            String traceId) {
        Selector sel = new Selector(Table.MESSAGE, "", afterKey, watermark, ScopeChecks.MAX_PAGE_LIMIT);
        return store.snapshot(scope, sel).thenCompose(snap -> {
            for (Row row : snap.rows()) {
                if (row.canonicalJson().isPresent()) {
                    StoreCodec.StoredMessage sm = StoreCodec.decodeMessageRow(row.canonicalJson().get(), traceId);
                    acc.put(sm.message().id(), sm);
                }
            }
            if (snap.nextKey().isPresent() && acc.size() <= MAX_TRAVERSAL_NODES * 2) {
                return loadMessagePageLoop(scope, snap.watermark(), snap.nextKey(), acc, traceId);
            }
            return CompletableFuture.completedFuture(acc);
        });
    }

    /**
     * Walks parent pointers from {@code tip} back to the root, detecting cycles, missing parents,
     * and exceeding {@link #MAX_TRAVERSAL_NODES}.
     *
     * @param tip optional head message ID
     * @param messages partition message index
     * @param traceId safe correlation identifier
     * @return chronological list from root to {@code tip}
     */
    public static List<Message> walkChain(
            Optional<MessageId> tip,
            Map<MessageId, StoreCodec.StoredMessage> messages,
            String traceId) {
        if (tip.isEmpty()) {
            return List.of();
        }
        List<Message> reversed = new ArrayList<>();
        Set<MessageId> visited = new HashSet<>();
        Optional<MessageId> cur = tip;
        while (cur.isPresent()) {
            MessageId id = cur.get();
            if (!visited.add(id)) {
                throw ScopeChecks.exception("STORE_CORRUPT", "Cycle detected in message parent chain", false, traceId);
            }
            if (reversed.size() >= MAX_TRAVERSAL_NODES) {
                throw ScopeChecks.exception("LIMIT", "Message parent traversal exceeded 10000 nodes", false, traceId);
            }
            StoreCodec.StoredMessage sm = messages.get(id);
            if (sm == null) {
                throw ScopeChecks.exception("STORE_CORRUPT", "Broken message parent pointer", false, traceId);
            }
            reversed.add(sm.message());
            cur = sm.message().parentId();
        }
        Collections.reverse(reversed);
        return reversed;
    }

    /**
     * Computes the nearest shared ancestor and divergent oldest-to-newest suffixes for two branches.
     *
     * @param left left branch
     * @param right right branch
     * @param messages partition message index
     * @param traceId safe correlation identifier
     * @return computed {@link BranchDiff}
     */
    private static BranchDiff computeDiff(
            Branch left,
            Branch right,
            Map<MessageId, StoreCodec.StoredMessage> messages,
            String traceId) {
        List<Message> leftChain = walkChain(left.head().messageId(), messages, traceId);
        List<Message> rightChain = walkChain(right.head().messageId(), messages, traceId);
        if (leftChain.size() + rightChain.size() > MAX_TRAVERSAL_NODES * 2) {
            throw ScopeChecks.exception("LIMIT", "Branch comparison exceeded node limit", false, traceId);
        }
        int common = 0;
        int minLen = Math.min(leftChain.size(), rightChain.size());
        while (common < minLen && leftChain.get(common).id().equals(rightChain.get(common).id())) {
            common++;
        }
        Optional<MessageId> ancestor = common > 0
                ? Optional.of(leftChain.get(common - 1).id())
                : Optional.empty();
        List<MessageId> leftSuffix = new ArrayList<>(leftChain.size() - common);
        for (int i = common; i < leftChain.size(); i++) {
            leftSuffix.add(leftChain.get(i).id());
        }
        List<MessageId> rightSuffix = new ArrayList<>(rightChain.size() - common);
        for (int i = common; i < rightChain.size(); i++) {
            rightSuffix.add(rightChain.get(i).id());
        }
        return new BranchDiff(ancestor, leftSuffix, rightSuffix);
    }

    /**
     * Loaded branch row paired with its store row revision.
     *
     * @param stored decoded branch row
     * @param rowRevision current store row revision
     */
    public record LoadedBranch(StoreCodec.StoredBranch stored, long rowRevision) {}
}
