package io.github.izuloom.korda.signalr.internal.binding;

import io.github.izuloom.korda.signalr.HubClients;
import io.github.izuloom.korda.signalr.HubGroups;
import io.github.izuloom.korda.signalr.spi.Exchange;
import java.util.concurrent.CompletionStage;

/**
 * Internal runtime backend contract delegated to by {@link io.github.izuloom.korda.signalr.SignalRServer}.
 */
public interface ServerBackend {

    /**
     * Dispatches one host exchange.
     *
     * @param exchange non-null host exchange
     * @return observation-only completion stage tracking exchange completion
     */
    CompletionStage<Void> handle(Exchange exchange);

    /**
     * Returns the client delivery facade for a registered endpoint path.
     *
     * @param path non-null registered endpoint path
     * @return client delivery handle
     */
    HubClients clients(String path);

    /**
     * Returns the group management facade for a registered endpoint path.
     *
     * @param path non-null registered endpoint path
     * @return group manager handle
     */
    HubGroups groups(String path);

    /**
     * Initiates idempotent graceful shutdown and returns the shared terminal outcome stage.
     *
     * @return observation-only shutdown completion stage
     */
    CompletionStage<Void> shutdown();
}
