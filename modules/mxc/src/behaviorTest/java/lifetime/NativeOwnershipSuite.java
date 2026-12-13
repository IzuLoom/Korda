package io.github.izuloom.korda.mxc.tests;

import static io.github.izuloom.korda.mxc.tests.TestSupport.*;

import io.github.izuloom.korda.mxc.*;
import io.github.izuloom.korda.mxc.internal.lifetime.ClientLifetime;
import io.github.izuloom.korda.mxc.internal.process.NativeLaunch;
import io.github.izuloom.korda.mxc.internal.process.ProcessOwner;
import io.github.izuloom.korda.mxc.internal.lifetime.ResourceCounters;
import java.util.Optional;

/** Actual SDK loading/query lifetime and failed-start owner release. */
public final class NativeOwnershipSuite {
    /** Prevents construction of the standalone native ownership suite. */
    private NativeOwnershipSuite() {}
    /**
     * Verifies real platform and telemetry queries, final client cleanup and retained diagnostics after
     * close.
     */
    public static void main(String[] arguments) throws Exception {
        Mxc client = Mxc.create();
        RuntimeInfo identity = client.runtimeInfo();
        check(client.platformSupport() != null && client.telemetry().policy() == TelemetryPolicy.NOT_APPLICABLE,
                "Actual client admits native platform and telemetry queries");
        await(client.closeAsync());
        check(client.runtimeInfo().equals(identity), "Cached loaded runtime identity remains readable after close");
        check(expect(MxcException.class, client::availableBackends).code() == ErrorCode.CLOSED,
                "Closed public client rejects new native query before entry");
        for (int i = 0; i < 128; i++) {
            ClientLifetime lifetime = new ClientLifetime(1);
            ProcessOwner<MxcProcess> owner = new ProcessOwner<>(lifetime, ClientOptions.defaults(),
                    new NativeLaunch("{invalid", false, NativeLaunch.Route.PIPE, Optional.empty(), 0));
            owner.startOwner();
            check(expect(MxcException.class, owner.startOperation()::await).code() == ErrorCode.MALFORMED_REQUEST,
                    "Actual Rust malformed start is a typed failure");
            check(await(owner.startOperation().cleanup()).nativeResourcesReleased() && lifetime.activeAdmissions() == 0,
                    "Actual failed-start arena/detail/control owner releases exactly one admission");
            await(lifetime.closeAsync());
        }
        var resources = ResourceCounters.snapshot();
        check(resources.liveHandles() == 0 && resources.liveDescriptors() == 0 && resources.controlOwners() == 0
                && resources.queryLeases() == 0, "Actual failed starts leave no hidden SDK ownership");
        check(resources.handlesAcquired() == resources.handlesReleased(), "Native handle acquisition/release parity");
        passed("Actual SDK native-query and failed-start ownership");
    }
}
