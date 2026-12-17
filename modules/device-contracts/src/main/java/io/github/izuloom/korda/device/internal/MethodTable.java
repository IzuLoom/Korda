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

    /** Immutable lookup table installed permanently when frozen, or {@code null} while mutable. */
    private volatile Map<TupleKey, Entry<?, ?>> frozenEntries;

    /** Immutable ordered capability snapshot installed permanently when frozen. */
    private volatile List<Capability> frozenCapabilities;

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
            if (frozenEntries != null) {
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
        List<Capability> capabilities = freezeAndGetCapabilities();
        return new Manifest(instance, capabilities, revision);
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
        Map<TupleKey, Entry<?, ?>> table = frozenEntries;
        if (table == null) {
            throw new IllegalStateException("Services table must be frozen before invoke");
        }
        byte[] inputCopy = input.clone();
        TupleKey key = new TupleKey(capability.service(), capability.methodId(), capability.version());
        Entry<?, ?> entry = table.get(key);
        if (entry == null || !entry.capability.equals(capability)) {
            return failedStage("UNSUPPORTED", "Capability is not registered", context.options().traceId());
        }
        return entry.dispatch(context, inputCopy);
    }

    /**
     * Freezes the table on first call and returns its immutable registration-ordered capability list.
     *
     * @return immutable capability list
     */
    private List<Capability> freezeAndGetCapabilities() {
        List<Capability> existing = frozenCapabilities;
        if (existing != null) {
            return existing;
        }
        synchronized (lock) {
            if (frozenCapabilities == null) {
                List<Capability> list = new ArrayList<>(mutableEntries.size());
                for (Entry<?, ?> entry : mutableEntries.values()) {
                    list.add(entry.capability);
                }
                frozenCapabilities = List.copyOf(list);
                frozenEntries = Map.copyOf(mutableEntries);
            }
            return frozenCapabilities;
        }
    }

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
         * @param inputCopy caller-isolated copy of raw input bytes
         * @return stage resolving to a defensive copy of encoded output bytes
         */
        CompletionStage<byte[]> dispatch(InvocationContext context, byte[] inputCopy) {
            String traceId = context.options().traceId();
            I decodedInput;
            try {
                FieldLimits.validateJsonObjectBytes(inputCopy, FieldLimits.MAX_PAYLOAD_BYTES, "input");
                decodedInput = inputCodec.decode(inputCopy.clone());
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
            } catch (DeviceException ex) {
                return CompletableFuture.failedFuture(ex);
            } catch (Throwable ex) {
                return failedStage("INTERNAL", "Handler execution failed", traceId);
            }
            if (stage == null) {
                return failedStage("INTERNAL", "Handler returned null stage", traceId);
            }

            CompletableFuture<byte[]> out = new CompletableFuture<>();
            stage.whenComplete((result, error) -> {
                if (error != null) {
                    Throwable unwrapped = unwrapCompletion(error);
                    if (unwrapped instanceof DeviceException deviceEx) {
                        out.completeExceptionally(deviceEx);
                    } else {
                        out.completeExceptionally(new DeviceException(
                                new Problem("INTERNAL", "Handler execution failed", false, 0L, traceId)));
                    }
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
         * Unwraps nested {@link CompletionException} wrappers to inspect the underlying failure.
         *
         * @param error throwable reported by an async stage
         * @return root cause when wrapped in {@link CompletionException}, otherwise {@code error}
         */
        private static Throwable unwrapCompletion(Throwable error) {
            Throwable current = error;
            while (current instanceof CompletionException && current.getCause() != null) {
                current = current.getCause();
            }
            return current;
        }
    }
}
