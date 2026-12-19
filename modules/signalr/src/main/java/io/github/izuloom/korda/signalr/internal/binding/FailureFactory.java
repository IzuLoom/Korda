package io.github.izuloom.korda.signalr.internal.binding;

import io.github.izuloom.korda.signalr.HubFailure;

/**
 * Server-owned factory supplied from the root package to construct {@link HubFailure} instances without reflection.
 */
public interface FailureFactory {

    /**
     * Creates a categorized {@link HubFailure} with a sanitized single-line summary.
     *
     * @param code non-null failure code
     * @param safeSummary non-null safe single-line diagnostic summary
     * @return newly created failure instance
     */
    HubFailure create(HubFailure.Code code, String safeSummary);
}
