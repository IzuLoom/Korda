package io.github.izuloom.korda.harness.usage;

import io.github.izuloom.korda.harness.CallContext;
import io.github.izuloom.korda.harness.ContextQuery;
import io.github.izuloom.korda.harness.Cursor;
import io.github.izuloom.korda.harness.ModelCallId;
import io.github.izuloom.korda.harness.Page;
import io.github.izuloom.korda.harness.RunId;
import io.github.izuloom.korda.harness.SessionId;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;

/**
 * Read-only query and observation service for context capacity and metered model usage.
 *
 * <p>Every read and watch delivery re-evaluates caller authorization via {@link UsageAccess}.
 * Rollups evaluate set union over physical facts at one pinned ledger watermark, and watching
 * never alters capture or advances durable store acknowledgments.</p>
 */
public interface UsageService {
    /**
     * Evaluates request-scoped context capacity independently of historical session usage.
     *
     * @param query context capacity query
     * @param caller authenticated caller context
     * @return stage completing with the calculated {@link ContextBudget}
     */
    CompletionStage<ContextBudget> context(ContextQuery query, CallContext caller);

    /**
     * Returns the aggregated usage view for a single logical model call.
     *
     * @param id logical model call identifier
     * @param caller authenticated caller context
     * @return stage completing with the authorized {@link CallUsage}
     */
    CompletionStage<CallUsage> call(ModelCallId id, CallContext caller);

    /**
     * Pages physical attempts for a logical model call ordered by {@code (submittedAt, attemptId)}.
     *
     * @param id logical model call identifier
     * @param after empty cursor for the first page, or an exclusive opaque cursor from a prior page
     * @param caller authenticated caller context
     * @return stage completing with a page of up to 50 {@link AttemptUsage} items at a fixed watermark
     */
    CompletionStage<Page<AttemptUsage>> attempts(ModelCallId id, Cursor after, CallContext caller);

    /**
     * Computes a watermark-consistent usage summary for a run scope.
     *
     * @param id run identifier
     * @param options descendant inclusion, watermark, and half-open time-range options
     * @param caller authenticated caller context
     * @return stage completing with the authorized {@link UsageSummary}
     */
    CompletionStage<UsageSummary> run(RunId id, RollupOptions options, CallContext caller);

    /**
     * Computes a watermark-consistent usage summary for a session scope.
     *
     * @param id session identifier
     * @param options descendant inclusion, watermark, and half-open time-range options
     * @param caller authenticated caller context
     * @return stage completing with the authorized {@link UsageSummary}
     */
    CompletionStage<UsageSummary> session(SessionId id, RollupOptions options, CallContext caller);

    /**
     * Computes a grouped usage breakdown partitioned by {@link UsageQuery#groupBy()}.
     *
     * @param filter scope, rollup options, and grouping dimension
     * @param caller authenticated caller context
     * @return stage completing with disjoint group summaries at one snapshot watermark
     */
    CompletionStage<UsageBreakdown> breakdown(UsageQuery filter, CallContext caller);

    /**
     * Subscribes to authorized {@link UsageEvent} notifications strictly after {@code after}.
     *
     * @param scope authorization and filtering scope
     * @param after empty cursor to start from the origin, or an exclusive scope-bound resume cursor
     * @param caller authenticated caller context
     * @return reactive publisher emitting events with fresh caller-bound resume cursors
     */
    Flow.Publisher<UsageEvent> watch(UsageScope scope, Cursor after, CallContext caller);

    /**
     * Looks up the auditor-protected {@link RawUsageRef} for a usage fact.
     *
     * <p>Requires a distinct raw-access auditor grant. Returns {@code GONE} to an authorized
     * auditor when the raw reference has expired, and {@code DENIED} without disclosing existence
     * when unauthorized.</p>
     *
     * @param id usage fact identifier
     * @param auditor authenticated auditor context
     * @return stage completing with the non-expired {@link RawUsageRef}
     */
    CompletionStage<RawUsageRef> raw(UsageFactId id, CallContext auditor);
}
