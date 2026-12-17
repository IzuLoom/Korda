package io.github.izuloom.korda.harness;

import java.util.concurrent.CompletionStage;

/**
 * Scoped asynchronous service for exporting redacted telemetry spans.
 *
 * <p>Every export reauthorizes {@link CallContext} and returns only identifiers, allowlisted metrics,
 * and redacted status outcomes — never raw user content.
 */
public interface Traces {
    /**
     * Exports a bounded page of authorized {@link SpanView} records matching {@code filter} after {@code cursor}.
     *
     * @param filter session, optional run, and time-range filter
     * @param cursor empty cursor for the first page, or a scope-bound continuation cursor
     * @param caller authenticated call context
     * @return stage completing with a {@link Page} of redacted {@link SpanView} records
     */
    CompletionStage<Page<SpanView>> export(TraceQuery filter, Cursor cursor, CallContext caller);
}
