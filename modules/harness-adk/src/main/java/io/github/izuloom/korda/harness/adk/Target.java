package io.github.izuloom.korda.harness.adk;

import io.github.izuloom.korda.harness.adk.internal.AdkChecks;

import io.github.izuloom.korda.harness.ModelRef;
import io.github.izuloom.korda.harness.ToolKey;
import io.github.izuloom.korda.harness.ToolTarget;
import io.github.izuloom.korda.harness.WorkspaceBinding;
import java.util.Optional;
import java.util.Set;

/**
 * Immutable target descriptor submitted to {@link PolicyService#evaluate(Action, Scope, InputDigest, Target)}.
 *
 * <p>Identifies the exact operation name alongside optional model, tool, device target, workspace
 * binding, and classified source references.</p>
 *
 * @param operation non-blank exact operation identifier (for example interface and method name)
 * @param model optional explicit target model reference
 * @param tool optional explicit target tool key
 * @param device optional explicit target execution device
 * @param workspace optional explicit target workspace binding
 * @param sourceRefs immutable set of non-blank source references contributing to the operation
 */
public record Target(
        String operation,
        Optional<ModelRef> model,
        Optional<ToolKey> tool,
        Optional<ToolTarget> device,
        Optional<WorkspaceBinding> workspace,
        Set<String> sourceRefs) {

    /**
     * Validates non-blank operation, non-null {@link Optional} containers, and defensively copies
     * {@code sourceRefs}.
     *
     * @throws NullPointerException if any component or {@code sourceRefs} element is null
     * @throws IllegalArgumentException if {@code operation} or any {@code sourceRefs} element is blank
     */
    public Target {
        AdkChecks.requireNonBlank(operation, "operation");
        AdkChecks.requireOptional(model, "model");
        AdkChecks.requireOptional(tool, "tool");
        AdkChecks.requireOptional(device, "device");
        AdkChecks.requireOptional(workspace, "workspace");
        sourceRefs = AdkChecks.copyNonBlankSet(sourceRefs, "sourceRefs");
    }
}
