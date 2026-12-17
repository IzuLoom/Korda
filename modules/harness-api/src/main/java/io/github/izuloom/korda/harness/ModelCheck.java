package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Authoritative verification result describing per-feature support, provenance, location, and
 * limitations for a {@link ModelRef}.
 *
 * @param model the evaluated model reference
 * @param features immutable map from model features to their support status
 * @param reason overall availability or refusal reason code
 * @param provenance non-blank provenance label identifying how this check was obtained
 * @param location non-blank serving region or location identifier
 * @param verifiedAt UTC instant when this capability check was verified
 * @param limitations immutable list of non-blank human-safe limitation notes
 */
public record ModelCheck(
        ModelRef model,
        Map<ModelFeature, Support> features,
        ModelReason reason,
        String provenance,
        String location,
        Instant verifiedAt,
        List<String> limitations) {

    /** Validates all fields and defensively copies feature map and limitations list synchronously. */
    public ModelCheck {
        Validation.requireNonNull(model, "model");
        features = Validation.copyMap(features, "features");
        Validation.requireNonNull(reason, "reason");
        Validation.requireNonBlank(provenance, "provenance");
        Validation.requireNonBlank(location, "location");
        Validation.requireNonNull(verifiedAt, "verifiedAt");
        limitations = Validation.copyList(limitations, "limitations");
        for (String limitation : limitations) {
            Validation.requireNonBlank(limitation, "limitations element");
        }
    }
}
