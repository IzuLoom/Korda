package io.github.izuloom.korda.mxc.tests;

import static io.github.izuloom.korda.mxc.tests.TestSupport.*;
import static io.github.izuloom.korda.mxc.tests.BackendSupport.*;

import io.github.izuloom.korda.mxc.*;
import io.github.izuloom.korda.mxc.dev.*;
import java.util.List;
import java.util.UUID;

/** Exact native generic-phase refusal, plus actual one-shot container ownership. */
public final class ContainerSuite {
    /** Prevents construction of the standalone container lifecycle suite. */
    private ContainerSuite() {}
    /** Verifies the structured refusals for lifecycle phases outside the supported backend contracts. */
    public static void unsupported() throws Exception {
        try (Mxc client = Mxc.create()) {
            MxcDev dev = MxcDev.attach(client);
            for (String prefix : List.of("process", "bubblewrap", "lxc")) {
                for (LifecyclePhase phase : List.of(LifecyclePhase.START, LifecyclePhase.STOP, LifecyclePhase.DEPROVISION)) {
                    ExactRequest request = ExactRequest.of("{\"version\":\"1.1.0-alpha\",\"phase\":\"" + phase.wireName()
                            + "\",\"sandboxId\":\"" + prefix + ":controlled-unregistered\"}");
                    for (boolean dryRun : List.of(false, true)) {
                        MxcException refusal = expect(MxcException.class, () -> dev.lifecycleJson(request, phase, dryRun, JsonOptions.defaults()));
                        check(refusal.code() == ErrorCode.UNSUPPORTED_CONTAINMENT && refusal.nativeDetail().isPresent(),
                                "Pinned native parser has no local phase ID route, including dry-run; never synthesize success");
                    }
                }
            }
            ExactRequest malformed = ExactRequest.of("{\"version\":\"1.1.0-alpha\",\"phase\":\"stop\",\"sandboxId\":\"unprefixed\"}");
            check(expect(MxcException.class, () -> dev.lifecycleJson(malformed, LifecyclePhase.STOP, false, JsonOptions.defaults())).code() == ErrorCode.MALFORMED_ID,
                    "Malformed opaque identifier retains actual native error");
            expect(IllegalArgumentException.class, () -> dev.lifecycleJsonAsync(malformed, LifecyclePhase.START, false, JsonOptions.defaults()));
        }
        passed("Actual SDK unsupported local generic lifecycle");
    }
    /** Verifies native lifecycle behavior while managing the ownership of a live controlled container. */
    public static void main(String[] arguments) throws Exception {
        unsupported();
        String name = "mxc-java-" + UUID.randomUUID();
        Mxc client = Mxc.create();
        try {
            baseline(client);
            var request = request("/bin/sleep 10").toBuilder().containerId(name).build();
            MxcProcess child = client.spawn(request);
            var observer = child.waitForAsync();
            if (System.getenv().getOrDefault("MXC_TEST_BACKEND", "bubblewrap").startsWith("lxc-")) {
                expect(MxcException.class, () -> client.spawn(request));
                check(child.poll().isEmpty(), "Failed duplicate one-shot LXC name claim does not terminate its existing owner");
            }
            check(await(client.closeAsync()).nativeResourcesReleased(), "Client closes active one-shot container and child before physical cleanup completes");
            check(observer.await().reason() == TerminationReason.CLIENT_CLOSED, "Actual active child retains client-close cause");
            check(await(child.closeAsync()).nativeResourcesReleased(), "Repeated one-shot child close is idempotent");
        } finally { client.close(); }
        passed("Actual SDK one-shot container ownership");
    }
}
