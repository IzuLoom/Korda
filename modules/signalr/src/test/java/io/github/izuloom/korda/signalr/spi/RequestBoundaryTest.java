package io.github.izuloom.korda.signalr.spi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.izuloom.korda.signalr.HubIdentity;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Exercises the boundary between an HTTP adapter and the immutable request snapshot. */
final class RequestBoundaryTest {

    /** Rejects separate entries whose keys become equal under ordinary string comparison. */
    @Test
    void rejectsAmbiguousNamesWithoutLosingValues() {
        Map<String, List<String>> query = new IdentityHashMap<>();
        query.put("id", List.of("first"));
        query.put(new String("id"), List.of("second"));
        assertThrows(IllegalArgumentException.class, () -> request("/chat", query, Map.of()));
        Map<String, List<String>> headers = new IdentityHashMap<>();
        headers.put("accept", List.of("text/plain"));
        headers.put(new String("accept"), List.of("text/event-stream"));
        assertThrows(IllegalArgumentException.class, () -> request("/chat", Map.of(), headers));
        assertThrows(NullPointerException.class, () -> request("/chat", query,
                Map.of("accept", Arrays.asList("text/plain", null))));
    }

    /** Preserves an empty query value and ordered header values while refusing repeated reserved inputs. */
    @Test
    void queryKeysHaveExactlyOneValue() {
        for (String key : List.of("id", "negotiateversion", "usestatefulreconnect")) {
            assertThrows(IllegalArgumentException.class, () -> request("/chat", Map.of(key, List.of()), Map.of()));
            assertThrows(IllegalArgumentException.class, () -> request("/chat", Map.of(key, List.of("1", "1")), Map.of()));
            List<String> accepts = List.of("text/plain", "text/event-stream");
            TransportRequest snapshot = request("/chat", Map.of(key, List.of("")), Map.of("accept", accepts));
            assertEquals(List.of(""), snapshot.query().get(key));
            assertEquals(accepts, snapshot.headers().get("accept"));
        }
    }

    /** Separates host availability from the HTTP/1.1 GET that carries a WebSocket upgrade. */
    @Test
    void upgradeRequiresAValidRequestEvenWhenTheContainerLacksWebSockets() {
        for (boolean available : List.of(false, true)) {
            TransportRequest upgrade = new TransportRequest("GET", "HTTP/1.1", "/chat",
                    Map.of(), Map.of(), available, true, HubIdentity.anonymous());
            assertEquals(available, upgrade.webSocketAvailable());
            for (String method : List.of("POST", "get", "CONNECT")) {
                assertThrows(IllegalArgumentException.class, () -> new TransportRequest(method, "HTTP/1.1",
                        "/chat", Map.of(), Map.of(), available, true, HubIdentity.anonymous()));
            }
            assertThrows(IllegalArgumentException.class, () -> new TransportRequest("GET", "HTTP/2.0",
                    "/chat", Map.of(), Map.of(), available, true, HubIdentity.anonymous()));
        }
        assertEquals("HTTP/2.0", new TransportRequest("GET", "HTTP/2.0", "/chat",
                Map.of(), Map.of(), true, false, HubIdentity.anonymous()).httpVersion());
    }

    /** Rejects malformed header values while retaining legal horizontal whitespace and ordered alternatives. */
    @Test
    void rejectsLineBreaksAndNulInHeaderValues() {
        for (String name : List.of("accept", "content-type")) {
            for (String value : List.of("a\rb", "a\nb", "a\0b")) {
                assertThrows(IllegalArgumentException.class, () ->
                        request("/chat", Map.of(), Map.of(name, List.of("text/plain", value))));
            }
        }
        List<String> accepts = List.of("text/plain,\ttext/event-stream");
        assertEquals(accepts, request("/chat", Map.of(), Map.of("accept", accepts)).headers().get("accept"));
    }

    /** Prevents a route from acquiring a different meaning through decoding, normalization or query parsing. */
    @Test
    void rejectsAmbiguousRequestPaths() {
        for (String path : List.of("//chat", "/a//b", "/a/../b", "/a/.", "/a/./b", "/a%2fb",
                "/a\\b", "/a;v=1", "/chat?id=value", "/chat#fragment")) {
            assertThrows(IllegalArgumentException.class, () -> request(path, Map.of(), Map.of()), path);
        }
        assertEquals("/Chat-1/_a/negotiate", request("/Chat-1/_a/negotiate", Map.of(), Map.of()).path());
    }

    /**
     * Builds a GET snapshot without opening a connection.
     *
     * @param path application path
     * @param query reserved query values
     * @param headers HTTP header values
     * @return the validated snapshot
     * @throws NullPointerException if an input or nested element is null
     * @throws IllegalArgumentException if a path, query or header is ambiguous
     */
    private static TransportRequest request(String path, Map<String, List<String>> query,
            Map<String, List<String>> headers) {
        return new TransportRequest("GET", "HTTP/1.1", path, query, headers, true, false, HubIdentity.anonymous());
    }
}
