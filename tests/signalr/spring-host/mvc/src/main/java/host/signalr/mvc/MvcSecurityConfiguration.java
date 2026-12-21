package host.signalr.mvc;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.firewall.RequestRejectedHandler;
import org.springframework.security.web.util.matcher.RequestMatcher;

/**
 * Optional Spring Security 7.2.0 configuration loaded ONLY when {@code --security-enabled} is active on plain MVC.
 * Keeps Security filters ahead of {@code SignalRHandlerMapping}, enforces CSRF on ambient cookie state-changing
 * requests without disabling CSRF globally, leaves SignalR as the sole CORS owner, and avoids login redirects.
 */
@Configuration(proxyBeanMethods = false)
@EnableWebSecurity
public class MvcSecurityConfiguration {
    /** Creates the optional Spring Security configuration for plain MVC. */
    public MvcSecurityConfiguration() {}

    /**
     * Configures the stateless Spring Security filter chain with cookie-scoped CSRF enforcement and host
     * {@link LabAuthFilter} credential validation ahead of SignalR dispatch.
     *
     * @param http Spring Security HTTP builder
     * @param tokens lab token authority
     * @return configured security filter chain
     * @throws Exception if security configuration fails
     */
    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http, LabTokenService tokens) throws Exception {
        RequestMatcher cookieMutationMatcher = MvcSecurityConfiguration::requiresCookieCsrf;
        http
            .cors(AbstractHttpConfigurer::disable)
            .formLogin(AbstractHttpConfigurer::disable)
            .httpBasic(AbstractHttpConfigurer::disable)
            .logout(AbstractHttpConfigurer::disable)
            .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .csrf(csrf -> csrf
                .csrfTokenRepository(CookieCsrfTokenRepository.withHttpOnlyFalse())
                .requireCsrfProtectionMatcher(cookieMutationMatcher))
            .addFilterBefore(new LabAuthFilter(tokens), AnonymousAuthenticationFilter.class)
            .authorizeHttpRequests(auth -> auth
                .dispatcherTypeMatchers(DispatcherType.ASYNC, DispatcherType.ERROR).permitAll()
                .anyRequest().permitAll());
        return http.build();
    }

    /**
     * Converts Spring Security firewall rejections (encoded separators, path traversal) into clean empty HTTP 400
     * responses without container error HTML.
     *
     * @return strict 400 request rejected handler
     */
    @Bean
    RequestRejectedHandler requestRejectedHandler() {
        return (request, response, ex) -> {
            response.setStatus(400);
            response.setHeader("Cache-Control", "no-store");
            response.setContentLength(0);
        };
    }

    /**
     * Determines whether an incoming request requires CSRF verification under SR-SPRING rules:
     * any state-changing HTTP method carrying ambient {@code Cookie} credentials outside private {@code /__lab/*}.
     *
     * @param request incoming HTTP request
     * @return true when CSRF token proof must be validated
     */
    private static boolean requiresCookieCsrf(HttpServletRequest request) {
        String method = request.getMethod();
        if ("GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method)
                || "OPTIONS".equalsIgnoreCase(method) || "TRACE".equalsIgnoreCase(method)) {
            return false;
        }
        String uri = request.getRequestURI();
        String ctx = request.getContextPath();
        String appPath = (ctx != null && !ctx.isEmpty() && uri.startsWith(ctx)) ? uri.substring(ctx.length()) : uri;
        if (appPath.startsWith("/__lab/")) {
            return false;
        }
        return request.getHeader("Cookie") != null;
    }
}
