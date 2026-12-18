package io.github.izuloom.korda.device;

import io.github.izuloom.korda.device.internal.MethodTable;

import java.util.concurrent.CompletionStage;

/**
 * Typed service registration table and public transport invocation bridge for DEV-C01 services.
 *
 * <p>Instances start empty, accept up to 64 distinct {@code (service, methodId, version)} tuples on
 * one registration thread prior to {@link #manifest(Endpoint, long)}, and freeze permanently upon
 * the first manifest creation. Only trusted transport code invokes
 * {@link #invoke(Capability, InvocationContext, byte[])} after authorization and atomic journal
 * consumption.
 */
public final class Services {
    private final MethodTable table;

    /**
     * Creates an empty, unfrozen service table ready for method registration.
     */
    public Services() {
        this.table = new MethodTable();
    }

    /**
     * Registers a typed service method and its handler before the table is frozen.
     *
     * @param <I> decoded input type
     * @param <O> decoded output type
     * @param method method definition providing capability metadata and deterministic codecs
     * @param handler typed application handler invoked after authorization and consumption
     * @throws NullPointerException if {@code method} or {@code handler} is null
     * @throws IllegalStateException if this table has already been frozen by {@link #manifest}
     * @throws IllegalArgumentException if the {@code (service, methodId, version)} tuple is already
     *     registered or registration would exceed 64 capabilities
     */
    public <I, O> void register(Method<I, O> method, ServiceHandler<I, O> handler) {
        table.register(method, handler);
    }

    /**
     * Permanently freezes this table and returns an immutable {@link Manifest} preserving
     * registration order.
     *
     * <p>Subsequent calls may describe the same frozen capability table for new endpoint
     * registrations or revisions. After any manifest call returns successfully, concurrent
     * invocations can use all advertised handlers immediately.
     *
     * @param instance endpoint advertising the capability manifest
     * @param revision positive manifest revision
     * @return immutable manifest snapshot
     * @throws NullPointerException if {@code instance} is null
     * @throws IllegalArgumentException if {@code revision <= 0}
     */
    public Manifest manifest(Endpoint instance, long revision) {
        return table.manifest(instance, revision);
    }

    /**
     * Dispatches an already authorized and consumed payload to the matching frozen handler.
     *
     * <p>Requires exact {@link Capability} equality, checks the 32768-byte limit before copying,
     * decodes the copied UTF-8 JSON input once using
     * the registered input codec, invokes the handler, and encodes the result with the registered
     * output codec. Unsupported capabilities fail with {@code UNSUPPORTED}, malformed inputs with
     * {@code INVALID_ARGUMENT}, and unexpected handler or output errors with {@code INTERNAL}.
     * A handler's retryable {@link DeviceException} becomes a non-retryable {@code UNKNOWN}
     * because execution has already begun. Reconcile by the original effect key before further action.
     * Decoding and handler entry run on the invoking thread, so the transport must call this method
     * from a bounded worker. Output encoding runs when the handler's stage completes.
     *
     * @param capability exact capability descriptor authorized for this invocation
     * @param context authorized invocation context with fencing epoch and cooperative callbacks
     * @param input raw UTF-8 JSON input bytes copied before decoding
     * @return stage resolving to encoded UTF-8 JSON output bytes or failing with {@link DeviceException}
     * @throws NullPointerException if any argument is null
     * @throws IllegalStateException if invoked before the table has been frozen by {@link #manifest}
     */
    public CompletionStage<byte[]> invoke(Capability capability, InvocationContext context, byte[] input) {
        return table.invoke(capability, context, input);
    }
}
