package io.github.izuloom.korda.signalr.spring;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Verifies {@link SignalRSecurity} origin parsing, normalization, duplicate rejection, immutability, and redaction.
 */
final class SignalRSecurityTest {

    /**
     * Ensures null origin sets and null set elements fail synchronously with {@link NullPointerException}.
     */
    @Test
    void rejectsNullSetAndNullElements() {
        assertThrows(NullPointerException.class, () -> new SignalRSecurity(null, false, false));
        Set<String> withNull = new LinkedHashSet<>();
        withNull.add("https://example.org");
        withNull.add(null);
        assertThrows(NullPointerException.class, () -> new SignalRSecurity(withNull, false, false));
    }

    /**
     * Verifies scheme/host lowercasing, default port stripping, IPv4/IPv6 canonicalization, insertion order,
     * immutability, and origin redaction in {@link SignalRSecurity#toString()}.
     */
    @Test
    void normalizesValidOriginsPreservesOrderAndRedactsToString() {
        Set<String> input = new LinkedHashSet<>();
        input.add("HTTPS://Chat.Example.ORG:443");
        input.add("http://LOCALHOST:80");
        input.add("http://127.0.0.1:8080");
        input.add("https://[2001:0DB8:0000:0000:0000:0000:0000:0001]:8443");
        input.add("https://[::1]:443");

        SignalRSecurity security = new SignalRSecurity(input, true, false);
        input.clear();

        assertEquals(
                List.of(
                        "https://chat.example.org",
                        "http://localhost",
                        "http://127.0.0.1:8080",
                        "https://[2001:db8::1]:8443",
                        "https://[::1]"),
                new ArrayList<>(security.allowedOrigins()));
        assertThrows(UnsupportedOperationException.class, () -> security.allowedOrigins().add("https://other.org"));
        assertTrue(security.allowCredentials());
        assertFalse(security.allowQueryAccessToken());

        String text = security.toString();
        assertFalse(text.contains("chat.example.org"));
        assertFalse(text.contains("127.0.0.1"));
        assertFalse(text.contains("2001:db8"));
    }

    /**
     * Verifies rejection of wildcards, opaque origins, userinfo, paths, queries, fragments, non-HTTP schemes,
     * non-ASCII hosts, invalid ports, and canonical duplicates.
     */
    @Test
    void rejectsInvalidOriginsAndCanonicalDuplicates() {
        List<String> invalid = List.of(
                "",
                " ",
                "null",
                "NULL",
                "*",
                "https://*",
                "https://*.example.org",
                "ws://example.org",
                "wss://example.org",
                "ftp://example.org",
                "https://user:pass@example.org",
                "https://example.org/",
                "https://example.org/chat",
                "https://example.org?x=1",
                "https://example.org#frag",
                "https://example.org:",
                "https://example.org:0",
                "https://example.org:65536",
                "https://example.org:-1",
                "https://example.org:0443",
                "https://exämple.org",
                "https://999.999.999.999",
                "https://127.1",
                "https://-bad.example.org",
                "https://bad-.example.org",
                "https://example.org.",
                "https://[::1",
                "https://::1]",
                "https://[gggg::1]",
                " https://example.org",
                "https://example.org\r\n");

        for (String origin : invalid) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new SignalRSecurity(Set.of(origin), false, false),
                    "Expected rejection for origin: " + origin);
        }

        Set<String> canonicalDup = new LinkedHashSet<>();
        canonicalDup.add("https://Example.ORG");
        canonicalDup.add("https://example.org:443");
        assertThrows(IllegalArgumentException.class, () -> new SignalRSecurity(canonicalDup, false, false));

        Set<String> ipv6Dup = new LinkedHashSet<>();
        ipv6Dup.add("http://[0:0:0:0:0:0:0:1]:80");
        ipv6Dup.add("http://[::1]");
        assertThrows(IllegalArgumentException.class, () -> new SignalRSecurity(ipv6Dup, false, false));
    }
}
