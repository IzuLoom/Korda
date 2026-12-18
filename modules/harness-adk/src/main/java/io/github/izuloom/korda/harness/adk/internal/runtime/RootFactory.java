package io.github.izuloom.korda.harness.adk.internal.runtime;

import com.google.adk.agents.BaseAgent;
import com.google.adk.agents.Instruction;
import com.google.adk.agents.LlmAgent;
import com.google.adk.agents.ParallelAgent;
import com.google.adk.agents.SequentialAgent;
import com.google.adk.models.BaseLlm;
import com.google.adk.tools.BaseTool;
import io.github.izuloom.korda.harness.Effect;
import io.github.izuloom.korda.harness.RegisteredTool;
import io.github.izuloom.korda.harness.RunChannel;
import io.github.izuloom.korda.harness.ToolKey;
import io.github.izuloom.korda.harness.adk.AgentDefinition;
import io.github.izuloom.korda.harness.adk.Workflow;
import io.github.izuloom.korda.harness.adk.internal.AdkChecks;
import io.github.izuloom.korda.harness.adk.internal.cloud.PolicyCheck;
import io.github.izuloom.korda.harness.adk.internal.model.MeteredGemini;
import io.github.izuloom.korda.harness.adk.internal.tool.BoundTool;
import io.github.izuloom.korda.harness.adk.internal.tool.ProposalDispatcher;
import io.github.izuloom.korda.harness.adk.internal.tool.ToolAliases;
import io.github.izuloom.korda.harness.adk.internal.usage.AttemptCollector;
import io.github.izuloom.korda.harness.usage.Purpose;
import io.reactivex.rxjava3.core.Scheduler;
import io.reactivex.rxjava3.core.Single;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * Builds one fresh, isolated ADK {@link BaseAgent} tree per active run from an immutable
 * {@link AgentDefinition} (AD-6 / AD-S01 / AD-S06 / AD-R01 / AD-R02).
 *
 * <p>Attaches verified system instructions via {@link Instruction.Provider} so ADK's
 * {@code canonicalInstruction} reports {@code true} and never performs template/state
 * interpolation. Rejects any {@link Workflow#PARALLEL} subtree containing a mutating
 * ({@link Effect#WRITE} or {@link Effect#EXECUTE}) tool. Binds each node to its own
 * {@link MeteredGemini} sharing a single atomic root call budget.</p>
 */
public final class RootFactory {
    /** Prevents instantiation of this static factory class. */
    private RootFactory() {
        throw new UnsupportedOperationException("RootFactory cannot be instantiated");
    }

    /**
     * Validates that no {@link Workflow#PARALLEL} branch declares a mutating tool.
     *
     * @param node root or child agent definition
     * @param resolvedTools resolved tool definitions by key
     * @param inParallel whether an ancestor workflow is {@link Workflow#PARALLEL}
     */
    public static void validateParallelSafety(
            AgentDefinition node, Map<ToolKey, RegisteredTool<?, ?>> resolvedTools, boolean inParallel) {
        boolean parallelHere = inParallel || node.workflow() == Workflow.PARALLEL;
        if (parallelHere) {
            for (ToolKey key : node.toolKeys()) {
                RegisteredTool<?, ?> tool = resolvedTools.get(key);
                if (tool != null && tool.definition().effect() != Effect.READ) {
                    throw new IllegalArgumentException(
                            "Mutating tool forbidden inside PARALLEL workflow: " + key);
                }
            }
        }
        for (AgentDefinition child : node.children()) {
            validateParallelSafety(child, resolvedTools, parallelHere);
        }
    }

    /**
     * Builds an isolated ADK {@link BaseAgent} hierarchy for one run.
     *
     * @param root immutable root agent definition
     * @param verifiedInstructions map of node name to exact SHA-256 verified UTF-8 instruction text
     * @param resolvedTools authorized frozen tool bindings for this run
     * @param llmFactory factory producing an underlying {@link BaseLlm} per node
     * @param channel active run channel
     * @param remainingRootCalls shared atomic root call budget
     * @param policyCheck fail-closed policy evaluator
     * @param collector optional usage attempt collector
     * @param dispatcher run-scoped tool proposal dispatcher
     * @param parallelScheduler bounded RxJava scheduler for {@link ParallelAgent}
     * @param clock UTC clock
     * @return freshly constructed ADK {@link BaseAgent}
     */
    public static BaseAgent buildTree(
            AgentDefinition root,
            Map<String, String> verifiedInstructions,
            Map<ToolKey, RegisteredTool<?, ?>> resolvedTools,
            Function<AgentDefinition, BaseLlm> llmFactory,
            RunChannel channel,
            AtomicInteger remainingRootCalls,
            PolicyCheck policyCheck,
            AttemptCollector collector,
            ProposalDispatcher dispatcher,
            Scheduler parallelScheduler,
            Clock clock) {
        validateParallelSafety(root, resolvedTools, false);
        return buildNode(
                root,
                true,
                verifiedInstructions,
                resolvedTools,
                llmFactory,
                channel,
                remainingRootCalls,
                policyCheck,
                collector,
                dispatcher,
                parallelScheduler,
                clock);
    }

    /** Recursively builds one ADK agent node ({@link LlmAgent}, {@link SequentialAgent}, or {@link ParallelAgent}). */
    private static BaseAgent buildNode(
            AgentDefinition node,
            boolean isRoot,
            Map<String, String> verifiedInstructions,
            Map<ToolKey, RegisteredTool<?, ?>> resolvedTools,
            Function<AgentDefinition, BaseLlm> llmFactory,
            RunChannel channel,
            AtomicInteger remainingRootCalls,
            PolicyCheck policyCheck,
            AttemptCollector collector,
            ProposalDispatcher dispatcher,
            Scheduler parallelScheduler,
            Clock clock) {
        return switch (node.workflow()) {
            case SINGLE -> {
                String instructionText = AdkChecks.requireNonNull(
                        verifiedInstructions.get(node.name()), "verified instruction for " + node.name());
                String instructionDigest = node.instructionRef().substring("sha256:".length());
                BaseLlm rawLlm = AdkChecks.requireNonNull(llmFactory.apply(node), "llmFactory");
                MeteredGemini metered = new MeteredGemini(
                        rawLlm,
                        node.name(),
                        node.model(),
                        isRoot ? Purpose.ANSWER : Purpose.SUBAGENT,
                        channel,
                        List.of(),
                        remainingRootCalls,
                        policyCheck,
                        collector,
                        clock,
                        instructionDigest);
                ToolAliases aliases = ToolAliases.freeze(node.toolKeys());
                List<BaseTool> tools = new ArrayList<>();
                for (ToolKey key : aliases.orderedKeys()) {
                    RegisteredTool<?, ?> rt = resolvedTools.get(key);
                    if (rt == null) {
                        throw AdkChecks.failure(
                                "DENIED", "Authorized tool missing from registry: " + key, false, channel.caller().requestId());
                    }
                    String alias = aliases.resolveAlias(key).orElseThrow();
                    tools.add(new BoundTool<>(alias, rt, dispatcher));
                }
                yield LlmAgent.builder()
                        .name(node.name())
                        .description("Korda agent " + node.name() + " v" + node.version())
                        .model(metered)
                        .instruction(new Instruction.Provider(ctx -> Single.just(instructionText)))
                        .tools(tools)
                        .disallowTransferToParent(true)
                        .disallowTransferToPeers(true)
                        .build();
            }
            case SEQUENTIAL -> {
                List<BaseAgent> subAgents = new ArrayList<>(node.children().size());
                for (AgentDefinition child : node.children()) {
                    subAgents.add(buildNode(
                            child, false, verifiedInstructions, resolvedTools, llmFactory,
                            channel, remainingRootCalls, policyCheck, collector, dispatcher, parallelScheduler, clock));
                }
                yield SequentialAgent.builder()
                        .name(node.name())
                        .description("Korda sequential workflow " + node.name())
                        .subAgents(subAgents)
                        .build();
            }
            case PARALLEL -> {
                List<BaseAgent> subAgents = new ArrayList<>(node.children().size());
                for (AgentDefinition child : node.children()) {
                    subAgents.add(buildNode(
                            child, false, verifiedInstructions, resolvedTools, llmFactory,
                            channel, remainingRootCalls, policyCheck, collector, dispatcher, parallelScheduler, clock));
                }
                ParallelAgent.Builder pb = ParallelAgent.builder()
                        .name(node.name())
                        .description("Korda parallel workflow " + node.name())
                        .subAgents(subAgents);
                if (parallelScheduler != null) {
                    pb.scheduler(parallelScheduler);
                }
                yield pb.build();
            }
        };
    }
}
