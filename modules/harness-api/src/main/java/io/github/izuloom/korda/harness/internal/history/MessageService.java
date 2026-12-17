package io.github.izuloom.korda.harness.internal.history;

import io.github.izuloom.korda.harness.AgentDriver;
import io.github.izuloom.korda.harness.Branch;
import io.github.izuloom.korda.harness.BranchId;
import io.github.izuloom.korda.harness.CallContext;
import io.github.izuloom.korda.harness.Cursor;
import io.github.izuloom.korda.harness.Head;
import io.github.izuloom.korda.harness.Message;
import io.github.izuloom.korda.harness.MessageDraft;
import io.github.izuloom.korda.harness.MessageEdit;
import io.github.izuloom.korda.harness.MessageId;
import io.github.izuloom.korda.harness.MessageStatus;
import io.github.izuloom.korda.harness.Messages;
import io.github.izuloom.korda.harness.Mutation;
import io.github.izuloom.korda.harness.Page;
import io.github.izuloom.korda.harness.Part;
import io.github.izuloom.korda.harness.Role;
import io.github.izuloom.korda.harness.Row;
import io.github.izuloom.korda.harness.RowKey;
import io.github.izuloom.korda.harness.RunStore;
import io.github.izuloom.korda.harness.Table;
import io.github.izuloom.korda.harness.internal.CanonicalJson;
import io.github.izuloom.korda.harness.internal.Validation;
import io.github.izuloom.korda.harness.internal.store.ScopeChecks;
import io.github.izuloom.korda.harness.internal.store.StoreCodec;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionStage;

/**
 * {@link Messages} implementation backed by {@link RunStore}, enforcing immutable message nodes,
 * active-session and unreserved-branch head CAS, sibling-branch revision, and zero-model-call regeneration.
 */
public final class MessageService implements Messages {
    private final RunStore store;
    private final SessionService sessions;
    private final BranchService branches;
    private final AgentDriver driver;
    private final Clock clock;
    private final String app;
    private final ScopeChecks.CursorRegistry cursors;

    /**
     * Creates a {@link MessageService}.
     *
     * @param store borrowed run store
     * @param sessions session service
     * @param branches branch service
     * @param driver trusted agent driver for authorization
     * @param clock borrowed UTC clock
     * @param app configured application identifier
     * @param cursors scoped cursor registry
     */
    public MessageService(
            RunStore store,
            SessionService sessions,
            BranchService branches,
            AgentDriver driver,
            Clock clock,
            String app,
            ScopeChecks.CursorRegistry cursors) {
        this.store = Validation.requireNonNull(store, "store");
        this.sessions = Validation.requireNonNull(sessions, "sessions");
        this.branches = Validation.requireNonNull(branches, "branches");
        this.driver = Validation.requireNonNull(driver, "driver");
        this.clock = Validation.requireNonNull(clock, "clock");
        this.app = Validation.requireNonBlank(app, "app");
        this.cursors = Validation.requireNonNull(cursors, "cursors");
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<Message> append(MessageDraft draft, Head expectedHead, CallContext caller) {
        Validation.requireNonNull(draft, "draft");
        Validation.requireNonNull(expectedHead, "expectedHead");
        Validation.requireNonNull(caller, "caller");
        requireUniquePartIds(draft.parts());
        Map<String, Object> input = Map.of(
                "branchId", draft.branchId().value(),
                "role", draft.role().name(),
                "expectedHead", StoreCodec.encodeHead(expectedHead));
        return ScopeChecks.authorize(driver, clock, "Messages.append", app, input, caller)
                .thenCompose(scope -> branches.loadBranch(scope, draft.branchId(), caller.traceId())
                        .thenCompose(optBr -> {
                            if (optBr.isEmpty()) {
                                return ScopeChecks.failedStage("NOT_FOUND", "Branch not found", false, caller.traceId());
                            }
                            BranchService.LoadedBranch lb = optBr.get();
                            Branch cur = lb.stored().branch();
                            return sessions.requireActiveSession(scope, cur.sessionId(), caller.traceId())
                                    .thenCompose(ls -> {
                                        if (lb.stored().reservedRun().isPresent()) {
                                            return ScopeChecks.failedStage(
                                                    "HEAD_CONFLICT", "Branch head is reserved by an active run", false, caller.traceId());
                                        }
                                        if (!cur.head().equals(expectedHead)) {
                                            return ScopeChecks.failedStage(
                                                    "HEAD_CONFLICT", "Expected branch head mismatch", false, caller.traceId());
                                        }
                                        Instant now = clock.instant();
                                        MessageId msgId = new MessageId("msg_" + Validation.randomId128());
                                        Message message = new Message(
                                                msgId,
                                                cur.head().messageId(),
                                                cur.id(),
                                                draft.role(),
                                                draft.parts(),
                                                MessageStatus.COMMITTED,
                                                draft.source(),
                                                now,
                                                1L);
                                        Head nextHead = new Head(Optional.of(msgId), Math.addExact(cur.head().revision(), 1L));
                                        Branch updatedBranch = new Branch(
                                                cur.id(), cur.sessionId(), cur.parent(), cur.forkPoint(), nextHead, cur.model());
                                        String nextPrefix = Validation.sha256Hex(
                                                CanonicalJson.encodeStringArray(lb.stored().prefixDigest(), msgId.value()));

                                        RowKey msgKey = new RowKey(Table.MESSAGE, msgId.value());
                                        RowKey brKey = new RowKey(Table.BRANCH, cur.id().value());
                                        Map<RowKey, Long> expected = new LinkedHashMap<>();
                                        expected.put(msgKey, 0L);
                                        expected.put(brKey, lb.rowRevision());
                                        List<Row> writes = List.of(
                                                new Row(msgKey, 1L, StoreCodec.SCHEMA_VERSION,
                                                        Optional.of(StoreCodec.encodeMessageRow(message, cur.sessionId()))),
                                                new Row(brKey, Math.addExact(lb.rowRevision(), 1L), StoreCodec.SCHEMA_VERSION,
                                                        Optional.of(StoreCodec.encodeBranchRow(
                                                                updatedBranch, Optional.empty(), nextPrefix))));
                                        String mutId = "msg_a_" + Validation.randomId128();
                                        String digest = StoreCodec.computeMutationDigest(expected, writes, List.of());
                                        return store.transact(
                                                        scope,
                                                        new Mutation(mutId, digest, expected, Optional.empty(), writes, List.of()))
                                                .thenApply(c -> message);
                                    });
                        }));
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<Message> get(MessageId id, CallContext caller) {
        Validation.requireNonNull(id, "id");
        Validation.requireNonNull(caller, "caller");
        return ScopeChecks.authorize(driver, clock, "Messages.get", app, Map.of("messageId", id.value()), caller)
                .thenCompose(scope -> branches.loadMessage(scope, id, caller.traceId())
                        .thenCompose(opt -> {
                            if (opt.isEmpty()) {
                                return ScopeChecks.failedStage("NOT_FOUND", "Message not found", false, caller.traceId());
                            }
                            StoreCodec.StoredMessage sm = opt.get();
                            return sessions.requireReadableSession(scope, sm.sessionId(), caller.traceId())
                                    .thenApply(ls -> sm.message());
                        }));
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<Page<Message>> page(BranchId branchId, Cursor cursor, CallContext caller) {
        Validation.requireNonNull(branchId, "branchId");
        Validation.requireNonNull(cursor, "cursor");
        Validation.requireNonNull(caller, "caller");
        String filterDigest = Validation.sha256Hex(CanonicalJson.encodeStringArray("messages", branchId.value()));
        Map<String, Object> input = Map.of("branchId", branchId.value(), "cursor", cursor.value());
        return ScopeChecks.authorize(driver, clock, "Messages.page", app, input, caller)
                .thenCompose(scope -> branches.loadBranch(scope, branchId, caller.traceId())
                        .thenCompose(optBr -> {
                            if (optBr.isEmpty()) {
                                return ScopeChecks.failedStage("NOT_FOUND", "Branch not found", false, caller.traceId());
                            }
                            Branch branch = optBr.get().stored().branch();
                            return sessions.requireReadableSession(scope, branch.sessionId(), caller.traceId())
                                    .thenCompose(ls -> {
                                        String p = ScopeChecks.partitionDigest(scope);
                                        ScopeChecks.CursorResolution res = cursors.resolve(
                                                cursor, p, "messages", caller.grantRevision(), filterDigest);
                                        if (res.status() == ScopeChecks.CursorStatus.DENIED) {
                                            return ScopeChecks.failedStage("DENIED", "Invalid or foreign cursor", false, caller.traceId());
                                        }
                                        if (res.status() == ScopeChecks.CursorStatus.EXPIRED) {
                                            return ScopeChecks.failedStage("INVALID_ARGUMENT", "Cursor has expired", false, caller.traceId());
                                        }
                                        int startIndex = res.entry().map(e -> (int) e.seq()).orElse(0);
                                        return branches.loadAllMessagesMap(scope, caller.traceId()).thenApply(map -> {
                                            List<Message> chain = BranchService.walkChain(
                                                    branch.head().messageId(), map, caller.traceId());
                                            int from = Math.min(startIndex, chain.size());
                                            int to = Math.min(from + ScopeChecks.DEFAULT_PAGE_LIMIT, chain.size());
                                            List<Message> slice = new ArrayList<>(chain.subList(from, to));
                                            Optional<Cursor> next = to < chain.size()
                                                    ? Optional.of(cursors.issue(
                                                            p, "messages", caller.grantRevision(), filterDigest,
                                                            branch.head().revision(), "", to, null))
                                                    : Optional.empty();
                                            return new Page<>(slice, next, branch.head().revision());
                                        });
                                    });
                        }));
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<Message> revise(MessageEdit edit, Head expectedHead, CallContext caller) {
        Validation.requireNonNull(edit, "edit");
        Validation.requireNonNull(expectedHead, "expectedHead");
        Validation.requireNonNull(caller, "caller");
        requireUniquePartIds(edit.replacement());
        Map<String, Object> input = Map.of(
                "messageId", edit.id().value(),
                "expectedHead", StoreCodec.encodeHead(expectedHead));
        return ScopeChecks.authorize(driver, clock, "Messages.revise", app, input, caller)
                .thenCompose(scope -> branches.loadMessage(scope, edit.id(), caller.traceId())
                        .thenCompose(optMsg -> {
                            if (optMsg.isEmpty()) {
                                return ScopeChecks.failedStage("NOT_FOUND", "Target message not found", false, caller.traceId());
                            }
                            StoreCodec.StoredMessage target = optMsg.get();
                            Message orig = target.message();
                            return sessions.requireActiveSession(scope, target.sessionId(), caller.traceId())
                                    .thenCompose(ls -> branches.loadBranch(scope, orig.branchId(), caller.traceId()))
                                    .thenCompose(optBr -> {
                                        if (optBr.isEmpty()) {
                                            return ScopeChecks.failedStage("NOT_FOUND", "Owning branch not found", false, caller.traceId());
                                        }
                                        BranchService.LoadedBranch lb = optBr.get();
                                        Branch srcBranch = lb.stored().branch();
                                        if (lb.stored().reservedRun().isPresent()) {
                                            return ScopeChecks.failedStage(
                                                    "HEAD_CONFLICT", "Source branch is reserved", false, caller.traceId());
                                        }
                                        if (!srcBranch.head().equals(expectedHead)) {
                                            return ScopeChecks.failedStage(
                                                    "HEAD_CONFLICT", "Expected branch head mismatch", false, caller.traceId());
                                        }
                                        Instant now = clock.instant();
                                        BranchId newBranchId = new BranchId("br_" + Validation.randomId128());
                                        MessageId siblingId = new MessageId("msg_" + Validation.randomId128());
                                        Message sibling = new Message(
                                                siblingId,
                                                orig.parentId(),
                                                newBranchId,
                                                orig.role(),
                                                edit.replacement(),
                                                MessageStatus.COMMITTED,
                                                orig.source(),
                                                now,
                                                1L);
                                        Branch newBranch = new Branch(
                                                newBranchId,
                                                srcBranch.sessionId(),
                                                Optional.of(srcBranch.id()),
                                                orig.parentId(),
                                                new Head(Optional.of(siblingId), 1L),
                                                srcBranch.model());

                                        RowKey msgKey = new RowKey(Table.MESSAGE, siblingId.value());
                                        RowKey brKey = new RowKey(Table.BRANCH, newBranchId.value());
                                        Map<RowKey, Long> expected = new LinkedHashMap<>();
                                        expected.put(msgKey, 0L);
                                        expected.put(brKey, 0L);
                                        List<Row> writes = List.of(
                                                new Row(msgKey, 1L, StoreCodec.SCHEMA_VERSION,
                                                        Optional.of(StoreCodec.encodeMessageRow(sibling, srcBranch.sessionId()))),
                                                new Row(brKey, 1L, StoreCodec.SCHEMA_VERSION,
                                                        Optional.of(StoreCodec.encodeBranchRow(
                                                                newBranch, Optional.empty(), Validation.sha256Hex(siblingId.value())))));
                                        String mutId = "msg_r_" + Validation.randomId128();
                                        String digest = StoreCodec.computeMutationDigest(expected, writes, List.of());
                                        return store.transact(
                                                        scope,
                                                        new Mutation(mutId, digest, expected, Optional.empty(), writes, List.of()))
                                                .thenApply(c -> sibling);
                                    });
                        }));
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<Branch> regenerate(MessageId id, Head expectedHead, CallContext caller) {
        Validation.requireNonNull(id, "id");
        Validation.requireNonNull(expectedHead, "expectedHead");
        Validation.requireNonNull(caller, "caller");
        Map<String, Object> input = Map.of(
                "messageId", id.value(),
                "expectedHead", StoreCodec.encodeHead(expectedHead));
        return ScopeChecks.authorize(driver, clock, "Messages.regenerate", app, input, caller)
                .thenCompose(scope -> branches.loadMessage(scope, id, caller.traceId())
                        .thenCompose(optMsg -> {
                            if (optMsg.isEmpty()) {
                                return ScopeChecks.failedStage("NOT_FOUND", "Target message not found", false, caller.traceId());
                            }
                            StoreCodec.StoredMessage target = optMsg.get();
                            Message orig = target.message();
                            return sessions.requireActiveSession(scope, target.sessionId(), caller.traceId())
                                    .thenCompose(ls -> branches.loadBranch(scope, orig.branchId(), caller.traceId()))
                                    .thenCompose(optBr -> {
                                        if (optBr.isEmpty()) {
                                            return ScopeChecks.failedStage("NOT_FOUND", "Owning branch not found", false, caller.traceId());
                                        }
                                        BranchService.LoadedBranch lb = optBr.get();
                                        Branch srcBranch = lb.stored().branch();
                                        if (!srcBranch.head().equals(expectedHead)) {
                                            return ScopeChecks.failedStage(
                                                    "HEAD_CONFLICT", "Expected branch head mismatch", false, caller.traceId());
                                        }
                                        return branches.loadAllMessagesMap(scope, caller.traceId()).thenCompose(msgMap -> {
                                            Optional<Message> priorUser = findPriorCommittedUser(orig, msgMap, caller.traceId());
                                            if (priorUser.isEmpty()) {
                                                return ScopeChecks.failedStage(
                                                        "NO_INPUT", "No prior committed USER message found for regeneration", false, caller.traceId());
                                            }
                                            MessageId userMsgId = priorUser.get().id();
                                            BranchId newBranchId = new BranchId("br_" + Validation.randomId128());
                                            Branch regenBranch = new Branch(
                                                    newBranchId,
                                                    srcBranch.sessionId(),
                                                    Optional.of(srcBranch.id()),
                                                    Optional.of(userMsgId),
                                                    new Head(Optional.of(userMsgId), 1L),
                                                    srcBranch.model());
                                            RowKey brKey = new RowKey(Table.BRANCH, newBranchId.value());
                                            Map<RowKey, Long> expected = Map.of(brKey, 0L);
                                            List<Row> writes = List.of(
                                                    new Row(brKey, 1L, StoreCodec.SCHEMA_VERSION,
                                                            Optional.of(StoreCodec.encodeBranchRow(
                                                                    regenBranch, Optional.empty(), Validation.sha256Hex(userMsgId.value())))));
                                            String mutId = "msg_g_" + Validation.randomId128();
                                            String digest = StoreCodec.computeMutationDigest(expected, writes, List.of());
                                            return store.transact(
                                                            scope,
                                                            new Mutation(mutId, digest, expected, Optional.empty(), writes, List.of()))
                                                    .thenApply(c -> regenBranch);
                                        });
                                    });
                        }));
    }

    /**
     * Traverses parent pointers starting from {@code target.parentId()} to locate the nearest
     * prior committed {@link Role#USER} message.
     *
     * @param target starting message
     * @param messages partition message map
     * @param traceId safe correlation identifier
     * @return nearest prior committed USER message, or empty if absent
     */
    private static Optional<Message> findPriorCommittedUser(
            Message target,
            Map<MessageId, StoreCodec.StoredMessage> messages,
            String traceId) {
        Set<MessageId> visited = new HashSet<>();
        visited.add(target.id());
        Optional<MessageId> cur = target.parentId();
        int steps = 0;
        while (cur.isPresent()) {
            MessageId id = cur.get();
            if (!visited.add(id)) {
                throw ScopeChecks.exception("STORE_CORRUPT", "Cycle detected in message ancestry", false, traceId);
            }
            if (++steps > BranchService.MAX_TRAVERSAL_NODES) {
                throw ScopeChecks.exception("LIMIT", "Parent traversal exceeded 10000 nodes", false, traceId);
            }
            StoreCodec.StoredMessage sm = messages.get(id);
            if (sm == null) {
                throw ScopeChecks.exception("STORE_CORRUPT", "Missing parent message during regenerate", false, traceId);
            }
            Message msg = sm.message();
            if (msg.role() == Role.USER && msg.status() == MessageStatus.COMMITTED) {
                return Optional.of(msg);
            }
            cur = msg.parentId();
        }
        return Optional.empty();
    }

    /**
     * Validates that every {@link Part} in {@code parts} has a distinct part identifier.
     *
     * @param parts message parts
     * @throws IllegalArgumentException if duplicate part IDs exist
     */
    private static void requireUniquePartIds(List<Part> parts) {
        Set<String> seen = new HashSet<>();
        for (Part p : parts) {
            if (!seen.add(p.id())) {
                throw new IllegalArgumentException("Duplicate part id in message: " + p.id());
            }
        }
    }
}
