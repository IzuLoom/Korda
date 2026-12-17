package io.github.izuloom.korda.harness;

import java.util.concurrent.CompletionStage;

/**
 * Scoped asynchronous service for discovering, activating, reading, and disabling skills.
 *
 * <p>Skill activation never grants a tool right. Every operation requires exact immutable origin,
 * version, and SHA-256 digest across the reader boundary and reauthorizes {@link CallContext}.
 */
public interface Skills {
    /**
     * Lists authorized skill summaries starting after {@code cursor}.
     *
     * @param cursor empty cursor for the first page, or a scope-bound continuation cursor
     * @param caller authenticated call context
     * @return stage completing with a {@link Page} of {@link SkillSummary} entries
     */
    CompletionStage<Page<SkillSummary>> list(Cursor cursor, CallContext caller);

    /**
     * Activates an exact pinned skill version using optimistic concurrency on its expected revision.
     *
     * @param selection immutable skill coordinates, SHA-256 digest, and expected revision
     * @param caller authenticated call context
     * @return stage completing with the committed {@link SkillBinding}, or failing with {@link HarnessException}
     */
    CompletionStage<SkillBinding> activate(SkillSelection selection, CallContext caller);

    /**
     * Resolves the verified {@code SKILL.md} instruction body for a currently activated and authorized skill.
     *
     * @param selection exact pinned skill selection whose instructions are requested
     * @param caller authenticated call context revalidated prior to disclosure
     * @return stage completing with the verified UTF-8 skill instruction text
     */
    CompletionStage<String> instructions(SkillSelection selection, CallContext caller);

    /**
     * Disables an activated skill using optimistic concurrency on its expected revision.
     *
     * @param selection exact pinned skill selection and expected revision
     * @param caller authenticated call context
     * @return stage completing with the new committed nonnegative revision
     */
    CompletionStage<Long> disable(SkillSelection selection, CallContext caller);
}
