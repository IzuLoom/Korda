package io.github.izuloom.korda.mxc.internal.io;

import io.github.izuloom.korda.mxc.internal.lifetime.ResourceCounters;
import java.lang.foreign.Arena;
import java.time.Duration;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/** Observes actual kernel readiness for Java queue transitions without timing the scheduler. */
final class MacPipeWakeupTest {
    /** Prevents construction of the Darwin user-event checks. */
    private MacPipeWakeupTest() {}

    /** Exercises notification before polling, coalescing, concurrent readiness and late signals. */
    static void verify() throws Exception {
        var before = ResourceCounters.snapshot();
        var wakeup = new MacPipeWakeup();
        var peer = new MacPipeWakeup();
        wakeup.signal();
        try (var arena = Arena.ofShared();
             var first = new Posix(arena, new long[3], peer);
             var owner = new Posix(arena, new long[] {-1, peer.descriptor(), -1}, wakeup)) {
            require(!wakeup.drain(), "Unopened queues must not retain signals");
            var input = new StreamEndpoint(true, 2, Duration.ofSeconds(1), wakeup);
            var output = new StreamEndpoint(false, 2, Duration.ofSeconds(1), wakeup);
            try {
                byte[] bytes = {1, 2};
                var offer = new FutureTask<>(() -> input.enqueue(bytes, 0, 1));
                Thread.ofPlatform().daemon(true).start(offer);
                require(offer.get(5, TimeUnit.SECONDS) == 1, "Writer did not queue input");
                require(!owner.await(0) && (owner.events(0) & PipeIo.READABLE) != 0,
                        "A pending stdin notification should wake poll without reporting a pipe");
                input.enqueue(bytes, 1, 1);
                require(!wakeup.drain(), "The owner must clear readiness until the next transition");
                output.enqueue(bytes, 0, 2);
                require(!wakeup.drain(), "Filling output should not wake the IO owner");
                output.remove(1);
                owner.interest(0, 1);
                require(!owner.await(1) && (owner.events(1) & PipeIo.READABLE) != 0,
                        "Freed output space did not wake a poll with an idle sibling");
                output.remove(1);
                require(!wakeup.drain(), "A partially full queue triggered a redundant notification");
                input.requestClose(false);
                output.requestClose(false);
                require(wakeup.drain() && !wakeup.drain(), "Multiple closes did not coalesce");
                input.requestClose(true);
                peer.signal();
                owner.interest(0, 1);
                require(owner.await(1) && (owner.events(0) & PipeIo.READABLE) != 0
                                && (owner.events(1) & PipeIo.READABLE) != 0 && !wakeup.drain(),
                        "Forced closure must preserve simultaneous pipe readiness");
                require(!first.await(0) && (first.events(0) & PipeIo.READABLE) != 0 && !peer.drain(),
                        "Peer readiness was consumed by another owner");
            } finally {
                input.requestClose(true);
                output.requestClose(true);
                input.releasedByOwner();
                output.releasedByOwner();
            }
        }
        wakeup.signal();
        var after = ResourceCounters.snapshot();
        require(wakeup.descriptor() == -1 && peer.descriptor() == -1 && !wakeup.unconfirmedRelease()
                        && !peer.unconfirmedRelease() && after.descriptorsAcquired() - before.descriptorsAcquired() == 2
                        && after.descriptorsReleased() - before.descriptorsReleased() == 2,
                "Wakeup descriptors were not acquired and released exactly once");
    }

    /** Fails when the observed user event disagrees with the Java queue state. */
    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
