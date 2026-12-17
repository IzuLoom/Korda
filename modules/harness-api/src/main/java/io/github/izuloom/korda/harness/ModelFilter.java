package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import java.util.Set;

/**
 * Filter specification for listing model cards in {@link ModelCatalog#list(ModelFilter, Cursor, CallContext)}.
 *
 * @param location non-blank serving region or location filter
 * @param required immutable set of features that returned models must support
 * @param limit maximum number of model cards per page, in the inclusive range {@code [1, 200]}
 */
public record ModelFilter(
        String location,
        Set<ModelFeature> required,
        int limit) {

    /** Validates location, defensively copies required features, and enforces page limit bounds. */
    public ModelFilter {
        Validation.requireNonBlank(location, "location");
        required = Validation.copySet(required, "required");
        Validation.requireRange(limit, 1, 200, "limit");
    }
}
