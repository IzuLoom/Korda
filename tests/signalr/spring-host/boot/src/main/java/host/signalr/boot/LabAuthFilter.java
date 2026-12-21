package host.signalr.boot;

import io.github.izuloom.korda.signalr.HubIdentity;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

/**
 * Host authentication servlet filter validating lab bearer or ambient cookie credentials ahead of SignalR mapping.
 * Stores verified {@link HubIdentity} instances in a request-scoped attribute and marks invalid credentials without
 * logging tokens or falling back to anonymous access.
 */
public final class LabAuthFilter implements Filter {
    /** Request attribute name recording that an invalid credential was presented. */
    public static final String AUTH_FAILED_ATTR = "host.signalr.authFailed";
    /** Request attribute name recording an ambient cookie credential requiring CSRF proof when Security is active. */
    public static final String AMBIENT_COOKIE_ATTR = "host.signalr.ambientCookie";

    /** Ephemeral lab token authority. */
    private final LabTokenService tokens;

    /**
     * Creates a host authentication filter backed by {@code tokens}.
     *
     * @param tokens lab token validator
     */
    public LabAuthFilter(LabTokenService tokens) {
        this.tokens = tokens;
    }

    /**
     * Extracts and verifies bearer or cookie credentials on HTTP requests before passing down the filter chain.
     *
     * @param servletRequest incoming servlet request
     * @param servletResponse outgoing servlet response
     * @param chain filter chain
     * @throws IOException if downstream I/O fails
     * @throws ServletException if downstream servlet handling fails
     */
    @Override
    public void doFilter(ServletRequest servletRequest, ServletResponse servletResponse, FilterChain chain)
            throws IOException, ServletException {
        if (servletRequest instanceof HttpServletRequest req && servletResponse instanceof HttpServletResponse) {
            authenticate(req);
        }
        chain.doFilter(servletRequest, servletResponse);
    }

    /**
     * Authenticates an HTTP request from its {@code Authorization} header or {@code LAB_AUTH} cookie,
     * setting either {@link HubIdentity} or {@link #AUTH_FAILED_ATTR}.
     *
     * @param req incoming HTTP request
     */
    public void authenticate(HttpServletRequest req) {
        List<String> authHeaders = Collections.list(req.getHeaders("Authorization"));
        if (authHeaders.size() > 1) {
            req.setAttribute(AUTH_FAILED_ATTR, Boolean.TRUE);
            return;
        }
        if (authHeaders.size() == 1) {
            String header = authHeaders.getFirst();
            if (header == null || !header.regionMatches(true, 0, "Bearer ", 0, 7)) {
                req.setAttribute(AUTH_FAILED_ATTR, Boolean.TRUE);
                return;
            }
            String rawToken = header.substring(7).trim();
            Optional<HubIdentity> id = tokens.validate(rawToken);
            if (id.isPresent()) {
                req.setAttribute(HubIdentity.class.getName(), id.get());
            } else {
                req.setAttribute(AUTH_FAILED_ATTR, Boolean.TRUE);
            }
            return;
        }
        Cookie[] cookies = req.getCookies();
        if (cookies != null) {
            for (Cookie cookie : cookies) {
                if ("LAB_AUTH".equals(cookie.getName())) {
                    req.setAttribute(AMBIENT_COOKIE_ATTR, Boolean.TRUE);
                    Optional<HubIdentity> id = tokens.validate(cookie.getValue());
                    if (id.isPresent()) {
                        req.setAttribute(HubIdentity.class.getName(), id.get());
                    } else {
                        req.setAttribute(AUTH_FAILED_ATTR, Boolean.TRUE);
                    }
                    return;
                }
            }
        }
    }
}
