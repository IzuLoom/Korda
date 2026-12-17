package io.github.izuloom.korda.harness.usage;

import io.github.izuloom.korda.harness.CallContext;
import io.github.izuloom.korda.harness.ContextQuery;
import java.util.concurrent.CompletionStage;

/**
 * Trusted host authorization and context-measurement callback interface used by {@link UsageLedger}.
 *
 * <p>A {@code false}, absent, or failed result from {@link #permits(UsageScope, boolean, CallContext)}
 * must fail closed before disclosing existence or material.</p>
 */
public interface UsageAccess {
    /**
     * Evaluates whether {@code caller} is currently authorized to read usage data for {@code scope}.
     *
     * @param scope target usage scope
     * @param raw {@code true} when requesting auditor-protected raw usage references, {@code false} for summaries
     * @param caller authenticated caller context
     * @return stage completing with {@code true} only if the caller is authorized
     */
    CompletionStage<Boolean> permits(UsageScope scope, boolean raw, CallContext caller);

    /**
     * Computes or retrieves the request-scoped {@link ContextBudget} for {@code query}.
     *
     * @param query context capacity query
     * @param caller authenticated caller context
     * @return stage completing with the evaluated {@link ContextBudget}
     */
    CompletionStage<ContextBudget> context(ContextQuery query, CallContext caller);
}
