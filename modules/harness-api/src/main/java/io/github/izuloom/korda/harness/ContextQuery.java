package io.github.izuloom.korda.harness;

import io.github.izuloom.korda.harness.internal.Validation;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Immutable specification of the history, model, tools, skills, memories, retrieval hits, and
 * attachments requested for a context snapshot.
 *
 * @param sessionId the session identifier
 * @param branchId the branch identifier
 * @param head the committed branch head to snapshot
 * @param model the model selection governing token limits and features
 * @param policy the context policy governing budget reserves and truncation
 * @param tools immutable set of tool keys projected into the request
 * @param skills immutable ordered list of skill selections to include
 * @param memories immutable ordered list of memory identifiers to include
 * @param retrieval immutable ordered list of retrieval hits to include
 * @param attachments immutable ordered list of artifact identifiers to attach
 * @param cacheRef optional non-blank provider cache reference
 */
public record ContextQuery(
        SessionId sessionId,
        BranchId branchId,
        Head head,
        ModelSelection model,
        ContextPolicy policy,
        Set<ToolKey> tools,
        List<SkillSelection> skills,
        List<MemoryId> memories,
        List<Hit> retrieval,
        List<ArtifactId> attachments,
        Optional<String> cacheRef) {

    /** Validates all query inputs and defensively copies all collections. */
    public ContextQuery {
        Validation.requireNonNull(sessionId, "sessionId");
        Validation.requireNonNull(branchId, "branchId");
        Validation.requireNonNull(head, "head");
        Validation.requireNonNull(model, "model");
        Validation.requireNonNull(policy, "policy");
        tools = Validation.copySet(tools, "tools");
        skills = Validation.copyList(skills, "skills");
        memories = Validation.copyList(memories, "memories");
        retrieval = Validation.copyList(retrieval, "retrieval");
        attachments = Validation.copyList(attachments, "attachments");
        Validation.requireOptional(cacheRef, "cacheRef");
        cacheRef.ifPresent(ref -> Validation.requireNonBlank(ref, "cacheRef"));
    }
}
