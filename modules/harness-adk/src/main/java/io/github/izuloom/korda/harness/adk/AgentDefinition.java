package io.github.izuloom.korda.harness.adk;

import io.github.izuloom.korda.harness.adk.internal.AdkChecks;

import io.github.izuloom.korda.harness.GenerationOptions;
import io.github.izuloom.korda.harness.ModelRef;
import io.github.izuloom.korda.harness.ToolKey;
import java.util.List;
import java.util.Set;

/**
 * Immutable allowlisted agent tree definition assembled into a frozen ADK agent hierarchy per run.
 *
 * <p>Every node requires a portable name matching {@code [A-Za-z][A-Za-z0-9]{0,62}} excluding
 * {@code user}, a non-blank immutable version, and a pinned {@code sha256:<64 hex>} instruction
 * reference resolved via {@link InstructionSource}. {@link Workflow#SINGLE} nodes are leaves with
 * no children; {@link Workflow#SEQUENTIAL} and {@link Workflow#PARALLEL} nodes require nonempty
 * ordered children. Trees are bounded to depth {@code 8}, total {@code 32} nodes, globally distinct
 * names, and no cycles.</p>
 *
 * @param name portable globally unique agent identifier excluding {@code user}
 * @param version non-blank immutable agent version string
 * @param instructionRef pinned {@code sha256:<64 lowercase hex>} instruction digest reference
 * @param model explicit versioned model reference for this node
 * @param options validated generation options for this node
 * @param toolKeys immutable set of allowlisted tool keys owned directly by this node
 * @param children immutable ordered child agent definitions (empty for {@link Workflow#SINGLE})
 * @param workflow v1 orchestration workflow mode for this node
 */
public record AgentDefinition(
        String name,
        String version,
        String instructionRef,
        ModelRef model,
        GenerationOptions options,
        Set<ToolKey> toolKeys,
        List<AgentDefinition> children,
        Workflow workflow) {

    /**
     * Validates node identity, instruction reference, workflow shape, and tree depth/size/uniqueness
     * invariants synchronously without performing I/O.
     *
     * @throws NullPointerException if any component or collection element is null
     * @throws IllegalArgumentException if {@code name}, {@code version}, {@code instructionRef},
     *     workflow-child shape, depth ({@code > 8}), total count ({@code > 32}), or name uniqueness
     *     is violated
     */
    public AgentDefinition {
        AdkChecks.requireAgentName(name, "name");
        AdkChecks.requireIdentifier(version, "version");
        AdkChecks.requireInstructionRef(instructionRef, "instructionRef");
        AdkChecks.requireNonNull(model, "model");
        AdkChecks.requireNonNull(options, "options");
        toolKeys = AdkChecks.copySet(toolKeys, "toolKeys");
        children = AdkChecks.copyList(children, "children");
        AdkChecks.requireNonNull(workflow, "workflow");
        if (workflow == Workflow.SINGLE && !children.isEmpty()) {
            throw new IllegalArgumentException("SINGLE workflow node must not declare children");
        }
        if ((workflow == Workflow.SEQUENTIAL || workflow == Workflow.PARALLEL) && children.isEmpty()) {
            throw new IllegalArgumentException(workflow + " workflow node requires nonempty children");
        }
        AdkChecks.validateAgentTree(name, children);
    }
}
