package io.github.izuloom.korda.signalr.spring;

import io.github.izuloom.korda.signalr.HubIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Optional;

/**
 * Host-supplied synchronous resolver extracting a verified {@link HubIdentity} from an incoming Servlet request
 * or an explicitly permitted query-string access token.
 */
public interface SignalRIdentityResolver {

    /**
     * Resolves a verified caller identity synchronously on the incoming Servlet request thread.
     *
     * <p>Implementations must not block, read the request body, retain the request reference, or rely on
     * thread-local security context after this method returns. Returning {@link Optional#empty()} denies
     * admission with HTTP 401. To permit anonymous access, return {@code Optional.of(HubIdentity.anonymous())}
     * explicitly.
     *
     * @param request non-null incoming Servlet request
     * @param queryAccessToken non-empty query {@code access_token} when explicitly permitted by
     *        {@link SignalRSecurity#allowQueryAccessToken()}, otherwise {@link Optional#empty()}
     * @return verified caller identity, or {@link Optional#empty()} if unauthenticated or invalid
     */
    Optional<HubIdentity> resolve(HttpServletRequest request, Optional<String> queryAccessToken);
}
