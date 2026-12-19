package consumer.core.gradle;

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
 * Standalone SR-API independent examples compiled solely against {@code io.github.izuloom.korda:signalr}
 * with zero Spring, Jackson, MessagePack, or internal API imports.
 */
public final class CoreGradleExamples {
    /** Prevents instantiation of this example holder class. */
    private CoreGradleExamples() {}

    /**
     * Builds the {@code /chat} hub endpoint requiring an authenticated principal to connect and the
     * {@code chat} scope claim to invoke {@code Echo} or {@code Mirror}.
     *
     * @return immutable {@code /chat} hub endpoint
     */
    public static HubEndpoint chat() {
        HubAccess policy = new HubAccess() {
            /**
             * Admits only authenticated principals to connect to {@code /chat}.
             *
             * @param path registered hub path
             * @param id verified caller identity
             * @return {@code true} when the identity is authenticated
             */
            @Override
            public boolean allowConnection(String path, HubIdentity id) {
                return id.authenticated();
            }

            /**
             * Admits invocations only when the caller holds the {@code chat} scope claim.
             *
             * @param call current invocation context
             * @param target canonical hub target name
             * @return {@code true} when {@code scope} contains {@code chat}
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
     * Requests a single text result from the calling client by invoking its {@code Name} callback with
     * a five-second timeout bound to the active call cancellation token.
     *
     * @param call active server-side hub invocation context
     * @return stage completing with the client's reply string
     */
    public static CompletionStage<String> requestName(HubCall call) {
        HubConnection c = call.connection();
        return c.clients().invoke(
            c.connectionId(),
            "Name",
            List.of(),
            HubCodecs.text(),
            Duration.ofSeconds(5),
            call.cancellation()
        );
    }

    /**
     * Adds {@code connectionId} to the {@code room} group on {@code /chat} and broadcasts a {@code Notice}
     * message carrying {@code "ready"} to all group members.
     *
     * @param server active SignalR server hosting {@code /chat}
     * @param connectionId target connection identifier to enroll and notify
     * @return stage completing when group enrollment and local broadcast dispatch finish
     */
    public static CompletionStage<Void> announce(SignalRServer server, String connectionId) {
        HubAudience room = new HubAudience(HubAudience.Kind.GROUPS, Set.of("room"), Set.of());
        return server.groups("/chat").add(connectionId, "room").thenCompose(ignored ->
            server.clients("/chat").send(room, "Notice", List.of(new HubValue.Text("ready")))
        );
    }
}
