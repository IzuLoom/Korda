package io.github.izuloom.korda.harness.adk.internal.usage;

import io.github.izuloom.korda.harness.CallContext;
import io.github.izuloom.korda.harness.ContextQuery;
import io.github.izuloom.korda.harness.Cursor;
import io.github.izuloom.korda.harness.ModelCallId;
import io.github.izuloom.korda.harness.Page;
import io.github.izuloom.korda.harness.RunId;
import io.github.izuloom.korda.harness.SessionId;
import io.github.izuloom.korda.harness.adk.Action;
import io.github.izuloom.korda.harness.adk.CloudProfile;
import io.github.izuloom.korda.harness.adk.InputDigest;
import io.github.izuloom.korda.harness.adk.Scope;
import io.github.izuloom.korda.harness.adk.Target;
import io.github.izuloom.korda.harness.adk.internal.AdkChecks;
import io.github.izuloom.korda.harness.adk.internal.cloud.PolicyCheck;
import io.github.izuloom.korda.harness.usage.AttemptUsage;
import io.github.izuloom.korda.harness.usage.CallUsage;
import io.github.izuloom.korda.harness.usage.ContextBudget;
import io.github.izuloom.korda.harness.usage.RawUsageRef;
import io.github.izuloom.korda.harness.usage.RollupOptions;
import io.github.izuloom.korda.harness.usage.UsageAccess;
import io.github.izuloom.korda.harness.usage.UsageBreakdown;
import io.github.izuloom.korda.harness.usage.UsageEvent;
import io.github.izuloom.korda.harness.usage.UsageFactId;
import io.github.izuloom.korda.harness.usage.UsageLedger;
import io.github.izuloom.korda.harness.usage.UsageLedgers;
import io.github.izuloom.korda.harness.usage.UsageQuery;
import io.github.izuloom.korda.harness.usage.UsageScope;
import io.github.izuloom.korda.harness.usage.UsageService;
import io.github.izuloom.korda.harness.usage.UsageSink;
import io.github.izuloom.korda.harness.usage.UsageStore;
import io.github.izuloom.korda.harness.usage.UsageSummary;
import java.time.Clock;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiFunction;
import java.util.function.Supplier;

/**
 * Partition-scoped {@link UsageService} router opening one {@link UsageLedger} single-flight per
 * authorized {@code (namespace, app, "google-cloud")} partition and awaiting recovery before
 * exposing read or write facets.
 */
public final class UsageRouter implements UsageService, AutoCloseable {
    private final String app;
    private final String providerScope;
    private final Supplier<UsageStore> storeSupplier;
    private final PolicyCheck policyCheck;
    private final BiFunction<ContextQuery, CallContext, CompletionStage<ContextBudget>> contextCalculator;
    private final Clock clock;
    private final Executor worker;
    private final ConcurrentHashMap<String, CompletableFuture<UsageLedger>> ledgers = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean();

    /** Constructs a partition-scoped usage router without performing I/O. */
    public UsageRouter(
            String app,
            CloudProfile profile,
            Supplier<UsageStore> storeSupplier,
            PolicyCheck policyCheck,
            BiFunction<ContextQuery, CallContext, CompletionStage<ContextBudget>> contextCalculator,
            Clock clock,
            Executor worker) {
        this.app = AdkChecks.requireNonBlank(app, "app");
        this.providerScope = deriveProviderScope(profile);
        this.storeSupplier = AdkChecks.requireNonNull(storeSupplier, "storeSupplier");
        this.policyCheck = AdkChecks.requireNonNull(policyCheck, "policyCheck");
        this.contextCalculator = AdkChecks.requireNonNull(contextCalculator, "contextCalculator");
        this.clock = AdkChecks.requireNonNull(clock, "clock");
        this.worker = AdkChecks.requireNonNull(worker, "worker");
    }

    /** Derives the canonical ADK usage partition key {@code SHA-256(JCS([namespace, app, "google-cloud"]))}. */
    public static String derivePartition(String namespace, String app) {
        return AdkChecks.sha256Utf8(AdkChecks.toJcs(List.of(namespace, app, "google-cloud")));
    }

    /** Derives the canonical providerScope {@code SHA-256(JCS(["google-cloud", project, location, apiVersion]))}. */
    public static String deriveProviderScope(CloudProfile profile) {
        AdkChecks.requireNonNull(profile, "profile");
        return AdkChecks.sha256Utf8(AdkChecks.toJcs(List.of(
                "google-cloud", profile.project(), profile.location(), profile.apiVersion())));
    }

    /** Returns the bound provider scope digest. */
    public String providerScope() {
        return providerScope;
    }

    /** Opens or reuses the recovered {@link UsageLedger} for {@code caller}'s namespace. */
    public CompletionStage<UsageLedger> ledgerFor(CallContext caller) {
        AdkChecks.requireNonNull(caller, "caller");
        if (closed.get()) {
            return CompletableFuture.failedFuture(
                    AdkChecks.failure("CLOSED", "UsageRouter is closed", false, caller.requestId()));
        }
        String partition = derivePartition(caller.namespace(), app);
        CompletableFuture<UsageLedger> existing = ledgers.get(partition);
        if (existing != null) {
            return existing;
        }
        CompletableFuture<UsageLedger> opening = new CompletableFuture<>();
        CompletableFuture<UsageLedger> prior = ledgers.putIfAbsent(partition, opening);
        if (prior != null) {
            return prior;
        }
        UsageAccess access = new UsageAccess() {
            /** Authorizes summary or raw auditor access via {@link PolicyCheck}. */
            @Override
            public CompletionStage<Boolean> permits(UsageScope scope, boolean raw, CallContext ctx) {
                Scope adkScope = PolicyCheck.toScope(ctx);
                Action action = raw ? Action.AUDIT : Action.AUTHORIZE;
                String op = raw ? "UsageService.raw" : "UsageService.read";
                String digest = AdkChecks.sha256Utf8(AdkChecks.toJcs(List.of(
                        op, scope.namespace(), scope.sessionId().value())));
                InputDigest input = new InputDigest(digest, policyCheck.policyVersion(), ctx.requestId());
                Target target = new Target(
                        op, Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(), Set.of());
                return policyCheck.evaluate(action, adkScope, input, target)
                        .handle((d, err) -> err == null && d != null && d.allowed());
            }

            /** Delegates context capacity queries to the adapter context calculator. */
            @Override
            public CompletionStage<ContextBudget> context(ContextQuery query, CallContext ctx) {
                return contextCalculator.apply(query, ctx);
            }
        };
        try {
            UsageLedger ledger = UsageLedgers.open(partition, storeSupplier.get(), access, clock, worker);
            ledger.recover().whenComplete((v, err) -> {
                if (err != null) {
                    ledgers.remove(partition, opening);
                    ledger.close();
                    opening.completeExceptionally(err);
                } else if (closed.get()) {
                    ledgers.remove(partition, opening);
                    ledger.close();
                    opening.completeExceptionally(
                            AdkChecks.failure("CLOSED", "UsageRouter closed during recovery", false, caller.requestId()));
                } else {
                    opening.complete(ledger);
                }
            });
        } catch (Throwable t) {
            ledgers.remove(partition, opening);
            opening.completeExceptionally(t);
        }
        return opening;
    }

    /** Returns the trusted write-side {@link UsageSink} for {@code caller}'s partition. */
    public CompletionStage<UsageSink> sinkFor(CallContext caller) {
        return ledgerFor(caller).thenApply(UsageLedger::sink);
    }

    /** {@inheritDoc} */
    @Override
    public CompletionStage<ContextBudget> context(ContextQuery query, CallContext caller) {
        return ledgerFor(caller).thenCompose(l -> l.service().context(query, caller));
    }

    /** {@inheritDoc} */
    @Override
    public CompletionStage<CallUsage> call(ModelCallId id, CallContext caller) {
        return ledgerFor(caller).thenCompose(l -> l.service().call(id, caller));
    }

    /** {@inheritDoc} */
    @Override
    public CompletionStage<Page<AttemptUsage>> attempts(ModelCallId id, Cursor after, CallContext caller) {
        return ledgerFor(caller).thenCompose(l -> l.service().attempts(id, after, caller));
    }

    /** {@inheritDoc} */
    @Override
    public CompletionStage<UsageSummary> run(RunId id, RollupOptions options, CallContext caller) {
        return ledgerFor(caller).thenCompose(l -> l.service().run(id, options, caller));
    }

    /** {@inheritDoc} */
    @Override
    public CompletionStage<UsageSummary> session(SessionId id, RollupOptions options, CallContext caller) {
        return ledgerFor(caller).thenCompose(l -> l.service().session(id, options, caller));
    }

    /** {@inheritDoc} */
    @Override
    public CompletionStage<UsageBreakdown> breakdown(UsageQuery filter, CallContext caller) {
        return ledgerFor(caller).thenCompose(l -> l.service().breakdown(filter, caller));
    }

    /** {@inheritDoc} */
    @Override
    public Flow.Publisher<UsageEvent> watch(UsageScope scope, Cursor after, CallContext caller) {
        return subscriber -> {
            AdkChecks.requireNonNull(subscriber, "subscriber");
            ledgerFor(caller).whenComplete((ledger, err) -> {
                if (err != null) {
                    subscriber.onSubscribe(new Flow.Subscription() {
                        /** No-op request on already-failed watch. */
                        @Override
                        public void request(long n) {}

                        /** No-op cancel on already-failed watch. */
                        @Override
                        public void cancel() {}
                    });
                    subscriber.onError(err);
                } else {
                    ledger.service().watch(scope, after, caller).subscribe(subscriber);
                }
            });
        };
    }

    /** {@inheritDoc} */
    @Override
    public CompletionStage<RawUsageRef> raw(UsageFactId id, CallContext auditor) {
        return ledgerFor(auditor).thenCompose(l -> l.service().raw(id, auditor));
    }

    /** Flushes and closes all owned {@link UsageLedger} instances without closing borrowed stores. */
    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            for (CompletableFuture<UsageLedger> f : ledgers.values()) {
                UsageLedger l = f.getNow(null);
                if (l != null) {
                    try {
                        l.flush().toCompletableFuture().join();
                    } catch (Throwable ignored) {
                        // Best-effort flush on shutdown.
                    }
                    l.close();
                }
            }
            ledgers.clear();
        }
    }
}
