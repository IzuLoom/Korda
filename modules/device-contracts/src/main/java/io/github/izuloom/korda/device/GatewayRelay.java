package io.github.izuloom.korda.device;

import java.util.concurrent.CompletionStage;

/**
 * Authenticated single-hop cluster relay SPI forwarding a {@link Dispatch} from an ingress gateway
 * to the recorded lease owner node.
 *
 * <p>Implementations recheck the active lease on arrival, reject any second hop with
 * {@code STALE_ROUTE}, preserve upstream call identity for observations and {@link CancelAck}, and
 * convert lost post-send authority to {@code UNKNOWN}.
 */
public interface GatewayRelay {
    /**
     * Initiates a single authorized relay hop to {@code owner} and returns immediately with a
     * non-null {@link Forward} handle.
     *
     * @param owner recorded active owner lease for the target endpoint
     * @param request verified dispatch with {@code hops == 1}
     * @return non-null forward handle observing acceptance, progress, cancellation and result
     * @throws NullPointerException if {@code owner} or {@code request} is null
     */
    Forward forward(Lease owner, Dispatch request);

    /**
     * Asynchronous relay handle extending {@link CallHandle} with an explicit owner acceptance
     * stage.
     *
     * <p>On rejection before acceptance, both {@link #accepted()} and {@link #result()} fail with
     * the same sanitized {@link DeviceException}. After acceptance, {@link #result()} resolves to a
     * single {@link DispatchResult} or fails exceptionally on observation loss.
     */
    interface Forward extends CallHandle<DispatchResult> {
        /**
         * Returns the stage completing once with {@code null} after durable owner reservation or
         * authorized observation of that reservation, or failing with {@link DeviceException} if
         * rejected before acceptance.
         *
         * @return non-null acceptance stage
         */
        CompletionStage<Void> accepted();
    }
}
