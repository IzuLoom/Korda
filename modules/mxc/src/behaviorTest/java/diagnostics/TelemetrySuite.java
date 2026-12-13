package io.github.izuloom.korda.mxc.tests;

import static io.github.izuloom.korda.mxc.tests.TestSupport.*;

import io.github.izuloom.korda.mxc.*;
import io.github.izuloom.korda.mxc.internal.diagnostics.TelemetryAdapter;
import io.github.izuloom.korda.mxc.internal.ffi.generated.NativeGateway;
import io.github.izuloom.korda.mxc.internal.lifetime.ClientLifetime;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

/** Linux values must come from the production native engine and never invoke a UI presenter. */
public final class TelemetrySuite {
    /** Prevents construction of the standalone Linux telemetry suite. */
    private TelemetrySuite() {}
    /**
     * Checks the native Linux telemetry policy and consent responses against the client lifetime contract.
     */
    public static void main(String[] arguments) throws Exception {
        ClientLifetime client = new ClientLifetime(1);
        TelemetryAdapter telemetry = new TelemetryAdapter(client);
        AtomicInteger presentations = new AtomicInteger();
        for (int run = 0; run < 64; run++) {
            check(telemetry.consent() == ConsentState.NOT_APPLICABLE, "Actual Linux consent is not applicable");
            ConsentStatus status = telemetry.consentStatus();
            check(status.storedState() == ConsentState.NOT_APPLICABLE && status.effectiveState() == ConsentState.NOT_APPLICABLE
                    && status.reason().orElseThrow() == ConsentStatusReason.NOT_APPLICABLE
                    && status.policy() == TelemetryPolicy.NOT_APPLICABLE, "Actual Linux status preserves every native field");
            check(!telemetry.needsConsentPrompt(), "Linux does not need a prompt");
            check(telemetry.policy() == TelemetryPolicy.NOT_APPLICABLE && telemetry.policy().allowsCollection(), "Native policy predicate stays distinct from consent");
            check(!telemetry.consent().allowsCollection(), "Linux consent does not authorize optional collection");
            check(telemetry.withdrawConsent().result() == ConsentActionResult.NOT_APPLICABLE, "Actual Linux withdrawal is not applicable");
            check(telemetry.requestConsent(Optional.of(prompt -> { presentations.incrementAndGet(); return ConsentDecision.YES; }),
                    Optional.of("en-US")).result() == ConsentActionResult.NOT_APPLICABLE, "Actual Linux request is not applicable");
            check(telemetry.requestConsent(Optional.empty(), Optional.empty()).result() == ConsentActionResult.NOT_APPLICABLE,
                    "Headless Linux request passes a valid no-op callback");
        }
        check(presentations.get() == 0, "Actual Linux engine invokes consent presenter zero times");
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment out = arena.allocate(ValueLayout.ADDRESS).fill((byte) 0);
            check(NativeGateway.mxc_telemetry_request_consent(MemorySegment.NULL, MemorySegment.NULL, MemorySegment.NULL, out) == 100,
                    "ABI still rejects a null callback before Linux not-applicable handling");
            check(out.get(ValueLayout.ADDRESS, 0).address() == 0, "Rejected callback allocates no response");
        }
        check(client.activeQueries() == 0, "All telemetry query leases are released");
        await(client.closeAsync());
        check(expect(MxcException.class, telemetry::policy).code() == ErrorCode.CLOSED, "Closed telemetry query rejects before native entry");
        passed("Actual Linux telemetry and consent");
    }
}
