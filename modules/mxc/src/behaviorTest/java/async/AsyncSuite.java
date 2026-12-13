package io.github.izuloom.korda.mxc.tests;

import static io.github.izuloom.korda.mxc.tests.TestSupport.*;
import static io.github.izuloom.korda.mxc.tests.BackendSupport.*;

import io.github.izuloom.korda.mxc.*;
import io.github.izuloom.korda.mxc.internal.async.HandlelessCall;
import io.github.izuloom.korda.mxc.internal.errors.NativeStrings;
import io.github.izuloom.korda.mxc.internal.ffi.generated.NativeGateway;
import io.github.izuloom.korda.mxc.internal.lifetime.ClientLifetime;
import io.github.izuloom.korda.mxc.internal.process.ProcessOwner;
import java.lang.foreign.ValueLayout;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Actual owned cancellation, borrowed wait cancellation and admission retention. */
public final class AsyncSuite {
    /** Prevents construction of the standalone asynchronous behavior suite. */
    private AsyncSuite() {}
    /** Runs bounded admission, wait observation and cancellation cases on the selected backend. */
    public static void main(String[] arguments) throws Exception {
        try (Mxc client = Mxc.create(ClientOptions.builder().maxActiveProcesses(2).build())) {
            baseline(client);
            boundedWaiters(client);
            independentControlOwners();
            for (int iteration = 0; iteration < 24; iteration++) {
                MxcOperation<ExecutionResult> run = client.runAsync(request("/bin/sleep 10"));
                check(run.cancel() == CancellationDisposition.ACCEPTED, "Owned async run accepts cancellation once");
                expect(CancellationException.class, run::await);
                check(run.cancel() == CancellationDisposition.ALREADY_REQUESTED, "Repeated cancellation is idempotent");
                check(await(run.cleanup()).nativeResourcesReleased(), "Cancellation retains cleanup until actual physical release");
            }
            liveAdmissions(client);
        }
        passed("Actual SDK async ownership and observer cancellation");
    }

    /** Verifies that live operations consume their admission slots until native cleanup completes. */
    static void liveAdmissions(Mxc client) throws Exception {
        try (MxcProcess first = client.spawn(workload("ready")); MxcProcess second = client.spawn(workload("ready"))) {
            checkReady(first);
            checkReady(second);
            check(expect(MxcException.class, () -> client.spawnAsync(request("/bin/true"))).code() == ErrorCode.RESOURCE_LIMIT,
                    "Live children consume the exact configured admission bound");
            var wait = first.waitForAsync(); wait.cancel();
            expect(CancellationException.class, wait::await);
            check(await(wait.cleanup()).nativeResourcesReleased() && first.poll().isEmpty(), "Cancelled waiter has immediate observer cleanup without child termination");
            var stillLive = first.waitForAsync();
            expect(TimeoutException.class, () -> stillLive.await(Duration.ofMillis(1)));
            check(first.poll().isEmpty(), "Async observation timeout keeps owned execution alive");
            var closed = client.closeAsync();
            check(await(closed).nativeResourcesReleased(), "Client close aggregates both actual children");
            check(stillLive.await().reason() == TerminationReason.CLIENT_CLOSED, "Client-close cause is preserved in completed waiter");
            check(second.waitFor().reason() == TerminationReason.CLIENT_CLOSED, "All children receive close before aggregate wait");
        }
    }

    /** Requires a readiness byte from a live controlled child without leaving a blocked test observer. */
    private static void checkReady(MxcProcess child) throws Exception {
        // Waiting closes unclaimed stdin. This workload stays live until it
        // receives a termination signal, independently of stdin and launch time.
        var stdout = child.stdout().orElseThrow();
        var ready = new FutureTask<Integer>(stdout::read);
        Thread.ofVirtual().start(ready);
        try {
            check(ready.get(30, TimeUnit.SECONDS) == 'R' && child.poll().isEmpty(),
                    "The isolated child signalled readiness and remains live");
        } finally {
            ready.cancel(true);
        }
    }

    /** Exercises immediate and asynchronous wait observations against the registered waiter limit. */
    private static void boundedWaiters(Mxc client) throws Exception {
        try (MxcProcess child = client.spawn(workload("ready"))) {
            checkReady(child);
            ProcessOwner<?> owner = (ProcessOwner<?>) child;
            for (int i = 0; i < 10_000; i++) {
                expect(TimeoutException.class, () -> child.waitFor(Duration.ZERO));
            }
            check(owner.waitRegistrationCount() == 0, "Ten thousand timed observations leave no registrations");
            List<MxcOperation<WaitResult>> waiters = new ArrayList<>();
            for (int i = 0; i < 1024; i++) waiters.add(child.waitForAsync());
            check(expect(MxcException.class, child::waitForAsync).code() == ErrorCode.RESOURCE_LIMIT,
                    "Live wait registrations stop at the documented limit");
            for (var waiter : waiters) waiter.cancel();
            check(owner.waitRegistrationCount() == 0 && child.poll().isEmpty(),
                    "Detaching every observer leaves the child alive and its registry empty");
        }
    }

    /** Runs the native owner isolation fixture with the verified SDK runtime opened. */
    public static void mechanisms() throws Exception {
        try (Mxc runtime = Mxc.create()) {
            check(runtime.runtimeInfo().nativeVersion().equals("1.1.0"), "Open the candidate runtime before native control calls");
            independentControlOwners();
        }
        passed("Independent native control owners");
    }

    /**
     * Confirms that a stalled native lifecycle call does not block work from an independent control owner.
     */
    private static void independentControlOwners() throws Exception {
        ClientLifetime lifetime = new ClientLifetime(2);
        try (NativeLifetimeFixture fixture = new NativeLifetimeFixture()) {
            HandlelessCall<Integer> stalled = new HandlelessCall<>(lifetime,
                    arena -> fixture.block(arena.allocateFrom(ValueLayout.JAVA_INT, 17)));
            stalled.start();
            try {
                eventually(() -> fixture.calls() == 1, "First control owner is blocked in its actual C call");
                HandlelessCall<String> independent = new HandlelessCall<>(lifetime,
                        arena -> NativeStrings.copy(NativeGateway.mxc_version(), 256));
                independent.start();
                check(independent.operation().await(Duration.ofSeconds(5)).equals("1.1.0"),
                        "Another admitted control owner completes a genuine MXC query while the first is blocked");
                await(independent.operation().cleanup());
                check(lifetime.activeAdmissions() == 1, "Only the stalled admission stays charged");
            } finally {
                fixture.release();
                await(stalled.operation().cleanup());
            }
        } finally {
            await(lifetime.closeAsync());
        }
    }
}
