package io.github.izuloom.korda.execution;

import io.github.izuloom.korda.execution.internal.Validation;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Verified reconciliation response combining the latest authorized snapshot with all unresolved
 * obligation codes.
 *
 * @param snapshot latest verified execution snapshot
 * @param outstanding immutable list of uppercase unresolved obligation codes
 */
public record Reconciliation(ExecutionSnapshot snapshot, List<String> outstanding) {
    /**
     * Validates the snapshot and every obligation code and defensively copies {@code outstanding}.
     *
     * @throws NullPointerException if {@code snapshot}, {@code outstanding}, or any element is null
     * @throws IllegalArgumentException if any obligation code violates the uppercase code grammar
     */
    public Reconciliation {
        Objects.requireNonNull(snapshot, "snapshot");
        Objects.requireNonNull(outstanding, "outstanding");
        List<String> copy = new ArrayList<>(outstanding.size());
        for (String code : outstanding) {
            copy.add(Validation.requireProblemCode(code, "outstanding code"));
        }
        outstanding = List.copyOf(copy);
    }

    /**
     * Renders this reconciliation result in redacted form.
     *
     * @return {@code "Reconciliation[redacted]"}
     */
    @Override
    public final String toString() {
        return "Reconciliation[redacted]";
    }
}
