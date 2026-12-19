package io.github.izuloom.korda.signalr.spring;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.signalr.HubAccess;
import io.github.izuloom.korda.signalr.HubCall;
import io.github.izuloom.korda.signalr.HubCodecs;
import io.github.izuloom.korda.signalr.HubEndpoint;
import io.github.izuloom.korda.signalr.HubIdentity;
import io.github.izuloom.korda.signalr.spi.TransportRequest;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import javax.net.ssl.SSLSocket;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.apache.catalina.filters.RemoteIpFilter;
import org.springframework.web.filter.DelegatingFilterProxy;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

/**
 * Real embedded Tomcat 11.0.27 + Spring Security 7.2.0 + TLS integration tests covering SPR-03, SR-S02 items 7–8,
 * and SR-P09: Bearer and Cookie CSRF security chains, CORS preflight and origin denial, query {@code access_token}
 * restrictions over real TLS versus spoofed forwarding, hostile path and duplicate parameter rejection, official
 * {@code X-SignalR-Connection-Token} refresh compatibility, refresh error codes, and canary redaction.
 */
final class SpringSecurityAndBrowserBoundaryTest {

    private static final String RS = "\u001e";
    private static final String CANARY_SECRET = "CANARY_SUPER_SECRET_991188";
    private static final String CANARY_QUERY = "CANARY_QUERY_TOK_774422";

    /**
     * Exercises Spring Security 7.2.0 Bearer auth, resolver exception sanitization, denied connection/invocation,
     * owner substitution across subject/tenant/issuer/userId, CORS preflight and origin checks, Cookie CSRF,
     * real TLS query {@code access_token} versus spoofed forwarding, hostile paths, SR-P09 refresh including
     * official {@code X-SignalR-Connection-Token} compatibility, and canary redaction.
     *
     * @throws Exception if network or TLS I/O fails
     */
    @Test
    void fullSecurityBrowserBoundaryTlsQueryTokenAndRefreshMatrix() throws Exception {
        List<String> capturedLogs = new CopyOnWriteArrayList<>();
        Logger rootSignalRLogger = Logger.getLogger("io.github.izuloom.korda.signalr");
        Handler logCapture = new Handler() {
            /** Captures formatted log messages for canary redaction assertions. @param record log record */
            @Override
            public void publish(LogRecord record) {
                if (record != null && record.getMessage() != null) {
                    capturedLogs.add(record.getMessage());
                }
            }

            /** No-op flush. */
            @Override
            public void flush() {
            }

            /** No-op close. */
            @Override
            public void close() {
            }
        };
        rootSignalRLogger.addHandler(logCapture);

        Map<String, Filter> filters = new LinkedHashMap<>();
        DelegatingFilterProxy securityFilter = new DelegatingFilterProxy("springSecurityFilterChain");
        filters.put("springSecurityFilterChain", securityFilter);

        try (TomcatTestSupport.RunningHost host = TomcatTestSupport.startHost(
                "", true, true, filters, SecuredMvcConfig.class)) {
            SecuredMvcConfig.SecurityState state = host.context.getBean(SecuredMvcConfig.SecurityState.class);

            // 1. Missing / bad-issuer / bad-audience / expired credentials -> 401; resolver exception -> sanitized 500; denied connection -> 403
            assertEquals(401, rawHttp(host, false, "POST /authRefreshHub/negotiate?negotiateVersion=1 HTTP/1.1\r\nHost: localhost\r\nContent-Length: 0\r\n\r\n", new byte[0]).status());
            assertEquals(401, rawHttp(host, false, "POST /authRefreshHub/negotiate?negotiateVersion=1 HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer bad-issuer\r\nContent-Length: 0\r\n\r\n", new byte[0]).status());
            assertEquals(401, rawHttp(host, false, "POST /authRefreshHub/negotiate?negotiateVersion=1 HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer expired-alice\r\nContent-Length: 0\r\n\r\n", new byte[0]).status());

            TomcatTestSupport.RawHttpResponse err500 = rawHttp(
                    host,
                    false,
                    "POST /authRefreshHub/negotiate?negotiateVersion=1 HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer throw-canary\r\nContent-Length: 0\r\n\r\n",
                    new byte[0]);
            assertEquals(500, err500.status());
            assertEquals(0, err500.body().length);
            assertFalse(err500.bodyText().contains(CANARY_SECRET));

            TomcatTestSupport.RawHttpResponse deniedConn = rawHttp(
                    host,
                    false,
                    "POST /authRefreshHub/negotiate?negotiateVersion=1 HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer banned-user\r\nContent-Length: 0\r\n\r\n",
                    new byte[0]);
            assertEquals(403, deniedConn.status());

            // 2. Hostile paths targeting registered endpoint prefix -> 400 (zero resolver calls, zero canary leak); unrelated MVC path still 200!
            int resolverBeforeHostile = state.resolverCalls.get();
            List<String> hostilePaths = List.of(
                    "/authRefreshHub%2fnegotiate",
                    "/authRefreshHub%5cnegotiate",
                    "/authRefreshHub\\negotiate",
                    "/authRefreshHub/../authRefreshHub",
                    "//authRefreshHub",
                    "/authRefreshHub;matrix=1",
                    "/authRefreshHub/negotiate;jsessionid=xyz",
                    "/authRefreshHub%2",
                    "/authRefreshHub%ZZ",
                    "/authRefreshHub%FF",
                    "/%61uthRefreshHub");
            for (String badPath : hostilePaths) {
                TomcatTestSupport.RawHttpResponse resp = rawHttp(
                        host,
                        false,
                        "GET " + badPath + " HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer alice-v1\r\n\r\n",
                        new byte[0]);
                assertEquals(400, resp.status(), "Expected 400 for hostile path: " + badPath);
                assertFalse(resp.bodyText().contains(CANARY_SECRET));
            }
            assertEquals(resolverBeforeHostile, state.resolverCalls.get(), "Hostile paths must never invoke resolver");
            // Encoded alias reaching SignalRHandlerMapping directly must return exact 400 empty body
            TomcatTestSupport.RawHttpResponse encodedAlias = rawHttp(
                    host,
                    false,
                    "GET /%61uthRefreshHub HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer alice-v1\r\n\r\n",
                    new byte[0]);
            assertEquals(400, encodedAlias.status());
            assertEquals(0, encodedAlias.body().length);
            TomcatTestSupport.RawHttpResponse unrelated = rawHttp(
                    host,
                    false,
                    "GET /public/hello%20world HTTP/1.1\r\nHost: localhost\r\n\r\n",
                    new byte[0]);
            assertEquals(200, unrelated.status());
            assertEquals("public-ok", unrelated.bodyText());

            // 3. Duplicate reserved query keys, bad query %/UTF-8, and multiple Authorization headers -> 400
            assertEquals(400, rawHttp(host, false, "POST /authRefreshHub/negotiate?negotiateVersion=1&NEGOTIATEVERSION=1 HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer alice-v1\r\nContent-Length: 0\r\n\r\n", new byte[0]).status());
            assertEquals(400, rawHttp(host, false, "GET /authRefreshHub?id=a&ID=b HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer alice-v1\r\n\r\n", new byte[0]).status());
            assertEquals(400, rawHttp(host, false, "GET /authRefreshHub?id=%ZZ HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer alice-v1\r\n\r\n", new byte[0]).status());
            assertEquals(400, rawHttp(host, false, "GET /authRefreshHub?id=%FF HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer alice-v1\r\n\r\n", new byte[0]).status());
            assertEquals(400, rawHttp(host, false, "POST /authRefreshHub/negotiate?negotiateVersion=1 HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer alice-v1\r\nAuthorization: Bearer alice-v2\r\nContent-Length: 0\r\n\r\n", new byte[0]).status());

            // 4. CORS preflight: valid 204 with exact headers & 3 Vary dimensions (zero resolver calls!), forbidden -> 403
            int resolverBeforePreflight = state.resolverCalls.get();
            TomcatTestSupport.RawHttpResponse preflightOk = rawHttp(
                    host,
                    false,
                    "OPTIONS /authRefreshHub/negotiate HTTP/1.1\r\nHost: localhost\r\n"
                            + "Origin: https://app.example.org\r\n"
                            + "Access-Control-Request-Method: POST\r\n"
                            + "Access-Control-Request-Headers: Authorization, X-SignalR-User-Agent, X-XSRF-TOKEN\r\n\r\n",
                    new byte[0]);
            assertEquals(204, preflightOk.status());
            assertEquals("https://app.example.org", preflightOk.firstHeader("access-control-allow-origin"));
            assertEquals("POST", preflightOk.firstHeader("access-control-allow-methods"));
            assertEquals("authorization, x-signalr-user-agent, x-xsrf-token",
                    preflightOk.firstHeader("access-control-allow-headers"));
            assertEquals("true", preflightOk.firstHeader("access-control-allow-credentials"));
            assertEquals("Origin, Access-Control-Request-Method, Access-Control-Request-Headers",
                    preflightOk.firstHeader("vary"));
            assertNull(preflightOk.firstHeader("content-length"));
            assertEquals(resolverBeforePreflight, state.resolverCalls.get(), "Preflight must not invoke resolver");

            // Forbidden preflight method (GET on /negotiate), forbidden header (X-Evil), disallowed origin, duplicate Origin -> 403
            assertEquals(403, rawHttp(host, false, "OPTIONS /authRefreshHub/negotiate HTTP/1.1\r\nHost: localhost\r\nOrigin: https://app.example.org\r\nAccess-Control-Request-Method: GET\r\n\r\n", new byte[0]).status());
            assertEquals(403, rawHttp(host, false, "OPTIONS /authRefreshHub HTTP/1.1\r\nHost: localhost\r\nOrigin: https://app.example.org\r\nAccess-Control-Request-Method: POST\r\nAccess-Control-Request-Headers: X-Evil\r\n\r\n", new byte[0]).status());
            assertEquals(403, rawHttp(host, false, "OPTIONS /authRefreshHub HTTP/1.1\r\nHost: localhost\r\nOrigin: https://evil.example.org\r\nAccess-Control-Request-Method: POST\r\n\r\n", new byte[0]).status());
            assertEquals(403, rawHttp(host, false, "POST /authRefreshHub/negotiate?negotiateVersion=1 HTTP/1.1\r\nHost: localhost\r\nOrigin: https://app.example.org\r\nOrigin: https://app.example.org\r\nAuthorization: Bearer alice-v1\r\nContent-Length: 0\r\n\r\n", new byte[0]).status());
            // Hostile WS origin -> 403
            assertEquals(403, rawHttp(host, false, "GET /authRefreshHub HTTP/1.1\r\nHost: localhost\r\nOrigin: https://evil.example.org\r\nAuthorization: Bearer alice-v1\r\nConnection: Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Version: 13\r\nSec-WebSocket-Key: " + TomcatTestSupport.randomWebSocketKey() + "\r\n\r\n", new byte[0]).status());

            // 5. Actual HTTP negotiate with valid Origin emits CORS headers + Vary: Origin + tokenLifetimeSeconds; verify 1 resolver call
            int resolverBeforeNeg = state.resolverCalls.get();
            TomcatTestSupport.RawHttpResponse negResp = rawHttp(
                    host,
                    false,
                    "POST /authRefreshHub/negotiate?negotiateVersion=1 HTTP/1.1\r\nHost: localhost\r\n"
                            + "Origin: https://app.example.org\r\n"
                            + "Authorization: Bearer alice-v1\r\nContent-Length: 0\r\n\r\n",
                    new byte[0]);
            assertEquals(200, negResp.status());
            assertEquals(resolverBeforeNeg + 1, state.resolverCalls.get());
            assertEquals("https://app.example.org", negResp.firstHeader("access-control-allow-origin"));
            assertEquals("Origin", negResp.firstHeader("vary"));
            assertEquals("true", negResp.firstHeader("access-control-allow-credentials"));
            assertTrue(negResp.bodyText().contains("\"tokenLifetimeSeconds\":"));
            String privToken = TomcatTestSupport.extractJsonString(negResp.bodyText(), "connectionToken");
            assertNotNull(privToken);

            // 6. Owner substitution across subject, tenant, issuer, userId -> 403 exact body
            for (String otherBearer : List.of("bob-v1", "alice-other-tenant", "alice-other-issuer", "alice-other-userid")) {
                TomcatTestSupport.RawHttpResponse subResp = rawHttp(
                        host,
                        false,
                        "GET /authRefreshHub?id=" + privToken + " HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer " + otherBearer + "\r\n\r\n",
                        new byte[0]);
                assertEquals(403, subResp.status(), "Expected 403 for owner mismatch: " + otherBearer);
                assertEquals("The user associated with this connection changed.", subResp.bodyText());
            }

            // Activate LP as alice-v1, complete handshake, verify denied invocation & cleared SecurityContext on hub worker
            assertEquals(200, rawHttp(host, false, "GET /authRefreshHub?id=" + privToken + " HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer alice-v1\r\n\r\n", new byte[0]).status());
            String hsAndCalls = "{\"protocol\":\"json\",\"version\":1}" + RS
                    + "{\"type\":1,\"invocationId\":\"c1\",\"target\":\"WhoAmI\",\"arguments\":[]}" + RS
                    + "{\"type\":1,\"invocationId\":\"c2\",\"target\":\"AdminOnly\",\"arguments\":[]}" + RS;
            assertEquals(200, rawHttp(
                    host,
                    false,
                    "POST /authRefreshHub?id=" + privToken + " HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer alice-v1\r\nContent-Length: " + hsAndCalls.length() + "\r\n\r\n",
                    hsAndCalls.getBytes(StandardCharsets.UTF_8)).status());

            StringBuilder pollText = new StringBuilder();
            for (int i = 0; i < 4 && (!pollText.toString().contains("\"c1\"") || !pollText.toString().contains("\"c2\"")); i++) {
                pollText.append(rawHttp(host, false, "GET /authRefreshHub?id=" + privToken + " HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer alice-v1\r\n\r\n", new byte[0]).bodyText());
            }
            assertEquals(0, state.refreshCalls.get(), "Repeated polls with alice-v1 must preserve the identity revision");
            assertTrue(pollText.toString().contains("rev1:secEmpty=true"), "Expected rev1 and empty SecurityContext on worker: " + pollText);
            assertTrue(pollText.toString().contains("Invocation denied."), "Expected Hub invocation error for AdminOnly: " + pollText);

            // 7. SR-P09 refresh: disabled route 404, non-POST 405, missing 400, unknown 404, v0 400, user_changed 403, veto 403,
            // official X-SignalR-Connection-Token header-only compatibility 200, conflict 400, duplicate header 400!
            assertEquals(404, rawHttp(host, false, "POST /noRefresh/refresh?id=abc HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer alice-v1\r\nContent-Length: 0\r\n\r\n", new byte[0]).status());
            assertEquals(405, rawHttp(host, false, "GET /authRefreshHub/refresh?id=" + privToken + " HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer alice-v1\r\n\r\n", new byte[0]).status());

            TomcatTestSupport.RawHttpResponse missingTok = rawHttp(host, false, "POST /authRefreshHub/refresh HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer alice-v1\r\nContent-Length: 0\r\n\r\n", new byte[0]);
            assertEquals(400, missingTok.status());
            assertEquals("{\"error\":\"missing_connection_token\"}", missingTok.bodyText());

            TomcatTestSupport.RawHttpResponse unknownTok = rawHttp(host, false, "POST /authRefreshHub/refresh?id=unknownToken1234567890 HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer alice-v1\r\nContent-Length: 0\r\n\r\n", new byte[0]);
            assertEquals(404, unknownTok.status());
            assertEquals("{\"error\":\"connection_not_found\"}", unknownTok.bodyText());

            // v0 negotiate -> refresh returns 400 unsupported_negotiate_version
            TomcatTestSupport.RawHttpResponse v0Neg = rawHttp(host, false, "POST /authRefreshHub/negotiate?negotiateVersion=0 HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer alice-v1\r\nContent-Length: 0\r\n\r\n", new byte[0]);
            String v0Id = TomcatTestSupport.extractJsonString(v0Neg.bodyText(), "connectionId");
            TomcatTestSupport.RawHttpResponse v0Refresh = rawHttp(host, false, "POST /authRefreshHub/refresh?id=" + v0Id + " HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer alice-v1\r\nContent-Length: 0\r\n\r\n", new byte[0]);
            assertEquals(400, v0Refresh.status());
            assertEquals("{\"error\":\"unsupported_negotiate_version\"}", v0Refresh.bodyText());

            // user_changed & permission_change_rejected
            TomcatTestSupport.RawHttpResponse userChanged = rawHttp(host, false, "POST /authRefreshHub/refresh?id=" + privToken + " HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer bob-v1\r\nContent-Length: 0\r\n\r\n", new byte[0]);
            assertEquals(403, userChanged.status());
            assertEquals("{\"error\":\"user_changed\"}", userChanged.bodyText());

            TomcatTestSupport.RawHttpResponse vetoed = rawHttp(host, false, "POST /authRefreshHub/refresh?id=" + privToken + " HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer alice-veto\r\nContent-Length: 0\r\n\r\n", new byte[0]);
            assertEquals(403, vetoed.status());
            assertEquals("{\"error\":\"permission_change_rejected\"}", vetoed.bodyText());

            // Official client header-only X-SignalR-Connection-Token (NO ?id=) -> 200 with updated principal rev2 & clamped lifetime!
            TomcatTestSupport.RawHttpResponse headerOnlyRefresh = rawHttp(
                    host,
                    false,
                    "POST /authRefreshHub/refresh HTTP/1.1\r\nHost: localhost\r\n"
                            + "Authorization: Bearer alice-v2-huge-exp\r\n"
                            + "X-SignalR-Connection-Token: " + privToken + "\r\nContent-Length: 0\r\n\r\n",
                    new byte[0]);
            assertEquals(200, headerOnlyRefresh.status());
            assertEquals("{\"tokenLifetimeSeconds\":2147483647}", headerOnlyRefresh.bodyText());

            // Duplicate X-SignalR-Connection-Token header -> 400; conflicting ?id= vs header -> 400
            assertEquals(400, rawHttp(host, false, "POST /authRefreshHub/refresh HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer alice-v2-huge-exp\r\nX-SignalR-Connection-Token: " + privToken + "\r\nX-SignalR-Connection-Token: " + privToken + "\r\nContent-Length: 0\r\n\r\n", new byte[0]).status());
            assertEquals(400, rawHttp(host, false, "POST /authRefreshHub/refresh?id=other HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer alice-v2-huge-exp\r\nX-SignalR-Connection-Token: " + privToken + "\r\nContent-Length: 0\r\n\r\n", new byte[0]).status());

            // Non-refresh route MUST NOT populate id from X-SignalR-Connection-Token
            TomcatTestSupport.RawHttpResponse nonRefreshHeader = rawHttp(
                    host,
                    false,
                    "POST /authRefreshHub HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer alice-v2-huge-exp\r\nX-SignalR-Connection-Token: " + privToken + "\r\nContent-Length: 0\r\n\r\n",
                    new byte[0]);
            assertEquals(400, nonRefreshHeader.status());
            assertEquals("Connection ID required", nonRefreshHeader.bodyText());

            // Verify updated principal revision rev2 is observed on the next WhoAmI invocation!
            int afterExplicitRefresh = state.refreshCalls.get();
            String whoAmI2 = "{\"type\":1,\"invocationId\":\"c3\",\"target\":\"WhoAmI\",\"arguments\":[]}" + RS;
            assertEquals(200, rawHttp(host, false, "POST /authRefreshHub?id=" + privToken + " HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer alice-v2-huge-exp\r\nContent-Length: " + whoAmI2.length() + "\r\n\r\n", whoAmI2.getBytes(StandardCharsets.UTF_8)).status());
            String afterRefreshPoll = rawHttp(host, false, "GET /authRefreshHub?id=" + privToken + " HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer alice-v2-huge-exp\r\n\r\n", new byte[0]).bodyText();
            assertEquals(afterExplicitRefresh, state.refreshCalls.get(), "Polling with alice-v2 must preserve the refreshed revision");
            assertTrue(afterRefreshPoll.contains("rev2:secEmpty=true"), "Expected refreshed rev2 identity: " + afterRefreshPoll);

            // 8. Cookie authentication + Spring Security CSRF enforcement on POST & DELETE
            // GET /csrf issues XSRF-TOKEN cookie
            TomcatTestSupport.RawHttpResponse csrfSeed = rawHttp(
                    host, false, "GET /csrf HTTP/1.1\r\nHost: localhost\r\nCookie: AUTH=cookie-alice\r\n\r\n", new byte[0]);
            assertEquals(200, csrfSeed.status());
            String xsrfToken = csrfSeed.bodyText();
            assertFalse(xsrfToken.isBlank());

            // Cookie POST without X-XSRF-TOKEN -> 403 CSRF failure
            assertEquals(403, rawHttp(host, false, "POST /authRefreshHub/negotiate?negotiateVersion=1 HTTP/1.1\r\nHost: localhost\r\nCookie: AUTH=cookie-alice; XSRF-TOKEN=" + xsrfToken + "\r\nContent-Length: 0\r\n\r\n", new byte[0]).status());
            // Cookie POST WITH valid X-XSRF-TOKEN -> 200!
            TomcatTestSupport.RawHttpResponse cookieNeg = rawHttp(
                    host,
                    false,
                    "POST /authRefreshHub/negotiate?negotiateVersion=1 HTTP/1.1\r\nHost: localhost\r\n"
                            + "Cookie: AUTH=cookie-alice; XSRF-TOKEN=" + xsrfToken + "\r\n"
                            + "X-XSRF-TOKEN: " + xsrfToken + "\r\nContent-Length: 0\r\n\r\n",
                    new byte[0]);
            assertEquals(200, cookieNeg.status());
            String cookieToken = TomcatTestSupport.extractJsonString(cookieNeg.bodyText(), "connectionToken");
            assertEquals(200, rawHttp(host, false, "GET /authRefreshHub?id=" + cookieToken + " HTTP/1.1\r\nHost: localhost\r\nCookie: AUTH=cookie-alice; XSRF-TOKEN=" + xsrfToken + "\r\n\r\n", new byte[0]).status());
            // Cookie DELETE without CSRF -> 403; WITH CSRF -> 202
            assertEquals(403, rawHttp(host, false, "DELETE /authRefreshHub?id=" + cookieToken + " HTTP/1.1\r\nHost: localhost\r\nCookie: AUTH=cookie-alice; XSRF-TOKEN=" + xsrfToken + "\r\n\r\n", new byte[0]).status());
            assertEquals(202, rawHttp(host, false, "DELETE /authRefreshHub?id=" + cookieToken + " HTTP/1.1\r\nHost: localhost\r\nCookie: AUTH=cookie-alice; XSRF-TOKEN=" + xsrfToken + "\r\nX-XSRF-TOKEN: " + xsrfToken + "\r\n\r\n", new byte[0]).status());

            // 9. Query access_token: allowed ONLY on real TLS WS GET or TLS SSE GET with no competing credential!
            // Plain HTTP with spoofed X-Forwarded-Proto: https -> 400!
            assertEquals(400, rawHttp(host, false, "GET /authRefreshHub?access_token=" + CANARY_QUERY + " HTTP/1.1\r\nHost: localhost\r\nX-Forwarded-Proto: https\r\nConnection: Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Version: 13\r\nSec-WebSocket-Key: " + TomcatTestSupport.randomWebSocketKey() + "\r\n\r\n", new byte[0]).status());
            // Real TLS but LP GET (neither WS nor SSE) -> 400!
            assertEquals(400, rawHttp(host, true, "GET /authRefreshHub?id=abc&access_token=" + CANARY_QUERY + " HTTP/1.1\r\nHost: localhost\r\n\r\n", new byte[0]).status());
            // Real TLS but POST /negotiate -> 400!
            assertEquals(400, rawHttp(host, true, "POST /authRefreshHub/negotiate?negotiateVersion=1&access_token=" + CANARY_QUERY + " HTTP/1.1\r\nHost: localhost\r\nContent-Length: 0\r\n\r\n", new byte[0]).status());
            // Real TLS WS GET with empty access_token -> 400!
            assertEquals(400, rawHttp(host, true, "GET /authRefreshHub?access_token= HTTP/1.1\r\nHost: localhost\r\nConnection: Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Version: 13\r\nSec-WebSocket-Key: " + TomcatTestSupport.randomWebSocketKey() + "\r\n\r\n", new byte[0]).status());
            // Real TLS WS GET with competing Authorization or Cookie -> 400!
            assertEquals(400, rawHttp(host, true, "GET /authRefreshHub?access_token=" + CANARY_QUERY + " HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer alice-v1\r\nConnection: Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Version: 13\r\nSec-WebSocket-Key: " + TomcatTestSupport.randomWebSocketKey() + "\r\n\r\n", new byte[0]).status());
            assertEquals(400, rawHttp(host, true, "GET /authRefreshHub?access_token=" + CANARY_QUERY + " HTTP/1.1\r\nHost: localhost\r\nCookie: AUTH=cookie-alice\r\nConnection: Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Version: 13\r\nSec-WebSocket-Key: " + TomcatTestSupport.randomWebSocketKey() + "\r\n\r\n", new byte[0]).status());

            // Real TLS WS GET with valid single query access_token and no competing credential -> 101 + Echo!
            try (SSLSocket tlsWs = host.openHttpsSocket(5_000)) {
                OutputStream out = tlsWs.getOutputStream();
                String req = "GET /authRefreshHub?access_token=" + CANARY_QUERY + " HTTP/1.1\r\n"
                        + "Host: localhost\r\n"
                        + "Origin: https://app.example.org\r\n"
                        + "Connection: Upgrade\r\n"
                        + "Upgrade: websocket\r\n"
                        + "Sec-WebSocket-Version: 13\r\n"
                        + "Sec-WebSocket-Key: " + TomcatTestSupport.randomWebSocketKey() + "\r\n\r\n";
                out.write(req.getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
                BufferedInputStream in = new BufferedInputStream(tlsWs.getInputStream());
                assertEquals(101, TomcatTestSupport.readHttpResponse(in, false).status());
                TomcatTestSupport.writeWsClientFrame(
                        out,
                        true,
                        1,
                        ("{\"protocol\":\"json\",\"version\":1}" + RS
                                + "{\"type\":1,\"invocationId\":\"q1\",\"target\":\"WhoAmI\",\"arguments\":[]}" + RS)
                                .getBytes(StandardCharsets.UTF_8));
                StringBuilder outText = new StringBuilder();
                while (!outText.toString().contains("query-alice")) {
                    outText.append(TomcatTestSupport.readWsServerFrame(in).payloadText());
                }
                assertTrue(outText.toString().contains("query-alice"));
                assertFalse(outText.toString().contains(CANARY_QUERY));
            }

            // 10. Canary redaction check across logs, SignalRSecurity.toString(), and TransportRequest.toString()
            SignalRSecurity sec = host.context.getBean(SignalRSecurity.class);
            assertFalse(sec.toString().contains("app.example.org"));
            TransportRequest sampleTr = new TransportRequest(
                    "GET",
                    "HTTP/1.1",
                    "/authRefreshHub",
                    Map.of("id", List.of(CANARY_SECRET)),
                    Map.of("accept", List.of("text/event-stream")),
                    true,
                    false,
                    new HubIdentity(true, "https://iss", "t", "s", Optional.of("u"), Map.of("tok", List.of(CANARY_SECRET)), Optional.empty()));
            assertFalse(sampleTr.toString().contains(CANARY_SECRET));
            for (String log : capturedLogs) {
                assertFalse(log.contains(CANARY_SECRET), "Canary leaked into log: " + log);
                assertFalse(log.contains(CANARY_QUERY), "Query canary leaked into log: " + log);
            }
        } finally {
            rootSignalRLogger.removeHandler(logCapture);
        }
    }

    /**
     * Verifies default empty {@code SignalRSecurity} denies any {@code Origin}-bearing request (including WebSocket)
     * with 403, and verifies trusted proxy forwarding via {@link ForwardedHeaderFilter} sets {@code isSecure()==true}
     * for query {@code access_token} on SSE GET.
     *
     * @throws Exception if socket I/O fails
     */
    @Test
    void defaultEmptyOriginsDenyAllOriginsAndTrustedForwardedHeaderEnablesSecureSseQueryToken() throws Exception {
        // 1. Default SignalRSecurity (empty allowedOrigins) rejects any Origin including WS with 403
        try (TomcatTestSupport.RunningHost defaultHost = TomcatTestSupport.startHost(
                "", true, false, Map.of(), DefaultSecurityMvcConfig.class)) {
            assertEquals(403, rawHttp(
                    defaultHost,
                    false,
                    "POST /default/negotiate?negotiateVersion=1 HTTP/1.1\r\nHost: localhost\r\nOrigin: https://any.example.org\r\nContent-Length: 0\r\n\r\n",
                    new byte[0]).status());
            assertEquals(403, rawHttp(
                    defaultHost,
                    false,
                    "GET /default HTTP/1.1\r\nHost: localhost\r\nOrigin: https://any.example.org\r\nConnection: Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Version: 13\r\nSec-WebSocket-Key: " + TomcatTestSupport.randomWebSocketKey() + "\r\n\r\n",
                    new byte[0]).status());
        }

        // 2. Trusted Tomcat RemoteIpFilter enables request.isSecure()==true for SSE GET query access_token
        Map<String, Filter> trustedFilters = new LinkedHashMap<>();
        RemoteIpFilter remoteIpFilter = new RemoteIpFilter();
        remoteIpFilter.setProtocolHeader("X-Forwarded-Proto");
        trustedFilters.put("remoteIpFilter", remoteIpFilter);
        try (TomcatTestSupport.RunningHost proxyHost = TomcatTestSupport.startHost(
                "", true, false, trustedFilters, TrustedProxyQueryTokenConfig.class)) {
            TomcatTestSupport.RawHttpResponse neg = rawHttp(
                    proxyHost,
                    false,
                    "POST /sse/negotiate?negotiateVersion=1 HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer query-user\r\nContent-Length: 0\r\n\r\n",
                    new byte[0]);
            assertEquals(200, neg.status());
            String tok = TomcatTestSupport.extractJsonString(neg.bodyText(), "connectionToken");

            try (Socket s = proxyHost.openHttpSocket(5_000)) {
                OutputStream out = s.getOutputStream();
                out.write(("GET /sse?id=" + tok + "&access_token=good-query-tok HTTP/1.1\r\n"
                        + "Host: localhost\r\n"
                        + "X-Forwarded-Proto: https\r\n"
                        + "Accept: text/event-stream\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
                BufferedInputStream in = new BufferedInputStream(s.getInputStream());
                TomcatTestSupport.RawHttpResponse sseResp = TomcatTestSupport.readHttpResponse(in, false);
                assertEquals(200, sseResp.status());
                assertEquals("text/event-stream", sseResp.firstHeader("content-type"));
            }
        }
    }

    /**
     * Sends a raw HTTP/1.1 request over plain TCP or TLS depending on {@code tls}.
     *
     * @param host running Tomcat host
     * @param tls {@code true} to connect to HTTPS connector
     * @param rawHeaders request line and headers terminated by {@code \r\n\r\n}
     * @param body request body bytes
     * @return parsed raw response
     * @throws Exception on I/O error
     */
    private static TomcatTestSupport.RawHttpResponse rawHttp(
            TomcatTestSupport.RunningHost host, boolean tls, String rawHeaders, byte[] body) throws Exception {
        try (Socket s = tls ? host.openHttpsSocket(5_000) : host.openHttpSocket(5_000)) {
            return TomcatTestSupport.sendRawHttp(s, rawHeaders, body);
        }
    }

    /** Spring MVC + Spring Security 7.2.0 configuration for full SPR-03 and SR-P09 tests. */
    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @EnableWebSecurity
    @Import(SignalRMvcConfiguration.class)
    static class SecuredMvcConfig {

        /** Mutable metrics holder for security assertions. */
        static final class SecurityState {
            final AtomicInteger resolverCalls = new AtomicInteger(0);
            final AtomicInteger refreshCalls = new AtomicInteger();
            final AtomicReference<Thread> lastResolverThread = new AtomicReference<>();

            /** Creates a fresh state holder. */
            SecurityState() {
            }
        }

        /**
         * Registers the observable security test state.
         *
         * @return security state
         */
        @Bean
        SecurityState securityState() {
            return new SecurityState();
        }

        /**
         * Configures a real Spring Security 7.2.0 filter chain enforcing CSRF for Cookie-authenticated requests
         * while ignoring CSRF for stateless Bearer requests and permitting CORS preflight and query-token handoff.
         *
         * @param http HttpSecurity builder
         * @return configured SecurityFilterChain
         * @throws Exception if configuration fails
         */
        @Bean
        SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
            CookieCsrfTokenRepository csrfRepo = CookieCsrfTokenRepository.withHttpOnlyFalse();
            CsrfTokenRequestAttributeHandler requestHandler = new CsrfTokenRequestAttributeHandler();
            requestHandler.setCsrfRequestAttributeName(null);
            return http
                    .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                    .csrf(csrf -> csrf
                            .csrfTokenRepository(csrfRepo)
                            .csrfTokenRequestHandler(requestHandler)
                            .ignoringRequestMatchers(req -> {
                                // Stateless Bearer or non-cookie requests skip CSRF; Cookie-bearing POST/DELETE enforce CSRF!
                                String auth = req.getHeader("Authorization");
                                if (auth != null && !auth.isEmpty()) {
                                    return true;
                                }
                                Cookie[] cookies = req.getCookies();
                                return cookies == null || cookies.length == 0;
                            }))
                    .addFilterBefore(new TestAuthFilter(), UsernamePasswordAuthenticationFilter.class)
                    .authorizeHttpRequests(auth -> auth.anyRequest().permitAll())
                    .build();
        }

        /**
         * Configures allowed browser origin {@code https://app.example.org}, credentials, and query access token mode.
         *
         * @return security configuration
         */
        @Bean
        SignalRSecurity signalRSecurity() {
            return new SignalRSecurity(Set.of("https://app.example.org"), true, true);
        }

        /**
         * Resolves verified {@link HubIdentity} from Bearer headers, Cookie authentication, or TLS query token.
         *
         * @param state observable state
         * @return identity resolver
         */
        @Bean
        SignalRIdentityResolver signalRIdentityResolver(SecurityState state) {
            // A credential retains its original expiration when the client presents it on subsequent polls.
            Instant issuedAt = Instant.now();
            return (request, queryToken) -> {
                state.resolverCalls.incrementAndGet();
                state.lastResolverThread.set(Thread.currentThread());
                if (queryToken.isPresent()) {
                    if (CANARY_QUERY.equals(queryToken.get())) {
                        return Optional.of(new HubIdentity(
                                true,
                                "https://iss",
                                "t1",
                                "query-alice",
                                Optional.of("query-alice"),
                                Map.of("rev", List.of("query-alice")),
                                Optional.of(issuedAt.plusSeconds(3600))));
                    }
                    return Optional.empty();
                }

                String auth = request.getHeader("Authorization");
                if (auth != null && auth.startsWith("Bearer ")) {
                    String tok = auth.substring("Bearer ".length()).trim();
                    return switch (tok) {
                        case "throw-canary" -> throw new RuntimeException("Resolver exploded: " + CANARY_SECRET);
                        case "bad-issuer" -> Optional.empty();
                        case "expired-alice" -> Optional.of(new HubIdentity(
                                true,
                                "https://iss",
                                "t1",
                                "alice",
                                Optional.of("u-alice"),
                                Map.of("rev", List.of("expired")),
                                Optional.of(issuedAt.minusSeconds(60))));
                        case "banned-user" -> Optional.of(new HubIdentity(
                                true, "https://iss", "t1", "banned", Optional.of("u-banned"), Map.of(), Optional.empty()));
                        case "alice-v1" -> Optional.of(new HubIdentity(
                                true,
                                "https://iss",
                                "t1",
                                "alice",
                                Optional.of("u-alice"),
                                Map.of("rev", List.of("rev1")),
                                Optional.of(issuedAt.plusSeconds(3600))));
                        case "alice-v2-huge-exp" -> Optional.of(new HubIdentity(
                                true,
                                "https://iss",
                                "t1",
                                "alice",
                                Optional.of("u-alice"),
                                Map.of("rev", List.of("rev2")),
                                Optional.of(issuedAt.plusSeconds(4_000_000_000L))));
                        case "alice-veto" -> Optional.of(new HubIdentity(
                                true,
                                "https://iss",
                                "t1",
                                "alice",
                                Optional.of("u-alice"),
                                Map.of("rev", List.of("veto")),
                                Optional.of(issuedAt.plusSeconds(7200))));
                        case "bob-v1" -> Optional.of(new HubIdentity(
                                true,
                                "https://iss",
                                "t1",
                                "bob",
                                Optional.of("u-bob"),
                                Map.of("rev", List.of("bob")),
                                Optional.of(issuedAt.plusSeconds(3600))));
                        case "alice-other-tenant" -> Optional.of(new HubIdentity(
                                true, "https://iss", "t2", "alice", Optional.of("u-alice"), Map.of(), Optional.empty()));
                        case "alice-other-issuer" -> Optional.of(new HubIdentity(
                                true, "https://other-iss", "t1", "alice", Optional.of("u-alice"), Map.of(), Optional.empty()));
                        case "alice-other-userid" -> Optional.of(new HubIdentity(
                                true, "https://iss", "t1", "alice", Optional.of("u-other"), Map.of(), Optional.empty()));
                        default -> Optional.empty();
                    };
                }

                Cookie[] cookies = request.getCookies();
                if (cookies != null) {
                    for (Cookie c : cookies) {
                        if ("AUTH".equals(c.getName()) && "cookie-alice".equals(c.getValue())) {
                            return Optional.of(new HubIdentity(
                                    true,
                                    "https://iss",
                                    "t1",
                                    "cookie-alice",
                                    Optional.of("u-cookie-alice"),
                                    Map.of("rev", List.of("cookie")),
                                    Optional.empty()));
                        }
                    }
                }
                return Optional.empty();
            };
        }

        /**
         * Registers the refresh-enabled {@code /authRefreshHub} endpoint.
         *
         * @param state records refresh policy evaluations for repeated credentials
         * @return refresh-enabled hub endpoint
         */
        @Bean
        HubEndpoint authRefreshHub(SecurityState state) {
            HubAccess access = new HubAccess() {
                /** Denies banned subject. @param path path @param id identity @return allowed */
                @Override
                public boolean allowConnection(String path, HubIdentity id) {
                    return id.authenticated() && !"banned".equals(id.subject());
                }

                /** Denies {@code AdminOnly} invocation. @param call call @param target target @return allowed */
                @Override
                public boolean allowInvocation(HubCall call, String target) {
                    return !"AdminOnly".equals(target);
                }

                /** Vetoes claims marked {@code veto}, allows {@code rev2} transition. @param path path @param prev prev @param next next @return allowed */
                @Override
                public boolean allowRefresh(String path, HubIdentity prev, HubIdentity next) {
                    state.refreshCalls.incrementAndGet();
                    List<String> revs = next.claims().getOrDefault("rev", List.of());
                    return !revs.contains("veto");
                }
            };
            return HubEndpoint.builder("/authRefreshHub", access)
                    .authenticationRefresh(true)
                    .method(
                            "WhoAmI",
                            args -> Boolean.TRUE,
                            HubCodecs.text(),
                            (call, ignored) -> {
                                String rev = call.identity().claims().getOrDefault("rev", List.of("none")).getFirst();
                                boolean secEmpty = SecurityContextHolder.getContext().getAuthentication() == null;
                                return CompletableFuture.completedFuture(rev + ":secEmpty=" + secEmpty);
                            })
                    .method(
                            "AdminOnly",
                            args -> Boolean.TRUE,
                            HubCodecs.text(),
                            (call, ignored) -> CompletableFuture.completedFuture("never-reached"))
                    .build();
        }

        /**
         * Registers a hub with authentication refresh disabled to verify {@code /noRefresh/refresh} returns 404.
         *
         * @return non-refresh hub endpoint
         */
        @Bean
        HubEndpoint noRefreshHub() {
            return SignalRSpringWiringTest.sampleEndpoint("/noRefresh", false);
        }

        /** Filter populating Spring Security context for cookie-authenticated requests. */
        static final class TestAuthFilter extends OncePerRequestFilter {

            /** Creates the test auth filter. */
            TestAuthFilter() {
            }

            /**
             * Populates SecurityContext for {@code AUTH=cookie-alice} requests so Spring Security CSRF runs authentically.
             *
             * @param request HTTP request
             * @param response HTTP response
             * @param filterChain filter chain
             * @throws ServletException on servlet error
             * @throws IOException on I/O error
             */
            @Override
            protected void doFilterInternal(
                    HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
                    throws ServletException, IOException {
                Cookie[] cookies = request.getCookies();
                if (cookies != null) {
                    for (Cookie c : cookies) {
                        if ("AUTH".equals(c.getName()) && "cookie-alice".equals(c.getValue())) {
                            SecurityContextHolder.getContext().setAuthentication(
                                    new UsernamePasswordAuthenticationToken(
                                            "cookie-alice",
                                            "n/a",
                                            List.of(new SimpleGrantedAuthority("ROLE_USER"))));
                        }
                    }
                }
                filterChain.doFilter(request, response);
            }
        }

        /** Controller serving an unrelated public path and exposing the Spring Security CSRF token. */
        @RestController
        static class PublicAndCsrfController {

            /**
             * Returns a constant string for verifying unrelated MVC routes with percent-encoded spaces.
             *
             * @return constant string
             */
            @GetMapping("/public/hello world")
            String publicHello() {
                return "public-ok";
            }

            /**
             * Materializes and returns the Spring Security {@link CsrfToken}.
             *
             * @param token injected CSRF token
             * @return CSRF token value
             */
            @GetMapping("/csrf")
            String csrf(CsrfToken token) {
                return token.getToken();
            }
        }
    }

    /** Configuration with default empty {@link SignalRSecurity} and explicit anonymous resolver. */
    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @Import(SignalRMvcConfiguration.class)
    static class DefaultSecurityMvcConfig {

        /**
         * Registers a default endpoint.
         *
         * @return hub endpoint
         */
        @Bean
        HubEndpoint defaultHub() {
            return SignalRSpringWiringTest.sampleEndpoint("/default");
        }

        /**
         * Registers a permissive resolver to isolate origin denial from authentication.
         *
         * @return identity resolver
         */
        @Bean
        SignalRIdentityResolver resolver() {
            return (req, tok) -> Optional.of(new HubIdentity(
                    true, "https://iss", "", "u", Optional.of("u"), Map.of(), Optional.empty()));
        }
    }

    /** Configuration enabling query tokens behind a trusted {@link ForwardedHeaderFilter}. */
    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @Import(SignalRMvcConfiguration.class)
    static class TrustedProxyQueryTokenConfig {

        /**
         * Registers {@code /sse} hub.
         *
         * @return hub endpoint
         */
        @Bean
        HubEndpoint sseHub() {
            return SignalRSpringWiringTest.sampleEndpoint("/sse");
        }

        /**
         * Enables query access token mode.
         *
         * @return security policy
         */
        @Bean
        SignalRSecurity security() {
            return new SignalRSecurity(Set.of(), false, true);
        }

        /**
         * Resolves identity from either Bearer or permitted query token.
         *
         * @return identity resolver
         */
        @Bean
        SignalRIdentityResolver resolver() {
            return (req, tok) -> {
                if (tok.isPresent() && "good-query-tok".equals(tok.get())) {
                    return Optional.of(new HubIdentity(
                            true, "https://iss", "", "query-user", Optional.of("query-user"), Map.of(), Optional.empty()));
                }
                String auth = req.getHeader("Authorization");
                if ("Bearer query-user".equals(auth)) {
                    return Optional.of(new HubIdentity(
                            true, "https://iss", "", "query-user", Optional.of("query-user"), Map.of(), Optional.empty()));
                }
                return Optional.empty();
            };
        }
    }
}
