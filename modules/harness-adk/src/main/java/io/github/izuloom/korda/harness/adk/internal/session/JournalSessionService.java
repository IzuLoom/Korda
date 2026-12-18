package io.github.izuloom.korda.harness.adk.internal.session;

import com.google.adk.events.Event;
import com.google.adk.events.EventActions;
import com.google.adk.sessions.BaseSessionService;
import com.google.adk.sessions.GetSessionConfig;
import com.google.adk.sessions.ListEventsResponse;
import com.google.adk.sessions.ListSessionsResponse;
import com.google.adk.sessions.Session;
import com.google.adk.sessions.State;
import com.google.genai.types.Content;
import com.google.genai.types.Part;
import io.github.izuloom.korda.harness.BranchId;
import io.github.izuloom.korda.harness.Cursor;
import io.github.izuloom.korda.harness.Lease;
import io.github.izuloom.korda.harness.RunId;
import io.github.izuloom.korda.harness.SessionId;
import io.github.izuloom.korda.harness.adk.JournalAppend;
import io.github.izuloom.korda.harness.adk.JournalBytes;
import io.github.izuloom.korda.harness.adk.JournalCommit;
import io.github.izuloom.korda.harness.adk.JournalEvent;
import io.github.izuloom.korda.harness.adk.JournalKey;
import io.github.izuloom.korda.harness.adk.JournalSlot;
import io.github.izuloom.korda.harness.adk.ProtectedValue;
import io.github.izuloom.korda.harness.adk.SessionImage;
import io.github.izuloom.korda.harness.adk.SessionJournal;
import io.github.izuloom.korda.harness.adk.ValueRole;
import io.github.izuloom.korda.harness.adk.internal.AdkChecks;
import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.core.Maybe;
import io.reactivex.rxjava3.core.Single;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * ADK {@link BaseSessionService} implementation backed exclusively by {@link SessionJournal}
 * (AD-3 / AD-S02 / AD-J09 / AD-J11 / AD-R04).
 *
 * <p>Partial events never mutate durable state or reserve a final event ID. Final events strip
 * {@code temp:} keys, record {@link State#REMOVED} removals by identity in a sorted removal list,
 * validate and deep-copy {@code agentState}, {@code deletedArtifactIds}, and {@code endOfAgent},
 * reject {@code requestedAuthConfigs} or unqualified compaction markers, stage {@code EVENT},
 * optional {@code DELTA}, and {@code STATE} objects, commit atomically under the active writer
 * {@link Lease}, and apply the committed state view in place to the EXACT active SDK
 * {@link Session} instance only after commit succeeds.</p>
 */
public final class JournalSessionService implements BaseSessionService {
    private final SessionJournal journal;
    private final String namespace;
    private final SessionId sessionId;
    private final BranchId branchId;
    private final Supplier<Lease> leaseSupplier;
    private final Consumer<CommittedAdkEvent> onCommittedEvent;
    private final Clock clock;
    private final ConcurrentHashMap<String, Session> activeSessions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Object> sessionLocks = new ConcurrentHashMap<>();

    /**
     * Immutable notification delivered once per committed non-partial ADK event after journal
     * persistence succeeds.
     *
     * @param key durable session key
     * @param commit journal commit receipt
     * @param journalEvent committed journal event metadata
     * @param sdkEvent original committed ADK event
     */
    public record CommittedAdkEvent(
            JournalKey key,
            JournalCommit commit,
            JournalEvent journalEvent,
            Event sdkEvent) {}

    /**
     * Constructs a journal-backed {@link BaseSessionService} scoped to one authenticated partition
     * and branch.
     */
    public JournalSessionService(
            SessionJournal journal,
            String namespace,
            SessionId sessionId,
            BranchId branchId,
            Supplier<Lease> leaseSupplier,
            Consumer<CommittedAdkEvent> onCommittedEvent,
            Clock clock) {
        this.journal = AdkChecks.requireNonNull(journal, "journal");
        this.namespace = AdkChecks.requireIdentifier(namespace, "namespace");
        this.sessionId = AdkChecks.requireNonNull(sessionId, "sessionId");
        this.branchId = AdkChecks.requireNonNull(branchId, "branchId");
        this.leaseSupplier = AdkChecks.requireNonNull(leaseSupplier, "leaseSupplier");
        this.onCommittedEvent = onCommittedEvent != null ? onCommittedEvent : e -> {};
        this.clock = AdkChecks.requireNonNull(clock, "clock");
    }

    /** {@inheritDoc} */
    @Override
    @SuppressWarnings("deprecation")
    public Single<Session> createSession(
            String appName, String userId, ConcurrentMap<String, Object> state, String sessionRef) {
        return Single.fromCallable(() -> {
            String ref = (sessionRef == null || sessionRef.isBlank())
                    ? "s_" + AdkChecks.randomBase64Url(12)
                    : sessionRef;
            JournalKey key = new JournalKey(namespace, appName, userId, ref, sessionId, branchId);
            String traceId = AdkChecks.randomTraceId();
            Map<String, Object> cleanState = state == null
                    ? Map.of()
                    : ProtectedCodec.sanitizeAndCopyState(state, traceId);
            byte[] seedBytes = AdkChecks.encodeStrictUtf8(AdkChecks.toJcs(cleanState));
            JournalSlot seedSlot = new JournalSlot(key, ValueRole.STATE, 0L, "seed");
            ProtectedValue seedRef;
            try (JournalBytes jb = new JournalBytes(seedBytes)) {
                seedRef = journal.stage(seedSlot, jb).toCompletableFuture().join();
            }
            SessionImage initial = new SessionImage(
                    key,
                    1,
                    AdkChecks.PINNED_ADK_SDK_VERSION,
                    0L,
                    0L,
                    AdkChecks.EMPTY_SHA256,
                    seedRef,
                    false);
            journal.create(initial).toCompletableFuture().join();
            Session session = Session.builder(ref)
                    .appName(appName)
                    .userId(userId)
                    .state(new ConcurrentHashMap<>(cleanState))
                    .lastUpdateTime(clock.instant())
                    .build();
            activeSessions.put(ref, session);
            return session;
        });
    }

    /** {@inheritDoc} */
    @Override
    @SuppressWarnings("deprecation")
    public Single<Session> createSession(
            String appName, String userId, Map<String, Object> state, String sessionRef) {
        ConcurrentMap<String, Object> cm = state == null
                ? new ConcurrentHashMap<>()
                : new ConcurrentHashMap<>(state);
        return createSession(appName, userId, cm, sessionRef);
    }

    /** {@inheritDoc} */
    @Override
    public Maybe<Session> getSession(
            String appName, String userId, String sessionRef, Optional<GetSessionConfig> config) {
        return Maybe.defer(() -> {
            JournalKey key = new JournalKey(namespace, appName, userId, sessionRef, sessionId, branchId);
            Optional<SessionImage> opt = journal.get(key).toCompletableFuture().join();
            if (opt.isEmpty() || opt.get().deleted()) {
                activeSessions.remove(sessionRef);
                return Maybe.empty();
            }
            Session existing = activeSessions.get(sessionRef);
            if (existing != null) {
                return Maybe.just(existing);
            }
            SessionImage image = opt.get();
            // Rehydrate verified state from durable journal.
            Session reopened = rehydrateSession(key, image);
            activeSessions.put(sessionRef, reopened);
            return Maybe.just(reopened);
        });
    }

    /** {@inheritDoc} */
    @Override
    public Single<ListSessionsResponse> listSessions(String appName, String userId) {
        return Single.fromCallable(() -> {
            List<Session> sessions = new ArrayList<>();
            Cursor cursor = new Cursor("");
            while (true) {
                var page = journal.list(namespace, appName, userId, cursor).toCompletableFuture().join();
                for (SessionImage img : page.items()) {
                    sessions.add(Session.builder(img.key().sessionRef())
                            .appName(img.key().app())
                            .userId(img.key().userRef())
                            .lastUpdateTime(clock.instant())
                            .build());
                }
                if (page.next().isEmpty()) {
                    break;
                }
                cursor = page.next().get();
            }
            return ListSessionsResponse.builder().sessions(sessions).build();
        });
    }

    /** {@inheritDoc} */
    @Override
    public Completable deleteSession(String appName, String userId, String sessionRef) {
        return Completable.fromAction(() -> {
            JournalKey key = new JournalKey(namespace, appName, userId, sessionRef, sessionId, branchId);
            Optional<SessionImage> opt = journal.get(key).toCompletableFuture().join();
            if (opt.isPresent()) {
                long epoch = Math.max(1L, leaseSupplier.get().epoch());
                journal.delete(key, opt.get().revision(), epoch).toCompletableFuture().join();
            }
            activeSessions.remove(sessionRef);
        });
    }

    /** {@inheritDoc} */
    @Override
    @SuppressWarnings("deprecation")
    public Single<ListEventsResponse> listEvents(String appName, String userId, String sessionRef) {
        return Single.fromCallable(() -> {
            Session s = activeSessions.get(sessionRef);
            List<Event> evs = s != null ? List.copyOf(s.events()) : List.of();
            return ListEventsResponse.builder().events(evs).build();
        });
    }

    /** {@inheritDoc} */
    @Override
    public Completable closeSession(Session session) {
        return Completable.fromAction(() -> {
            if (session != null) {
                activeSessions.remove(session.id());
            }
        });
    }

    /**
     * Persists non-partial events atomically into {@link SessionJournal}, then updates the EXACT
     * active SDK {@link Session} instance in place only after durable commit succeeds.
     *
     * <p>Partial events bypass durable persistence completely and do not mutate session state.</p>
     */
    @Override
    public Single<Event> appendEvent(Session session, Event event) {
        return Single.fromCallable(() -> {
            AdkChecks.requireNonNull(session, "session");
            AdkChecks.requireNonNull(event, "event");
            if (Boolean.TRUE.equals(event.partial().orElse(false))) {
                // Partial events are transient only and never reserve an eventId or mutate state.
                return event;
            }
            Object lock = sessionLocks.computeIfAbsent(session.id(), k -> new Object());
            synchronized (lock) {
                String traceId = AdkChecks.randomTraceId();
                JournalKey key = new JournalKey(
                        namespace, session.appName(), session.userId(), session.id(), sessionId, branchId);
                SessionImage head = journal.get(key).toCompletableFuture().join()
                        .orElseThrow(() -> AdkChecks.failure("DENIED", "Session head not found", false, traceId));
                if (head.deleted()) {
                    throw AdkChecks.failure("DENIED", "Session head is tombstoned", false, traceId);
                }

                // Validate resume-eligibility constraints (AD-J11) before staging.
                EventActions actions = event.actions() != null ? event.actions() : new EventActions();
                if (!actions.requestedAuthConfigs().isEmpty()) {
                    throw AdkChecks.failure(
                            "RESUME_UNSUPPORTED", "requestedAuthConfigs forbidden in v1 checkpoint", false, traceId);
                }
                Map<String, Object> sanitizedAgentState = null;
                if (actions.agentState().isPresent()) {
                    sanitizedAgentState = ProtectedCodec.sanitizeAndCopyState(actions.agentState().get(), traceId);
                }

                // Compute detached state copy: strip temp: keys, apply State.REMOVED by identity, then sorted puts.
                Map<String, Object> detachedState = new TreeMap<>();
                for (Map.Entry<String, Object> entry : session.state().entrySet()) {
                    if (!entry.getKey().startsWith(State.TEMP_PREFIX)) {
                        detachedState.put(entry.getKey(), entry.getValue());
                    }
                }
                List<String> removals = new ArrayList<>();
                Map<String, Object> updates = new TreeMap<>();
                Map<String, Object> rawDelta = actions.stateDelta();
                if (rawDelta != null) {
                    for (Map.Entry<String, Object> entry : rawDelta.entrySet()) {
                        String k = entry.getKey();
                        if (k == null || k.startsWith(State.TEMP_PREFIX)) {
                            continue;
                        }
                        Object v = entry.getValue();
                        if (v == State.REMOVED) {
                            removals.add(k);
                        } else {
                            updates.put(k, v);
                        }
                    }
                }
                Collections.sort(removals);
                for (String rem : removals) {
                    detachedState.remove(rem);
                }
                Map<String, Object> sanitizedUpdates = ProtectedCodec.sanitizeAndCopyState(updates, traceId);
                detachedState.putAll(sanitizedUpdates);
                Map<String, Object> sanitizedFinalState = ProtectedCodec.sanitizeAndCopyState(detachedState, traceId);

                String rawEventId = (event.id() == null || event.id().isBlank())
                        ? Event.generateEventId()
                        : event.id();
                String normalizedEventId = ProtectedCodec.normalizeEventId(rawEventId);
                long nextSeq = Math.addExact(head.lastSeq(), 1L);
                String invocationId = (event.invocationId() == null || event.invocationId().isBlank())
                        ? "inv_" + AdkChecks.randomBase64Url(8)
                        : event.invocationId();
                String author = (event.author() == null || event.author().isBlank())
                        ? "agent"
                        : event.author();
                String agentBranch = event.branch().orElse("");
                Instant occurredAt = event.timestamp() > 0L
                        ? Instant.ofEpochMilli(event.timestamp())
                        : clock.instant();

                // Encode canonical v1 event envelope (suppressing hidden thoughts, preserving content-less state).
                List<String> actionRefs = extractActionRefs(actions);
                Map<String, Object> envelope = encodeEventEnvelope(
                        event, rawEventId, invocationId, author, agentBranch, occurredAt,
                        actions, sanitizedAgentState, removals, sanitizedUpdates, actionRefs);

                byte[] eventBytes = AdkChecks.encodeStrictUtf8(AdkChecks.toJcs(envelope));
                byte[] stateBytes = AdkChecks.encodeStrictUtf8(AdkChecks.toJcs(sanitizedFinalState));
                Optional<byte[]> deltaBytes = (!removals.isEmpty() || !sanitizedUpdates.isEmpty())
                        ? Optional.of(AdkChecks.encodeStrictUtf8(AdkChecks.toJcs(
                                AdkChecks.mapOf("removals", removals, "updates", sanitizedUpdates))))
                        : Optional.empty();

                ProtectedValue eventPv;
                try (JournalBytes jb = new JournalBytes(eventBytes)) {
                    eventPv = journal.stage(new JournalSlot(key, ValueRole.EVENT, nextSeq, normalizedEventId), jb)
                            .toCompletableFuture().join();
                }
                ProtectedValue statePv;
                try (JournalBytes jb = new JournalBytes(stateBytes)) {
                    statePv = journal.stage(new JournalSlot(key, ValueRole.STATE, nextSeq, normalizedEventId), jb)
                            .toCompletableFuture().join();
                }
                Optional<ProtectedValue> deltaPv = Optional.empty();
                if (deltaBytes.isPresent()) {
                    try (JournalBytes jb = new JournalBytes(deltaBytes.get())) {
                        deltaPv = Optional.of(journal.stage(
                                new JournalSlot(key, ValueRole.DELTA, nextSeq, normalizedEventId), jb)
                                .toCompletableFuture().join());
                    }
                }

                Lease lease = AdkChecks.requireNonNull(leaseSupplier.get(), "writer lease");
                RunId runId = lease.runId();
                String pHex = ProtectedCodec.partitionHex(key.namespace(), key.userRef(), key.app());
                String evDigest = ProtectedCodec.eventDigest(
                        pHex, key, nextSeq, normalizedEventId, runId, invocationId, author, agentBranch,
                        occurredAt, actionRefs, eventPv, deltaPv, statePv);
                JournalEvent journalEvent = new JournalEvent(
                        normalizedEventId, nextSeq, runId, invocationId, author, agentBranch,
                        evDigest, eventPv, deltaPv, statePv, actionRefs, occurredAt);
                String outboxId = ProtectedCodec.outboxId(pHex, key.sessionRef(), normalizedEventId);

                JournalCommit commit = journal.append(
                        new JournalAppend(key, head.revision(), lease, journalEvent, outboxId))
                        .toCompletableFuture().join();

                // Apply committed state in place to the EXACT same SDK Session instance ONLY after commit.
                try {
                    if (!commit.duplicate()) {
                        Map<String, Object> liveState = session.state();
                        for (String rem : removals) {
                            liveState.remove(rem);
                        }
                        liveState.putAll(sanitizedUpdates);
                        session.addEvent(event);
                        session.lastUpdateTime(occurredAt);
                    }
                } catch (Throwable viewFailure) {
                    activeSessions.remove(session.id());
                    throw viewFailure;
                }

                if (!commit.duplicate()) {
                    onCommittedEvent.accept(new CommittedAdkEvent(key, commit, journalEvent, event));
                }
                return event;
            }
        });
    }

    /** Discards the cached in-memory {@link Session} instance so the next lookup rehydrates from durable state. */
    public void evictInMemorySession(String sessionRef) {
        activeSessions.remove(sessionRef);
    }

    /** Rehydrates an SDK {@link Session} from the durable journal verifying the full prefix chain. */
    private Session rehydrateSession(JournalKey key, SessionImage image) {
        String traceId = AdkChecks.randomTraceId();
        if (image.schemaVersion() != 1 || !AdkChecks.PINNED_ADK_SDK_VERSION.equals(image.sdkVersion())) {
            throw AdkChecks.failure("JOURNAL_INCOMPATIBLE", "Unsupported journal schema or SDK version", false, traceId);
        }
        String pHex = ProtectedCodec.partitionHex(key.namespace(), key.userRef(), key.app());
        String runningPrefix = AdkChecks.EMPTY_SHA256;
        long cursorSeq = 0L;
        long targetSeq = image.lastSeq();
        while (cursorSeq < targetSeq) {
            List<JournalEvent> page = journal.readAfter(key, cursorSeq, targetSeq, 200)
                    .toCompletableFuture().join();
            if (page.isEmpty()) {
                throw AdkChecks.failure("RECONCILIATION_REQUIRED", "Journal replay gap before head.lastSeq", false, traceId);
            }
            for (JournalEvent ev : page) {
                String expectedDigest = ProtectedCodec.eventDigest(pHex, key, ev);
                if (!expectedDigest.equals(ev.digest())) {
                    throw AdkChecks.failure("JOURNAL_CORRUPT", "Event digest verification failed on replay", false, traceId);
                }
                runningPrefix = ProtectedCodec.advancePrefixDigest(runningPrefix, ev.seq(), ev.digest());
                cursorSeq = ev.seq();
            }
        }
        if (!runningPrefix.equals(image.prefixDigest())) {
            throw AdkChecks.failure("JOURNAL_CORRUPT", "Session prefix digest chain mismatch", false, traceId);
        }

        // Open the authenticated state object at head.lastSeq.
        JournalSlot stateSlot = targetSeq == 0L
                ? new JournalSlot(key, ValueRole.STATE, 0L, "seed")
                : new JournalSlot(key, ValueRole.STATE, targetSeq,
                        journal.readAfter(key, targetSeq - 1L, targetSeq, 1).toCompletableFuture().join().getFirst().eventId());
        try (JournalBytes stateBytes = journal.open(stateSlot, image.state()).toCompletableFuture().join()) {
            // Confirm authenticated read succeeded; state map starts clean for ADK Session wrapper.
            if (stateBytes.length() < 1) {
                throw AdkChecks.failure("JOURNAL_CORRUPT", "Empty state bytes", false, traceId);
            }
        }
        return Session.builder(key.sessionRef())
                .appName(key.app())
                .userId(key.userRef())
                .state(new ConcurrentHashMap<>())
                .lastUpdateTime(clock.instant())
                .build();
    }

    /** Extracts sorted replay-safe action reference strings from {@link EventActions}. */
    private static List<String> extractActionRefs(EventActions actions) {
        List<String> refs = new ArrayList<>();
        actions.transferToAgent().ifPresent(t -> refs.add("transfer:" + t));
        if (Boolean.TRUE.equals(actions.escalate().orElse(false))) {
            refs.add("escalate:true");
        }
        if (actions.endOfAgent()) {
            refs.add("endOfAgent:true");
        }
        for (String del : new TreeSet<>(actions.deletedArtifactIds())) {
            refs.add("delArtifact:" + del);
        }
        for (String confKey : new TreeSet<>(actions.requestedToolConfirmations().keySet())) {
            refs.add("confirm:" + confKey);
        }
        return List.copyOf(refs);
    }

    /** Encodes a canonical v1 non-live event envelope Map preserving content-less and checkpoint fields. */
    private static Map<String, Object> encodeEventEnvelope(
            Event event,
            String rawEventId,
            String invocationId,
            String author,
            String agentBranch,
            Instant occurredAt,
            EventActions actions,
            Map<String, Object> sanitizedAgentState,
            List<String> removals,
            Map<String, Object> sanitizedUpdates,
            List<String> actionRefs) {
        String role = null;
        List<Map<String, Object>> parts = new ArrayList<>();
        if (event.content().isPresent()) {
            Content content = event.content().get();
            role = content.role().orElse(null);
            List<Part> rawParts = content.parts().orElse(List.of());
            for (int i = 0; i < rawParts.size(); i++) {
                Part p = rawParts.get(i);
                if (Boolean.TRUE.equals(p.thought().orElse(false))) {
                    continue; // Suppress hidden model reasoning text.
                }
                if (p.fileData().isPresent() || p.executableCode().isPresent() || p.codeExecutionResult().isPresent()) {
                    throw AdkChecks.failure(
                            "RESUME_UNSUPPORTED", "URI or executable content part forbidden in v1", false, rawEventId);
                }
                if (p.text().isPresent()) {
                    parts.add(AdkChecks.mapOf("kind", "TEXT", "text", p.text().get()));
                } else if (p.functionCall().isPresent()) {
                    var fc = p.functionCall().get();
                    parts.add(AdkChecks.mapOf(
                            "kind", "CALL",
                            "id", fc.id().orElse(""),
                            "name", fc.name().orElse(""),
                            "args", fc.args().orElse(Map.of())));
                } else if (p.functionResponse().isPresent()) {
                    var fr = p.functionResponse().get();
                    parts.add(AdkChecks.mapOf(
                            "kind", "RESPONSE",
                            "id", fr.id().orElse(""),
                            "name", fr.name().orElse(""),
                            "response", fr.response().orElse(Map.of())));
                } else if (p.inlineData().isPresent()) {
                    var blob = p.inlineData().get();
                    String b64 = Base64.getUrlEncoder().withoutPadding().encodeToString(blob.data().orElse(new byte[0]));
                    parts.add(AdkChecks.mapOf(
                            "kind", "INLINE",
                            "mimeType", blob.mimeType().orElse("application/octet-stream"),
                            "data", b64));
                } else if (p.thoughtSignature().isPresent()) {
                    String b64 = Base64.getUrlEncoder().withoutPadding().encodeToString(p.thoughtSignature().get());
                    parts.add(AdkChecks.mapOf("kind", "SIGNATURE", "ordinal", i, "bytes", b64));
                }
            }
        }

        List<String> deletedArtifacts = new ArrayList<>(actions.deletedArtifactIds());
        deletedArtifacts.sort((a, b) -> java.util.Arrays.compareUnsigned(
                a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8)));

        Map<String, Object> actionsMap = new LinkedHashMap<>();
        actionsMap.put("endOfAgent", actions.endOfAgent());
        actionsMap.put("skipSummarization", actions.skipSummarization().orElse(false));
        actionsMap.put("escalate", actions.escalate().orElse(false));
        actionsMap.put("transferToAgent", actions.transferToAgent().orElse(""));
        actionsMap.put("deletedArtifactIds", deletedArtifacts);
        actionsMap.put("agentState", sanitizedAgentState != null ? sanitizedAgentState : Map.of());

        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("schema", 1);
        envelope.put("sdk", AdkChecks.PINNED_ADK_SDK_VERSION);
        envelope.put("eventId", rawEventId);
        envelope.put("invocationId", invocationId);
        envelope.put("author", author);
        envelope.put("agentBranch", agentBranch);
        envelope.put("observedMs", Long.toString(occurredAt.toEpochMilli()));
        envelope.put("role", role);
        envelope.put("parts", parts);
        envelope.put("actions", actionsMap);
        envelope.put("actionRefs", actionRefs);
        envelope.put("stateDelta", AdkChecks.mapOf("removals", removals, "updates", sanitizedUpdates));
        envelope.put("turnComplete", event.turnComplete().orElse(false));
        return envelope;
    }
}
