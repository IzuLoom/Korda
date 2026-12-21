package host.signalr.boot;

import io.github.izuloom.korda.signalr.HubIdentity;
import io.github.izuloom.korda.signalr.spring.SignalRIdentityResolver;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Optional;

/**
 * Host {@link SignalRIdentityResolver} enforcing strict verified authentication on protected routes,
 * query-token validation without fallback, and explicit anonymous admission solely on {@code /anonymous}.
 */
public final class LabIdentityResolver implements SignalRIdentityResolver {
    /** Token validator used for permitted query tokens. */
    private final LabTokenService tokens;
    /** Private control token authenticating negative-test resolver error injection. */
    private final byte[] controlTokenBytes;

    /**
     * Creates a lab identity resolver backed by {@code tokens} and {@code controlToken}.
     *
     * @param tokens token validation authority
     * @param controlToken private control token
     */
    public LabIdentityResolver(LabTokenService tokens, String controlToken) {
        this.tokens = tokens;
        this.controlTokenBytes = controlToken.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Resolves a verified {@link HubIdentity} for the current request without blocking or leaking secrets.
     *
     * @param request current HTTP request
     * @param queryAccessToken optional query {@code access_token} supplied by the adapter under TLS rules
     * @return verified identity, anonymous solely for credential-free {@code /anonymous} requests, or empty for 401
     */
    @Override
    public Optional<HubIdentity> resolve(HttpServletRequest request, Optional<String> queryAccessToken) {
        String trigger = request.getHeader("X-Lab-Trigger-Resolver-Error");
        if (trigger != null && !trigger.isBlank()) {
            String supplied = request.getHeader("X-Lab-Control-Token");
            if (supplied != null
                    && MessageDigest.isEqual(supplied.getBytes(StandardCharsets.UTF_8), controlTokenBytes)) {
                throw new IllegalStateException("sensitive-resolver-canary-500");
            }
        }

        if (queryAccessToken.isPresent()) {
            if (request.getAttribute(HubIdentity.class.getName()) != null
                    || Boolean.TRUE.equals(request.getAttribute(LabAuthFilter.AUTH_FAILED_ATTR))
                    || Boolean.TRUE.equals(request.getAttribute(LabAuthFilter.AMBIENT_COOKIE_ATTR))) {
                return Optional.empty();
            }
            return tokens.validate(queryAccessToken.get());
        }

        if (Boolean.TRUE.equals(request.getAttribute(LabAuthFilter.AUTH_FAILED_ATTR))) {
            return Optional.empty();
        }
        Object attr = request.getAttribute(HubIdentity.class.getName());
        if (attr instanceof HubIdentity identity) {
            return Optional.of(identity);
        }

        String appPath = applicationPath(request);
        if (("/anonymous".equals(appPath) || "/anonymous/negotiate".equals(appPath))
                && request.getHeader("Authorization") == null) {
            return Optional.of(HubIdentity.anonymous());
        }
        return Optional.empty();
    }

    /**
     * Extracts the application-relative request path after stripping the Servlet context path.
     *
     * @param request incoming HTTP request
     * @return application-relative URI path
     */
    private static String applicationPath(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String ctx = request.getContextPath();
        if (ctx != null && !ctx.isEmpty() && uri.startsWith(ctx)) {
            return uri.substring(ctx.length());
        }
        return uri;
    }
}
