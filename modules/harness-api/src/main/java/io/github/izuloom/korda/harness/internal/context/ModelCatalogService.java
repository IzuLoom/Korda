package io.github.izuloom.korda.harness.internal.context;

import io.github.izuloom.korda.harness.AgentDriver;
import io.github.izuloom.korda.harness.BranchId;
import io.github.izuloom.korda.harness.CallContext;
import io.github.izuloom.korda.harness.Cursor;
import io.github.izuloom.korda.harness.Head;
import io.github.izuloom.korda.harness.ModelCard;
import io.github.izuloom.korda.harness.ModelCatalog;
import io.github.izuloom.korda.harness.ModelCheck;
import io.github.izuloom.korda.harness.ModelFeature;
import io.github.izuloom.korda.harness.ModelFilter;
import io.github.izuloom.korda.harness.ModelReason;
import io.github.izuloom.korda.harness.ModelRef;
import io.github.izuloom.korda.harness.ModelSelection;
import io.github.izuloom.korda.harness.Page;
import io.github.izuloom.korda.harness.Support;
import io.github.izuloom.korda.harness.internal.Validation;
import io.github.izuloom.korda.harness.internal.history.BranchService;
import io.github.izuloom.korda.harness.internal.store.ScopeChecks;
import io.github.izuloom.korda.harness.internal.store.StoreCodec;
import java.time.Clock;
import java.util.Map;
import java.util.concurrent.CompletionStage;

/**
 * Policy-enforcing {@link ModelCatalog} facade delegating read/check operations to the host
 * catalog and routing {@link #select} through the coordinator's {@link BranchService} CAS.
 *
 * <p>Never falls back silently to another model when a model check fails or a required feature
 * is unsupported or unknown.</p>
 */
public final class ModelCatalogService implements ModelCatalog {
    private final ModelCatalog delegate;
    private final BranchService branches;
    private final AgentDriver driver;
    private final Clock clock;
    private final String app;

    /**
     * Creates a {@link ModelCatalogService}.
     *
     * @param delegate host-supplied read-only model catalog
     * @param branches coordinator branch service owning branch model CAS
     * @param driver trusted agent driver for authorization
     * @param clock borrowed UTC clock
     * @param app configured application identifier
     */
    public ModelCatalogService(
            ModelCatalog delegate,
            BranchService branches,
            AgentDriver driver,
            Clock clock,
            String app) {
        this.delegate = Validation.requireNonNull(delegate, "delegate");
        this.branches = Validation.requireNonNull(branches, "branches");
        this.driver = Validation.requireNonNull(driver, "driver");
        this.clock = Validation.requireNonNull(clock, "clock");
        this.app = Validation.requireNonBlank(app, "app");
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<Page<ModelCard>> list(ModelFilter filter, Cursor cursor, CallContext caller) {
        Validation.requireNonNull(filter, "filter");
        Validation.requireNonNull(cursor, "cursor");
        Validation.requireNonNull(caller, "caller");
        return ScopeChecks.authorize(
                        driver, clock, "ModelCatalog.list", app,
                        Map.of("location", filter.location(), "limit", filter.limit(), "cursor", cursor.value()), caller)
                .thenCompose(scope -> delegate.list(filter, cursor, caller));
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<ModelCard> describe(ModelRef model, CallContext caller) {
        Validation.requireNonNull(model, "model");
        Validation.requireNonNull(caller, "caller");
        return ScopeChecks.authorize(
                        driver, clock, "ModelCatalog.describe", app, StoreCodec.encodeModelRef(model), caller)
                .thenCompose(scope -> delegate.describe(model, caller));
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<ModelCard> refresh(ModelRef model, CallContext caller) {
        Validation.requireNonNull(model, "model");
        Validation.requireNonNull(caller, "caller");
        return ScopeChecks.authorize(
                        driver, clock, "ModelCatalog.refresh", app, StoreCodec.encodeModelRef(model), caller)
                .thenCompose(scope -> delegate.refresh(model, caller));
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<ModelCheck> check(ModelSelection selection, CallContext caller) {
        Validation.requireNonNull(selection, "selection");
        Validation.requireNonNull(caller, "caller");
        return ScopeChecks.authorize(
                        driver, clock, "ModelCatalog.check", app, StoreCodec.encodeModelSelection(selection), caller)
                .thenCompose(scope -> delegate.check(selection, caller));
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public CompletionStage<Head> select(
            BranchId branch,
            ModelSelection selection,
            Head expectedHead,
            CallContext caller) {
        Validation.requireNonNull(branch, "branch");
        Validation.requireNonNull(selection, "selection");
        Validation.requireNonNull(expectedHead, "expectedHead");
        Validation.requireNonNull(caller, "caller");
        Map<String, Object> input = Map.of(
                "branchId", branch.value(),
                "selection", StoreCodec.encodeModelSelection(selection),
                "expectedHead", StoreCodec.encodeHead(expectedHead));
        return ScopeChecks.authorize(driver, clock, "ModelCatalog.select", app, input, caller)
                .thenCompose(scope -> verifyEligible(selection, caller)
                        .thenCompose(check -> branches.selectModel(scope, branch, selection, expectedHead, caller.traceId())));
    }

    /**
     * Performs a fresh authoritative eligibility check and refuses unsupported, unknown, or unavailable selections.
     *
     * @param selection model selection to validate
     * @param caller authenticated caller
     * @return stage resolving to the verified {@link ModelCheck} or failing with {@code UNSUPPORTED} / {@code DENIED}
     */
    public CompletionStage<ModelCheck> verifyEligible(ModelSelection selection, CallContext caller) {
        return delegate.check(selection, caller).thenApply(check -> {
            if (check == null) {
                throw ScopeChecks.exception("UNSUPPORTED", "Model check returned no result", false, caller.traceId());
            }
            if (!check.model().equals(selection.model())) {
                throw ScopeChecks.exception("UNSUPPORTED", "Model check returned mismatched model reference", false, caller.traceId());
            }
            if (check.reason() != ModelReason.AVAILABLE) {
                String code = check.reason() == ModelReason.IAM_DENIED ? "DENIED" : "UNSUPPORTED";
                throw ScopeChecks.exception(code, "Selected model is unavailable: " + check.reason(), false, caller.traceId());
            }
            for (ModelFeature required : selection.required()) {
                Support sup = check.features().getOrDefault(required, Support.UNKNOWN);
                if (sup != Support.SUPPORTED) {
                    throw ScopeChecks.exception(
                            "UNSUPPORTED", "Selected model does not support required feature " + required, false, caller.traceId());
                }
            }
            return check;
        });
    }
}
