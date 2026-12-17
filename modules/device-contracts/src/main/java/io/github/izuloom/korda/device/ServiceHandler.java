package io.github.izuloom.korda.device;

import java.util.concurrent.CompletionStage;

/**
 * Typed asynchronous application handler registered in {@link Services} and executed on a bounded
 * worker after policy, lease and atomic consume checks succeed.
 *
 * <p>Implementations must not return {@code null} or complete with {@code null}. Unexpected
 * synchronous failures or invalid outputs are translated by {@link Services} into a sanitized
 * {@code INTERNAL} problem.
 *
 * @param <I> decoded input domain type
 * @param <O> output domain type to encode
 */
public interface ServiceHandler<I, O> {
    /**
     * Handles one authorized and consumed invocation.
     *
     * @param context invocation metadata, fencing epoch and cooperative callbacks
     * @param input non-null decoded domain input
     * @return non-null completion stage resolving to a non-null domain output or failing with
     *     {@link DeviceException}
     */
    CompletionStage<O> handle(InvocationContext context, I input);
}
