package io.github.izuloom.korda.device;

import java.util.Optional;
import java.util.concurrent.CompletionStage;

/**
 * Authoritative host SPI resolving a single authorized {@link Endpoint} matching a complete
 * {@link Capability} prior to approval.
 *
 * <p>{@link Selection.Mode#LOCAL} requires a host-authenticated active {@code origin} lease;
 * {@link Selection.Mode#FIXED} and {@link Selection.Mode#AUTO} require {@link Optional#empty()}.
 * Implementations surface {@code OFFLINE} when an authorized route is unavailable and
 * {@code ACCESS_DENIED} for hidden targets, and never choose an alternate instance after approval.
 */
public interface RouteResolver {
    /**
     * Resolves one authorized target endpoint matching {@code requirement}.
     *
     * @param caller verified invoking principal
     * @param origin active authenticated origin lease for {@link Selection.Mode#LOCAL}, or empty
     *     for other modes
     * @param choice route selection policy
     * @param requirement complete capability required on the resolved endpoint
     * @return stage resolving to the fixed authorized {@link Endpoint} or failing with
     *     {@link DeviceException}
     */
    CompletionStage<Endpoint> resolve(
            Principal caller, Optional<Lease> origin, Selection choice, Capability requirement);
}
