package consumer.core.maven;

import io.github.izuloom.korda.signalr.HubAccess;
import io.github.izuloom.korda.signalr.HubAudience;
import io.github.izuloom.korda.signalr.HubCall;
import io.github.izuloom.korda.signalr.HubCodec;
import io.github.izuloom.korda.signalr.HubCodecs;
import io.github.izuloom.korda.signalr.HubConnection;
import io.github.izuloom.korda.signalr.HubEndpoint;
import io.github.izuloom.korda.signalr.HubIdentity;
import io.github.izuloom.korda.signalr.HubValue;
import io.github.izuloom.korda.signalr.SignalRServer;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Independent SR-API Java 27 examples compiled exclusively against the packaged {@code io.github.izuloom.korda:signalr}
 * artifact with zero framework or wire-library compile dependencies.
 */
public final class CoreApiExamples {

    /** Prevents instantiation of this static example holder. */
    private CoreApiExamples() {}

    /**
     * Builds the SR-API {@code /chat} hub endpoint requiring an authenticated caller and {@code scope=chat}
     * claim for invocations, exposing the {@code Echo} method and {@code Mirror} bidirectional stream.
     *
     * @return immutable {@code /chat} hub endpoint definition
     */
    public static HubEndpoint chat() {
        HubAccess policy = new HubAccess() {
            /**
             * Admits only authenticated callers to the {@code /chat} endpoint.
             *
             * @param path registered hub path
             * @param id host-verified caller identity
             * @return {@code true} when {@code id.authenticated()} is true
             */
            @Override
            public boolean allowConnection(String path, HubIdentity id) {
                return id.authenticated();
            }

            /**
             * Permits hub target invocations only when the caller holds the {@code chat} value in {@code scope}.
             *
             * @param call active invocation context
             * @param target canonical target name
             * @return {@code true} when the caller's {@code scope} claim contains {@code "chat"}
             */
            @Override
            public boolean allowInvocation(HubCall call, String target) {
                return call.identity().claims().getOrDefault("scope", List.of()).contains("chat");
            }
        };
        HubCodec<String> text = HubCodecs.text();
        return HubEndpoint.builder("/chat", policy)
                .method("Echo", a -> a.next(text), text, (call, s) -> CompletableFuture.completedFuture(s))
                .stream("Mirror", a -> a.upload(text), text, (call, input) -> input)
                .build();
    }

    /**
     * Invokes the reverse client target {@code Name} on the calling connection with a five-second deadline
     * bound to the active invocation cancellation token.
     *
     * @param call active server invocation context
     * @return completion stage yielding the decoded client name string
     */
    public static CompletionStage<String> requestName(HubCall call) {
        HubConnection c = call.connection();
        return c.clients()
                .invoke(
                        c.connectionId(),
                        "Name",
                        List.of(),
                        HubCodecs.text(),
                        Duration.ofSeconds(5),
                        call.cancellation());
    }

    /**
     * Adds {@code connectionId} to group {@code room} on {@code /chat} and broadcasts {@code Notice("ready")}
     * to that group.
     *
     * @param server active SignalR server hosting {@code /chat}
     * @param connectionId target logical connection identifier
     * @return completion stage settling once group enrollment and group send finish
     */
    public static CompletionStage<Void> announce(SignalRServer server, String connectionId) {
        HubAudience room = new HubAudience(HubAudience.Kind.GROUPS, Set.of("room"), Set.of());
        return server.groups("/chat")
                .add(connectionId, "room")
                .thenCompose(ignored ->
                        server.clients("/chat").send(room, "Notice", List.of(new HubValue.Text("ready"))));
    }
}
