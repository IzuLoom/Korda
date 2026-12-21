package host.signalr.boot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Checks the expiry used to order explicit and implicit refreshes for a single owner. */
final class LabTokenLifetimeTest {
    /** A relative lifetime starts at issuance, including the fraction of the current second. */
    @Test
    void relativeLifetimeSurvivesSigningAndRepeatedValidation() {
        var issuer = new LabTokenService(new byte[32]);
        Instant earliest = Instant.now().plusSeconds(300);
        var token = issuer.mint("userA", "tenant1", List.of("protected"), 300L, null, null);
        Instant latest = Instant.now().plusSeconds(300);
        var identity = issuer.validate(token.token()).orElseThrow();
        Instant expiry = identity.expiresAt().orElseThrow();
        assertFalse(expiry.isBefore(earliest));
        assertFalse(expiry.isAfter(latest));
        assertEquals(token.payload().expUnixSeconds().longValue(), expiry.getEpochSecond());
        assertEquals(identity, issuer.validate(token.token()).orElseThrow());
    }

    /** Explicit deadlines keep equal expiry even when the set of scopes changes. */
    @Test
    void explicitDeadlineTakesPrecedenceOverRelativeLifetime() {
        var issuer = new LabTokenService(new byte[32]);
        long deadline = Instant.now().getEpochSecond() + 300;
        for (String scope : List.of("chat", "protected")) {
            var token = issuer.mint("userA", "tenant1", List.of(scope), 600L, deadline, null);
            var identity = issuer.validate(token.token()).orElseThrow();
            assertEquals(Instant.ofEpochSecond(deadline), identity.expiresAt().orElseThrow());
        }
    }
}
