package io.github.izuloom.korda.mxc.internal.diagnostics;

import io.github.izuloom.korda.mxc.ConsentActionOutcome;
import io.github.izuloom.korda.mxc.ConsentActionResult;
import io.github.izuloom.korda.mxc.ConsentDecision;
import io.github.izuloom.korda.mxc.ConsentMessage;
import io.github.izuloom.korda.mxc.ConsentPresenter;
import io.github.izuloom.korda.mxc.ConsentPrompt;
import io.github.izuloom.korda.mxc.ConsentState;
import io.github.izuloom.korda.mxc.ConsentStatus;
import io.github.izuloom.korda.mxc.ConsentStatusReason;
import io.github.izuloom.korda.mxc.TelemetryPolicy;
import io.github.izuloom.korda.mxc.config.JsonValue;
import io.github.izuloom.korda.mxc.internal.errors.NativeErrorReader;
import io.github.izuloom.korda.mxc.internal.errors.NativeStrings;
import io.github.izuloom.korda.mxc.internal.errors.NativeCleanup;
import io.github.izuloom.korda.mxc.internal.ffi.generated.NativeGateway;
import io.github.izuloom.korda.mxc.internal.lifetime.ClientLifetime;
import io.github.izuloom.korda.mxc.internal.platform.JsonFields;
import io.github.izuloom.korda.mxc.internal.platform.PlatformQueries;
import io.github.izuloom.korda.mxc.internal.spi.TelemetryAccess;
import java.lang.foreign.Arena;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.net.URI;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/** Actual native telemetry controls; Linux's not-applicable values remain native results. */
@SuppressWarnings({"restricted", "try"})
public final class TelemetryAdapter implements TelemetryAccess {
    private static final AtomicLong NEXT_CONTEXT = new AtomicLong();
    private static final ConcurrentHashMap<Long, ConsentPresenter> PRESENTERS = new ConcurrentHashMap<>();
    private static final MethodHandle TRAMPOLINE = trampolineHandle();
    private final ClientLifetime lifetime;

    public TelemetryAdapter(ClientLifetime lifetime) { this.lifetime = Objects.requireNonNull(lifetime); }

    @Override public ConsentState consent() {
        return state(stringCall(NativeGateway::mxc_telemetry_get_consent));
    }
    @Override public ConsentStatus consentStatus() {
        return status(JsonFields.object(PlatformQueries.parse(stringCall(NativeGateway::mxc_telemetry_get_consent_status))));
    }
    @Override public TelemetryPolicy policy() {
        return policy(stringCall(NativeGateway::mxc_telemetry_get_policy));
    }
    @Override public ConsentActionOutcome withdrawConsent() {
        return action(stringCall(NativeGateway::mxc_telemetry_withdraw_consent));
    }
    @Override public boolean needsConsentPrompt() {
        return query(() -> { try (Arena arena = Arena.ofConfined()) {
            MemorySegment out = arena.allocate(ValueLayout.JAVA_INT).fill((byte) 0);
            NativeErrorReader.check(NativeGateway.mxc_telemetry_needs_consent_prompt(out));
            return switch (out.get(ValueLayout.JAVA_INT, 0)) {
                case 0 -> false;
                case 1 -> true;
                default -> throw NativeStrings.protocol("Native consent prompt result is not a boolean");
            };
        } });
    }

    @Override public ConsentActionOutcome requestConsent(Optional<ConsentPresenter> presenter, Optional<String> locale) {
        Objects.requireNonNull(presenter);
        Objects.requireNonNull(locale).ifPresent(NativeStrings::requireText);
        return query(() -> { try (Arena arena = Arena.ofConfined()) {
            try (Presentation presentation = presentation(presenter, arena)) {
                MemorySegment out = arena.allocate(ValueLayout.ADDRESS).fill((byte) 0);
                MemorySegment language = locale.map(value -> NativeStrings.input(arena, value)).orElse(MemorySegment.NULL);
                return NativeCleanup.withRelease(out, () -> {
                    NativeErrorReader.check(NativeGateway.mxc_telemetry_request_consent(language, presentation.stub,
                            presentation.context, out));
                    return action(NativeStrings.copy(out.get(ValueLayout.ADDRESS, 0), NativeStrings.MAX_RESULT_BYTES));
                }, TelemetryAdapter::freeString);
            }
        } });
    }

    /** Scoped callback registration shared by the real call and controlled callback tests. */
    static Presentation presentation(Optional<ConsentPresenter> presenter, Arena arena) {
        long identity = nextContext();
        presenter.ifPresent(value -> PRESENTERS.put(identity, value));
        try {
            MemorySegment stub = Linker.nativeLinker().upcallStub(TRAMPOLINE, NativeGateway.consentDescriptor(), arena);
            return new Presentation(stub, MemorySegment.ofAddress(identity));
        } catch (Throwable failure) { PRESENTERS.remove(identity); throw failure; }
    }

    static final class Presentation implements AutoCloseable {
        final MemorySegment stub;
        final MemorySegment context;
        Presentation(MemorySegment stub, MemorySegment context) { this.stub = stub; this.context = context; }
        @Override public void close() { PRESENTERS.remove(context.address()); }
    }

    private String stringCall(NativeStringCall call) {
        return query(() -> { try (Arena arena = Arena.ofConfined()) {
            MemorySegment out = arena.allocate(ValueLayout.ADDRESS).fill((byte) 0);
            return NativeCleanup.withRelease(out, () -> {
                NativeErrorReader.check(call.invoke(out));
                return NativeStrings.copy(out.get(ValueLayout.ADDRESS, 0), NativeStrings.MAX_RESULT_BYTES);
            }, TelemetryAdapter::freeString);
        } });
    }

    private static void freeString(MemorySegment out) {
        MemorySegment result = out.get(ValueLayout.ADDRESS, 0);
        if (result.address() != 0) NativeCleanup.release(result, NativeGateway::mxc_string_free);
    }
    private <T> T query(java.util.function.Supplier<T> body) {
        try (var lease = lifetime.query()) {
            try { return body.get(); }
            catch (Throwable failure) {
                if (NativeCleanup.unconfirmed(failure)) {
                    lease.retainUnreleased(failure);
                    throw NativeCleanup.detachedFailure(failure);
                }
                throw failure;
            }
        }
    }

    private static long nextContext() {
        long value = NEXT_CONTEXT.incrementAndGet();
        if (value <= 0) throw new IllegalStateException("Consent context identity exhausted");
        return value;
    }

    private static MethodHandle trampolineHandle() {
        try {
            return MethodHandles.lookup().findStatic(TelemetryAdapter.class, "present",
                    MethodType.methodType(int.class, MemorySegment.class, MemorySegment.class));
        } catch (ReflectiveOperationException failure) { throw new ExceptionInInitializerError(failure); }
    }

    /** Exact C05 static direct-upcall target. It never permits Throwable to cross C. */
    public static int present(MemorySegment prompt, MemorySegment context) {
        try {
            ConsentPresenter presenter = PRESENTERS.get(context.address());
            if (presenter == null) return -1;
            var object = JsonFields.object(PlatformQueries.parse(NativeStrings.copy(prompt, NativeStrings.MAX_RESULT_BYTES)));
            long version = JsonFields.number(object.get("resourceVersion")).longValueExact();
            ConsentPrompt value = new ConsentPrompt(version, JsonFields.string(object.get("locale")),
                    message(object.get("title")), message(object.get("body")), message(object.get("affirmativeLabel")),
                    message(object.get("negativeLabel")), message(object.get("learnMoreLabel")),
                    URI.create(JsonFields.string(object.get("learnMoreUrl"))));
            return switch (Objects.requireNonNull(presenter.present(value))) {
                case YES -> 1;
                case NO -> 0;
                case DISMISSED -> 2;
            };
        } catch (Throwable failure) { return -1; }
    }

    private static ConsentMessage message(JsonValue value) {
        var fields = JsonFields.object(value);
        return new ConsentMessage(JsonFields.string(fields.get("id")), JsonFields.string(fields.get("text")));
    }

    public static ConsentActionOutcome action(String json) {
        Map<String, JsonValue> fields = JsonFields.object(PlatformQueries.parse(json));
        String result = JsonFields.string(fields.get("result"));
        ConsentActionResult action = java.util.Arrays.stream(ConsentActionResult.values())
                .filter(value -> value.wireName().equals(result)).findFirst()
                .orElseThrow(() -> NativeStrings.protocol("Native consent action value is incompatible"));
        return new ConsentActionOutcome(action, status(fields));
    }

    private static ConsentStatus status(Map<String, JsonValue> fields) {
        Optional<ConsentStatusReason> reason = JsonFields.optionalString(fields, "reason").map(text ->
                java.util.Arrays.stream(ConsentStatusReason.values()).filter(value -> value.wireName().equals(text))
                        .findFirst().orElseThrow(() -> NativeStrings.protocol("Native consent reason is incompatible")));
        return new ConsentStatus(state(JsonFields.string(fields.get("storedState"))),
                state(JsonFields.string(fields.get("effectiveState"))), reason, policy(JsonFields.string(fields.get("policy"))));
    }
    private static ConsentState state(String text) {
        for (ConsentState value : ConsentState.values()) if (value.wireName().equals(text)) return value;
        throw NativeStrings.protocol("Native consent state is incompatible");
    }
    private static TelemetryPolicy policy(String text) {
        for (TelemetryPolicy value : TelemetryPolicy.values()) if (value.wireName().equals(text)) return value;
        throw NativeStrings.protocol("Native telemetry policy is incompatible");
    }
    @FunctionalInterface private interface NativeStringCall { int invoke(MemorySegment out); }
}
