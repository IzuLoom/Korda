package io.github.izuloom.korda.device.fixture;

import io.github.izuloom.korda.device.Ack;
import io.github.izuloom.korda.device.CallOptions;
import io.github.izuloom.korda.device.CancelAck;
import io.github.izuloom.korda.device.CancelState;
import io.github.izuloom.korda.device.Capability;
import io.github.izuloom.korda.device.CatalogChange;
import io.github.izuloom.korda.device.CatalogPage;
import io.github.izuloom.korda.device.ConnectionRegistry;
import io.github.izuloom.korda.device.Decision;
import io.github.izuloom.korda.device.DeviceAuthenticator;
import io.github.izuloom.korda.device.DeviceAuthorizer;
import io.github.izuloom.korda.device.DeviceException;
import io.github.izuloom.korda.device.Dispatch;
import io.github.izuloom.korda.device.DispatchJournal;
import io.github.izuloom.korda.device.DispatchResult;
import io.github.izuloom.korda.device.Endpoint;
import io.github.izuloom.korda.device.Evidence;
import io.github.izuloom.korda.device.GatewayRelay;
import io.github.izuloom.korda.device.Lease;
import io.github.izuloom.korda.device.Manifest;
import io.github.izuloom.korda.device.Principal;
import io.github.izuloom.korda.device.Problem;
import io.github.izuloom.korda.device.Progress;
import io.github.izuloom.korda.device.Receipt;
import io.github.izuloom.korda.device.ReceiptInbox;
import io.github.izuloom.korda.device.ReceiptReplay;
import io.github.izuloom.korda.device.Reservation;
import io.github.izuloom.korda.device.RouteResolver;
import io.github.izuloom.korda.device.Selection;
import io.github.izuloom.korda.device.ServiceCatalog;
import io.github.izuloom.korda.device.TransferBroker;
import io.github.izuloom.korda.device.TransferOffer;
import io.github.izuloom.korda.device.Verdict;
import io.github.izuloom.korda.device.internal.ControlRules;
import io.github.izuloom.korda.device.internal.CursorRules;
import io.github.izuloom.korda.device.internal.FieldLimits;
import io.github.izuloom.korda.device.internal.GrantRules;
import io.github.izuloom.korda.device.internal.IntentDigest;
import io.github.izuloom.korda.device.internal.LeaseRules;
import io.github.izuloom.korda.device.internal.ProofGuard;
import io.github.izuloom.korda.device.internal.ReceiptRules;
import io.github.izuloom.korda.device.internal.ReservationRules;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiPredicate;

/**
 * Pure-JDK, test-only in-memory authoritative host fixture implementing all DEV-C01 SPIs with
 * serialized transactions, deterministic fake clock, atomic quota tracking, catalog snapshot cuts
 * and fault injection.
 */
public final class InMemoryAuthority
        implements DeviceAuthenticator,
                DeviceAuthorizer,
                ConnectionRegistry,
                ServiceCatalog,
                RouteResolver,
                DispatchJournal,
                ReceiptInbox,
                ReceiptReplay,
                TransferBroker {

    private final Object lock = new Object();
    private final TestClock clock;

    private final Map<String, byte[]> registeredCredentials = new HashMap<>();
    private final Map<String, Principal> credentialPrincipals = new HashMap<>();
    private final Map<String, GrantBinding> grants = new HashMap<>();
    private final Map<String, Long> revocationFences = new HashMap<>();
    private final Map<String, OwnerRow> owners = new HashMap<>();
    private final Map<String, Long> epochCounters = new HashMap<>();
    private final Map<String, PublishedEntry> published = new HashMap<>();
    private final Map<String, Long> catalogHigh = new HashMap<>();
    private final Map<String, List<CatalogDeltaRow>> catalogDeltas = new HashMap<>();
    private final Map<String, CursorState> cursors = new HashMap<>();
    private final List<WatchSubscription> activeWatches = new ArrayList<>();
    private final Map<String, DispatchRow> dispatches = new HashMap<>();
    private final Map<String, DeliveryRow> deliveriesByKey = new HashMap<>();
    private final Map<String, DeliveryRow> deliveriesByWorkerReq = new HashMap<>();
    private final Map<String, StreamInboxState> inboxStreams = new HashMap<>();
    private final Map<String, Receipt> inboxByReceiptId = new HashMap<>();
    private final Map<String, OutboxStreamState> replayOutbox = new HashMap<>();
    private final Map<String, TransferRow> transfers = new HashMap<>();

    private final AtomicLong tokenSeq = new AtomicLong(1L);
    private final AtomicLong decisionSeq = new AtomicLong(1L);
    private final AtomicInteger activeQuotaCount = new AtomicInteger(0);
    private final AtomicInteger insertCount = new AtomicInteger(0);
    private final AtomicInteger consumeWinCount = new AtomicInteger(0);

    private String policyVersion = "pol-1";
    private Verdict invokeVerdict = Verdict.ALLOW;
    private Verdict cancelVerdict = Verdict.ALLOW;
    private long decisionTtlMs = 30_000L;
    private boolean authorityUnavailable;
    private boolean workerOnlyAuthorizer;
    private boolean storageFull;
    private boolean serializationRollback;
    private boolean ambiguousCommit;
    private boolean receiptReplayEnabled = true;
    private boolean transferBrokerEnabled = true;
    private boolean refreshAvailable = true;
    private boolean autoPolicyAllowed = true;
    private BiPredicate<Principal, Endpoint> visibilityRule = (p, ep) -> true;
    private BiPredicate<Principal, Capability> capabilityPolicy = (p, cap) -> true;
    private final Set<String> hiddenEndpoints = new HashSet<>();
    private final Set<String> authorizedReceiptStreams = new HashSet<>();
    private long deltaRetentionFloorOffset;

    /**
     * Creates an isolated test authority backed by {@code clock}.
     *
     * @param clock deterministic test clock
     */
    public InMemoryAuthority(TestClock clock) {
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * Registers a synthetic transport credential mapped to {@code principal}.
     *
     * @param transportId expected transport identifier
     * @param secret credential bytes copied into authority storage
     * @param principal verified principal issued upon authentication
     */
    public void registerCredential(String transportId, byte[] secret, Principal principal) {
        synchronized (lock) {
            registeredCredentials.put(transportId, secret.clone());
            credentialPrincipals.put(transportId, principal);
            revocationFences.putIfAbsent(principalKey(principal.tenant(), principal.subject()),
                    principal.revocationVersion());
        }
    }

    /**
     * Registers an authorized opaque grant reference bound to principal, target and capability.
     *
     * @param grantRef opaque grant reference
     * @param principal bound principal
     * @param target bound target endpoint
     * @param method bound capability
     */
    public void registerGrant(String grantRef, Principal principal, Endpoint target, Capability method) {
        synchronized (lock) {
            grants.put(grantRef, new GrantBinding(principal, target, method, false));
            revocationFences.putIfAbsent(principalKey(principal.tenant(), principal.subject()),
                    principal.revocationVersion());
        }
    }

    /**
     * Authorizes a receipt stream identifier for inbox operations.
     *
     * @param streamId stream identifier
     */
    public void authorizeReceiptStream(String streamId) {
        synchronized (lock) {
            authorizedReceiptStreams.add(streamId);
        }
    }

    /**
     * Adds an outbound pending receipt to the connector host's {@link ReceiptReplay} outbox.
     *
     * @param instance connector endpoint
     * @param receipt immutable pending receipt
     */
    public void seedOutboxReceipt(Endpoint instance, Receipt receipt) {
        synchronized (lock) {
            String key = outboxKey(instance, receipt.streamId());
            OutboxStreamState state = replayOutbox.computeIfAbsent(key, k -> new OutboxStreamState(receipt.streamId()));
            state.rows.put(receipt.seq(), receipt);
        }
    }

    /**
     * Sets confirmed and offered outbox watermarks for a stream in {@link ReceiptReplay}.
     *
     * @param instance connector endpoint
     * @param streamId stream identifier
     * @param confirmedThrough last confirmed contiguous position
     * @param highestOffered durable highest offered sequence
     */
    public void setOutboxWatermark(Endpoint instance, String streamId, long confirmedThrough, long highestOffered) {
        synchronized (lock) {
            OutboxStreamState state = replayOutbox.computeIfAbsent(
                    outboxKey(instance, streamId), k -> new OutboxStreamState(streamId));
            state.confirmedThrough = confirmedThrough;
            state.highestOffered = highestOffered;
        }
    }

    /**
     * Returns the confirmed outbox watermark for a stream in {@link ReceiptReplay}.
     *
     * @param instance connector endpoint
     * @param streamId stream identifier
     * @return confirmed contiguous position
     */
    public long outboxConfirmedThrough(Endpoint instance, String streamId) {
        synchronized (lock) {
            OutboxStreamState state = replayOutbox.get(outboxKey(instance, streamId));
            return state == null ? 0L : state.confirmedThrough;
        }
    }

    /**
     * Pre-seeds an endpoint's durable epoch counter (for testing rollover or {@link Long#MAX_VALUE}
     * exhaustion).
     *
     * @param tenant tenant identifier
     * @param instance endpoint identity
     * @param epoch durable counter value
     */
    public void setEpochCounter(String tenant, Endpoint instance, long epoch) {
        synchronized (lock) {
            epochCounters.put(endpointKey(tenant, instance), epoch);
        }
    }

    /**
     * Updates the active policy version (invalidating prior decisions and catalog cursors).
     *
     * @param newPolicyVersion new plain policy identifier
     */
    public void setPolicyVersion(String newPolicyVersion) {
        synchronized (lock) {
            this.policyVersion = FieldLimits.requirePlainId(newPolicyVersion, "newPolicyVersion");
            notifyWatchesOnPolicyChange();
        }
    }

    /**
     * Sets the policy verdict returned by {@link #decide}.
     *
     * @param verdict verdict to return
     */
    public void setInvokeVerdict(Verdict verdict) {
        synchronized (lock) {
            this.invokeVerdict = Objects.requireNonNull(verdict, "verdict");
        }
    }

    /**
     * Sets the policy verdict returned by {@link #decideCancellation}.
     *
     * @param verdict cancellation verdict to return
     */
    public void setCancelVerdict(Verdict verdict) {
        synchronized (lock) {
            this.cancelVerdict = Objects.requireNonNull(verdict, "verdict");
        }
    }

    /**
     * Configures whether the authority simulates an outage.
     *
     * @param unavailable {@code true} to fail authority operations
     */
    public void setAuthorityUnavailable(boolean unavailable) {
        synchronized (lock) {
            this.authorityUnavailable = unavailable;
        }
    }

    /**
     * Configures whether this authorizer operates in worker-only mode (rejecting
     * {@link #issueDownstream}).
     *
     * @param workerOnly {@code true} for worker-only mode
     */
    public void setWorkerOnlyAuthorizer(boolean workerOnly) {
        synchronized (lock) {
            this.workerOnlyAuthorizer = workerOnly;
        }
    }

    /**
     * Configures simulated storage-full, serialization-rollback or ambiguous-commit faults.
     *
     * @param storageFull whether writes reject with {@code BUSY}
     * @param serializationRollback whether writes reject as rollback failure
     * @param ambiguousCommit whether writes commit yet surface {@code UNKNOWN}
     */
    public void setStorageFaults(boolean storageFull, boolean serializationRollback, boolean ambiguousCommit) {
        synchronized (lock) {
            this.storageFull = storageFull;
            this.serializationRollback = serializationRollback;
            this.ambiguousCommit = ambiguousCommit;
        }
    }

    /**
     * Configures whether {@link ReceiptReplay} is enabled on this host.
     *
     * @param enabled {@code false} for a host without receipt capability
     */
    public void setReceiptReplayEnabled(boolean enabled) {
        synchronized (lock) {
            this.receiptReplayEnabled = enabled;
        }
    }

    /**
     * Configures whether {@link TransferBroker} is enabled on this host.
     *
     * @param enabled {@code false} to reject authorized transfer offers with {@code UNSUPPORTED}
     */
    public void setTransferBrokerEnabled(boolean enabled) {
        synchronized (lock) {
            this.transferBrokerEnabled = enabled;
        }
    }

    /**
     * Configures whether out-of-band host snapshot refresh succeeds in {@link #reconcile}.
     *
     * @param available {@code false} to fail refresh with {@code RESYNC_REQUIRED}
     */
    public void setRefreshAvailable(boolean available) {
        synchronized (lock) {
            this.refreshAvailable = available;
        }
    }

    /**
     * Configures whether {@link Selection.Mode#AUTO} routing is permitted by host policy.
     *
     * @param allowed {@code true} if AUTO selection is permitted
     */
    public void setAutoPolicyAllowed(boolean allowed) {
        synchronized (lock) {
            this.autoPolicyAllowed = allowed;
        }
    }

    /**
     * Marks an endpoint hidden from discovery and route resolution.
     *
     * @param instance endpoint to hide
     */
    public void hideEndpoint(Endpoint instance) {
        synchronized (lock) {
            hiddenEndpoints.add(endpointKey("", instance));
        }
    }

    /**
     * Configures a custom visibility predicate for catalog discovery and watches.
     *
     * @param rule predicate deciding whether a principal may observe an endpoint
     */
    public void setVisibilityRule(BiPredicate<Principal, Endpoint> rule) {
        synchronized (lock) {
            this.visibilityRule = Objects.requireNonNull(rule, "rule");
        }
    }

    /**
     * Configures a custom capability authorization predicate.
     *
     * @param policy predicate deciding whether a principal may invoke a capability
     */
    public void setCapabilityPolicy(BiPredicate<Principal, Capability> policy) {
        synchronized (lock) {
            this.capabilityPolicy = Objects.requireNonNull(policy, "policy");
        }
    }

    /**
     * Simulates delta retention compaction below {@code offsetFloor} so older watch cursors fail
     * with {@code RESYNC_REQUIRED}.
     *
     * @param offsetFloor minimum retained catalog delta offset
     */
    public void pruneCatalogDeltasBefore(long offsetFloor) {
        synchronized (lock) {
            this.deltaRetentionFloorOffset = offsetFloor;
        }
    }

    /**
     * Simulates a worker crash after consuming a reservation without committing a terminal result,
     * fencing the row as {@code UNKNOWN}.
     *
     * @param reservationKey 64-hex reservation key
     */
    public void simulateCrashAfterConsume(String reservationKey) {
        synchronized (lock) {
            DispatchRow row = dispatches.get(reservationKey);
            if (row != null && row.state == Reservation.State.IN_FLIGHT) {
                row.unresolvedUnknown = true;
            }
        }
    }

    /**
     * Returns the current active durable dispatch quota count.
     *
     * @return live active quota count
     */
    public int activeQuotaCount() {
        return activeQuotaCount.get();
    }

    /**
     * Returns the total number of distinct dispatch rows inserted.
     *
     * @return total dispatch insert count
     */
    public int totalDispatchInserts() {
        return insertCount.get();
    }

    /**
     * Returns the total number of winning {@link #consume} transitions.
     *
     * @return total consume winner count
     */
    public int totalConsumeWinners() {
        return consumeWinCount.get();
    }

    /**
     * Returns whether a reservation row has been quarantined due to conflicting completion.
     *
     * @param reservationKey 64-hex reservation key
     * @return {@code true} if quarantined
     */
    public boolean isDispatchQuarantined(String reservationKey) {
        synchronized (lock) {
            DispatchRow row = dispatches.get(reservationKey);
            return row != null && row.quarantined;
        }
    }

    /**
     * Returns the number of active live watch subscriptions registered on this authority.
     *
     * @return active watch count
     */
    public int activeWatchCount() {
        synchronized (lock) {
            return activeWatches.size();
        }
    }

    /**
     * Returns whether a receipt stream has been quarantined in the in-memory inbox.
     *
     * @param streamId stream identifier
     * @return {@code true} if quarantined
     */
    public boolean isInboxQuarantined(String streamId) {
        synchronized (lock) {
            StreamInboxState st = inboxStreams.get(streamId);
            return st != null && st.quarantined;
        }
    }

    /**
     * Authenticates borrowed handshake {@link Evidence}.
     *
     * @param evidence handshake proof borrowed until settlement
     * @return stage resolving to the verified principal or failing with {@code ACCESS_DENIED}
     */
    @Override
    public CompletionStage<Principal> authenticate(Evidence evidence) {
        Objects.requireNonNull(evidence, "evidence");
        byte[] presented;
        try {
            presented = evidence.credential();
        } catch (IllegalStateException ex) {
            return CompletableFuture.failedFuture(ProofGuard.accessDenied("Evidence closed", "auth-trace"));
        }
        try {
            synchronized (lock) {
                if (authorityUnavailable) {
                    return failedBusy("Authority unavailable", "auth-trace");
                }
                byte[] expected = registeredCredentials.get(evidence.transportId());
                Principal principal = credentialPrincipals.get(evidence.transportId());
                if (expected == null || principal == null || !Arrays.equals(expected, presented)) {
                    return CompletableFuture.failedFuture(
                            ProofGuard.accessDenied("Invalid transport credentials", "auth-trace"));
                }
                long fence = revocationFences.getOrDefault(
                        principalKey(principal.tenant(), principal.subject()), 0L);
                if (principal.revocationVersion() < fence || clock.wallMs() >= principal.validUntilMs()) {
                    return CompletableFuture.failedFuture(
                            ProofGuard.accessDenied("Principal revoked or expired", "auth-trace"));
                }
                return CompletableFuture.completedFuture(principal);
            }
        } finally {
            ProofGuard.erase(presented);
        }
    }

    /**
     * Resolves an opaque grant reference against the exact endpoint and capability.
     *
     * @param grantRef opaque grant reference
     * @param target resolved target endpoint
     * @param method exact capability descriptor
     * @return stage resolving to the bound verified principal or failing with {@code ACCESS_DENIED}
     */
    @Override
    public CompletionStage<Principal> resolve(String grantRef, Endpoint target, Capability method) {
        FieldLimits.requirePlainId(grantRef, "grantRef");
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(method, "method");
        synchronized (lock) {
            if (authorityUnavailable) {
                return failedBusy("Authority unavailable", "resolve-trace");
            }
            GrantBinding binding = grants.get(grantRef);
            if (binding == null || !binding.target.equals(target) || !binding.method.equals(method)) {
                return CompletableFuture.failedFuture(
                        ProofGuard.accessDenied("Grant mismatch or unknown", "resolve-trace"));
            }
            Principal p = binding.principal;
            long fence = revocationFences.getOrDefault(principalKey(p.tenant(), p.subject()), 0L);
            if (p.revocationVersion() < fence || clock.wallMs() >= p.validUntilMs()) {
                return CompletableFuture.failedFuture(
                        ProofGuard.accessDenied("Grant principal revoked or expired", "resolve-trace"));
            }
            return CompletableFuture.completedFuture(p);
        }
    }

    /**
     * Atomically advances the principal's revocation fence, invalidates matching leases and
     * terminates active watchers. Repeated revocation of the same revision has one effect.
     *
     * @param principal principal to revoke
     * @return stage completing with {@code null}
     */
    @Override
    public CompletionStage<Void> revoke(Principal principal) {
        Objects.requireNonNull(principal, "principal");
        synchronized (lock) {
            String key = principalKey(principal.tenant(), principal.subject());
            long current = revocationFences.getOrDefault(key, 0L);
            if (principal.revocationVersion() >= current) {
                revocationFences.put(key, principal.revocationVersion() + 1L);
                // Invalidate matching leases owned by this subject/tenant.
                for (OwnerRow row : owners.values()) {
                    if (row.active != null && row.tenant.equals(principal.tenant())
                            && principal.subject().equals(row.ownerSubject)) {
                        row.active = null;
                    }
                }
                notifyWatchesOnRevocation(principal.tenant(), principal.subject());
            }
            return CompletableFuture.completedFuture(null);
        }
    }

    /**
     * Evaluates policy for an invocation under current policy, revocation and capability rules.
     *
     * @param principal verified principal
     * @param method exact capability
     * @param target resolved target endpoint
     * @param options invocation options
     * @param digest 64-hex dispatch digest
     * @return stage resolving to a {@link Decision}
     */
    @Override
    public CompletionStage<Decision> decide(
            Principal principal, Capability method, Endpoint target, CallOptions options, String digest) {
        Objects.requireNonNull(principal, "principal");
        Objects.requireNonNull(method, "method");
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(options, "options");
        FieldLimits.requireSha256Hex(digest, "digest");
        synchronized (lock) {
            if (authorityUnavailable) {
                return failedBusy("Authority unavailable", options.traceId());
            }
            long now = clock.wallMs();
            long fence = revocationFences.getOrDefault(
                    principalKey(principal.tenant(), principal.subject()), 0L);
            Verdict verdict = invokeVerdict;
            if (principal.revocationVersion() < fence
                    || now >= principal.validUntilMs()
                    || now >= options.deadlineMs()
                    || !capabilityPolicy.test(principal, method)
                    || isHidden(principal, target)) {
                verdict = Verdict.DENY;
            }
            GrantBinding grant = grants.get(options.grantRef());
            if (grant == null || !grant.target.equals(target) || !grant.method.equals(method)
                    || !grant.principal.tenant().equals(principal.tenant())
                    || !grant.principal.subject().equals(principal.subject())) {
                verdict = Verdict.DENY;
            }
            long expiresMs = now + decisionTtlMs;
            String ref = "dec-" + decisionSeq.getAndIncrement();
            return CompletableFuture.completedFuture(new Decision(verdict, policyVersion, expiresMs, ref));
        }
    }

    /**
     * Gateway-only atomic downstream grant issuance and worker delivery binding.
     *
     * @param original upstream dispatch
     * @param owner active target owner lease
     * @param reservation unconsumed {@code NEW} reservation
     * @param decision allowed invoke policy decision
     * @param downstreamRequestId distinct owner-generated attempt ID
     * @return stage resolving to attenuated downstream {@link CallOptions}
     */
    @Override
    public CompletionStage<CallOptions> issueDownstream(
            Dispatch original,
            Lease owner,
            Reservation reservation,
            Decision decision,
            String downstreamRequestId) {
        Objects.requireNonNull(original, "original");
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(reservation, "reservation");
        Objects.requireNonNull(decision, "decision");
        FieldLimits.requirePlainId(downstreamRequestId, "downstreamRequestId");
        String traceId = original.options().traceId();
        synchronized (lock) {
            if (workerOnlyAuthorizer) {
                return CompletableFuture.failedFuture(ProofGuard.workerIssuanceDenied(traceId));
            }
            if (authorityUnavailable) {
                return failedBusy("Authority unavailable", traceId);
            }
            if (downstreamRequestId.equals(original.options().requestId())) {
                return CompletableFuture.failedFuture(
                        ProofGuard.accessDenied("Downstream requestId must be distinct", traceId));
            }
            if (reservation.state() != Reservation.State.NEW) {
                return CompletableFuture.failedFuture(
                        ProofGuard.accessDenied("Reservation must be NEW for downstream issuance", traceId));
            }
            long now = clock.wallMs();
            long fence = revocationFences.getOrDefault(
                    principalKey(original.caller().tenant(), original.caller().subject()), 0L);
            try {
                GrantRules.requireAdmissible(
                        original.caller(), fence, policyVersion, owner, decision, original.options(), now);
            } catch (DeviceException ex) {
                return CompletableFuture.failedFuture(ex);
            }
            OwnerRow ownerRow = owners.get(endpointKey(original.caller().tenant(), original.target()));
            if (ownerRow == null || !LeaseRules.isActiveOwner(ownerRow.active, owner, now)) {
                return CompletableFuture.failedFuture(new DeviceException(new Problem(
                        "STALE_ROUTE", "Owner lease does not match current active lease",
                        true, FieldLimits.DEFAULT_RETRY_AFTER_MS, traceId)));
            }
            DispatchRow row = dispatches.get(reservation.key());
            if (row == null
                    || row.state != Reservation.State.NEW
                    || !row.digest.equals(original.digest())
                    || !row.digest.equals(reservation.digest())
                    || row.epoch != owner.epoch()
                    || !row.target.equals(original.target())
                    || !row.method.equals(original.method())) {
                return CompletableFuture.failedFuture(
                        ProofGuard.accessDenied("Reservation binding mismatch", traceId));
            }
            DeliveryRow existing = deliveriesByKey.get(reservation.key());
            if (existing != null) {
                return CompletableFuture.failedFuture(
                        ProofGuard.accessDenied("Downstream delivery already issued for reservation", traceId));
            }
            long effectiveDeadline = GrantRules.effectiveDeadlineMs(
                    now, original.options(), original.caller(), decision, owner);
            String downstreamGrant = "dg-" + tokenSeq.getAndIncrement();
            CallOptions downstreamOptions = new CallOptions(
                    downstreamRequestId,
                    original.options().idempotencyKey(),
                    effectiveDeadline,
                    original.options().traceId(),
                    downstreamGrant);
            GrantRules.verifyDownstreamPostconditions(original, downstreamOptions, downstreamRequestId, effectiveDeadline);
            grants.put(downstreamGrant, new GrantBinding(
                    original.caller(), original.target(), original.method(), true));
            DeliveryRow delivery = new DeliveryRow(
                    reservation.key(),
                    original.digest(),
                    original.target(),
                    owner,
                    original.options().requestId(),
                    downstreamRequestId,
                    downstreamGrant,
                    decision.decisionRef());
            deliveriesByKey.put(reservation.key(), delivery);
            deliveriesByWorkerReq.put(downstreamRequestId, delivery);
            row.workerRequestId = downstreamRequestId;
            return CompletableFuture.completedFuture(downstreamOptions);
        }
    }

    /**
     * Evaluates independent {@code CANCEL} permission under current revocation and policy rules.
     *
     * @param original immutable dispatch for the active enforcement hop
     * @param reason safe cancellation reason identifier
     * @return stage resolving to a cancellation {@link Decision}
     */
    @Override
    public CompletionStage<Decision> decideCancellation(Dispatch original, String reason) {
        try {
            ProofGuard.requireCancellable(original, reason);
        } catch (DeviceException ex) {
            return CompletableFuture.failedFuture(ex);
        }
        synchronized (lock) {
            if (authorityUnavailable) {
                return failedBusy("Authority unavailable", original.options().traceId());
            }
            long now = clock.wallMs();
            Principal p = original.caller();
            long fence = revocationFences.getOrDefault(principalKey(p.tenant(), p.subject()), 0L);
            Verdict verdict = cancelVerdict;
            if (p.revocationVersion() < fence || now >= p.validUntilMs()) {
                verdict = Verdict.DENY;
            }
            String ref = "cdec-" + decisionSeq.getAndIncrement();
            return CompletableFuture.completedFuture(new Decision(verdict, policyVersion, now + decisionTtlMs, ref));
        }
    }

    /**
     * Atomically increments the durable epoch counter and installs a new owner lease.
     *
     * @param tenant tenant identifier
     * @param instance endpoint claiming ownership
     * @param node owner node identifier
     * @param connectionId connection identifier
     * @param ttlMs positive TTL in {@code 1..30000}
     * @return stage resolving to the new {@link Lease}
     */
    @Override
    public CompletionStage<Lease> claim(
            String tenant, Endpoint instance, String node, String connectionId, long ttlMs) {
        FieldLimits.requirePlainId(tenant, "tenant");
        Objects.requireNonNull(instance, "instance");
        FieldLimits.requirePlainId(node, "node");
        FieldLimits.requirePlainId(connectionId, "connectionId");
        LeaseRules.requireValidTtlMs(ttlMs);
        synchronized (lock) {
            if (authorityUnavailable) {
                return failedBusy("Authority unavailable", "claim-trace");
            }
            String key = endpointKey(tenant, instance);
            long prev = epochCounters.getOrDefault(key, 0L);
            long nextEpoch;
            try {
                nextEpoch = LeaseRules.nextEpoch(prev, "claim-trace");
            } catch (DeviceException ex) {
                return CompletableFuture.failedFuture(ex);
            }
            long expiresMs = LeaseRules.computeExpiresMs(clock.wallMs(), ttlMs);
            Lease lease = new Lease(instance, node, connectionId, nextEpoch, expiresMs);
            epochCounters.put(key, nextEpoch);
            OwnerRow row = owners.computeIfAbsent(key, k -> new OwnerRow(tenant, instance));
            row.active = lease;
            // New claim clears previous visibility until explicit publish under the new epoch.
            published.remove(key);
            return CompletableFuture.completedFuture(lease);
        }
    }

    /**
     * Conditionally renews an active lease matching the exact owner tuple.
     *
     * @param tenant tenant identifier
     * @param observed currently held lease
     * @param ttlMs positive renewal TTL in {@code 1..30000}
     * @return stage resolving to renewed {@link Lease}
     */
    @Override
    public CompletionStage<Lease> renew(String tenant, Lease observed, long ttlMs) {
        FieldLimits.requirePlainId(tenant, "tenant");
        Objects.requireNonNull(observed, "observed");
        LeaseRules.requireValidTtlMs(ttlMs);
        synchronized (lock) {
            if (authorityUnavailable) {
                return failedBusy("Authority unavailable", "renew-trace");
            }
            String key = endpointKey(tenant, observed.instance());
            OwnerRow row = owners.get(key);
            if (row == null || !LeaseRules.isActiveOwner(row.active, observed, clock.wallMs())) {
                return CompletableFuture.failedFuture(new DeviceException(new Problem(
                        "STALE_ROUTE", "Lease is no longer the active unexpired owner",
                        true, FieldLimits.DEFAULT_RETRY_AFTER_MS, "renew-trace")));
            }
            Lease renewed = LeaseRules.renewLease(row.active, clock.wallMs(), ttlMs);
            row.active = renewed;
            return CompletableFuture.completedFuture(renewed);
        }
    }

    /**
     * Looks up the active unexpired owner lease for {@code (tenant, instance)}.
     *
     * @param tenant tenant identifier
     * @param instance endpoint to look up
     * @return stage resolving to the live lease if present and unexpired, else empty
     */
    @Override
    public CompletionStage<Optional<Lease>> ownerOf(String tenant, Endpoint instance) {
        FieldLimits.requirePlainId(tenant, "tenant");
        Objects.requireNonNull(instance, "instance");
        synchronized (lock) {
            if (authorityUnavailable) {
                return failedBusy("Authority unavailable", "owner-trace");
            }
            OwnerRow row = owners.get(endpointKey(tenant, instance));
            if (row == null || row.active == null || !LeaseRules.isLive(row.active, clock.wallMs())) {
                return CompletableFuture.completedFuture(Optional.empty());
            }
            return CompletableFuture.completedFuture(Optional.of(row.active));
        }
    }

    /**
     * Conditionally releases ownership only if {@code observed} matches the current active tuple.
     *
     * @param tenant tenant identifier
     * @param observed lease requesting release
     * @return stage resolving to {@code true} only if that exact active lease was removed
     */
    @Override
    public CompletionStage<Boolean> releaseIfOwner(String tenant, Lease observed) {
        FieldLimits.requirePlainId(tenant, "tenant");
        Objects.requireNonNull(observed, "observed");
        synchronized (lock) {
            if (authorityUnavailable) {
                return failedBusy("Authority unavailable", "release-trace");
            }
            String key = endpointKey(tenant, observed.instance());
            OwnerRow row = owners.get(key);
            if (row == null || !LeaseRules.matchesOwnerTuple(row.active, observed)) {
                return CompletableFuture.completedFuture(false);
            }
            row.active = null;
            return CompletableFuture.completedFuture(true);
        }
    }

    /**
     * Publishes an approved manifest under the active owner lease, recording an ordered catalog
     * delta and notifying active watchers.
     *
     * @param owner endpoint owner principal
     * @param lease active ownership lease
     * @param approved approved manifest
     * @return stage completing with {@code null}
     */
    @Override
    public CompletionStage<Void> publish(Principal owner, Lease lease, Manifest approved) {
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(lease, "lease");
        Objects.requireNonNull(approved, "approved");
        synchronized (lock) {
            if (authorityUnavailable) {
                return failedBusy("Authority unavailable", "pub-trace");
            }
            if (!lease.instance().equals(approved.instance())) {
                return CompletableFuture.failedFuture(
                        ProofGuard.accessDenied("Manifest endpoint mismatches lease", "pub-trace"));
            }
            long now = clock.wallMs();
            long fence = revocationFences.getOrDefault(
                    principalKey(owner.tenant(), owner.subject()), 0L);
            if (owner.revocationVersion() < fence || now >= owner.validUntilMs()) {
                return CompletableFuture.failedFuture(
                        ProofGuard.accessDenied("Owner principal revoked or expired", "pub-trace"));
            }
            String key = endpointKey(owner.tenant(), lease.instance());
            OwnerRow row = owners.get(key);
            if (row == null || !LeaseRules.isActiveOwner(row.active, lease, now)) {
                return CompletableFuture.failedFuture(new DeviceException(new Problem(
                        "STALE_ROUTE", "Publish lease is not the active owner",
                        true, FieldLimits.DEFAULT_RETRY_AFTER_MS, "pub-trace")));
            }
            row.ownerSubject = owner.subject();
            PublishedEntry existing = published.get(key);
            if (existing != null
                    && LeaseRules.matchesOwnerTuple(existing.lease, lease)
                    && existing.manifest.equals(approved)) {
                return CompletableFuture.completedFuture(null);
            }
            Manifest before = existing == null ? null : existing.manifest;
            published.put(key, new PublishedEntry(owner, lease, approved));
            long offset = appendCatalogDelta(owner.tenant(), lease.instance(), lease.epoch(), before, approved);
            dispatchWatchDelta(owner.tenant(), offset, lease.instance(), before, approved);
            return CompletableFuture.completedFuture(null);
        }
    }

    /**
     * Discovers an immutable authorized catalog page with strictly ordered manifests and either a
     * pagination {@code next} cursor or a terminal {@code watchCursor}.
     *
     * @param caller discovering principal
     * @param service dotted service name
     * @param after optional previous page cursor
     * @param limit inclusive page size in {@code 1..100}
     * @return stage resolving to a {@link CatalogPage}
     */
    @Override
    public CompletionStage<CatalogPage> discover(
            Principal caller, String service, Optional<String> after, int limit) {
        Objects.requireNonNull(caller, "caller");
        FieldLimits.requireDottedId(service, "service");
        Objects.requireNonNull(after, "after");
        CursorRules.requireDiscoverLimit(limit);
        synchronized (lock) {
            if (authorityUnavailable) {
                return failedBusy("Authority unavailable", "disc-trace");
            }
            long now = clock.wallMs();
            long fence = revocationFences.getOrDefault(
                    principalKey(caller.tenant(), caller.subject()), 0L);
            if (caller.revocationVersion() < fence || now >= caller.validUntilMs()) {
                return CompletableFuture.failedFuture(
                        ProofGuard.accessDenied("Caller revoked or expired", "disc-trace"));
            }
            List<Manifest> snapshot;
            long cutHigh;
            long cutMs;
            int offset;
            if (after.isEmpty()) {
                cutHigh = catalogHigh.getOrDefault(caller.tenant(), 0L);
                cutMs = now;
                snapshot = materializeVisibleSnapshot(caller, service, now);
                offset = 0;
            } else {
                CursorState cs = cursors.get(after.get());
                if (cs == null
                        || cs.kind != CursorKind.PAGE
                        || !cs.tenant.equals(caller.tenant())
                        || !cs.subject.equals(caller.subject())
                        || !cs.service.equals(service)
                        || !cs.policyVersion.equals(policyVersion)
                        || cs.revocationVersion < fence
                        || CursorRules.isCursorExpired(cs.cutMs, now)) {
                    return CompletableFuture.failedFuture(
                            CursorRules.resyncRequired("Catalog page cursor invalidated", "disc-trace"));
                }
                snapshot = cs.snapshot;
                cutHigh = cs.cutHigh;
                cutMs = cs.cutMs;
                offset = cs.nextOrdinal;
                // Revalidate remaining entries are still visible and unchanged.
                for (int i = offset; i < snapshot.size(); i++) {
                    Manifest planned = snapshot.get(i);
                    PublishedEntry live = published.get(endpointKey(caller.tenant(), planned.instance()));
                    if (live == null
                            || !LeaseRules.isLive(live.lease, now)
                            || isHidden(caller, planned.instance())) {
                        return CompletableFuture.failedFuture(
                                CursorRules.resyncRequired("Catalog snapshot invalidated", "disc-trace"));
                    }
                    Manifest filteredLive = CursorRules.filterManifestForService(live.manifest, service);
                    if (!planned.equals(filteredLive)) {
                        return CompletableFuture.failedFuture(
                                CursorRules.resyncRequired("Catalog manifest changed during paging", "disc-trace"));
                    }
                }
            }
            int end = Math.min(offset + limit, snapshot.size());
            List<Manifest> pageEntries = List.copyOf(snapshot.subList(offset, end));
            if (end < snapshot.size()) {
                String nextToken = "pg-" + tokenSeq.getAndIncrement();
                cursors.put(nextToken, new CursorState(
                        CursorKind.PAGE,
                        caller.tenant(),
                        caller.subject(),
                        service,
                        policyVersion,
                        caller.revocationVersion(),
                        cutHigh,
                        cutMs,
                        snapshot,
                        end));
                return CompletableFuture.completedFuture(
                        new CatalogPage(pageEntries, Optional.of(nextToken), Optional.empty()));
            }
            String watchToken = "wt-" + tokenSeq.getAndIncrement();
            cursors.put(watchToken, new CursorState(
                    CursorKind.WATCH,
                    caller.tenant(),
                    caller.subject(),
                    service,
                    policyVersion,
                    caller.revocationVersion(),
                    cutHigh,
                    cutMs,
                    snapshot,
                    snapshot.size()));
            return CompletableFuture.completedFuture(
                    new CatalogPage(pageEntries, Optional.empty(), Optional.of(watchToken)));
        }
    }

    /**
     * Subscribes to ordered visible catalog changes starting strictly after the terminal
     * {@code watchCursor}'s snapshot cut.
     *
     * @param caller watching principal
     * @param cursor terminal {@code watchCursor}
     * @return reactive publisher of {@link CatalogChange}
     */
    @Override
    public Flow.Publisher<CatalogChange> watch(Principal caller, String cursor) {
        Objects.requireNonNull(caller, "caller");
        FieldLimits.requirePlainId(cursor, "cursor");
        return subscriber -> {
            Objects.requireNonNull(subscriber, "subscriber");
            WatchSubscription sub;
            synchronized (lock) {
                long now = clock.wallMs();
                long fence = revocationFences.getOrDefault(
                        principalKey(caller.tenant(), caller.subject()), 0L);
                CursorState cs = cursors.get(cursor);
                if (cs == null
                        || cs.kind != CursorKind.WATCH
                        || !cs.tenant.equals(caller.tenant())
                        || !cs.subject.equals(caller.subject())
                        || !cs.policyVersion.equals(policyVersion)
                        || caller.revocationVersion() < fence
                        || cs.revocationVersion < fence
                        || now >= caller.validUntilMs()
                        || CursorRules.isCursorExpired(cs.cutMs, now)
                        || cs.cutHigh < deltaRetentionFloorOffset) {
                    sub = new WatchSubscription(subscriber, caller, cs,
                            CursorRules.resyncRequired("Catalog watch cursor invalid or expired", "watch-trace"));
                } else {
                    sub = new WatchSubscription(subscriber, caller, cs, null);
                    // Catch up any deltas committed strictly after cs.cutHigh before subscribing.
                    List<CatalogDeltaRow> deltas = catalogDeltas.getOrDefault(cs.tenant, List.of());
                    for (CatalogDeltaRow delta : deltas) {
                        if (delta.offset > cs.cutHigh) {
                            sub.enqueueDeltaLocked(delta);
                        }
                    }
                    if (!sub.isTerminated()) {
                        activeWatches.add(sub);
                    }
                }
            }
            subscriber.onSubscribe(sub);
            sub.drain();
        };
    }

    /**
     * Conditionally withdraws the published manifest only for the matching active lease.
     *
     * @param tenant tenant identifier
     * @param observed lease requesting withdrawal
     * @return stage resolving to {@code true} only if the current publication was withdrawn
     */
    @Override
    public CompletionStage<Boolean> withdraw(String tenant, Lease observed) {
        FieldLimits.requirePlainId(tenant, "tenant");
        Objects.requireNonNull(observed, "observed");
        synchronized (lock) {
            if (authorityUnavailable) {
                return failedBusy("Authority unavailable", "withdraw-trace");
            }
            String key = endpointKey(tenant, observed.instance());
            PublishedEntry existing = published.get(key);
            if (existing == null || !LeaseRules.matchesOwnerTuple(existing.lease, observed)) {
                return CompletableFuture.completedFuture(false);
            }
            published.remove(key);
            long offset = appendCatalogDelta(tenant, observed.instance(), observed.epoch(), existing.manifest, null);
            dispatchWatchDelta(tenant, offset, observed.instance(), existing.manifest, null);
            return CompletableFuture.completedFuture(true);
        }
    }

    /**
     * Resolves a single authorized endpoint matching {@code requirement} before approval.
     *
     * @param caller invoking principal
     * @param origin active authenticated origin lease for {@code LOCAL}, empty otherwise
     * @param choice route selection policy
     * @param requirement exact capability required
     * @return stage resolving to the fixed endpoint or failing with {@code OFFLINE} /
     *     {@code ACCESS_DENIED}
     */
    @Override
    public CompletionStage<Endpoint> resolve(
            Principal caller, Optional<Lease> origin, Selection choice, Capability requirement) {
        Objects.requireNonNull(caller, "caller");
        IntentDigest.validateRouteInput(choice, origin);
        Objects.requireNonNull(requirement, "requirement");
        synchronized (lock) {
            if (authorityUnavailable) {
                return failedBusy("Authority unavailable", "route-trace");
            }
            long now = clock.wallMs();
            long fence = revocationFences.getOrDefault(
                    principalKey(caller.tenant(), caller.subject()), 0L);
            if (caller.revocationVersion() < fence || now >= caller.validUntilMs()) {
                return CompletableFuture.failedFuture(
                        ProofGuard.accessDenied("Caller revoked or expired", "route-trace"));
            }
            if (choice.mode() == Selection.Mode.LOCAL) {
                Lease origLease = origin.get();
                OwnerRow ownerRow = owners.get(endpointKey(caller.tenant(), origLease.instance()));
                if (ownerRow == null
                        || !LeaseRules.isActiveOwner(ownerRow.active, origLease, now)
                        || (ownerRow.ownerSubject != null && !ownerRow.ownerSubject.equals(caller.subject()))) {
                    return CompletableFuture.failedFuture(
                            ProofGuard.accessDenied("Origin lease is foreign, expired or inactive", "route-trace"));
                }
                PublishedEntry entry = published.get(endpointKey(caller.tenant(), origLease.instance()));
                if (entry == null || !entry.manifest.methods().contains(requirement)) {
                    return CompletableFuture.failedFuture(new DeviceException(new Problem(
                            "OFFLINE", "Origin endpoint does not advertise required capability",
                            true, FieldLimits.DEFAULT_RETRY_AFTER_MS, "route-trace")));
                }
                return CompletableFuture.completedFuture(origLease.instance());
            }
            if (choice.mode() == Selection.Mode.FIXED) {
                Endpoint target = choice.fixed().get();
                if (isHidden(caller, target)) {
                    return CompletableFuture.failedFuture(
                            ProofGuard.accessDenied("Target endpoint is hidden", "route-trace"));
                }
                PublishedEntry entry = published.get(endpointKey(caller.tenant(), target));
                if (entry == null
                        || !LeaseRules.isLive(entry.lease, now)
                        || !entry.manifest.methods().contains(requirement)) {
                    return CompletableFuture.failedFuture(new DeviceException(new Problem(
                            "OFFLINE", "Fixed endpoint is unavailable",
                            true, FieldLimits.DEFAULT_RETRY_AFTER_MS, "route-trace")));
                }
                return CompletableFuture.completedFuture(target);
            }
            // AUTO mode
            if (!autoPolicyAllowed) {
                return CompletableFuture.failedFuture(
                        ProofGuard.accessDenied("AUTO selection denied by host policy", "route-trace"));
            }
            List<Manifest> visible = materializeVisibleSnapshot(caller, requirement.service(), now);
            Optional<Endpoint> selected = IntentDigest.selectAutoEndpoint(visible, requirement);
            if (selected.isEmpty()) {
                return CompletableFuture.failedFuture(new DeviceException(new Problem(
                        "OFFLINE", "No authorized endpoint available for capability",
                        true, FieldLimits.DEFAULT_RETRY_AFTER_MS, "route-trace")));
            }
            return CompletableFuture.completedFuture(selected.get());
        }
    }

    /**
     * Non-creating trusted worker join on an existing delivery binding and reservation.
     *
     * @param owner active owner lease presenting the delivery
     * @param downstream immutable downstream worker dispatch
     * @return stage resolving to the matching {@link Reservation}
     */
    @Override
    public CompletionStage<Reservation> joinDelivery(Lease owner, Dispatch downstream) {
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(downstream, "downstream");
        String traceId = downstream.options().traceId();
        synchronized (lock) {
            if (authorityUnavailable) {
                return failedBusy("Authority unavailable", traceId);
            }
            long now = clock.wallMs();
            DeliveryRow delivery = deliveriesByWorkerReq.get(downstream.options().requestId());
            if (delivery == null) {
                return CompletableFuture.failedFuture(
                        ProofGuard.accessDenied("Unknown worker delivery binding", traceId));
            }
            if (!LeaseRules.isActiveOwner(delivery.owner, owner, now)
                    || !delivery.target.equals(downstream.target())
                    || !delivery.digest.equals(downstream.digest())
                    || !delivery.downstreamGrant.equals(downstream.options().grantRef())) {
                return CompletableFuture.failedFuture(
                        ProofGuard.accessDenied("Worker delivery binding mismatch", traceId));
            }
            DispatchRow row = dispatches.get(delivery.reservationKey);
            if (row == null) {
                return CompletableFuture.failedFuture(
                        ReservationRules.unknownOutcome("Reservation missing for delivery", traceId));
            }
            if (row.quarantined) {
                return CompletableFuture.failedFuture(
                        ReservationRules.idempotencyConflict("Reservation quarantined", traceId));
            }
            if (row.unresolvedUnknown) {
                return CompletableFuture.failedFuture(
                        ReservationRules.unknownOutcome("Unresolved in-flight dispatch", traceId));
            }
            return CompletableFuture.completedFuture(row.toReservation());
        }
    }

    /**
     * Reauthorized non-creating observation for duplicate waiters (returns {@code IN_FLIGHT} or
     * {@code COMPLETE}, never {@code NEW}).
     *
     * @param request original immutable dispatch
     * @return stage resolving to the observed {@link Reservation}
     */
    @Override
    public CompletionStage<Reservation> observe(Dispatch request) {
        Objects.requireNonNull(request, "request");
        String traceId = request.options().traceId();
        synchronized (lock) {
            if (authorityUnavailable) {
                return failedBusy("Authority unavailable", traceId);
            }
            Principal caller = request.caller();
            long now = clock.wallMs();
            long fence = revocationFences.getOrDefault(
                    principalKey(caller.tenant(), caller.subject()), 0L);
            if (caller.revocationVersion() < fence || now >= caller.validUntilMs()) {
                return CompletableFuture.failedFuture(
                        ProofGuard.accessDenied("Observer principal revoked or expired", traceId));
            }
            String key = IntentDigest.reservationKey(
                    caller.tenant(), caller.subject(), request.options().idempotencyKey());
            DispatchRow row = dispatches.get(key);
            if (row == null) {
                return CompletableFuture.failedFuture(
                        ReservationRules.unknownOutcome("No reservation exists for key", traceId));
            }
            try {
                ReservationRules.requireMatchingDigest(row.digest, request.digest(), traceId);
            } catch (DeviceException ex) {
                return CompletableFuture.failedFuture(ex);
            }
            if (row.quarantined) {
                return CompletableFuture.failedFuture(
                        ReservationRules.idempotencyConflict("Reservation is quarantined", traceId));
            }
            if (row.unresolvedUnknown) {
                return CompletableFuture.failedFuture(
                        ReservationRules.unknownOutcome("Unresolved dispatch outcome", traceId));
            }
            if (row.state == Reservation.State.COMPLETE) {
                return CompletableFuture.completedFuture(row.toReservation());
            }
            // observe never returns NEW; a still-reserved row appears IN_FLIGHT to duplicate waiters.
            return CompletableFuture.completedFuture(new Reservation(
                    row.key, row.digest, row.epoch, Reservation.State.IN_FLIGHT, Optional.empty()));
        }
    }

    /**
     * Atomically reserves a dispatch under the active owner lease or returns an existing matching
     * pending/completed reservation.
     *
     * @param owner active owner lease
     * @param request immutable dispatch
     * @return stage resolving to the {@link Reservation}
     */
    @Override
    public CompletionStage<Reservation> reserve(Lease owner, Dispatch request) {
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(request, "request");
        String traceId = request.options().traceId();
        synchronized (lock) {
            if (authorityUnavailable) {
                return failedBusy("Authority unavailable", traceId);
            }
            if (storageFull) {
                return failedBusy("Journal storage pressure", traceId);
            }
            if (serializationRollback) {
                return CompletableFuture.failedFuture(new DeviceException(new Problem(
                        "BUSY", "Serialization rollback", true, FieldLimits.DEFAULT_RETRY_AFTER_MS, traceId)));
            }
            long now = clock.wallMs();
            Principal caller = request.caller();
            long fence = revocationFences.getOrDefault(
                    principalKey(caller.tenant(), caller.subject()), 0L);
            if (caller.revocationVersion() < fence || now >= caller.validUntilMs()) {
                return CompletableFuture.failedFuture(
                        ProofGuard.accessDenied("Principal revoked or expired", traceId));
            }
            OwnerRow ownerRow = owners.get(endpointKey(caller.tenant(), request.target()));
            if (ownerRow == null || !LeaseRules.isActiveOwner(ownerRow.active, owner, now)) {
                return CompletableFuture.failedFuture(new DeviceException(new Problem(
                        "STALE_ROUTE", "Stale or expired owner lease",
                        true, FieldLimits.DEFAULT_RETRY_AFTER_MS, traceId)));
            }
            String key = IntentDigest.reservationKey(
                    caller.tenant(), caller.subject(), request.options().idempotencyKey());
            DispatchRow existing = dispatches.get(key);
            if (existing != null) {
                try {
                    ReservationRules.requireMatchingDigest(existing.digest, request.digest(), traceId);
                } catch (DeviceException ex) {
                    return CompletableFuture.failedFuture(ex);
                }
                if (existing.quarantined) {
                    return CompletableFuture.failedFuture(
                            ReservationRules.idempotencyConflict("Reservation is quarantined", traceId));
                }
                if (existing.unresolvedUnknown) {
                    return CompletableFuture.failedFuture(
                            ReservationRules.unknownOutcome("Unresolved dispatch requires reconciliation", traceId));
                }
                if (existing.state == Reservation.State.COMPLETE) {
                    return CompletableFuture.completedFuture(existing.toReservation());
                }
                return CompletableFuture.completedFuture(new Reservation(
                        existing.key, existing.digest, existing.epoch, Reservation.State.IN_FLIGHT, Optional.empty()));
            }
            DispatchRow fresh = new DispatchRow(
                    key,
                    caller.tenant(),
                    caller.subject(),
                    request.target(),
                    request.method(),
                    request.options(),
                    request.digest(),
                    owner.epoch());
            dispatches.put(key, fresh);
            insertCount.incrementAndGet();
            activeQuotaCount.incrementAndGet();
            if (ambiguousCommit) {
                return CompletableFuture.failedFuture(
                        ReservationRules.unknownOutcome("Ambiguous reservation commit", traceId));
            }
            return CompletableFuture.completedFuture(fresh.toReservation());
        }
    }

    /**
     * Atomically verifies live lease, decision, policy and revocation state and transitions
     * {@code NEW -> IN_FLIGHT} at most once.
     *
     * @param reservation reservation previously obtained
     * @param owner active owner lease
     * @param decision live {@link Verdict#ALLOW} decision
     * @return stage resolving to {@code true} for the sole winning consumer, else {@code false}
     */
    @Override
    public CompletionStage<Boolean> consume(Reservation reservation, Lease owner, Decision decision) {
        Objects.requireNonNull(reservation, "reservation");
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(decision, "decision");
        synchronized (lock) {
            if (authorityUnavailable) {
                return failedBusy("Authority unavailable", "consume-trace");
            }
            long now = clock.wallMs();
            DispatchRow row = dispatches.get(reservation.key());
            if (row == null || row.quarantined || row.unresolvedUnknown) {
                return CompletableFuture.completedFuture(false);
            }
            OwnerRow ownerRow = owners.get(endpointKey(row.tenant, row.target));
            if (ownerRow == null || !LeaseRules.isActiveOwner(ownerRow.active, owner, now)) {
                return CompletableFuture.completedFuture(false);
            }
            long fence = revocationFences.getOrDefault(principalKey(row.tenant, row.subject), 0L);
            Principal caller = new Principal(row.tenant, row.subject, row.options.deadlineMs() + 60_000L, 0L);
            // Lookup actual registered principal revocation version from grant if present.
            GrantBinding grant = grants.get(row.options.grantRef());
            if (grant != null) {
                caller = grant.principal;
            }
            if (caller.revocationVersion() < fence
                    || now >= caller.validUntilMs()
                    || !policyVersion.equals(decision.policyVersion())
                    || now >= decision.expiresMs()
                    || decision.verdict() != Verdict.ALLOW
                    || now >= row.options.deadlineMs()) {
                return CompletableFuture.completedFuture(false);
            }
            if (!ReservationRules.canTransitionFromNew(
                    row.state, row.key, row.digest, row.epoch, reservation, owner)) {
                return CompletableFuture.completedFuture(false);
            }
            row.state = Reservation.State.IN_FLIGHT;
            consumeWinCount.incrementAndGet();
            return CompletableFuture.completedFuture(true);
        }
    }

    /**
     * Commits an immutable terminal {@link DispatchResult} for an already consumed reservation,
     * idempotently accepting identical completions and quarantining conflicting completions.
     *
     * @param reservation consumed reservation
     * @param result terminal result
     * @return stage completing with {@code null}
     */
    @Override
    public CompletionStage<Void> complete(Reservation reservation, DispatchResult result) {
        Objects.requireNonNull(reservation, "reservation");
        Objects.requireNonNull(result, "result");
        synchronized (lock) {
            if (authorityUnavailable) {
                return failedBusy("Authority unavailable", "complete-trace");
            }
            DispatchRow row = dispatches.get(reservation.key());
            if (row == null) {
                return CompletableFuture.failedFuture(
                        ReservationRules.unknownOutcome("Reservation not found", "complete-trace"));
            }
            if (row.quarantined) {
                return CompletableFuture.failedFuture(
                        ReservationRules.idempotencyConflict("Reservation is quarantined", "complete-trace"));
            }
            if (row.state == Reservation.State.NEW) {
                return CompletableFuture.failedFuture(
                        ProofGuard.accessDenied("Cannot complete an unconsumed reservation", "complete-trace"));
            }
            if (row.state == Reservation.State.COMPLETE) {
                if (ReservationRules.isIdempotentCompletion(row.terminalResult, result)) {
                    return CompletableFuture.completedFuture(null);
                }
                row.quarantined = true;
                return CompletableFuture.failedFuture(
                        ReservationRules.idempotencyConflict("Conflicting completion quarantined", "complete-trace"));
            }
            row.state = Reservation.State.COMPLETE;
            row.terminalResult = result;
            row.unresolvedUnknown = false;
            if (!row.quotaReleased) {
                row.quotaReleased = true;
                activeQuotaCount.decrementAndGet();
            }
            return CompletableFuture.completedFuture(null);
        }
    }

    /**
     * Conditionally transitions a still-{@code NEW} reservation to a committed pre-consume denial,
     * racing {@link #consume} under the same authority lock and releasing quota once.
     *
     * @param reservation unconsumed reservation
     * @param owner active owner lease
     * @param failure safe operational failure
     * @return stage resolving to {@code true} on winning or identical committed pre-consume denial,
     *     else {@code false}
     */
    @Override
    public CompletionStage<Boolean> rejectBeforeConsume(
            Reservation reservation, Lease owner, Problem failure) {
        Objects.requireNonNull(reservation, "reservation");
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(failure, "failure");
        synchronized (lock) {
            if (authorityUnavailable) {
                return failedBusy("Authority unavailable", failure.traceId());
            }
            DispatchRow row = dispatches.get(reservation.key());
            if (row == null || row.quarantined) {
                return CompletableFuture.completedFuture(false);
            }
            if (row.preConsumeDenied && row.state == Reservation.State.COMPLETE) {
                boolean exactMatch = row.terminalResult.failure().isPresent()
                        && row.terminalResult.failure().get().equals(failure)
                        && row.epoch == owner.epoch();
                return CompletableFuture.completedFuture(exactMatch);
            }
            OwnerRow ownerRow = owners.get(endpointKey(row.tenant, row.target));
            if (ownerRow == null || !LeaseRules.isActiveOwner(ownerRow.active, owner, clock.wallMs())) {
                return CompletableFuture.completedFuture(false);
            }
            if (!ReservationRules.canTransitionFromNew(
                    row.state, row.key, row.digest, row.epoch, reservation, owner)) {
                return CompletableFuture.completedFuture(false);
            }
            row.state = Reservation.State.COMPLETE;
            row.preConsumeDenied = true;
            row.terminalResult = new DispatchResult(Optional.empty(), Optional.of(failure));
            if (!row.quotaReleased) {
                row.quotaReleased = true;
                activeQuotaCount.decrementAndGet();
            }
            return CompletableFuture.completedFuture(true);
        }
    }

    /**
     * Authorizes and durably records an inbound receipt, returning the contiguous committed
     * {@link Ack}.
     *
     * @param sender authenticated sender principal
     * @param delivery active lease of the presenting connection
     * @param receipt immutable receipt
     * @return stage resolving to contiguous committed {@link Ack}
     */
    @Override
    public CompletionStage<Ack> accept(Principal sender, Lease delivery, Receipt receipt) {
        Objects.requireNonNull(sender, "sender");
        Objects.requireNonNull(delivery, "delivery");
        Objects.requireNonNull(receipt, "receipt");
        synchronized (lock) {
            if (authorityUnavailable) {
                return failedBusy("Authority unavailable", "rcpt-trace");
            }
            long now = clock.wallMs();
            long fence = revocationFences.getOrDefault(
                    principalKey(sender.tenant(), sender.subject()), 0L);
            if (sender.revocationVersion() < fence || now >= sender.validUntilMs()) {
                return CompletableFuture.failedFuture(
                        ProofGuard.accessDenied("Sender revoked or expired", "rcpt-trace"));
            }
            OwnerRow ownerRow = owners.get(endpointKey(sender.tenant(), delivery.instance()));
            if (ownerRow == null || !LeaseRules.isActiveOwner(ownerRow.active, delivery, now)) {
                return CompletableFuture.failedFuture(
                        ProofGuard.accessDenied("Presenting delivery lease is not active", "rcpt-trace"));
            }
            if (!authorizedReceiptStreams.isEmpty() && !authorizedReceiptStreams.contains(receipt.streamId())) {
                return CompletableFuture.failedFuture(
                        ProofGuard.accessDenied("Stream not authorized", "rcpt-trace"));
            }
            StreamInboxState st = inboxStreams.computeIfAbsent(receipt.streamId(), k -> new StreamInboxState());
            if (st.quarantined) {
                return CompletableFuture.failedFuture(
                        ReservationRules.idempotencyConflict("Receipt stream is quarantined", "rcpt-trace"));
            }
            Receipt existingSeq = st.rows.get(receipt.seq());
            Receipt existingId = inboxByReceiptId.get(receipt.receiptId() + ":" + receipt.revision());
            if (existingSeq != null || existingId != null) {
                Receipt existing = existingSeq != null ? existingSeq : existingId;
                if (ReceiptRules.isExactDuplicate(existing, receipt)) {
                    return CompletableFuture.completedFuture(new Ack(receipt.streamId(), st.through));
                }
                st.quarantined = true;
                return CompletableFuture.failedFuture(
                        ReservationRules.idempotencyConflict("Conflicting receipt quarantined stream", "rcpt-trace"));
            }
            long sparseBytes = 0L;
            for (Map.Entry<Long, Receipt> e : st.rows.entrySet()) {
                if (e.getKey() > st.through) {
                    sparseBytes += e.getValue().payload().length;
                }
            }
            if (!ReceiptRules.withinSparseBounds(
                    st.through, receipt.seq(), sparseBytes, receipt.payload().length)) {
                return failedBusy("Sparse receipt window exceeded", "rcpt-trace");
            }
            st.rows.put(receipt.seq(), receipt);
            inboxByReceiptId.put(receipt.receiptId() + ":" + receipt.revision(), receipt);
            st.through = ReceiptRules.advanceContiguous(st.through, st.rows.keySet());
            return CompletableFuture.completedFuture(new Ack(receipt.streamId(), st.through));
        }
    }

    /**
     * Reads authorized contiguous committed prefixes for 0..64 requested streams in ascending
     * stream-ID order without creating rows.
     *
     * @param sender authenticated sender principal
     * @param delivery active lease of presenting connection
     * @param requested requested stream position hints
     * @return stage resolving to sorted authoritative {@link Ack} positions
     */
    @Override
    public CompletionStage<List<Ack>> positions(Principal sender, Lease delivery, List<Ack> requested) {
        Objects.requireNonNull(sender, "sender");
        Objects.requireNonNull(delivery, "delivery");
        ReceiptRules.validateRequestedPositions(requested);
        synchronized (lock) {
            if (authorityUnavailable) {
                return failedBusy("Authority unavailable", "pos-trace");
            }
            long now = clock.wallMs();
            long fence = revocationFences.getOrDefault(
                    principalKey(sender.tenant(), sender.subject()), 0L);
            if (sender.revocationVersion() < fence || now >= sender.validUntilMs()) {
                return CompletableFuture.failedFuture(
                        ProofGuard.accessDenied("Sender revoked or expired", "pos-trace"));
            }
            OwnerRow ownerRow = owners.get(endpointKey(sender.tenant(), delivery.instance()));
            if (ownerRow == null || !LeaseRules.isActiveOwner(ownerRow.active, delivery, now)) {
                return CompletableFuture.failedFuture(
                        ProofGuard.accessDenied("Presenting delivery lease is not active", "pos-trace"));
            }
            Map<String, Ack> sorted = new TreeMap<>();
            for (Ack req : requested) {
                if (!authorizedReceiptStreams.isEmpty() && !authorizedReceiptStreams.contains(req.streamId())) {
                    return CompletableFuture.failedFuture(
                            ProofGuard.accessDenied("Requested stream not authorized", "pos-trace"));
                }
                StreamInboxState st = inboxStreams.get(req.streamId());
                long committed = st == null ? 0L : st.through;
                sorted.put(req.streamId(), new Ack(req.streamId(), committed));
            }
            return CompletableFuture.completedFuture(List.copyOf(sorted.values()));
        }
    }

    /**
     * Returns sorted pending outbound stream positions for {@code instance}.
     *
     * @param instance connector endpoint incarnation
     * @return stage resolving to sorted pending {@link Ack} list
     */
    @Override
    public CompletionStage<List<Ack>> pending(Endpoint instance) {
        Objects.requireNonNull(instance, "instance");
        synchronized (lock) {
            if (!receiptReplayEnabled) {
                return CompletableFuture.completedFuture(List.of());
            }
            Map<String, Ack> sorted = new TreeMap<>();
            String prefix = endpointKey("", instance) + "|";
            for (Map.Entry<String, OutboxStreamState> entry : replayOutbox.entrySet()) {
                if (entry.getKey().startsWith(prefix)) {
                    OutboxStreamState st = entry.getValue();
                    sorted.put(st.streamId, new Ack(st.streamId, st.confirmedThrough));
                }
            }
            if (sorted.size() > ReceiptRules.MAX_POSITION_STREAMS) {
                return CompletableFuture.failedFuture(
                        CursorRules.resyncRequired("Pending streams exceed 64-stream Resume ceiling", "replay-trace"));
            }
            return CompletableFuture.completedFuture(List.copyOf(sorted.values()));
        }
    }

    /**
     * Verifies the immutable pending sender row and records the durable offered upper bound.
     *
     * @param delivery active connection lease
     * @param receipt immutable pending receipt to send
     * @return stage resolving to the durable highest offered sequence on that stream
     */
    @Override
    public CompletionStage<Long> prepare(Lease delivery, Receipt receipt) {
        Objects.requireNonNull(delivery, "delivery");
        Objects.requireNonNull(receipt, "receipt");
        synchronized (lock) {
            if (!receiptReplayEnabled) {
                return CompletableFuture.failedFuture(new DeviceException(new Problem(
                        "UNSUPPORTED", "Receipt replay is disabled on this host", false, 0L, "replay-trace")));
            }
            OutboxStreamState st = replayOutbox.get(outboxKey(delivery.instance(), receipt.streamId()));
            if (st == null) {
                return CompletableFuture.failedFuture(
                        ProofGuard.accessDenied("No pending outbox stream", "replay-trace"));
            }
            Receipt stored = st.rows.get(receipt.seq());
            if (stored == null || !ReceiptRules.isExactDuplicate(stored, receipt)) {
                return CompletableFuture.failedFuture(
                        ReservationRules.idempotencyConflict("Outbox row mismatch", "replay-trace"));
            }
            if (receipt.seq() > st.highestOffered) {
                st.highestOffered = receipt.seq();
            }
            return CompletableFuture.completedFuture(st.highestOffered);
        }
    }

    /**
     * Validates observed remote prefixes against local durable confirmed lower bounds and offered
     * upper bounds without retiring unconfirmed rows on a Snapshot alone.
     *
     * @param delivery active connection lease
     * @param observed observed remote stream positions
     * @param refreshRequired whether an out-of-band host snapshot refresh is required
     * @return stage completing with {@code null} or failing with {@code RESYNC_REQUIRED}
     */
    @Override
    public CompletionStage<Void> reconcile(Lease delivery, List<Ack> observed, boolean refreshRequired) {
        Objects.requireNonNull(delivery, "delivery");
        Objects.requireNonNull(observed, "observed");
        synchronized (lock) {
            if (!receiptReplayEnabled) {
                if (!observed.isEmpty() || refreshRequired) {
                    return CompletableFuture.failedFuture(
                            CursorRules.resyncRequired("Unexpected receipt observation on disabled host", "replay-trace"));
                }
                return CompletableFuture.completedFuture(null);
            }
            if (refreshRequired) {
                if (!refreshAvailable) {
                    return CompletableFuture.failedFuture(
                            CursorRules.resyncRequired("Authorized host snapshot refresh unavailable", "replay-trace"));
                }
                return CompletableFuture.completedFuture(null);
            }
            // Validate exact stream set, ascending order, and watermarks within [confirmed, highestOffered].
            Map<String, OutboxStreamState> expected = new TreeMap<>();
            String prefix = endpointKey("", delivery.instance()) + "|";
            for (Map.Entry<String, OutboxStreamState> entry : replayOutbox.entrySet()) {
                if (entry.getKey().startsWith(prefix)) {
                    expected.put(entry.getValue().streamId, entry.getValue());
                }
            }
            if (observed.size() != expected.size()) {
                return CompletableFuture.failedFuture(
                        CursorRules.resyncRequired("Observed stream set does not match pending outbox", "replay-trace"));
            }
            String prevId = null;
            for (Ack ack : observed) {
                Objects.requireNonNull(ack, "observed element");
                if (prevId != null && prevId.compareTo(ack.streamId()) >= 0) {
                    return CompletableFuture.failedFuture(
                            CursorRules.resyncRequired("Observed streams must be strictly sorted", "replay-trace"));
                }
                prevId = ack.streamId();
                OutboxStreamState st = expected.get(ack.streamId());
                if (st == null || ack.through() < st.confirmedThrough || ack.through() > st.highestOffered) {
                    return CompletableFuture.failedFuture(
                            CursorRules.resyncRequired("Contradictory remote watermark requires repair", "replay-trace"));
                }
            }
            // Snapshot observation never advances confirmedThrough; domain outbox settles only on Ack.
            return CompletableFuture.completedFuture(null);
        }
    }

    /**
     * Validates and reserves immutable transfer metadata returning exactly {@code 4194304} bytes.
     *
     * @param caller verified connector principal
     * @param delivery active lease of presenting connection
     * @param offer immutable transfer offer
     * @return stage resolving to {@code 4194304L} or failing with {@link DeviceException}
     */
    @Override
    public CompletionStage<Long> ready(Principal caller, Lease delivery, TransferOffer offer) {
        Objects.requireNonNull(caller, "caller");
        Objects.requireNonNull(delivery, "delivery");
        Objects.requireNonNull(offer, "offer");
        synchronized (lock) {
            if (authorityUnavailable) {
                return failedBusy("Authority unavailable", "xfer-trace");
            }
            long now = clock.wallMs();
            long fence = revocationFences.getOrDefault(
                    principalKey(caller.tenant(), caller.subject()), 0L);
            if (caller.revocationVersion() < fence || now >= caller.validUntilMs() || now >= offer.expiresMs()) {
                return CompletableFuture.failedFuture(
                        ProofGuard.accessDenied("Transfer caller or offer expired", "xfer-trace"));
            }
            OwnerRow ownerRow = owners.get(endpointKey(caller.tenant(), delivery.instance()));
            if (ownerRow == null || !LeaseRules.isActiveOwner(ownerRow.active, delivery, now)) {
                return CompletableFuture.failedFuture(
                        ProofGuard.accessDenied("Transfer delivery lease is not active", "xfer-trace"));
            }
            if (!transferBrokerEnabled) {
                return CompletableFuture.failedFuture(new DeviceException(new Problem(
                        "UNSUPPORTED", "Transfer broker is disabled", false, 0L, "xfer-trace")));
            }
            String key = caller.tenant() + "|" + caller.subject() + "|" + offer.transferId();
            TransferRow existing = transfers.get(key);
            if (existing != null) {
                if (existing.direction == offer.directionOfBytes()
                        && existing.endpoint.equals(delivery.instance())
                        && existing.length == offer.length()
                        && existing.digest.equals(offer.digest())
                        && existing.expiresMs == offer.expiresMs()) {
                    return CompletableFuture.completedFuture(FieldLimits.TRANSFER_PART_BYTES);
                }
                return CompletableFuture.failedFuture(
                        ReservationRules.idempotencyConflict("Changed transfer offer metadata", "xfer-trace"));
            }
            transfers.put(key, new TransferRow(
                    offer.directionOfBytes(), delivery.instance(), offer.length(), offer.digest(), offer.expiresMs()));
            return CompletableFuture.completedFuture(FieldLimits.TRANSFER_PART_BYTES);
        }
    }

    /**
     * Returns the count of distinct reserved transfers stored in this broker fixture.
     *
     * @return transfer reservation count
     */
    public int transferReservationCount() {
        synchronized (lock) {
            return transfers.size();
        }
    }

    /**
     * Materializes the sorted visible filtered manifests for {@code (caller, service)} at {@code now}.
     *
     * @param caller discovering principal
     * @param service dotted service name
     * @param now current UTC milliseconds
     * @return sorted list of visible filtered manifests
     */
    private List<Manifest> materializeVisibleSnapshot(Principal caller, String service, long now) {
        List<Manifest> list = new ArrayList<>();
        for (Map.Entry<String, PublishedEntry> e : published.entrySet()) {
            PublishedEntry pe = e.getValue();
            if (!pe.owner.tenant().equals(caller.tenant())) {
                continue;
            }
            if (!LeaseRules.isLive(pe.lease, now)) {
                continue;
            }
            if (isHidden(caller, pe.manifest.instance())) {
                continue;
            }
            Manifest filtered = CursorRules.filterManifestForService(pe.manifest, service);
            if (filtered != null) {
                list.add(filtered);
            }
        }
        CursorRules.sortManifestsByEndpoint(list);
        return List.copyOf(list);
    }

    /**
     * Checks whether {@code endpoint} is hidden from {@code caller}.
     *
     * @param caller principal requesting visibility
     * @param endpoint candidate endpoint
     * @return {@code true} if hidden
     */
    private boolean isHidden(Principal caller, Endpoint endpoint) {
        return hiddenEndpoints.contains(endpointKey("", endpoint))
                || !visibilityRule.test(caller, endpoint);
    }

    /**
     * Appends a catalog delta entry and increments the tenant catalog high-water mark.
     *
     * @param tenant tenant identifier
     * @param instance endpoint changed
     * @param epoch owner lease epoch
     * @param before prior manifest or {@code null}
     * @param after new manifest or {@code null}
     * @return newly assigned monotonic delta offset
     */
    private long appendCatalogDelta(
            String tenant, Endpoint instance, long epoch, Manifest before, Manifest after) {
        long next = catalogHigh.getOrDefault(tenant, 0L) + 1L;
        catalogHigh.put(tenant, next);
        catalogDeltas.computeIfAbsent(tenant, k -> new ArrayList<>())
                .add(new CatalogDeltaRow(next, instance, epoch, before, after));
        return next;
    }

    /**
     * Delivers an ordered catalog delta to all live watchers on {@code tenant}.
     *
     * @param tenant tenant identifier
     * @param offset delta offset
     * @param instance affected endpoint
     * @param before prior manifest or {@code null}
     * @param after new manifest or {@code null}
     */
    private void dispatchWatchDelta(
            String tenant, long offset, Endpoint instance, Manifest before, Manifest after) {
        CatalogDeltaRow delta = new CatalogDeltaRow(offset, instance, 1L, before, after);
        List<WatchSubscription> copy = new ArrayList<>(activeWatches);
        for (WatchSubscription sub : copy) {
            if (sub.cursor.tenant.equals(tenant)) {
                sub.enqueueDeltaLocked(delta);
            }
        }
        for (WatchSubscription sub : copy) {
            if (sub.cursor.tenant.equals(tenant)) {
                sub.drain();
            }
        }
    }

    /**
     * Terminates all active watches with {@code RESYNC_REQUIRED} when policy changes.
     */
    private void notifyWatchesOnPolicyChange() {
        List<WatchSubscription> copy = new ArrayList<>(activeWatches);
        activeWatches.clear();
        for (WatchSubscription sub : copy) {
            sub.failLocked(CursorRules.resyncRequired("Catalog policy changed", "watch-trace"));
        }
        for (WatchSubscription sub : copy) {
            sub.drain();
        }
    }

    /**
     * Terminates active watches for a revoked {@code (tenant, subject)} pair.
     *
     * @param tenant revoked tenant
     * @param subject revoked subject
     */
    private void notifyWatchesOnRevocation(String tenant, String subject) {
        List<WatchSubscription> toNotify = new ArrayList<>();
        activeWatches.removeIf(sub -> {
            boolean match = sub.caller.tenant().equals(tenant) && sub.caller.subject().equals(subject);
            if (match) {
                sub.failLocked(CursorRules.resyncRequired("Watcher principal revoked", "watch-trace"));
                toNotify.add(sub);
            }
            return match;
        });
        for (WatchSubscription sub : toNotify) {
            sub.drain();
        }
    }

    /**
     * Builds a failed stage carrying a retryable {@code BUSY} {@link DeviceException}.
     *
     * @param message safe message
     * @param traceId trace identifier
     * @param <T> stage result type
     * @return failed completion stage
     */
    private static <T> CompletionStage<T> failedBusy(String message, String traceId) {
        return CompletableFuture.failedFuture(new DeviceException(new Problem(
                "BUSY", message, true, FieldLimits.DEFAULT_RETRY_AFTER_MS, traceId)));
    }

    /**
     * Formats an internal lookup key for {@code (tenant, subject)}.
     *
     * @param tenant tenant ID
     * @param subject subject ID
     * @return composite map key
     */
    private static String principalKey(String tenant, String subject) {
        return tenant + "|" + subject;
    }

    /**
     * Formats an internal lookup key for {@code (tenant, endpoint)}.
     *
     * @param tenant tenant ID
     * @param ep endpoint identity
     * @return composite map key
     */
    private static String endpointKey(String tenant, Endpoint ep) {
        return tenant + "|" + ep.deviceId() + "|" + ep.applicationId() + "|" + ep.instanceId();
    }

    /**
     * Formats an internal lookup key for a connector outbox stream.
     *
     * @param ep endpoint identity
     * @param streamId stream identifier
     * @return composite map key
     */
    private static String outboxKey(Endpoint ep, String streamId) {
        return endpointKey("", ep) + "|" + streamId;
    }

    /** Cursor kind separating pagination cursors from terminal watch cursors. */
    private enum CursorKind {
        /** Intermediate page cursor valid only for {@link ServiceCatalog#discover}. */
        PAGE,
        /** Terminal snapshot-cut cursor valid only for {@link ServiceCatalog#watch}. */
        WATCH
    }

    /** Stored grant reference binding. */
    private static final class GrantBinding {
        final Principal principal;
        final Endpoint target;
        final Capability method;
        final boolean downstream;

        /**
         * Creates a grant binding record.
         *
         * @param principal bound principal
         * @param target bound target endpoint
         * @param method bound capability
         * @param downstream whether issued as a downstream worker grant
         */
        GrantBinding(Principal principal, Endpoint target, Capability method, boolean downstream) {
            this.principal = principal;
            this.target = target;
            this.method = method;
            this.downstream = downstream;
        }
    }

    /** Stored endpoint lease ownership row. */
    private static final class OwnerRow {
        final String tenant;
        final Endpoint instance;
        Lease active;
        String ownerSubject;

        /**
         * Creates an owner row.
         *
         * @param tenant tenant identifier
         * @param instance endpoint identity
         */
        OwnerRow(String tenant, Endpoint instance) {
            this.tenant = tenant;
            this.instance = instance;
        }
    }

    /** Stored live manifest publication. */
    private static final class PublishedEntry {
        final Principal owner;
        final Lease lease;
        final Manifest manifest;

        /**
         * Creates a published catalog entry.
         *
         * @param owner publisher principal
         * @param lease active lease
         * @param manifest published manifest
         */
        PublishedEntry(Principal owner, Lease lease, Manifest manifest) {
            this.owner = owner;
            this.lease = lease;
            this.manifest = manifest;
        }
    }

    /** Stored ordered catalog delta row. */
    private static final class CatalogDeltaRow {
        final long offset;
        final Endpoint instance;
        final long epoch;
        final Manifest before;
        final Manifest after;

        /**
         * Creates a catalog delta row.
         *
         * @param offset monotonic catalog delta offset
         * @param instance affected endpoint
         * @param epoch lease epoch
         * @param before prior manifest or {@code null}
         * @param after updated manifest or {@code null}
         */
        CatalogDeltaRow(long offset, Endpoint instance, long epoch, Manifest before, Manifest after) {
            this.offset = offset;
            this.instance = instance;
            this.epoch = epoch;
            this.before = before;
            this.after = after;
        }
    }

    /** Stored opaque catalog cursor metadata. */
    private static final class CursorState {
        final CursorKind kind;
        final String tenant;
        final String subject;
        final String service;
        final String policyVersion;
        final long revocationVersion;
        final long cutHigh;
        final long cutMs;
        final List<Manifest> snapshot;
        final int nextOrdinal;

        /**
         * Creates a catalog cursor state entry.
         *
         * @param kind page or watch cursor kind
         * @param tenant bound tenant
         * @param subject bound subject
         * @param service bound service
         * @param policyVersion bound policy version
         * @param revocationVersion bound revocation version
         * @param cutHigh catalog high-water mark at cut
         * @param cutMs UTC timestamp of snapshot cut
         * @param snapshot materialized visible snapshot
         * @param nextOrdinal next page offset
         */
        CursorState(
                CursorKind kind,
                String tenant,
                String subject,
                String service,
                String policyVersion,
                long revocationVersion,
                long cutHigh,
                long cutMs,
                List<Manifest> snapshot,
                int nextOrdinal) {
            this.kind = kind;
            this.tenant = tenant;
            this.subject = subject;
            this.service = service;
            this.policyVersion = policyVersion;
            this.revocationVersion = revocationVersion;
            this.cutHigh = cutHigh;
            this.cutMs = cutMs;
            this.snapshot = snapshot;
            this.nextOrdinal = nextOrdinal;
        }
    }

    /** Stored durable dispatch journal row. */
    private static final class DispatchRow {
        final String key;
        final String tenant;
        final String subject;
        final Endpoint target;
        final Capability method;
        final CallOptions options;
        final String digest;
        final long epoch;
        Reservation.State state = Reservation.State.NEW;
        DispatchResult terminalResult;
        String workerRequestId;
        boolean preConsumeDenied;
        boolean quarantined;
        boolean unresolvedUnknown;
        boolean quotaReleased;

        /**
         * Creates a new RESERVED dispatch row.
         *
         * @param key 64-hex reservation key
         * @param tenant tenant ID
         * @param subject subject ID
         * @param target target endpoint
         * @param method invoked capability
         * @param options original call options
         * @param digest 64-hex dispatch digest
         * @param epoch owner fencing epoch
         */
        DispatchRow(
                String key,
                String tenant,
                String subject,
                Endpoint target,
                Capability method,
                CallOptions options,
                String digest,
                long epoch) {
            this.key = key;
            this.tenant = tenant;
            this.subject = subject;
            this.target = target;
            this.method = method;
            this.options = options;
            this.digest = digest;
            this.epoch = epoch;
        }

        /**
         * Converts the current row state into an immutable {@link Reservation}.
         *
         * @return current reservation snapshot
         */
        Reservation toReservation() {
            return new Reservation(
                    key,
                    digest,
                    epoch,
                    state,
                    state == Reservation.State.COMPLETE ? Optional.of(terminalResult) : Optional.empty());
        }
    }

    /** Stored gateway-issued worker delivery binding row. */
    private static final class DeliveryRow {
        final String reservationKey;
        final String digest;
        final Endpoint target;
        final Lease owner;
        final String originalRequestId;
        final String workerRequestId;
        final String downstreamGrant;
        final String decisionRef;

        /**
         * Creates a delivery binding row.
         *
         * @param reservationKey 64-hex reservation key
         * @param digest 64-hex dispatch digest
         * @param target target endpoint
         * @param owner owner lease
         * @param originalRequestId upstream request ID
         * @param workerRequestId downstream worker request ID
         * @param downstreamGrant downstream grant ref
         * @param decisionRef invoke decision ref
         */
        DeliveryRow(
                String reservationKey,
                String digest,
                Endpoint target,
                Lease owner,
                String originalRequestId,
                String workerRequestId,
                String downstreamGrant,
                String decisionRef) {
            this.reservationKey = reservationKey;
            this.digest = digest;
            this.target = target;
            this.owner = owner;
            this.originalRequestId = originalRequestId;
            this.workerRequestId = workerRequestId;
            this.downstreamGrant = downstreamGrant;
            this.decisionRef = decisionRef;
        }
    }

    /** Stored in-memory receipt inbox state for one stream. */
    private static final class StreamInboxState {
        long through;
        boolean quarantined;
        final Map<Long, Receipt> rows = new TreeMap<>();

        /** Creates an empty stream inbox state. */
        StreamInboxState() {}
    }

    /** Stored connector outbox state for one stream. */
    private static final class OutboxStreamState {
        final String streamId;
        long confirmedThrough;
        long highestOffered;
        final Map<Long, Receipt> rows = new TreeMap<>();

        /**
         * Creates an outbox stream state.
         *
         * @param streamId stream identifier
         */
        OutboxStreamState(String streamId) {
            this.streamId = streamId;
        }
    }

    /** Stored immutable transfer metadata reservation. */
    private static final class TransferRow {
        final TransferOffer.Direction direction;
        final Endpoint endpoint;
        final long length;
        final String digest;
        final long expiresMs;

        /**
         * Creates a transfer reservation row.
         *
         * @param direction upload/download direction
         * @param endpoint presenting endpoint
         * @param length content byte length
         * @param digest SHA-256 content digest
         * @param expiresMs expiry timestamp
         */
        TransferRow(
                TransferOffer.Direction direction,
                Endpoint endpoint,
                long length,
                String digest,
                long expiresMs) {
            this.direction = direction;
            this.endpoint = endpoint;
            this.length = length;
            this.digest = digest;
            this.expiresMs = expiresMs;
        }
    }

    /**
     * Reactive catalog watch subscription enforcing positive demand, per-subscription monotonic
     * revision numbering, visibility filtering, 128-delta overflow bounding and {@code RESYNC_REQUIRED}
     * termination.
     */
    private final class WatchSubscription implements Flow.Subscription {
        private final Flow.Subscriber<? super CatalogChange> subscriber;
        private final Principal caller;
        private final CursorState cursor;
        private final Deque<CatalogChange> queue = new ArrayDeque<>();
        private final Set<Endpoint> visibleEndpoints = new HashSet<>();
        private long nextRevision = 1L;
        private long demand;
        private boolean cancelled;
        private boolean terminated;
        private boolean draining;
        private Throwable pendingError;

        /**
         * Creates a watch subscription initialized from {@code cursor} or an immediate error.
         *
         * @param subscriber downstream subscriber
         * @param caller watching principal
         * @param cursor snapshot cut cursor (may be {@code null} on immediate failure)
         * @param immediateError immediate terminal failure if cursor validation failed
         */
        WatchSubscription(
                Flow.Subscriber<? super CatalogChange> subscriber,
                Principal caller,
                CursorState cursor,
                Throwable immediateError) {
            this.subscriber = subscriber;
            this.caller = caller;
            this.cursor = cursor;
            this.pendingError = immediateError;
            if (cursor != null) {
                for (Manifest m : cursor.snapshot) {
                    visibleEndpoints.add(m.instance());
                }
            }
        }

        /**
         * Returns whether this subscription has already queued or delivered a terminal signal.
         *
         * @return {@code true} if cancelled, failed or terminated
         */
        boolean isTerminated() {
            return cancelled || terminated || pendingError != null;
        }

        /**
         * Filters and enqueues a catalog delta while holding {@link #lock}.
         *
         * @param delta committed catalog delta
         */
        void enqueueDeltaLocked(CatalogDeltaRow delta) {
            if (isTerminated()) {
                return;
            }
            long now = clock.wallMs();
            if (CursorRules.isCursorExpired(cursor.cutMs, now)) {
                failLocked(CursorRules.resyncRequired("Catalog watch cursor expired", "watch-trace"));
                return;
            }
            boolean previouslyVisible = visibleEndpoints.contains(delta.instance);
            Manifest nextVisible = null;
            if (delta.after != null && !isHidden(caller, delta.instance)) {
                nextVisible = CursorRules.filterManifestForService(delta.after, cursor.service);
            }
            CatalogChange change;
            if (nextVisible != null) {
                visibleEndpoints.add(delta.instance);
                change = new CatalogChange(nextRevision++, delta.instance, false, Optional.of(nextVisible));
            } else if (previouslyVisible) {
                visibleEndpoints.remove(delta.instance);
                change = new CatalogChange(nextRevision++, delta.instance, true, Optional.empty());
            } else {
                // Hidden-to-hidden transition emits nothing and does not increment revision.
                return;
            }
            if (queue.size() >= CursorRules.MAX_WATCH_QUEUE) {
                queue.clear();
                failLocked(CursorRules.resyncRequired("Catalog watch queue overflow", "watch-trace"));
                return;
            }
            queue.addLast(change);
        }

        /**
         * Schedules a terminal error while holding {@link #lock}.
         *
         * @param error terminal failure
         */
        void failLocked(Throwable error) {
            if (!cancelled && !terminated && pendingError == null) {
                pendingError = error;
                activeWatches.remove(this);
            }
        }

        /**
         * Requests {@code n} watch deltas or fails with {@link IllegalArgumentException} on
         * nonpositive demand.
         *
         * @param n requested element count
         */
        @Override
        public void request(long n) {
            synchronized (lock) {
                if (cancelled || terminated) {
                    return;
                }
                if (n <= 0L) {
                    failLocked(new IllegalArgumentException("Watch demand must be positive"));
                } else {
                    long updated = demand + n;
                    demand = updated < 0L ? Long.MAX_VALUE : updated;
                }
            }
            drain();
        }

        /**
         * Cancels this watch subscription and removes it from the authority registry.
         */
        @Override
        public void cancel() {
            synchronized (lock) {
                cancelled = true;
                queue.clear();
                activeWatches.remove(this);
            }
        }

        /**
         * Drains queued changes or a terminal error sequentially to the subscriber.
         */
        void drain() {
            synchronized (lock) {
                if (draining) {
                    return;
                }
                draining = true;
            }
            try {
                while (true) {
                    CatalogChange item = null;
                    Throwable err = null;
                    synchronized (lock) {
                        if (cancelled || terminated) {
                            draining = false;
                            return;
                        }
                        if (pendingError != null) {
                            err = pendingError;
                            pendingError = null;
                            terminated = true;
                            activeWatches.remove(this);
                        } else if (!queue.isEmpty() && demand > 0L) {
                            item = queue.removeFirst();
                            if (demand != Long.MAX_VALUE) {
                                demand--;
                            }
                        } else {
                            draining = false;
                            return;
                        }
                    }
                    if (err != null) {
                        subscriber.onError(err);
                        return;
                    }
                    if (item != null) {
                        subscriber.onNext(item);
                    }
                }
            } finally {
                synchronized (lock) {
                    draining = false;
                }
            }
        }
    }

    /**
     * Test-only {@link GatewayRelay} implementation exercising single-hop forwarding, ordered
     * {@code accepted -> progress -> result} callback mailboxes, independent cancellation and
     * {@code UNKNOWN} loss handling without downcasts.
     */
    public static final class InMemoryGatewayRelay implements GatewayRelay {
        private final InMemoryAuthority authority;
        private final AtomicLong workerAttemptSeq = new AtomicLong(10L);
        private boolean linkDropAfterAccept;
        private boolean delayAcceptCallback;

        /**
         * Creates a relay fixture wired to {@code authority}.
         *
         * @param authority authoritative test host
         */
        public InMemoryGatewayRelay(InMemoryAuthority authority) {
            this.authority = Objects.requireNonNull(authority, "authority");
        }

        /**
         * Configures whether the relay drops the link after acceptance (producing {@code UNKNOWN}).
         *
         * @param drop {@code true} to simulate post-accept observation loss
         */
        public void setLinkDropAfterAccept(boolean drop) {
            this.linkDropAfterAccept = drop;
        }

        /**
         * Configures whether the relay simulates an out-of-order worker result arriving before the
         * acceptance callback, verifying mailbox ordering keeps {@code accepted()} first.
         *
         * @param delay {@code true} to test buffered result-before-accept ordering
         */
        public void setDelayAcceptCallback(boolean delay) {
            this.delayAcceptCallback = delay;
        }

        /**
         * Starts one authorized relay hop to {@code owner} and returns a non-null {@link Forward}.
         *
         * @param owner active target owner lease
         * @param request dispatch to forward
         * @return forward handle observing acceptance, progress, cancellation and terminal result
         */
        @Override
        public Forward forward(Lease owner, Dispatch request) {
            Objects.requireNonNull(owner, "owner");
            Objects.requireNonNull(request, "request");
            RelayForwardHandle handle = new RelayForwardHandle(request, authority);
            if (request.hops() != 1) {
                DeviceException stale = new DeviceException(new Problem(
                        "STALE_ROUTE", "Relay requires hops == 1",
                        true, FieldLimits.DEFAULT_RETRY_AFTER_MS, request.options().traceId()));
                handle.failBeforeAccept(stale);
                return handle;
            }
            authority.decide(
                    request.caller(), request.method(), request.target(), request.options(), request.digest())
                    .whenComplete((decision, decErr) -> {
                        if (decErr != null) {
                            handle.failBeforeAccept(unwrap(decErr, request.options().traceId()));
                            return;
                        }
                        if (decision.verdict() != Verdict.ALLOW) {
                            String code = decision.verdict() == Verdict.APPROVAL_REQUIRED
                                    ? "APPROVAL_REQUIRED"
                                    : "ACCESS_DENIED";
                            handle.failBeforeAccept(new DeviceException(new Problem(
                                    code, "Relay invocation not allowed", false, 0L, request.options().traceId())));
                            return;
                        }
                        authority.reserve(owner, request).whenComplete((res, resErr) -> {
                            if (resErr != null) {
                                handle.failBeforeAccept(unwrap(resErr, request.options().traceId()));
                                return;
                            }
                            if (res.state() == Reservation.State.COMPLETE && res.previous().isPresent()) {
                                handle.markAccepted();
                                handle.completeResult(res.previous().get());
                                return;
                            }
                            if (linkDropAfterAccept) {
                                handle.markAccepted();
                                handle.failObservation(ReservationRules.unknownOutcome(
                                        "Relay link lost after acceptance", request.options().traceId()));
                                return;
                            }
                            if (res.state() == Reservation.State.NEW) {
                                String workerReqId = String.format("%032x", workerAttemptSeq.getAndIncrement());
                                handle.bindReservation(owner, res, decision, workerReqId);
                                if (!delayAcceptCallback) {
                                    handle.markAccepted();
                                }
                            } else {
                                handle.markAccepted();
                            }
                        });
                    });
            return handle;
        }

        /**
         * Unwraps an asynchronous failure into a sanitized {@link DeviceException}.
         *
         * @param err raw throwable
         * @param traceId trace identifier
         * @return sanitized {@link DeviceException}
         */
        private static DeviceException unwrap(Throwable err, String traceId) {
            Throwable cur = err;
            while (cur instanceof java.util.concurrent.CompletionException && cur.getCause() != null) {
                cur = cur.getCause();
            }
            if (cur instanceof DeviceException de) {
                return de;
            }
            return new DeviceException(new Problem("INTERNAL", "Relay operation failed", false, 0L, traceId));
        }

        /**
         * Concrete {@link GatewayRelay.Forward} fixture maintaining strict {@code accepted ->
         * progress -> result} mailbox ordering and single-shot authorized cancellation.
         */
        public static final class RelayForwardHandle implements Forward {
            private final Dispatch request;
            private final InMemoryAuthority authority;
            private final ControlRules.CoalescingProgressChannel progressChannel;
            private final CompletableFuture<Void> acceptedFuture = new CompletableFuture<>();
            private final CompletableFuture<DispatchResult> resultFuture = new CompletableFuture<>();
            private final Object mailboxLock = new Object();

            private boolean acceptedDelivered;
            private DispatchResult bufferedResult;
            private Throwable bufferedObservationError;
            private CompletionStage<CancelAck> sharedCancelStage;
            private final AtomicInteger cancelAttempts = new AtomicInteger(0);
            private Lease boundOwner;
            private Reservation boundReservation;
            private Decision boundDecision;
            private String boundWorkerRequestId;

            /**
             * Creates a forward handle for {@code request}.
             *
             * @param request relayed dispatch
             * @param authority backing authority
             */
            RelayForwardHandle(Dispatch request, InMemoryAuthority authority) {
                this.request = request;
                this.authority = authority;
                this.progressChannel = ControlRules.newProgressChannel(request.method().progress(), null);
            }

            /**
             * Records the owner reservation and generated worker attempt identifier.
             *
             * @param owner active owner lease
             * @param reservation fresh reservation
             * @param decision invoke policy decision
             * @param workerRequestId 32-hex worker attempt ID
             */
            void bindReservation(Lease owner, Reservation reservation, Decision decision, String workerRequestId) {
                synchronized (mailboxLock) {
                    this.boundOwner = owner;
                    this.boundReservation = reservation;
                    this.boundDecision = decision;
                    this.boundWorkerRequestId = workerRequestId;
                }
            }

            /**
             * Returns the 32-digit lowercase hex worker attempt ID allocated for a NEW reservation.
             *
             * @return allocated worker attempt ID or {@code null}
             */
            public String workerRequestId() {
                synchronized (mailboxLock) {
                    return boundWorkerRequestId;
                }
            }

            /**
             * Returns the reservation bound to this forward handle.
             *
             * @return bound reservation
             */
            public Reservation reservation() {
                synchronized (mailboxLock) {
                    return boundReservation;
                }
            }

            /**
             * Returns the invoke decision bound to this forward handle.
             *
             * @return bound decision
             */
            public Decision decision() {
                synchronized (mailboxLock) {
                    return boundDecision;
                }
            }

            /**
             * Returns the owner lease bound to this forward handle.
             *
             * @return bound owner lease
             */
            public Lease owner() {
                synchronized (mailboxLock) {
                    return boundOwner;
                }
            }

            /**
             * Returns how many authorized cancellation attempts were created for this handle.
             *
             * @return cancellation attempt count
             */
            public int cancelAttemptCount() {
                return cancelAttempts.get();
            }

            /**
             * Fails both {@link #accepted()} and {@link #result()} with the same sanitized
             * {@link DeviceException} before acceptance.
             *
             * @param ex failure to report
             */
            public void failBeforeAccept(DeviceException ex) {
                synchronized (mailboxLock) {
                    acceptedFuture.completeExceptionally(ex);
                    resultFuture.completeExceptionally(ex);
                    progressChannel.complete();
                }
            }

            /**
             * Completes {@link #accepted()} and flushes any terminal result buffered while waiting
             * for acceptance so {@code accepted} is strictly observed first.
             */
            public void markAccepted() {
                DispatchResult toDeliver = null;
                Throwable errToDeliver = null;
                synchronized (mailboxLock) {
                    if (acceptedDelivered) {
                        return;
                    }
                    acceptedDelivered = true;
                    toDeliver = bufferedResult;
                    bufferedResult = null;
                    errToDeliver = bufferedObservationError;
                    bufferedObservationError = null;
                }
                acceptedFuture.complete(null);
                if (toDeliver != null) {
                    resultFuture.complete(toDeliver);
                    progressChannel.complete();
                } else if (errToDeliver != null) {
                    resultFuture.completeExceptionally(errToDeliver);
                    progressChannel.complete();
                }
            }

            /**
             * Offers a worker progress notice, translating attempt-scoped stream IDs to the
             * upstream request ID.
             *
             * @param workerProgress progress emitted by the worker
             * @return {@code true} if queued immediately, {@code false} if coalesced or closed
             */
            public boolean deliverWorkerProgress(Progress workerProgress) {
                String workerId = workerRequestId();
                Progress translated = workerId == null
                        ? workerProgress
                        : ControlRules.translateRelayProgress(
                                workerProgress, workerId, request.options().requestId());
                return progressChannel.offer(translated);
            }

            /**
             * Delivers a terminal {@link DispatchResult}, buffering it until {@link #markAccepted()}
             * completes if acceptance has not yet been observed.
             *
             * @param result terminal dispatch result
             */
            public void completeResult(DispatchResult result) {
                boolean deliverNow;
                synchronized (mailboxLock) {
                    if (!acceptedDelivered) {
                        bufferedResult = result;
                        return;
                    }
                    deliverNow = true;
                }
                if (deliverNow) {
                    resultFuture.complete(result);
                    progressChannel.complete();
                }
            }

            /**
             * Fails observation after acceptance (e.g., {@code UNKNOWN} on link loss).
             *
             * @param ex sanitized observation exception
             */
            public void failObservation(DeviceException ex) {
                synchronized (mailboxLock) {
                    if (!acceptedDelivered) {
                        bufferedObservationError = ex;
                        return;
                    }
                }
                resultFuture.completeExceptionally(ex);
                progressChannel.complete();
            }

            /**
             * Returns the acceptance completion stage.
             *
             * @return non-null acceptance stage
             */
            @Override
            public CompletionStage<Void> accepted() {
                return acceptedFuture.minimalCompletionStage();
            }

            /**
             * Returns the terminal result completion stage.
             *
             * @return non-null result stage
             */
            @Override
            public CompletionStage<DispatchResult> result() {
                return resultFuture.minimalCompletionStage();
            }

            /**
             * Returns the coalescing progress publisher.
             *
             * @return non-null progress publisher
             */
            @Override
            public Flow.Publisher<Progress> progress() {
                return progressChannel;
            }

            /**
             * Evaluates independent {@code CANCEL} permission and shares the single cancellation
             * stage across repeated calls.
             *
             * @param reason safe cancellation reason identifier
             * @return stage resolving to correlated {@link CancelAck} or failing with
             *     {@link DeviceException}
             */
            @Override
            public CompletionStage<CancelAck> cancel(String reason) {
                FieldLimits.requirePlainId(reason, "reason");
                if (!request.method().cancellable()) {
                    return CompletableFuture.failedFuture(new DeviceException(new Problem(
                            "UNSUPPORTED", "Capability is not cancellable", false, 0L, request.options().traceId())));
                }
                synchronized (mailboxLock) {
                    if (sharedCancelStage != null) {
                        return sharedCancelStage;
                    }
                    CompletableFuture<CancelAck> stage = new CompletableFuture<>();
                    authority.decideCancellation(request, reason).whenComplete((dec, err) -> {
                        if (err != null) {
                            stage.completeExceptionally(unwrap(err, request.options().traceId()));
                            return;
                        }
                        if (dec.verdict() != Verdict.ALLOW) {
                            stage.completeExceptionally(ProofGuard.accessDenied(
                                    "Cancellation denied", request.options().traceId()));
                            return;
                        }
                        cancelAttempts.incrementAndGet();
                        CancelState state = resultFuture.isDone()
                                ? CancelState.FINISHED
                                : CancelState.DELIVERED;
                        stage.complete(new CancelAck(request.options().requestId(), state));
                    });
                    sharedCancelStage = stage.minimalCompletionStage();
                    return sharedCancelStage;
                }
            }
        }
    }
}
