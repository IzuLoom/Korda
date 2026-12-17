package io.github.izuloom.korda.harness.internal.store;

import io.github.izuloom.korda.harness.ApprovalId;
import io.github.izuloom.korda.harness.ApprovalRequest;
import io.github.izuloom.korda.harness.ApprovalState;
import io.github.izuloom.korda.harness.ApprovalView;
import io.github.izuloom.korda.harness.ArtifactId;
import io.github.izuloom.korda.harness.Blob;
import io.github.izuloom.korda.harness.Branch;
import io.github.izuloom.korda.harness.BranchId;
import io.github.izuloom.korda.harness.CallContext;
import io.github.izuloom.korda.harness.Checkpoint;
import io.github.izuloom.korda.harness.CheckpointId;
import io.github.izuloom.korda.harness.Citation;
import io.github.izuloom.korda.harness.ContextPolicy;
import io.github.izuloom.korda.harness.Cursor;
import io.github.izuloom.korda.harness.Effect;
import io.github.izuloom.korda.harness.EventHeader;
import io.github.izuloom.korda.harness.GenerationOptions;
import io.github.izuloom.korda.harness.Head;
import io.github.izuloom.korda.harness.Locator;
import io.github.izuloom.korda.harness.Message;
import io.github.izuloom.korda.harness.MessageId;
import io.github.izuloom.korda.harness.MessageStatus;
import io.github.izuloom.korda.harness.ModelCallId;
import io.github.izuloom.korda.harness.ModelFeature;
import io.github.izuloom.korda.harness.ModelRef;
import io.github.izuloom.korda.harness.ModelSelection;
import io.github.izuloom.korda.harness.Part;
import io.github.izuloom.korda.harness.Problem;
import io.github.izuloom.korda.harness.Role;
import io.github.izuloom.korda.harness.Row;
import io.github.izuloom.korda.harness.RowKey;
import io.github.izuloom.korda.harness.RunEvent;
import io.github.izuloom.korda.harness.RunId;
import io.github.izuloom.korda.harness.RunLimits;
import io.github.izuloom.korda.harness.RunRequest;
import io.github.izuloom.korda.harness.RunSnapshot;
import io.github.izuloom.korda.harness.RunState;
import io.github.izuloom.korda.harness.Session;
import io.github.izuloom.korda.harness.SessionId;
import io.github.izuloom.korda.harness.SessionState;
import io.github.izuloom.korda.harness.SnapshotId;
import io.github.izuloom.korda.harness.SourceRef;
import io.github.izuloom.korda.harness.Table;
import io.github.izuloom.korda.harness.ToolCallId;
import io.github.izuloom.korda.harness.ToolKey;
import io.github.izuloom.korda.harness.ToolProposal;
import io.github.izuloom.korda.harness.ToolStatus;
import io.github.izuloom.korda.harness.ToolTarget;
import io.github.izuloom.korda.harness.WorkspaceBinding;
import io.github.izuloom.korda.harness.internal.CanonicalJson;
import io.github.izuloom.korda.harness.internal.Validation;
import io.github.izuloom.korda.harness.usage.Coverage;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.Set;
import java.util.TreeSet;

/**
 * HNS-01 v1 internal canonical JSON row and digest codec for {@code RunStore} persistence,
 * idempotency hashing, and event wire verification.
 *
 * <p>Encodes 64-bit longs as decimal strings, instants with exactly nine fractional digits,
 * durations as decimal nanoseconds, finite doubles as 16 lowercase IEEE-754 hex digits,
 * sets sorted by canonical bytes, and omits absent optional fields.</p>
 */
public final class StoreCodec {
    /** Supported internal schema version. */
    public static final int SCHEMA_VERSION = 1;

    /** Maximum JSON size for persisted row payloads (1 MiB). */
    public static final int MAX_ROW_BYTES = 1_048_576;

    /** Maximum JSON nesting depth for persisted row payloads. */
    public static final int MAX_ROW_DEPTH = 64;

    /** Prevents instantiation of this static utility class. */
    private StoreCodec() {
        throw new UnsupportedOperationException("Static utility class");
    }

    /**
     * Encodes an HNS-01 v1 row envelope {@code {type, value, meta}}.
     *
     * @param table the table discriminator
     * @param value canonical JSON map for the domain value
     * @param meta canonical JSON map for internal metadata
     * @return compact canonical JSON string
     */
    public static String encodeEnvelope(Table table, Map<String, Object> value, Map<String, Object> meta) {
        Map<String, Object> env = new LinkedHashMap<>();
        env.put("type", table.name());
        env.put("value", value);
        env.put("meta", meta == null ? Map.of() : meta);
        return CanonicalJson.encode(env);
    }

    /**
     * Parses and validates an HNS-01 v1 row envelope for {@code expectedTable}.
     *
     * @param json raw canonical JSON from a {@link Row}
     * @param expectedTable expected table discriminator
     * @param traceId safe correlation identifier
     * @return parsed envelope object containing {@code value} and {@code meta}
     * @throws io.github.izuloom.korda.harness.HarnessException with {@code STORE_CORRUPT} if invalid
     */
    public static Envelope decodeEnvelope(String json, Table expectedTable, String traceId) {
        try {
            Object parsed = CanonicalJson.parseStrict(json, MAX_ROW_BYTES, MAX_ROW_DEPTH);
            Map<String, Object> root = asObject(parsed, "envelope");
            String type = reqString(root, "type");
            if (!expectedTable.name().equals(type)) {
                throw ScopeChecks.exception("STORE_CORRUPT", "Row envelope type mismatch", false, traceId);
            }
            Map<String, Object> value = asObject(root.get("value"), "value");
            Map<String, Object> meta = root.containsKey("meta") ? asObject(root.get("meta"), "meta") : Map.of();
            return new Envelope(type, value, meta);
        } catch (RuntimeException e) {
            if (e instanceof io.github.izuloom.korda.harness.HarnessException he) {
                throw he;
            }
            throw ScopeChecks.exception("STORE_CORRUPT", "Malformed stored row payload", false, traceId);
        }
    }

    /**
     * Parsed internal row envelope.
     *
     * @param type the table discriminator name
     * @param value the domain value map
     * @param meta the internal metadata map
     */
    public record Envelope(String type, Map<String, Object> value, Map<String, Object> meta) {}

    /**
     * Computes the canonical SHA-256 digest of a logical mutation (excluding the mutable lease envelope).
     *
     * @param expected expected revisions map
     * @param writes ordered row writes
     * @param events ordered run events
     * @return 64-character lowercase hex SHA-256 digest
     */
    public static String computeMutationDigest(
            Map<RowKey, Long> expected,
            List<Row> writes,
            List<RunEvent> events) {
        List<Object> expList = new ArrayList<>();
        List<Map.Entry<RowKey, Long>> sortedExp = new ArrayList<>(expected.entrySet());
        sortedExp.sort(Comparator
                .comparing((Map.Entry<RowKey, Long> e) -> e.getKey().table().name())
                .thenComparing(e -> e.getKey().key(), ScopeChecks::compareUtf8Unsigned));
        for (Map.Entry<RowKey, Long> e : sortedExp) {
            expList.add(List.of(e.getKey().table().name(), e.getKey().key(), Long.toString(e.getValue())));
        }
        List<Object> writeList = new ArrayList<>();
        for (Row w : writes) {
            Map<String, Object> wm = new LinkedHashMap<>();
            wm.put("table", w.key().table().name());
            wm.put("key", w.key().key());
            wm.put("revision", Long.toString(w.revision()));
            wm.put("schemaVersion", w.schemaVersion());
            w.canonicalJson().ifPresent(cj -> wm.put("canonicalJson", cj));
            writeList.add(wm);
        }
        List<Object> eventList = new ArrayList<>();
        for (RunEvent ev : events) {
            eventList.add(encodeRunEventMap(ev));
        }
        Map<String, Object> logical = new LinkedHashMap<>();
        logical.put("expected", expList);
        logical.put("writes", writeList);
        logical.put("events", eventList);
        return Validation.sha256Hex(CanonicalJson.encode(logical));
    }

    /**
     * Computes the canonical SHA-256 idempotency digest for a {@link RunRequest} and authenticated scope.
     *
     * <p>Includes subject, namespace, app, sorted scopes, decimal grant revision, and the full
     * {@link RunRequest} including optional {@code contextId}. Excludes transport IDs and caller deadline.</p>
     *
     * @param caller the authenticated caller
     * @param app the configured application name
     * @param request the run request
     * @return 64-character lowercase hex SHA-256 digest
     */
    public static String computeRunRequestDigest(CallContext caller, String app, RunRequest request) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("subject", caller.subject());
        m.put("namespace", caller.namespace());
        m.put("app", app);
        m.put("scopes", sortedStrings(caller.scopes()));
        m.put("grantRevision", Long.toString(caller.grantRevision()));
        m.put("request", encodeRunRequest(request));
        return Validation.sha256Hex(CanonicalJson.encode(m));
    }

    /**
     * Computes the canonical SHA-256 digest of an {@link ApprovalRequest}, excluding only the
     * display-only {@code safeDiff} rendering.
     *
     * @param request the approval request
     * @return 64-character lowercase hex SHA-256 digest
     */
    public static String computeApprovalRequestDigest(ApprovalRequest request) {
        Map<String, Object> m = encodeApprovalRequestMap(request, false);
        return Validation.sha256Hex(CanonicalJson.encode(m));
    }

    /**
     * Encodes a {@link Session} and its internal lifecycle metadata into a row envelope.
     *
     * @param session the public session value
     * @param retentionDeadline UTC instant after which a deleted session may be purged
     * @param deletionEpoch monotonic deletion counter
     * @return canonical JSON envelope
     */
    public static String encodeSessionRow(Session session, Optional<Instant> retentionDeadline, long deletionEpoch) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("id", session.id().value());
        v.put("app", session.app());
        v.put("subject", session.subject());
        v.put("namespace", session.namespace());
        v.put("title", session.title());
        v.put("revision", Long.toString(session.revision()));
        v.put("defaultBranch", session.defaultBranch().value());
        v.put("selectedBranch", session.selectedBranch().value());
        v.put("retention", Long.toString(session.retention().toNanos()));
        v.put("state", session.state().name());
        v.put("createdAt", Validation.formatInstant9(session.createdAt()));
        Map<String, Object> meta = new LinkedHashMap<>();
        retentionDeadline.ifPresent(inst -> meta.put("retentionDeadline", Validation.formatInstant9(inst)));
        meta.put("deletionEpoch", Long.toString(deletionEpoch));
        return encodeEnvelope(Table.SESSION, v, meta);
    }

    /**
     * Decodes a stored {@link Table#SESSION} row.
     *
     * @param json canonical JSON envelope
     * @param traceId safe correlation identifier
     * @return decoded session row bundle
     */
    public static StoredSession decodeSessionRow(String json, String traceId) {
        Envelope env = decodeEnvelope(json, Table.SESSION, traceId);
        Map<String, Object> v = env.value();
        Map<String, Object> meta = env.meta();
        Session session = new Session(
                new SessionId(reqString(v, "id")),
                reqString(v, "app"),
                reqString(v, "subject"),
                reqString(v, "namespace"),
                reqString(v, "title"),
                reqLong(v, "revision"),
                new BranchId(reqString(v, "defaultBranch")),
                new BranchId(reqString(v, "selectedBranch")),
                Duration.ofNanos(reqLong(v, "retention")),
                SessionState.valueOf(reqString(v, "state")),
                Instant.parse(reqString(v, "createdAt")));
        Optional<Instant> retentionDeadline = optString(meta, "retentionDeadline").map(Instant::parse);
        long deletionEpoch = meta.containsKey("deletionEpoch") ? reqLong(meta, "deletionEpoch") : 0L;
        return new StoredSession(session, retentionDeadline, deletionEpoch);
    }

    /**
     * Stored session payload with internal deletion epoch and retention deadline.
     *
     * @param session public session snapshot
     * @param retentionDeadline optional purge deadline for soft-deleted sessions
     * @param deletionEpoch monotonic deletion epoch
     */
    public record StoredSession(Session session, Optional<Instant> retentionDeadline, long deletionEpoch) {}

    /**
     * Encodes a {@link Branch} and its optional reservation metadata into a row envelope.
     *
     * @param branch the public branch value
     * @param reservedRun optional run currently holding the branch head reservation
     * @param prefixDigest canonical digest of the branch prefix
     * @return canonical JSON envelope
     */
    public static String encodeBranchRow(Branch branch, Optional<RunId> reservedRun, String prefixDigest) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("id", branch.id().value());
        v.put("sessionId", branch.sessionId().value());
        branch.parent().ifPresent(p -> v.put("parent", p.value()));
        branch.forkPoint().ifPresent(fp -> v.put("forkPoint", fp.value()));
        v.put("head", encodeHead(branch.head()));
        branch.model().ifPresent(ms -> v.put("model", encodeModelSelection(ms)));
        Map<String, Object> meta = new LinkedHashMap<>();
        reservedRun.ifPresent(r -> meta.put("reservedRun", r.value()));
        meta.put("prefixDigest", prefixDigest);
        return encodeEnvelope(Table.BRANCH, v, meta);
    }

    /**
     * Decodes a stored {@link Table#BRANCH} row.
     *
     * @param json canonical JSON envelope
     * @param traceId safe correlation identifier
     * @return decoded branch bundle
     */
    public static StoredBranch decodeBranchRow(String json, String traceId) {
        Envelope env = decodeEnvelope(json, Table.BRANCH, traceId);
        Map<String, Object> v = env.value();
        Map<String, Object> meta = env.meta();
        Branch branch = new Branch(
                new BranchId(reqString(v, "id")),
                new SessionId(reqString(v, "sessionId")),
                optString(v, "parent").map(BranchId::new),
                optString(v, "forkPoint").map(MessageId::new),
                decodeHead(asObject(v.get("head"), "head")),
                v.containsKey("model") ? Optional.of(decodeModelSelection(asObject(v.get("model"), "model"))) : Optional.empty());
        Optional<RunId> reservedRun = optString(meta, "reservedRun").map(RunId::new);
        String prefixDigest = meta.containsKey("prefixDigest")
                ? reqString(meta, "prefixDigest")
                : Validation.sha256Hex("empty");
        return new StoredBranch(branch, reservedRun, prefixDigest);
    }

    /**
     * Stored branch payload with reservation and prefix digest.
     *
     * @param branch public branch snapshot
     * @param reservedRun optional active run holding the write reservation
     * @param prefixDigest prefix SHA-256 digest
     */
    public record StoredBranch(Branch branch, Optional<RunId> reservedRun, String prefixDigest) {}

    /**
     * Encodes a {@link Message} row envelope.
     *
     * @param message the immutable message node
     * @param sessionId owning session identifier
     * @return canonical JSON envelope
     */
    public static String encodeMessageRow(Message message, SessionId sessionId) {
        Map<String, Object> v = encodeMessageMap(message);
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("sessionId", sessionId.value());
        return encodeEnvelope(Table.MESSAGE, v, meta);
    }

    /**
     * Decodes a stored {@link Table#MESSAGE} row.
     *
     * @param json canonical JSON envelope
     * @param traceId safe correlation identifier
     * @return decoded message bundle
     */
    public static StoredMessage decodeMessageRow(String json, String traceId) {
        Envelope env = decodeEnvelope(json, Table.MESSAGE, traceId);
        Message msg = decodeMessageMap(env.value());
        SessionId sid = new SessionId(reqString(env.meta(), "sessionId"));
        return new StoredMessage(msg, sid);
    }

    /**
     * Stored message payload with owning session ID.
     *
     * @param message the immutable message node
     * @param sessionId owning session identifier
     */
    public record StoredMessage(Message message, SessionId sessionId) {}

    /**
     * Encodes an idempotency {@link Table#REQUEST} row.
     *
     * @param requestDigest canonical SHA-256 digest of request and scope
     * @param runId allocated run ID
     * @param terminalRef optional final message ID
     * @param replayHorizon UTC instant through which replay holds
     * @return canonical JSON envelope
     */
    public static String encodeRequestRow(
            String requestDigest,
            RunId runId,
            Optional<MessageId> terminalRef,
            Instant replayHorizon) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("requestDigest", requestDigest);
        v.put("runId", runId.value());
        terminalRef.ifPresent(m -> v.put("terminalRef", m.value()));
        v.put("replayHorizon", Validation.formatInstant9(replayHorizon));
        return encodeEnvelope(Table.REQUEST, v, Map.of());
    }

    /**
     * Decodes a stored {@link Table#REQUEST} row.
     *
     * @param json canonical JSON envelope
     * @param traceId safe correlation identifier
     * @return decoded request idempotency record
     */
    public static StoredRequest decodeRequestRow(String json, String traceId) {
        Envelope env = decodeEnvelope(json, Table.REQUEST, traceId);
        Map<String, Object> v = env.value();
        return new StoredRequest(
                reqString(v, "requestDigest"),
                new RunId(reqString(v, "runId")),
                optString(v, "terminalRef").map(MessageId::new),
                Instant.parse(reqString(v, "replayHorizon")));
    }

    /**
     * Stored idempotency receipt row.
     *
     * @param requestDigest canonical request and scope digest
     * @param runId allocated run ID
     * @param terminalRef optional terminal message reference
     * @param replayHorizon replay window instant
     */
    public record StoredRequest(
            String requestDigest,
            RunId runId,
            Optional<MessageId> terminalRef,
            Instant replayHorizon) {}

    /**
     * Encodes a {@link Table#RUN} row containing the {@link RunSnapshot} and execution metadata.
     *
     * @param record the stored run record
     * @return canonical JSON envelope
     */
    public static String encodeRunRow(StoredRun record) {
        Map<String, Object> v = encodeRunSnapshotMap(record.snapshot());
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("request", encodeRunRequest(record.request()));
        meta.put("modelCallsUsed", record.modelCallsUsed());
        meta.put("toolCallsUsed", record.toolCallsUsed());
        meta.put("activeTools", record.activeTools());
        meta.put("outputBytesUsed", Long.toString(record.outputBytesUsed()));
        meta.put("ownerEpoch", Long.toString(record.ownerEpoch()));
        meta.put("effectiveDeadline", Validation.formatInstant9(record.effectiveDeadline()));
        record.checkpointId().ifPresent(c -> meta.put("checkpointId", c.value()));
        record.contextSnapshotId().ifPresent(s -> meta.put("contextSnapshotId", s.value()));
        meta.put("grantRevision", Long.toString(record.grantRevision()));
        return encodeEnvelope(Table.RUN, v, meta);
    }

    /**
     * Decodes a stored {@link Table#RUN} row.
     *
     * @param json canonical JSON envelope
     * @param traceId safe correlation identifier
     * @return decoded run record
     */
    public static StoredRun decodeRunRow(String json, String traceId) {
        Envelope env = decodeEnvelope(json, Table.RUN, traceId);
        RunSnapshot snap = decodeRunSnapshotMap(env.value());
        Map<String, Object> meta = env.meta();
        return new StoredRun(
                snap,
                decodeRunRequest(asObject(meta.get("request"), "request")),
                reqInt(meta, "modelCallsUsed"),
                reqInt(meta, "toolCallsUsed"),
                reqInt(meta, "activeTools"),
                reqLong(meta, "outputBytesUsed"),
                reqLong(meta, "ownerEpoch"),
                Instant.parse(reqString(meta, "effectiveDeadline")),
                optString(meta, "checkpointId").map(CheckpointId::new),
                optString(meta, "contextSnapshotId").map(SnapshotId::new),
                reqLong(meta, "grantRevision"));
    }

    /**
     * Stored run state record combining the public {@link RunSnapshot} with coordinator counters and bindings.
     *
     * @param snapshot public run snapshot
     * @param request immutable run request
     * @param modelCallsUsed reserved model call count
     * @param toolCallsUsed reserved tool call count
     * @param activeTools currently active concurrent tool count
     * @param outputBytesUsed emitted visible output UTF-8 bytes
     * @param ownerEpoch active lease epoch owning this run
     * @param effectiveDeadline earliest UTC deadline
     * @param checkpointId optional latest checkpoint ID
     * @param contextSnapshotId optional bound context snapshot ID
     * @param grantRevision grant revision at admission
     */
    public record StoredRun(
            RunSnapshot snapshot,
            RunRequest request,
            int modelCallsUsed,
            int toolCallsUsed,
            int activeTools,
            long outputBytesUsed,
            long ownerEpoch,
            Instant effectiveDeadline,
            Optional<CheckpointId> checkpointId,
            Optional<SnapshotId> contextSnapshotId,
            long grantRevision) {}

    /**
     * Encodes an {@link Table#APPROVAL} row envelope.
     *
     * @param record stored approval record
     * @return canonical JSON envelope
     */
    public static String encodeApprovalRow(StoredApproval record) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("request", encodeApprovalRequestMap(record.view().request(), true));
        v.put("state", record.view().state().name());
        v.put("revision", Long.toString(record.view().revision()));
        v.put("remainingUses", record.view().remainingUses());
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("grantRevision", Long.toString(record.grantRevision()));
        meta.put("requestDigest", record.requestDigest());
        record.decisionDigest().ifPresent(d -> meta.put("decisionDigest", d));
        record.decisionSubject().ifPresent(s -> meta.put("decisionSubject", s));
        record.decidedAt().ifPresent(t -> meta.put("decidedAt", Validation.formatInstant9(t)));
        return encodeEnvelope(Table.APPROVAL, v, meta);
    }

    /**
     * Decodes a stored {@link Table#APPROVAL} row.
     *
     * @param json canonical JSON envelope
     * @param traceId safe correlation identifier
     * @return decoded approval record
     */
    public static StoredApproval decodeApprovalRow(String json, String traceId) {
        Envelope env = decodeEnvelope(json, Table.APPROVAL, traceId);
        Map<String, Object> v = env.value();
        Map<String, Object> meta = env.meta();
        ApprovalRequest req = decodeApprovalRequestMap(asObject(v.get("request"), "request"));
        ApprovalView view = new ApprovalView(
                req,
                ApprovalState.valueOf(reqString(v, "state")),
                reqLong(v, "revision"),
                reqInt(v, "remainingUses"));
        return new StoredApproval(
                view,
                reqLong(meta, "grantRevision"),
                reqString(meta, "requestDigest"),
                optString(meta, "decisionDigest"),
                optString(meta, "decisionSubject"),
                optString(meta, "decidedAt").map(Instant::parse));
    }

    /**
     * Stored approval record combining {@link ApprovalView} with decision audit metadata.
     *
     * @param view public approval view
     * @param grantRevision grant revision at issuance
     * @param requestDigest canonical SHA-256 of the request excluding safeDiff
     * @param decisionDigest optional decision digest
     * @param decisionSubject optional subject who decided
     * @param decidedAt optional decision timestamp
     */
    public record StoredApproval(
            ApprovalView view,
            long grantRevision,
            String requestDigest,
            Optional<String> decisionDigest,
            Optional<String> decisionSubject,
            Optional<Instant> decidedAt) {}

    /**
     * Encodes a {@link Table#TOOL} durable lifecycle row.
     *
     * @param record stored tool record
     * @return canonical JSON envelope
     */
    public static String encodeToolRow(StoredTool record) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("toolCallId", record.toolCallId().value());
        v.put("runId", record.runId().value());
        v.put("modelCallId", record.modelCallId().value());
        record.providerCallId().ifPresent(p -> v.put("providerCallId", p));
        v.put("key", encodeToolKey(record.key()));
        v.put("argumentsDigest", record.argumentsDigest());
        v.put("canonicalArgsJson", record.canonicalArgsJson());
        record.target().ifPresent(t -> v.put("target", encodeToolTarget(t)));
        record.workspace().ifPresent(w -> v.put("workspace", encodeWorkspace(w)));
        v.put("winningIdempotencyKey", record.winningIdempotencyKey());
        v.put("deadline", Validation.formatInstant9(record.deadline()));
        v.put("phase", record.phase());
        record.proposal().ifPresent(p -> v.put("proposal", encodeToolProposal(p)));
        record.approvalId().ifPresent(a -> v.put("approvalId", a.value()));
        record.invocationId().ifPresent(i -> v.put("invocationId", i));
        record.confirmationId().ifPresent(c -> v.put("confirmationId", c));
        record.receiptId().ifPresent(r -> v.put("receiptId", r));
        record.resultStatus().ifPresent(s -> v.put("resultStatus", s.name()));
        record.resultModelText().ifPresent(t -> v.put("resultModelText", t));
        record.resultDigest().ifPresent(d -> v.put("resultDigest", d));
        v.put("resultTruncated", record.resultTruncated());
        return encodeEnvelope(Table.TOOL, v, Map.of());
    }

    /**
     * Decodes a stored {@link Table#TOOL} row.
     *
     * @param json canonical JSON envelope
     * @param traceId safe correlation identifier
     * @return decoded tool record
     */
    public static StoredTool decodeToolRow(String json, String traceId) {
        Envelope env = decodeEnvelope(json, Table.TOOL, traceId);
        Map<String, Object> v = env.value();
        return new StoredTool(
                new ToolCallId(reqString(v, "toolCallId")),
                new RunId(reqString(v, "runId")),
                new ModelCallId(reqString(v, "modelCallId")),
                optString(v, "providerCallId"),
                decodeToolKey(asObject(v.get("key"), "key")),
                reqString(v, "argumentsDigest"),
                reqString(v, "canonicalArgsJson"),
                v.containsKey("target") ? Optional.of(decodeToolTarget(asObject(v.get("target"), "target"))) : Optional.empty(),
                v.containsKey("workspace") ? Optional.of(decodeWorkspace(asObject(v.get("workspace"), "workspace"))) : Optional.empty(),
                reqString(v, "winningIdempotencyKey"),
                Instant.parse(reqString(v, "deadline")),
                reqString(v, "phase"),
                v.containsKey("proposal") ? Optional.of(decodeToolProposal(asObject(v.get("proposal"), "proposal"))) : Optional.empty(),
                optString(v, "approvalId").map(ApprovalId::new),
                optString(v, "invocationId"),
                optString(v, "confirmationId"),
                optString(v, "receiptId"),
                optString(v, "resultStatus").map(ToolStatus::valueOf),
                optString(v, "resultModelText"),
                optString(v, "resultDigest"),
                Boolean.TRUE.equals(v.get("resultTruncated")));
    }

    /**
     * Durable tool phase and identity record persisted in {@link Table#TOOL}.
     *
     * @param toolCallId tool call identifier
     * @param runId owning run identifier
     * @param modelCallId reserved model call identifier
     * @param providerCallId optional provider correlation identifier
     * @param key tool key
     * @param argumentsDigest canonical SHA-256 of arguments
     * @param canonicalArgsJson canonical JSON string of arguments
     * @param target optional tool target
     * @param workspace optional workspace binding
     * @param winningIdempotencyKey winning effect/proposal key committed in RECEIVED
     * @param deadline immutable deadline committed in RECEIVED
     * @param phase durable phase (RECEIVED, PREPARED, WAITING, INTENT, RECEIPT, UNRESOLVED, RETURNED)
     * @param proposal optional immutable tool proposal
     * @param approvalId optional linked approval identifier
     * @param invocationId optional correlated SDK invocation ID
     * @param confirmationId optional correlated SDK confirmation ID
     * @param receiptId optional execution receipt identifier
     * @param resultStatus optional terminal tool status
     * @param resultModelText optional bounded model text
     * @param resultDigest optional canonical SHA-256 of the result projection
     * @param resultTruncated whether the model text was truncated
     */
    public record StoredTool(
            ToolCallId toolCallId,
            RunId runId,
            ModelCallId modelCallId,
            Optional<String> providerCallId,
            ToolKey key,
            String argumentsDigest,
            String canonicalArgsJson,
            Optional<ToolTarget> target,
            Optional<WorkspaceBinding> workspace,
            String winningIdempotencyKey,
            Instant deadline,
            String phase,
            Optional<ToolProposal> proposal,
            Optional<ApprovalId> approvalId,
            Optional<String> invocationId,
            Optional<String> confirmationId,
            Optional<String> receiptId,
            Optional<ToolStatus> resultStatus,
            Optional<String> resultModelText,
            Optional<String> resultDigest,
            boolean resultTruncated) {}

    /**
     * Encodes an {@link Table#OUTBOX} source projection receipt.
     *
     * @param sessionRef session reference
     * @param eventId source event identifier
     * @param sourceDigest canonical source digest
     * @param sourceSeq source sequence number
     * @param runId run identifier
     * @param state receipt state (e.g. {@code "APPLIED"})
     * @param eventIds assigned RunEvent identifiers
     * @return canonical JSON envelope
     */
    public static String encodeOutboxProjection(
            String sessionRef,
            String eventId,
            String sourceDigest,
            long sourceSeq,
            RunId runId,
            String state,
            List<String> eventIds) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("sessionRef", sessionRef);
        v.put("eventId", eventId);
        v.put("sourceDigest", sourceDigest);
        v.put("sourceSeq", Long.toString(sourceSeq));
        v.put("runId", runId.value());
        v.put("state", state);
        v.put("eventIds", eventIds);
        return encodeEnvelope(Table.OUTBOX, v, Map.of());
    }

    /**
     * Decodes a stored {@link Table#OUTBOX} source projection receipt.
     *
     * @param json canonical JSON envelope
     * @param traceId safe correlation identifier
     * @return decoded projection receipt
     */
    public static StoredOutboxProjection decodeOutboxProjection(String json, String traceId) {
        Envelope env = decodeEnvelope(json, Table.OUTBOX, traceId);
        Map<String, Object> v = env.value();
        return new StoredOutboxProjection(
                reqString(v, "sessionRef"),
                reqString(v, "eventId"),
                reqString(v, "sourceDigest"),
                reqLong(v, "sourceSeq"),
                new RunId(reqString(v, "runId")),
                reqString(v, "state"),
                reqStringList(v, "eventIds"));
    }

    /**
     * Stored outbox projection receipt.
     *
     * @param sessionRef source session reference
     * @param eventId source event identifier
     * @param sourceDigest source payload digest
     * @param sourceSeq source sequence
     * @param runId run identifier
     * @param state projection state
     * @param eventIds assigned event IDs
     */
    public record StoredOutboxProjection(
            String sessionRef,
            String eventId,
            String sourceDigest,
            long sourceSeq,
            RunId runId,
            String state,
            List<String> eventIds) {}

    /**
     * Encodes a {@link Checkpoint} into a {@link Table#CHECKPOINT} row envelope.
     *
     * @param checkpoint the checkpoint value
     * @param grantRevision grant revision when created
     * @return canonical JSON envelope
     */
    public static String encodeCheckpointRow(Checkpoint checkpoint, long grantRevision) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("id", checkpoint.id().value());
        v.put("runId", checkpoint.runId().value());
        v.put("branchId", checkpoint.branchId().value());
        v.put("head", encodeHead(checkpoint.head()));
        v.put("cursor", checkpoint.cursor().value());
        v.put("seq", Long.toString(checkpoint.seq()));
        v.put("agentVersion", checkpoint.agentVersion());
        v.put("model", encodeModelRef(checkpoint.model()));
        v.put("invocationRef", checkpoint.invocationRef());
        v.put("sessionRef", checkpoint.sessionRef());
        List<String> pending = new ArrayList<>();
        for (ToolCallId t : checkpoint.pendingTools()) {
            pending.add(t.value());
        }
        pending.sort(ScopeChecks::compareUtf8Unsigned);
        v.put("pendingTools", pending);
        checkpoint.workspace().ifPresent(w -> v.put("workspace", encodeWorkspace(w)));
        v.put("stateDigest", checkpoint.stateDigest());
        v.put("objectDigests", sortedStrings(checkpoint.objectDigests()));
        v.put("schemaVersion", checkpoint.schemaVersion());
        v.put("createdAt", Validation.formatInstant9(checkpoint.createdAt()));
        Map<String, Object> meta = Map.of("grantRevision", Long.toString(grantRevision));
        return encodeEnvelope(Table.CHECKPOINT, v, meta);
    }

    /**
     * Decodes a stored {@link Table#CHECKPOINT} row.
     *
     * @param json canonical JSON envelope
     * @param traceId safe correlation identifier
     * @return decoded checkpoint and grant revision
     */
    public static StoredCheckpoint decodeCheckpointRow(String json, String traceId) {
        Envelope env = decodeEnvelope(json, Table.CHECKPOINT, traceId);
        Map<String, Object> v = env.value();
        Set<ToolCallId> pending = new LinkedHashSet<>();
        for (String s : reqStringList(v, "pendingTools")) {
            pending.add(new ToolCallId(s));
        }
        Set<String> objDigests = new LinkedHashSet<>(reqStringList(v, "objectDigests"));
        Checkpoint cp = new Checkpoint(
                new CheckpointId(reqString(v, "id")),
                new RunId(reqString(v, "runId")),
                new BranchId(reqString(v, "branchId")),
                decodeHead(asObject(v.get("head"), "head")),
                new Cursor(reqString(v, "cursor")),
                reqLong(v, "seq"),
                reqString(v, "agentVersion"),
                decodeModelRef(asObject(v.get("model"), "model")),
                reqString(v, "invocationRef"),
                reqString(v, "sessionRef"),
                pending,
                v.containsKey("workspace") ? Optional.of(decodeWorkspace(asObject(v.get("workspace"), "workspace"))) : Optional.empty(),
                reqString(v, "stateDigest"),
                objDigests,
                reqInt(v, "schemaVersion"),
                Instant.parse(reqString(v, "createdAt")));
        long grantRevision = reqLong(env.meta(), "grantRevision");
        return new StoredCheckpoint(cp, grantRevision);
    }

    /**
     * Stored checkpoint row bundle.
     *
     * @param checkpoint public checkpoint
     * @param grantRevision grant revision captured at creation
     */
    public record StoredCheckpoint(Checkpoint checkpoint, long grantRevision) {}

    /**
     * Encodes a {@link RunEvent} to a canonical map with v1 wire kind, flattened header, and payload.
     *
     * @param event the run event
     * @return canonical JSON map
     */
    public static Map<String, Object> encodeRunEventMap(RunEvent event) {
        Map<String, Object> m = new LinkedHashMap<>();
        EventHeader h = event.header();
        m.put("kind", event.getClass().getSimpleName());
        m.put("schemaVersion", h.schemaVersion());
        m.put("streamId", h.streamId().value());
        m.put("seq", Long.toString(h.seq()));
        m.put("eventId", h.eventId());
        m.put("occurredAt", Validation.formatInstant9(h.occurredAt()));
        m.put("correlationId", h.correlationId());
        h.causationId().ifPresent(c -> m.put("causationId", c));
        m.put("cursor", "");
        Map<String, Object> payload = new LinkedHashMap<>();
        switch (event) {
            case RunEvent.RunAccepted e -> {
                payload.put("sessionId", e.sessionId().value());
                payload.put("branchId", e.branchId().value());
                payload.put("revision", Long.toString(e.revision()));
            }
            case RunEvent.RunStateChanged e -> {
                payload.put("previous", e.previous().name());
                payload.put("current", e.current().name());
                payload.put("revision", Long.toString(e.revision()));
            }
            case RunEvent.RunSuspended e -> {
                payload.put("checkpointId", e.checkpointId().value());
                payload.put("reason", e.reason());
            }
            case RunEvent.RunFinished e -> payload.put("snapshot", encodeRunSnapshotMap(e.snapshot()));
            case RunEvent.MessageStarted e -> {
                payload.put("messageId", e.messageId().value());
                payload.put("revision", Long.toString(e.revision()));
            }
            case RunEvent.TextDelta e -> {
                payload.put("messageId", e.messageId().value());
                payload.put("partId", e.partId());
                payload.put("offset", Long.toString(e.offset()));
                payload.put("revision", Long.toString(e.revision()));
                payload.put("text", e.text());
            }
            case RunEvent.PartReplaced e -> {
                payload.put("messageId", e.messageId().value());
                payload.put("part", encodePart(e.part()));
                payload.put("revision", Long.toString(e.revision()));
            }
            case RunEvent.MessageCommitted e -> payload.put("message", encodeMessageMap(e.message()));
            case RunEvent.ContextPrepared e -> {
                payload.put("snapshotId", e.snapshotId().value());
                payload.put("requestDigest", e.requestDigest());
            }
            case RunEvent.ContextCompacted e -> {
                payload.put("before", e.before().value());
                payload.put("after", e.after().value());
                payload.put("modelCallId", e.modelCallId().value());
            }
            case RunEvent.RetrievalCompleted e -> {
                payload.put("citationCount", e.citations().size());
                payload.put("unavailableCount", e.unavailable().size());
            }
            case RunEvent.ModelCallStarted e -> {
                payload.put("modelCallId", e.modelCallId().value());
                payload.put("agentId", e.agentId());
                payload.put("model", encodeModelRef(e.model()));
            }
            case RunEvent.UsageEstimated e -> {
                payload.put("eventId", e.fact().eventId());
                payload.put("factId", e.fact().factId().value());
                payload.put("revision", Long.toString(e.fact().revision()));
            }
            case RunEvent.UsageConfirmed e -> {
                payload.put("eventId", e.fact().eventId());
                payload.put("factId", e.fact().factId().value());
                payload.put("revision", Long.toString(e.fact().revision()));
            }
            case RunEvent.UsageCorrected e -> {
                payload.put("eventId", e.fact().eventId());
                payload.put("factId", e.fact().factId().value());
                payload.put("revision", Long.toString(e.fact().revision()));
            }
            case RunEvent.ToolRequested e -> {
                payload.put("toolCallId", e.toolCallId().value());
                payload.put("tool", encodeToolKey(e.tool()));
                payload.put("argumentsDigest", e.argumentsDigest());
            }
            case RunEvent.ApprovalPending e -> {
                payload.put("approvalId", e.approval().request().id().value());
                payload.put("state", e.approval().state().name());
                payload.put("revision", Long.toString(e.approval().revision()));
            }
            case RunEvent.ApprovalDecided e -> {
                payload.put("approvalId", e.decision().id().value());
                payload.put("state", e.decision().state().name());
                payload.put("revision", Long.toString(e.decision().revision()));
                payload.put("decisionDigest", e.decision().decisionDigest());
            }
            case RunEvent.ToolStarted e -> {
                payload.put("toolCallId", e.toolCallId().value());
                payload.put("effectKey", e.effectKey());
            }
            case RunEvent.ToolFinished e -> {
                payload.put("toolCallId", e.toolCallId().value());
                payload.put("status", e.status().name());
                e.receiptId().ifPresent(r -> payload.put("receiptId", r));
            }
            case RunEvent.ExecutionChanged e -> {
                payload.put("executionId", e.executionId());
                payload.put("revision", Long.toString(e.revision()));
                payload.put("state", e.state());
            }
            case RunEvent.OutputAvailable e -> {
                payload.put("executionId", e.executionId());
                payload.put("channel", e.channel());
                payload.put("from", Long.toString(e.from()));
                payload.put("through", Long.toString(e.through()));
            }
            case RunEvent.ArtifactPublished e -> {
                payload.put("artifactId", e.artifactId().value());
                payload.put("version", Long.toString(e.version()));
            }
            case RunEvent.CheckpointSaved e -> payload.put("checkpointId", e.checkpointId().value());
            case RunEvent.RetryScheduled e -> {
                payload.put("operation", e.operation());
                payload.put("attempt", e.attempt());
                payload.put("retryAt", Validation.formatInstant9(e.retryAt()));
            }
            case RunEvent.StreamGap e -> {
                payload.put("firstAvailable", Long.toString(e.firstAvailable()));
                payload.put("lastAvailable", Long.toString(e.lastAvailable()));
            }
            case RunEvent.FailureReported e -> payload.put("problem", encodeProblem(e.problem()));
        }
        m.put("payload", payload);
        return m;
    }

    /**
     * Validates a raw v1 wire JSON event string: accepts additive/reordered optional fields within
     * schemaVersion 1, and rejects unknown critical kinds or unsupported schema versions.
     *
     * @param json wire JSON for a run event
     * @param traceId safe correlation identifier
     * @return the validated event kind name
     */
    public static String validateWireEventJson(String json, String traceId) {
        Object parsed;
        try {
            parsed = CanonicalJson.parseStrict(json, MAX_ROW_BYTES, MAX_ROW_DEPTH);
        } catch (RuntimeException e) {
            throw ScopeChecks.exception("STORE_CORRUPT", "Malformed event JSON", false, traceId);
        }
        Map<String, Object> root = asObject(parsed, "event");
        int schemaVersion = reqInt(root, "schemaVersion");
        if (schemaVersion != SCHEMA_VERSION) {
            throw ScopeChecks.exception("SCHEMA_UNSUPPORTED", "Unsupported event schema version", false, traceId);
        }
        String kind = reqString(root, "kind");
        if (!KNOWN_EVENT_KINDS.contains(kind)) {
            throw ScopeChecks.exception("SCHEMA_UNSUPPORTED", "Unknown critical event kind: " + kind, false, traceId);
        }
        return kind;
    }

    private static final Set<String> KNOWN_EVENT_KINDS = Set.of(
            "RunAccepted", "RunStateChanged", "RunSuspended", "RunFinished",
            "MessageStarted", "TextDelta", "PartReplaced", "MessageCommitted",
            "ContextPrepared", "ContextCompacted", "RetrievalCompleted", "ModelCallStarted",
            "UsageEstimated", "UsageConfirmed", "UsageCorrected", "ToolRequested",
            "ApprovalPending", "ApprovalDecided", "ToolStarted", "ToolFinished",
            "ExecutionChanged", "OutputAvailable", "ArtifactPublished", "CheckpointSaved",
            "RetryScheduled", "StreamGap", "FailureReported");

    /**
     * Encodes a {@link Head} into a canonical JSON map.
     *
     * @param head the branch head
     * @return canonical map
     */
    public static Map<String, Object> encodeHead(Head head) {
        Map<String, Object> m = new LinkedHashMap<>();
        head.messageId().ifPresent(id -> m.put("messageId", id.value()));
        m.put("revision", Long.toString(head.revision()));
        return m;
    }

    /**
     * Decodes a {@link Head} from a JSON map.
     *
     * @param m JSON map
     * @return decoded {@link Head}
     */
    public static Head decodeHead(Map<String, Object> m) {
        return new Head(optString(m, "messageId").map(MessageId::new), reqLong(m, "revision"));
    }

    /**
     * Encodes a {@link ModelRef} into a canonical JSON map.
     *
     * @param ref model reference
     * @return canonical map
     */
    public static Map<String, Object> encodeModelRef(ModelRef ref) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("publisher", ref.publisher());
        m.put("name", ref.name());
        m.put("version", ref.version());
        return m;
    }

    /**
     * Decodes a {@link ModelRef} from a JSON map.
     *
     * @param m JSON map
     * @return decoded {@link ModelRef}
     */
    public static ModelRef decodeModelRef(Map<String, Object> m) {
        return new ModelRef(reqString(m, "publisher"), reqString(m, "name"), reqString(m, "version"));
    }

    /**
     * Encodes a {@link ModelSelection} into a canonical JSON map.
     *
     * @param selection model selection
     * @return canonical map
     */
    public static Map<String, Object> encodeModelSelection(ModelSelection selection) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("model", encodeModelRef(selection.model()));
        m.put("options", encodeGenerationOptions(selection.options()));
        List<String> req = new ArrayList<>();
        for (ModelFeature f : selection.required()) {
            req.add(f.name());
        }
        req.sort(ScopeChecks::compareUtf8Unsigned);
        m.put("required", req);
        return m;
    }

    /**
     * Decodes a {@link ModelSelection} from a JSON map.
     *
     * @param m JSON map
     * @return decoded {@link ModelSelection}
     */
    public static ModelSelection decodeModelSelection(Map<String, Object> m) {
        ModelRef ref = decodeModelRef(asObject(m.get("model"), "model"));
        GenerationOptions opts = decodeGenerationOptions(asObject(m.get("options"), "options"));
        Set<ModelFeature> req = new LinkedHashSet<>();
        for (String s : reqStringList(m, "required")) {
            req.add(ModelFeature.valueOf(s));
        }
        return new ModelSelection(ref, opts, req);
    }

    /**
     * Encodes {@link GenerationOptions} into a canonical JSON map using IEEE-754 hex for finite doubles.
     *
     * @param options generation options
     * @return canonical map
     */
    public static Map<String, Object> encodeGenerationOptions(GenerationOptions options) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (options.temperature().isPresent()) {
            m.put("temperature", CanonicalJson.canonicalDoubleBitsHex(options.temperature().getAsDouble()));
        }
        if (options.topP().isPresent()) {
            m.put("topP", CanonicalJson.canonicalDoubleBitsHex(options.topP().getAsDouble()));
        }
        m.put("maxOutputTokens", options.maxOutputTokens());
        options.thinkingConfigJson().ifPresent(t -> m.put("thinkingConfigJson", t));
        options.responseMimeType().ifPresent(r -> m.put("responseMimeType", r));
        options.responseSchemaJson().ifPresent(s -> m.put("responseSchemaJson", s));
        m.put("toolMode", options.toolMode());
        m.put("safetySettings", options.safetySettings());
        return m;
    }

    /**
     * Decodes {@link GenerationOptions} from a JSON map.
     *
     * @param m JSON map
     * @return decoded {@link GenerationOptions}
     */
    public static GenerationOptions decodeGenerationOptions(Map<String, Object> m) {
        OptionalDouble temp = optString(m, "temperature").isPresent()
                ? OptionalDouble.of(parseDoubleBitsHex(reqString(m, "temperature")))
                : OptionalDouble.empty();
        OptionalDouble topP = optString(m, "topP").isPresent()
                ? OptionalDouble.of(parseDoubleBitsHex(reqString(m, "topP")))
                : OptionalDouble.empty();
        return new GenerationOptions(
                temp,
                topP,
                reqInt(m, "maxOutputTokens"),
                optString(m, "thinkingConfigJson"),
                optString(m, "responseMimeType"),
                optString(m, "responseSchemaJson"),
                reqString(m, "toolMode"),
                reqStringMap(m, "safetySettings"));
    }

    /**
     * Encodes a {@link ToolKey} into a canonical JSON map.
     *
     * @param key tool key
     * @return canonical map
     */
    public static Map<String, Object> encodeToolKey(ToolKey key) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("namespace", key.namespace());
        m.put("name", key.name());
        m.put("version", key.version());
        return m;
    }

    /**
     * Decodes a {@link ToolKey} from a JSON map.
     *
     * @param m JSON map
     * @return decoded {@link ToolKey}
     */
    public static ToolKey decodeToolKey(Map<String, Object> m) {
        return new ToolKey(reqString(m, "namespace"), reqString(m, "name"), reqString(m, "version"));
    }

    /**
     * Encodes a {@link ToolTarget} into a canonical JSON map.
     *
     * @param target tool target
     * @return canonical map
     */
    public static Map<String, Object> encodeToolTarget(ToolTarget target) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("deviceId", target.deviceId());
        m.put("applicationId", target.applicationId());
        m.put("instanceId", target.instanceId());
        return m;
    }

    /**
     * Decodes a {@link ToolTarget} from a JSON map.
     *
     * @param m JSON map
     * @return decoded {@link ToolTarget}
     */
    public static ToolTarget decodeToolTarget(Map<String, Object> m) {
        return new ToolTarget(reqString(m, "deviceId"), reqString(m, "applicationId"), reqString(m, "instanceId"));
    }

    /**
     * Encodes a {@link WorkspaceBinding} into a canonical JSON map.
     *
     * @param binding workspace binding
     * @return canonical map
     */
    public static Map<String, Object> encodeWorkspace(WorkspaceBinding binding) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("target", encodeToolTarget(binding.target()));
        m.put("workspaceId", binding.workspaceId());
        m.put("generation", Long.toString(binding.generation()));
        return m;
    }

    /**
     * Decodes a {@link WorkspaceBinding} from a JSON map.
     *
     * @param m JSON map
     * @return decoded {@link WorkspaceBinding}
     */
    public static WorkspaceBinding decodeWorkspace(Map<String, Object> m) {
        return new WorkspaceBinding(
                decodeToolTarget(asObject(m.get("target"), "target")),
                reqString(m, "workspaceId"),
                reqLong(m, "generation"));
    }

    /**
     * Encodes a {@link ContextPolicy} into a canonical JSON map.
     *
     * @param policy context policy
     * @return canonical map
     */
    public static Map<String, Object> encodeContextPolicy(ContextPolicy policy) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("version", policy.version());
        m.put("reservedOutput", Long.toString(policy.reservedOutput()));
        m.put("safetyMargin", Long.toString(policy.safetyMargin()));
        m.put("hardLimit", policy.hardLimit());
        m.put("allowCompaction", policy.allowCompaction());
        m.put("maxRetrievalItems", policy.maxRetrievalItems());
        return m;
    }

    /**
     * Decodes a {@link ContextPolicy} from a JSON map.
     *
     * @param m JSON map
     * @return decoded {@link ContextPolicy}
     */
    public static ContextPolicy decodeContextPolicy(Map<String, Object> m) {
        return new ContextPolicy(
                reqString(m, "version"),
                reqLong(m, "reservedOutput"),
                reqLong(m, "safetyMargin"),
                Boolean.TRUE.equals(m.get("hardLimit")),
                Boolean.TRUE.equals(m.get("allowCompaction")),
                reqInt(m, "maxRetrievalItems"));
    }

    /**
     * Encodes {@link RunLimits} into a canonical JSON map.
     *
     * @param limits run limits
     * @return canonical map
     */
    public static Map<String, Object> encodeRunLimits(RunLimits limits) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("maxModelCalls", limits.maxModelCalls());
        m.put("maxToolCalls", limits.maxToolCalls());
        m.put("maxParallelTools", limits.maxParallelTools());
        m.put("outputBytes", Long.toString(limits.outputBytes()));
        m.put("timeout", Long.toString(limits.timeout().toNanos()));
        return m;
    }

    /**
     * Decodes {@link RunLimits} from a JSON map.
     *
     * @param m JSON map
     * @return decoded {@link RunLimits}
     */
    public static RunLimits decodeRunLimits(Map<String, Object> m) {
        return new RunLimits(
                reqInt(m, "maxModelCalls"),
                reqInt(m, "maxToolCalls"),
                reqInt(m, "maxParallelTools"),
                reqLong(m, "outputBytes"),
                Duration.ofNanos(reqLong(m, "timeout")));
    }

    /**
     * Encodes a {@link RunRequest} into a canonical JSON map.
     *
     * @param request run request
     * @return canonical map
     */
    public static Map<String, Object> encodeRunRequest(RunRequest request) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("sessionId", request.sessionId().value());
        m.put("branchId", request.branchId().value());
        m.put("expectedHead", encodeHead(request.expectedHead()));
        m.put("inputMessageId", request.inputMessageId().value());
        m.put("agentVersion", request.agentVersion());
        m.put("modelSelection", encodeModelSelection(request.modelSelection()));
        m.put("contextPolicy", encodeContextPolicy(request.contextPolicy()));
        List<ToolKey> sortedTools = new ArrayList<>(request.allowedTools());
        sortedTools.sort(Comparator
                .comparing(ToolKey::namespace, ScopeChecks::compareUtf8Unsigned)
                .thenComparing(ToolKey::name, ScopeChecks::compareUtf8Unsigned)
                .thenComparing(ToolKey::version, ScopeChecks::compareUtf8Unsigned));
        List<Object> toolList = new ArrayList<>();
        for (ToolKey tk : sortedTools) {
            toolList.add(encodeToolKey(tk));
        }
        m.put("allowedTools", toolList);
        request.toolTarget().ifPresent(t -> m.put("toolTarget", encodeToolTarget(t)));
        request.workspace().ifPresent(w -> m.put("workspace", encodeWorkspace(w)));
        m.put("limits", encodeRunLimits(request.limits()));
        m.put("deadline", Validation.formatInstant9(request.deadline()));
        request.contextId().ifPresent(c -> m.put("contextId", c.value()));
        return m;
    }

    /**
     * Decodes a {@link RunRequest} from a JSON map.
     *
     * @param m JSON map
     * @return decoded {@link RunRequest}
     */
    public static RunRequest decodeRunRequest(Map<String, Object> m) {
        Set<ToolKey> tools = new LinkedHashSet<>();
        for (Object item : asList(m.get("allowedTools"), "allowedTools")) {
            tools.add(decodeToolKey(asObject(item, "toolKey")));
        }
        return new RunRequest(
                new SessionId(reqString(m, "sessionId")),
                new BranchId(reqString(m, "branchId")),
                decodeHead(asObject(m.get("expectedHead"), "expectedHead")),
                new MessageId(reqString(m, "inputMessageId")),
                reqString(m, "agentVersion"),
                decodeModelSelection(asObject(m.get("modelSelection"), "modelSelection")),
                decodeContextPolicy(asObject(m.get("contextPolicy"), "contextPolicy")),
                tools,
                m.containsKey("toolTarget") ? Optional.of(decodeToolTarget(asObject(m.get("toolTarget"), "toolTarget"))) : Optional.empty(),
                m.containsKey("workspace") ? Optional.of(decodeWorkspace(asObject(m.get("workspace"), "workspace"))) : Optional.empty(),
                decodeRunLimits(asObject(m.get("limits"), "limits")),
                Instant.parse(reqString(m, "deadline")),
                optString(m, "contextId").map(SnapshotId::new));
    }

    /**
     * Encodes a {@link Problem} into a canonical JSON map.
     *
     * @param p the problem
     * @return canonical map
     */
    public static Map<String, Object> encodeProblem(Problem p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("code", p.code());
        m.put("message", p.message());
        m.put("retryable", p.retryable());
        p.retryAfter().ifPresent(d -> m.put("retryAfter", Long.toString(d.toNanos())));
        m.put("traceId", p.traceId());
        m.put("details", p.details());
        return m;
    }

    /**
     * Decodes a {@link Problem} from a JSON map.
     *
     * @param m JSON map
     * @return decoded {@link Problem}
     */
    public static Problem decodeProblem(Map<String, Object> m) {
        return new Problem(
                reqString(m, "code"),
                reqString(m, "message"),
                Boolean.TRUE.equals(m.get("retryable")),
                m.containsKey("retryAfter") ? Optional.of(Duration.ofNanos(reqLong(m, "retryAfter"))) : Optional.empty(),
                reqString(m, "traceId"),
                reqStringMap(m, "details"));
    }

    /**
     * Encodes a {@link RunSnapshot} into a canonical JSON map.
     *
     * @param s run snapshot
     * @return canonical map
     */
    public static Map<String, Object> encodeRunSnapshotMap(RunSnapshot s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", s.id().value());
        m.put("sessionId", s.sessionId().value());
        m.put("branchId", s.branchId().value());
        m.put("state", s.state().name());
        m.put("revision", Long.toString(s.revision()));
        m.put("head", encodeHead(s.head()));
        m.put("lastSeq", Long.toString(s.lastSeq()));
        m.put("cursor", s.cursor().value());
        List<String> appIds = new ArrayList<>();
        for (ApprovalId a : s.activeApprovalIds()) {
            appIds.add(a.value());
        }
        m.put("activeApprovalIds", appIds);
        m.put("pendingExecutions", s.pendingExecutions());
        m.put("usageRevision", Long.toString(s.usageRevision()));
        m.put("usageCompleteness", s.usageCompleteness().name());
        s.problem().ifPresent(p -> m.put("problem", encodeProblem(p)));
        s.finalMessageId().ifPresent(f -> m.put("finalMessageId", f.value()));
        return m;
    }

    /**
     * Decodes a {@link RunSnapshot} from a JSON map.
     *
     * @param m JSON map
     * @return decoded {@link RunSnapshot}
     */
    public static RunSnapshot decodeRunSnapshotMap(Map<String, Object> m) {
        List<ApprovalId> appIds = new ArrayList<>();
        for (String a : reqStringList(m, "activeApprovalIds")) {
            appIds.add(new ApprovalId(a));
        }
        return new RunSnapshot(
                new RunId(reqString(m, "id")),
                new SessionId(reqString(m, "sessionId")),
                new BranchId(reqString(m, "branchId")),
                RunState.valueOf(reqString(m, "state")),
                reqLong(m, "revision"),
                decodeHead(asObject(m.get("head"), "head")),
                reqLong(m, "lastSeq"),
                new Cursor(reqString(m, "cursor")),
                appIds,
                reqStringList(m, "pendingExecutions"),
                reqLong(m, "usageRevision"),
                Coverage.valueOf(reqString(m, "usageCompleteness")),
                m.containsKey("problem") ? Optional.of(decodeProblem(asObject(m.get("problem"), "problem"))) : Optional.empty(),
                optString(m, "finalMessageId").map(MessageId::new));
    }

    /**
     * Encodes a {@link Message} into a canonical JSON map.
     *
     * @param message message value
     * @return canonical map
     */
    public static Map<String, Object> encodeMessageMap(Message message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", message.id().value());
        message.parentId().ifPresent(p -> m.put("parentId", p.value()));
        m.put("branchId", message.branchId().value());
        m.put("role", message.role().name());
        List<Object> parts = new ArrayList<>();
        for (Part p : message.parts()) {
            parts.add(encodePart(p));
        }
        m.put("parts", parts);
        m.put("status", message.status().name());
        m.put("source", message.source());
        m.put("createdAt", Validation.formatInstant9(message.createdAt()));
        m.put("revision", Long.toString(message.revision()));
        return m;
    }

    /**
     * Decodes a {@link Message} from a JSON map.
     *
     * @param m JSON map
     * @return decoded {@link Message}
     */
    public static Message decodeMessageMap(Map<String, Object> m) {
        List<Part> parts = new ArrayList<>();
        for (Object item : asList(m.get("parts"), "parts")) {
            parts.add(decodePart(asObject(item, "part")));
        }
        return new Message(
                new MessageId(reqString(m, "id")),
                optString(m, "parentId").map(MessageId::new),
                new BranchId(reqString(m, "branchId")),
                Role.valueOf(reqString(m, "role")),
                parts,
                MessageStatus.valueOf(reqString(m, "status")),
                reqString(m, "source"),
                Instant.parse(reqString(m, "createdAt")),
                reqLong(m, "revision"));
    }

    /**
     * Encodes a sealed {@link Part} into a canonical JSON map.
     *
     * @param part the message part
     * @return canonical map
     */
    public static Map<String, Object> encodePart(Part part) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", part.id());
        switch (part) {
            case Part.Text t -> {
                m.put("kind", "Text");
                m.put("text", t.text());
            }
            case Part.Attachment a -> {
                m.put("kind", "Attachment");
                m.put("blob", encodeBlob(a.blob()));
                m.put("mediaType", a.mediaType());
            }
            case Part.Invocation i -> {
                m.put("kind", "Invocation");
                m.put("callId", i.callId().value());
                m.put("key", encodeToolKey(i.key()));
                m.put("argumentsDigest", i.argumentsDigest());
            }
            case Part.Result r -> {
                m.put("kind", "Result");
                m.put("callId", r.callId().value());
                m.put("status", r.status().name());
                m.put("summary", r.summary());
            }
            case Part.Reference ref -> {
                m.put("kind", "Reference");
                m.put("citation", encodeCitation(ref.citation()));
            }
            case Part.Artifact art -> {
                m.put("kind", "Artifact");
                m.put("artifactId", art.artifactId().value());
                m.put("version", Long.toString(art.version()));
            }
        }
        return m;
    }

    /**
     * Decodes a {@link Part} from a JSON map.
     *
     * @param m JSON map
     * @return decoded {@link Part}
     */
    public static Part decodePart(Map<String, Object> m) {
        String id = reqString(m, "id");
        String kind = reqString(m, "kind");
        return switch (kind) {
            case "Text" -> new Part.Text(id, reqString(m, "text"));
            case "Attachment" -> new Part.Attachment(id, decodeBlob(asObject(m.get("blob"), "blob")), reqString(m, "mediaType"));
            case "Invocation" -> new Part.Invocation(
                    id, new ToolCallId(reqString(m, "callId")), decodeToolKey(asObject(m.get("key"), "key")), reqString(m, "argumentsDigest"));
            case "Result" -> new Part.Result(
                    id, new ToolCallId(reqString(m, "callId")), ToolStatus.valueOf(reqString(m, "status")), reqString(m, "summary"));
            case "Reference" -> new Part.Reference(id, decodeCitation(asObject(m.get("citation"), "citation")));
            case "Artifact" -> new Part.Artifact(id, new ArtifactId(reqString(m, "artifactId")), reqLong(m, "version"));
            default -> throw new IllegalArgumentException("Unknown part kind: " + kind);
        };
    }

    /**
     * Encodes a {@link Blob} into a canonical JSON map.
     *
     * @param blob blob value
     * @return canonical map
     */
    public static Map<String, Object> encodeBlob(Blob blob) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("algorithm", blob.algorithm());
        m.put("digest", blob.digest());
        m.put("length", Long.toString(blob.length()));
        return m;
    }

    /**
     * Decodes a {@link Blob} from a JSON map.
     *
     * @param m JSON map
     * @return decoded {@link Blob}
     */
    public static Blob decodeBlob(Map<String, Object> m) {
        return new Blob(reqString(m, "algorithm"), reqString(m, "digest"), reqLong(m, "length"));
    }

    /**
     * Encodes a {@link Citation} into a canonical JSON map.
     *
     * @param c citation value
     * @return canonical map
     */
    public static Map<String, Object> encodeCitation(Citation c) {
        Map<String, Object> m = new LinkedHashMap<>();
        Map<String, Object> src = new LinkedHashMap<>();
        src.put("origin", c.source().origin());
        src.put("sourceId", c.source().sourceId());
        src.put("version", c.source().version());
        src.put("digest", c.source().digest());
        m.put("source", src);
        m.put("chunkId", c.chunkId());
        Map<String, Object> loc = new LinkedHashMap<>();
        c.location().page().ifPresent(p -> loc.put("page", p));
        c.location().block().ifPresent(b -> loc.put("block", b));
        loc.put("start", Long.toString(c.location().start()));
        loc.put("end", Long.toString(c.location().end()));
        loc.put("anchorDigest", c.location().anchorDigest());
        m.put("location", loc);
        m.put("quoteDigest", c.quoteDigest());
        return m;
    }

    /**
     * Decodes a {@link Citation} from a JSON map.
     *
     * @param m JSON map
     * @return decoded {@link Citation}
     */
    public static Citation decodeCitation(Map<String, Object> m) {
        Map<String, Object> src = asObject(m.get("source"), "source");
        SourceRef sr = new SourceRef(reqString(src, "origin"), reqString(src, "sourceId"), reqString(src, "version"), reqString(src, "digest"));
        Map<String, Object> loc = asObject(m.get("location"), "location");
        Locator l = new Locator(
                loc.containsKey("page") ? OptionalInt.of(reqInt(loc, "page")) : OptionalInt.empty(),
                loc.containsKey("block") ? OptionalInt.of(reqInt(loc, "block")) : OptionalInt.empty(),
                reqLong(loc, "start"),
                reqLong(loc, "end"),
                reqString(loc, "anchorDigest"));
        return new Citation(sr, reqString(m, "chunkId"), l, reqString(m, "quoteDigest"));
    }

    /**
     * Encodes a {@link ToolProposal} into a canonical JSON map.
     *
     * @param p tool proposal
     * @return canonical map
     */
    public static Map<String, Object> encodeToolProposal(ToolProposal p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ref", p.ref());
        m.put("planDigest", p.planDigest());
        m.put("policyDigest", p.policyDigest());
        m.put("inputs", sortedStrings(p.inputs()));
        Map<String, Object> ceilings = new LinkedHashMap<>();
        for (Map.Entry<String, Long> e : p.ceilings().entrySet()) {
            ceilings.put(e.getKey(), Long.toString(e.getValue()));
        }
        m.put("ceilings", ceilings);
        m.put("expiresAt", Validation.formatInstant9(p.expiresAt()));
        m.put("safeDiff", p.safeDiff());
        return m;
    }

    /**
     * Decodes a {@link ToolProposal} from a JSON map.
     *
     * @param m JSON map
     * @return decoded {@link ToolProposal}
     */
    public static ToolProposal decodeToolProposal(Map<String, Object> m) {
        Map<String, Long> ceilings = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : asObject(m.get("ceilings"), "ceilings").entrySet()) {
            ceilings.put(e.getKey(), Long.parseLong(String.valueOf(e.getValue())));
        }
        return new ToolProposal(
                reqString(m, "ref"),
                reqString(m, "planDigest"),
                reqString(m, "policyDigest"),
                new LinkedHashSet<>(reqStringList(m, "inputs")),
                ceilings,
                Instant.parse(reqString(m, "expiresAt")),
                reqString(m, "safeDiff"));
    }

    /**
     * Encodes an {@link ApprovalRequest} into a canonical JSON map, optionally omitting display-only {@code safeDiff}.
     *
     * @param req approval request
     * @param includeSafeDiff whether to include the {@code safeDiff} field
     * @return canonical map
     */
    public static Map<String, Object> encodeApprovalRequestMap(ApprovalRequest req, boolean includeSafeDiff) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", req.id().value());
        m.put("runId", req.runId().value());
        m.put("toolCallId", req.toolCallId().value());
        m.put("tool", encodeToolKey(req.tool()));
        m.put("effect", req.effect().name());
        m.put("argumentsDigest", req.argumentsDigest());
        m.put("inputDigests", sortedStrings(req.inputDigests()));
        m.put("planDigest", req.planDigest());
        m.put("policyDigest", req.policyDigest());
        req.target().ifPresent(t -> m.put("target", encodeToolTarget(t)));
        req.workspace().ifPresent(w -> m.put("workspace", encodeWorkspace(w)));
        m.put("scopes", sortedStrings(req.scopes()));
        Map<String, Object> ceilings = new LinkedHashMap<>();
        for (Map.Entry<String, Long> e : req.ceilings().entrySet()) {
            ceilings.put(e.getKey(), Long.toString(e.getValue()));
        }
        m.put("ceilings", ceilings);
        m.put("expiresAt", Validation.formatInstant9(req.expiresAt()));
        if (includeSafeDiff) {
            m.put("safeDiff", req.safeDiff());
        }
        return m;
    }

    /**
     * Decodes an {@link ApprovalRequest} from a JSON map.
     *
     * @param m JSON map
     * @return decoded {@link ApprovalRequest}
     */
    public static ApprovalRequest decodeApprovalRequestMap(Map<String, Object> m) {
        Map<String, Long> ceilings = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : asObject(m.get("ceilings"), "ceilings").entrySet()) {
            ceilings.put(e.getKey(), Long.parseLong(String.valueOf(e.getValue())));
        }
        return new ApprovalRequest(
                new ApprovalId(reqString(m, "id")),
                new RunId(reqString(m, "runId")),
                new ToolCallId(reqString(m, "toolCallId")),
                decodeToolKey(asObject(m.get("tool"), "tool")),
                Effect.valueOf(reqString(m, "effect")),
                reqString(m, "argumentsDigest"),
                new LinkedHashSet<>(reqStringList(m, "inputDigests")),
                reqString(m, "planDigest"),
                reqString(m, "policyDigest"),
                m.containsKey("target") ? Optional.of(decodeToolTarget(asObject(m.get("target"), "target"))) : Optional.empty(),
                m.containsKey("workspace") ? Optional.of(decodeWorkspace(asObject(m.get("workspace"), "workspace"))) : Optional.empty(),
                new LinkedHashSet<>(reqStringList(m, "scopes")),
                ceilings,
                Instant.parse(reqString(m, "expiresAt")),
                reqString(m, "safeDiff"));
    }

    /**
     * Returns a deterministically sorted list of strings in binary UTF-8 order.
     *
     * @param set the input string set
     * @return sorted list
     */
    public static List<String> sortedStrings(Set<String> set) {
        TreeSet<String> sorted = new TreeSet<>(ScopeChecks::compareUtf8Unsigned);
        sorted.addAll(set);
        return List.copyOf(sorted);
    }

    /**
     * Parses a 16-character lowercase hexadecimal IEEE-754 bit pattern into a {@code double}.
     *
     * @param hex 16-char lowercase hex string
     * @return decoded finite double
     */
    private static double parseDoubleBitsHex(String hex) {
        long bits = Long.parseUnsignedLong(hex, 16);
        return Validation.requireFinite(Double.longBitsToDouble(bits), "double");
    }

    /**
     * Casts a parsed JSON value to a string-keyed map.
     *
     * @param obj the parsed JSON value
     * @param name field name for diagnostics
     * @return the map
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> asObject(Object obj, String name) {
        if (obj instanceof Map<?, ?> map) {
            return (Map<String, Object>) map;
        }
        throw new IllegalArgumentException(name + " must be a JSON object");
    }

    /**
     * Casts a parsed JSON value to a list.
     *
     * @param obj the parsed JSON value
     * @param name field name for diagnostics
     * @return the list
     */
    @SuppressWarnings("unchecked")
    private static List<Object> asList(Object obj, String name) {
        if (obj instanceof List<?> list) {
            return (List<Object>) list;
        }
        throw new IllegalArgumentException(name + " must be a JSON array");
    }

    /**
     * Reads a required string field from a JSON map.
     *
     * @param m JSON map
     * @param key field key
     * @return string value
     */
    private static String reqString(Map<String, Object> m, String key) {
        Object v = m.get(key);
        if (v instanceof String s) {
            return s;
        }
        throw new IllegalArgumentException("Missing or non-string field: " + key);
    }

    /**
     * Reads an optional string field from a JSON map.
     *
     * @param m JSON map
     * @param key field key
     * @return optional string value
     */
    private static Optional<String> optString(Map<String, Object> m, String key) {
        if (!m.containsKey(key) || m.get(key) == null) {
            return Optional.empty();
        }
        return Optional.of(reqString(m, key));
    }

    /**
     * Reads a required 64-bit long encoded as a decimal string (or JSON integer).
     *
     * @param m JSON map
     * @param key field key
     * @return parsed long
     */
    private static long reqLong(Map<String, Object> m, String key) {
        Object v = m.get(key);
        if (v instanceof String s) {
            return Long.parseLong(s);
        }
        if (v instanceof BigDecimal bd) {
            return bd.longValueExact();
        }
        if (v instanceof Number n) {
            return n.longValue();
        }
        throw new IllegalArgumentException("Missing or invalid long field: " + key);
    }

    /**
     * Reads a required 32-bit int from a JSON map.
     *
     * @param m JSON map
     * @param key field key
     * @return parsed int
     */
    private static int reqInt(Map<String, Object> m, String key) {
        Object v = m.get(key);
        if (v instanceof BigDecimal bd) {
            return bd.intValueExact();
        }
        if (v instanceof Number n) {
            return n.intValue();
        }
        if (v instanceof String s) {
            return Integer.parseInt(s);
        }
        throw new IllegalArgumentException("Missing or invalid int field: " + key);
    }

    /**
     * Reads a required list of strings from a JSON map.
     *
     * @param m JSON map
     * @param key field key
     * @return list of strings
     */
    private static List<String> reqStringList(Map<String, Object> m, String key) {
        List<Object> raw = asList(m.get(key), key);
        List<String> out = new ArrayList<>(raw.size());
        for (Object item : raw) {
            if (!(item instanceof String s)) {
                throw new IllegalArgumentException("Expected string element in " + key);
            }
            out.add(s);
        }
        return out;
    }

    /**
     * Reads a required string-to-string map from a JSON map.
     *
     * @param m JSON map
     * @param key field key
     * @return map of strings
     */
    private static Map<String, String> reqStringMap(Map<String, Object> m, String key) {
        Map<String, Object> raw = asObject(m.get(key), key);
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : raw.entrySet()) {
            if (!(e.getValue() instanceof String s)) {
                throw new IllegalArgumentException("Expected string value in " + key);
            }
            out.put(e.getKey(), s);
        }
        return out;
    }
}
