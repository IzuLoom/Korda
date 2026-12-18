package io.github.izuloom.korda.device.internal;

import io.github.izuloom.korda.device.Capability;
import io.github.izuloom.korda.device.Codec;
import io.github.izuloom.korda.device.DeviceException;
import io.github.izuloom.korda.device.Endpoint;
import io.github.izuloom.korda.device.InvocationContext;
import io.github.izuloom.korda.device.Manifest;
import io.github.izuloom.korda.device.Method;
import io.github.izuloom.korda.device.Problem;
import io.github.izuloom.korda.device.ServiceHandler;
import io.github.izuloom.korda.device.Services;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;

/**
 * Internal registration table and typed dispatch bridge backing {@link Services}.
 *
 * <p>Enforces the 64-capability ceiling, rejects duplicate {@code (service, methodId, version)}
 * tuples, freezes permanently on first {@link #manifest(Endpoint, long)}, and dispatches only on
 * exact {@link Capability} equality with zero unchecked casts from peer data.
 */
public final class MethodTable {
    /** Registration lock synchronizing builder writes and permanent freeze visibility. */
    private final Object lock = new Object();

    /** Ordered entries indexed by {@code (service, methodId, version)} before freeze. */
    private final Map<TupleKey, Entry<?, ?>> mutableEntries = new LinkedHashMap<>();

    /** A single release publishes the advertised capabilities and their dispatch bindings together. */
    private volatile Frozen frozen;

    /** Creates an empty mutable method table. */
    public MethodTable() {}

    /**
     * Registers one typed method and its handler prior to freeze.
     *
     * @param <I> decoded input type
     * @param <O> decoded output type
     * @param method method definition carrying codecs and capability metadata
     * @param handler typed application handler
     * @throws NullPointerException if {@code method} or {@code handler} is null
     * @throws IllegalStateException if the table has already been frozen by {@code manifest}
     * @throws IllegalArgumentException if the tuple is already registered or exceeds 64 entries
     */
    public <I, O> void register(Method<I, O> method, ServiceHandler<I, O> handler) {
        Objects.requireNonNull(method, "method");
        Objects.requireNonNull(handler, "handler");
        Capability capability = method.capability();
        TupleKey key = new TupleKey(capability.service(), capability.methodId(), capability.version());
        synchronized (lock) {
            if (frozen != null) {
                throw new IllegalStateException("Services table is already frozen");
            }
            if (mutableEntries.containsKey(key)) {
                throw new IllegalArgumentException("Duplicate capability tuple");
            }
            if (mutableEntries.size() >= FieldLimits.MAX_CAPABILITIES) {
                throw new IllegalArgumentException("Cannot register more than 64 capabilities");
            }
            mutableEntries.put(key, new Entry<>(capability, method.inputCodec(), method.outputCodec(), handler));
        }
    }

    /**
     * Permanently freezes the registered table and returns a {@link Manifest} in registration order.
     *
     * @param instance endpoint advertising the manifest
     * @param revision positive manifest revision
     * @return immutable manifest describing the frozen capabilities
     * @throws NullPointerException if {@code instance} is null
     * @throws IllegalArgumentException if {@code revision <= 0}
     */
    public Manifest manifest(Endpoint instance, long revision) {
        Objects.requireNonNull(instance, "instance");
        FieldLimits.requirePositiveLong(revision, "revision");
        return new Manifest(instance, freeze().capabilities(), revision);
    }

    /**
     * Invokes a registered handler from the frozen table after verifying exact capability equality
     * and Wire v1 payload bounds.
     *
     * @param capability exact capability descriptor requested by trusted transport code
     * @param context authorized invocation context
     * @param input raw UTF-8 JSON input bytes
     * @return stage resolving to encoded UTF-8 JSON output bytes or failing with {@link DeviceException}
     * @throws NullPointerException if any argument is null
     * @throws IllegalStateException if called before {@link #manifest(Endpoint, long)} freezes the table
     */
    public CompletionStage<byte[]> invoke(Capability capability, InvocationContext context, byte[] input) {
        Objects.requireNonNull(capability, "capability");
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(input, "input");
        Frozen table = frozen;
        if (table == null) {
            throw new IllegalStateException("Services table must be frozen before invoke");
        }
        TupleKey key = new TupleKey(capability.service(), capability.methodId(), capability.version());
        Entry<?, ?> entry = table.entries().get(key);
        if (entry == null || !entry.capability.equals(capability)) {
            return failedStage("UNSUPPORTED", "Capability is not registered", context.options().traceId());
        }
        return entry.dispatch(context, input);
    }

    /**
     * Freezes the table on first call and publishes the complete snapshot to concurrent readers.
     *
     * @return immutable registration and lookup snapshot
     */
    private Frozen freeze() {
        Frozen existing = frozen;
        if (existing != null) {
            return existing;
        }
        synchronized (lock) {
            if (frozen == null) {
                List<Capability> list = new ArrayList<>(mutableEntries.size());
                for (Entry<?, ?> entry : mutableEntries.values()) {
                    list.add(entry.capability);
                }
                frozen = new Frozen(List.copyOf(list), Map.copyOf(mutableEntries));
                mutableEntries.clear();
            }
            return frozen;
        }
    }

    /**
     * Immutable table visible from the first successful manifest onward.
     *
     * @param capabilities descriptors in registration order
     * @param entries exactly the corresponding registered handlers and codecs
     */
    private record Frozen(List<Capability> capabilities, Map<TupleKey, Entry<?, ?>> entries) {}

    /**
     * Creates a failed {@link CompletionStage} wrapping a sanitized non-retryable {@link Problem}.
     *
     * @param code stable DEV-C01 machine code
     * @param message safe human-readable explanation
     * @param traceId trace identifier from the invocation options
     * @return failed stage containing a {@link DeviceException}
     */
    private static CompletionStage<byte[]> failedStage(String code, String message, String traceId) {
        return CompletableFuture.failedFuture(new DeviceException(new Problem(code, message, false, 0L, traceId)));
    }

    /**
     * Composite key identifying a capability by {@code (service, methodId, version)}.
     *
     * @param service dotted service identifier
     * @param methodId plain method identifier
     * @param version positive capability version
     */
    private record TupleKey(String service, String methodId, int version) {}

    /**
     * Type-safe binding of a registered {@link Capability}, its codecs and its {@link ServiceHandler}.
     *
     * @param <I> decoded input type
     * @param <O> decoded output type
     */
    private static final class Entry<I, O> {
        private final Capability capability;
        private final Codec<I> inputCodec;
        private final Codec<O> outputCodec;
        private final ServiceHandler<I, O> handler;

        /**
         * Creates an immutable handler binding.
         *
         * @param capability exact capability descriptor
         * @param inputCodec input decoder
         * @param outputCodec output encoder
         * @param handler typed application handler
         */
        Entry(Capability capability, Codec<I> inputCodec, Codec<O> outputCodec, ServiceHandler<I, O> handler) {
            this.capability = capability;
            this.inputCodec = inputCodec;
            this.outputCodec = outputCodec;
            this.handler = handler;
        }

        /**
         * Validates and decodes the input payload once, invokes the handler, and encodes and
         * validates the output payload with safe error translation.
         *
         * @param context invocation context
         * @param input raw input bytes, copied after the byte-limit check and before decoding
         * @return stage resolving to a defensive copy of encoded output bytes
         */
        CompletionStage<byte[]> dispatch(InvocationContext context, byte[] input) {
            String traceId = context.options().traceId();
            I decodedInput;
            try {
                decodedInput = inputCodec.decode(FieldLimits.copyAndValidateJsonPayload(input, "input"));
                if (decodedInput == null) {
                    return failedStage("INVALID_ARGUMENT", "Input codec returned null", traceId);
                }
            } catch (IllegalArgumentException ex) {
                return failedStage("INVALID_ARGUMENT", "Malformed input payload", traceId);
            } catch (Throwable ex) {
                return failedStage("INTERNAL", "Input decoding failed", traceId);
            }

            CompletionStage<O> stage;
            try {
                stage = handler.handle(context, decodedInput);
            } catch (Throwable ex) {
                return CompletableFuture.failedFuture(handlerFailure(ex, traceId));
            }
            if (stage == null) {
                return failedStage("INTERNAL", "Handler returned null stage", traceId);
            }

            CompletableFuture<byte[]> out = new CompletableFuture<>();
            stage.whenComplete((result, error) -> {
                if (error != null) {
                    out.completeExceptionally(handlerFailure(error, traceId));
                    return;
                }
                if (result == null) {
                    out.completeExceptionally(new DeviceException(
                            new Problem("INTERNAL", "Handler returned null output", false, 0L, traceId)));
                    return;
                }
                try {
                    byte[] encoded = outputCodec.encode(result);
                    if (encoded == null) {
                        out.completeExceptionally(new DeviceException(
                                new Problem("INTERNAL", "Output codec returned null", false, 0L, traceId)));
                        return;
                    }
                    byte[] validated = FieldLimits.copyAndValidateJsonPayload(encoded, "output");
                    out.complete(validated);
                } catch (Throwable ex) {
                    out.completeExceptionally(new DeviceException(
                            new Problem("INTERNAL", "Output encoding failed", false, 0L, traceId)));
                }
            });
            return out;
        }

        /**
         * Translates a failure after handler entry without exposing handler exception chains.
         * A handler cannot prove pre-admission failure, even when a dependency reports overload.
         *
         * @param error failure thrown by the handler or reported by its completion stage
         * @param traceId authorized call's correlation identifier
         * @return a fresh exception with a non-retryable problem
         */
        private static DeviceException handlerFailure(Throwable error, String traceId) {
            Throwable current = error;
            while (current instanceof CompletionException && current.getCause() != null) {
                current = current.getCause();
            }
            if (current instanceof DeviceException failure) {
                if (failure.problem().retryable()) {
                    return new DeviceException(new Problem(
                            "UNKNOWN", "Handler outcome requires reconciliation", false, 0L, traceId));
                }
                return new DeviceException(failure.problem());
            }
            return new DeviceException(new Problem("INTERNAL", "Handler execution failed", false, 0L, traceId));
        }
    }
}
