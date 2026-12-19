package host.signalr.boot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.signalr.CancellationSource;
import io.github.izuloom.korda.signalr.CancellationToken;
import io.github.izuloom.korda.signalr.HubCall;
import io.github.izuloom.korda.signalr.HubConnection;
import io.github.izuloom.korda.signalr.HubIdentity;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Flow;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Checks the observer evidence for both orders of the stream completion and cancellation race. */
final class StreamCancellationTest implements Flow.Subscriber<Integer> {
    private final LabState state = new LabState();
    private final List<String> deliveries = new ArrayList<>();
    private Flow.Subscription subscription;

    /** Creates an isolated observer and subscriber for a single trial. */
    StreamCancellationTest() {}

    /**
     * Exercises inline notification while the publisher is installing its cancellation registration.
     *
     * @param gate whether to test the gated stream instead of the integer range
     */
    @ParameterizedTest(name = "{displayName} [gate={0}]")
    @ValueSource(booleans = {false, true})
    void alreadyCancelledTokenStillRecordsCancellation(boolean gate) {
        try (CancellationSource source = new CancellationSource()) {
            source.cancel();
            subscribe(gate, source.token());
            subscription.request(1);
            subscription.cancel();
            assertEquals(List.of(), deliveries);
            assertEquals(gate ? List.of("gate_canceled", "gate_disposed") : List.of("stream_canceled"), events());
        }
    }

    /**
     * Verifies that cancellation after the last item cannot replace a completed outcome.
     *
     * @param gate whether to exercise the gated publisher
     */
    @ParameterizedTest(name = "{displayName} [gate={0}]")
    @ValueSource(booleans = {false, true})
    void completedStreamIgnoresLateCancellation(boolean gate) {
        try (CancellationSource source = new CancellationSource()) {
            subscribe(gate, source.token());
            subscription.request(1);
            source.cancel();
            subscription.cancel();
            assertEquals(List.of("0", "complete"), deliveries);
            assertEquals(gate ? List.of("gate_item", "gate_complete", "gate_disposed")
                : List.of("stream_complete"), events());
        }
    }

    /** Checks that cancelling a paused gate disposes it once and a late release cannot emit its item. */
    @Test
    void pausedGateIgnoresLateRelease() {
        LabState.LabBarrier barrier = state.armBarrier("gate:0");
        try (CancellationSource source = new CancellationSource()) {
            subscribe(true, source.token());
            subscription.request(1);
            assertEquals(1, barrier.hitCount());
            source.cancel();
            subscription.cancel();
            assertTrue(state.releaseBarrier("gate:0", 1, true));
            assertEquals(List.of(), deliveries);
            assertEquals(List.of("barrier_hit", "gate_canceled", "gate_disposed"), events());
        }
    }

    /**
     * Subscribes to one item using the public call and connection properties read by the fixture.
     *
     * @param gate whether to use the gated publisher
     * @param token invocation cancellation token
     */
    private void subscribe(boolean gate, CancellationToken token) {
        HubCall call = (HubCall) Proxy.newProxyInstance(getClass().getClassLoader(),
            new Class<?>[] {HubCall.class, HubConnection.class}, (proxy, method, args) -> switch (method.getName()) {
                case "connection" -> proxy;
                case "connectionId" -> "test-id";
                case "identity" -> HubIdentity.anonymous();
                case "cancellation" -> token;
                default -> throw new AssertionError(method);
            });
        Flow.Publisher<Integer> publisher = gate
            ? new LabEndpoints.GateStreamPublisher(1, call, state)
            : new LabEndpoints.RangeStreamPublisher(1, call, state);
        publisher.subscribe(this);
    }

    /**
     * Reads the event kinds from the same observation surface used by the external drivers.
     *
     * @return event kinds in insertion order
     */
    private List<String> events() {
        return ((List<?>) state.snapshot().get("events")).stream()
            .map(event -> (String) ((Map<?, ?>) event).get("kind")).toList();
    }

    /**
     * Saves the subscription until the test grants demand.
     *
     * @param value subscription under test
     */
    @Override
    public void onSubscribe(Flow.Subscription value) {
        subscription = value;
    }

    /**
     * Records each delivered integer in order.
     *
     * @param item delivered integer
     */
    @Override
    public void onNext(Integer item) {
        deliveries.add(item.toString());
    }

    /**
     * Records any unexpected publisher failure.
     *
     * @param failure unexpected error
     */
    @Override
    public void onError(Throwable failure) {
        deliveries.add(failure.toString());
    }

    /** Records terminal completion, including duplicates. */
    @Override
    public void onComplete() {
        deliveries.add("complete");
    }
}
