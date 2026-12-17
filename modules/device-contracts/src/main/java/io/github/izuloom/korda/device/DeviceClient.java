package io.github.izuloom.korda.device;

/**
 * Typed asynchronous client interface for initiating a single DEV-C01 service invocation.
 *
 * <p>Implementations validate arguments synchronously before consuming transport permits, return a
 * {@link CallHandle} immediately without blocking, and perform no transparent invoke replay,
 * automatic retargeting or ambient credential lookup.
 */
public interface DeviceClient {
    /**
     * Starts a single typed asynchronous invocation against an exact target endpoint.
     *
     * @param <I> input domain type
     * @param <O> output domain type
     * @param target resolved target endpoint identity
     * @param method typed method definition carrying capability metadata and codecs
     * @param input non-null domain input value encoded once for this intent
     * @param options invocation options carrying attempt ID, idempotency key, deadline, trace and
     *     grant reference
     * @return non-null asynchronous handle observing result, progress and explicit cancellation
     * @throws NullPointerException if any argument is null
     * @throws IllegalArgumentException if arguments fail synchronous local validation
     */
    <I, O> CallHandle<O> call(Endpoint target, Method<I, O> method, I input, CallOptions options);
}
