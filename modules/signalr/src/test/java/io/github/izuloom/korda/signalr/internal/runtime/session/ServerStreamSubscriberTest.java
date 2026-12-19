package io.github.izuloom.korda.signalr.internal.runtime.session;

import static io.github.izuloom.korda.signalr.internal.runtime.session.SessionTestHarness.allowAllAccess;
import static io.github.izuloom.korda.signalr.internal.runtime.session.SessionTestHarness.decodeMessages;
import static io.github.izuloom.korda.signalr.internal.runtime.session.SessionTestHarness.userIdentity;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import io.github.izuloom.korda.signalr.HubCodecs;
import io.github.izuloom.korda.signalr.HubValue;
import io.github.izuloom.korda.signalr.ServerOptions;
import io.github.izuloom.korda.signalr.internal.binding.EndpointDescriptor;
import io.github.izuloom.korda.signalr.internal.binding.TargetRegistration;
import io.github.izuloom.korda.signalr.internal.binding.ValueChecks;
import io.github.izuloom.korda.signalr.internal.runtime.session.SessionTestHarness.SessionFixture;
import io.github.izuloom.korda.signalr.internal.transport.TransportEndCause;
import io.github.izuloom.korda.signalr.internal.transport.TransportKind;
import io.github.izuloom.korda.signalr.internal.wire.frame.HubProtocol;
import io.github.izuloom.korda.signalr.internal.wire.frame.WireMessage;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Flow;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** RUN-09 tests controlling output admission independently of the application worker issuing demand. */
final class ServerStreamSubscriberTest {
    private Flow.Subscriber<? super String> subscriber;

    /**
     * Delays the first demand worker after reservation and verifies an unsolicited item fails the call.
     *
     * @param protocol negotiated wire protocol
     */
    @ParameterizedTest
    @EnumSource(HubProtocol.class)
    void reservedCreditDoesNotAuthorizeAnItemBeforeRequest(HubProtocol protocol) {
        SessionFixture fx = startStream(protocol);
        List<String> events = new ArrayList<>();
        subscriber.onSubscribe(new Flow.Subscription() {
            /** Records any demand issued after the violation. */
            @Override
            public void request(long n) {
                events.add("request");
            }

            /** Records how often the offending subscription is cancelled. */
            @Override
            public void cancel() {
                events.add("cancel");
            }
        });
        fx.scheduler.pumpAll();
        assertEquals(1, fx.appExecutor.pendingCount());
        subscriber.onNext("unsolicited");
        fx.pump();

        assertEquals(List.of("cancel"), events);
        assertEquals(List.of(new WireMessage.Completion(
                Map.of(), "s", new WireMessage.Completion.Outcome.Error(HubErrorMessages.INVOCATION_FAILED))),
                decodeMessages(protocol, fx.output.postHandshakePayloads()));
        assertReleased(fx);
    }

    /**
     * Lets the session admit the first item and grant fresh credit while the publisher is still
     * processing its first request. A second worker must wait for that request to return.
     *
     * @param protocol negotiated wire protocol
     */
    @ParameterizedTest
    @EnumSource(HubProtocol.class)
    void renewedCreditWaitsForRequestToReturn(HubProtocol protocol) {
        SessionFixture fx = startStream(protocol);
        List<String> events = new ArrayList<>();
        subscriber.onSubscribe(new Flow.Subscription() {
            private int requests;

            /** Emits one item, then lets all other runnable tasks progress before returning. */
            @Override
            public void request(long n) {
                int ordinal = ++requests;
                events.add("enter " + ordinal + "/" + n);
                if (ordinal == 1) {
                    subscriber.onNext("first");
                    fx.pump();
                } else {
                    subscriber.onComplete();
                }
                events.add("exit " + ordinal);
            }

            /** No additional resources are held by this publisher. */
            @Override
            public void cancel() {}
        });
        fx.pump();

        assertEquals(List.of("enter 1/1", "exit 1", "enter 2/1", "exit 2"), events);
        List<WireMessage> messages = decodeMessages(protocol, fx.output.postHandshakePayloads());
        assertEquals(2, messages.size());
        WireMessage.StreamItem first = assertInstanceOf(WireMessage.StreamItem.class, messages.getFirst());
        assertEquals("s", first.invocationId());
        assertEquals(new HubValue.Text("first"), first.item().toHubValue());
        assertEquals(new WireMessage.Completion(
                Map.of(), "s", WireMessage.Completion.Outcome.VoidResult.INSTANCE), messages.getLast());
        assertReleased(fx);
    }

    /**
     * Starts a stream whose publisher defers onSubscribe until the test supplies a subscription.
     *
     * @param protocol negotiated wire protocol
     * @return active session with the subscriber captured for controlled signals
     */
    private SessionFixture startStream(HubProtocol protocol) {
        EndpointDescriptor endpoint = new EndpointDescriptor(
                "/demand", allowAllAccess(), ValueChecks.noOpLifecycle(), false, false, false,
                Map.of("items", TargetRegistration.stream(
                        "Items", _ -> Boolean.TRUE, HubCodecs.text(), (_, _) -> sub -> subscriber = sub)));
        SessionFixture fx = new SessionFixture(
                endpoint, ServerOptions.defaults(), userIdentity("user", Map.of()), "stream",
                TransportKind.WEBSOCKETS, false);
        fx.completeHandshake(protocol, 1);
        fx.sendInbound(protocol, new WireMessage.StreamInvocation(Map.of(), "s", "Items", List.of(), List.of()));
        return fx;
    }

    /**
     * Checks the call returned all reservations before closing the fixture.
     *
     * @param fx session whose stream has terminated
     */
    private static void assertReleased(SessionFixture fx) {
        assertEquals(0, fx.session.snapshot().activeStreamingCalls());
        assertEquals(0, fx.session.snapshot().queuedOutboundFrames());
        assertEquals(0, fx.session.snapshot().queuedOutboundBytes());
        fx.session.end(TransportEndCause.ORDERLY_CLOSE);
        fx.pump();
    }
}
