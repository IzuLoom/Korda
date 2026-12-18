package io.github.izuloom.korda.execution.ext;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.execution.ExecutionException;
import io.github.izuloom.korda.execution.Problem;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * External-package contract test verifying {@link ExecutionException#of(Problem)} sanitization for
 * BUSY, malformed codes, unrecognized well-formed codes, and attempted secret/cause leaks (XA-A).
 */
class ExternalExceptionTest {
    /** Verifies BUSY retains retryability and retryAfter while replacing message with code. */
    @Test
    void busyRetainsRetryabilityAndSanitizesMessageAndDetails() {
        Problem raw = new Problem(
                "BUSY",
                "internal host=10.0.0.1 token=secret",
                true,
                Optional.of(Duration.ofSeconds(2)),
                "tr-busy",
                Map.of("channel", "STDOUT", "offset", "12", "limit", "64", "secret", "leaked"));
        ExecutionException ex = ExecutionException.of(raw);
        assertEquals("BUSY", ex.getMessage());
        assertEquals("BUSY", ex.problem().code());
        assertEquals("BUSY", ex.problem().message());
        assertTrue(ex.problem().retryable());
        assertEquals(Optional.of(Duration.ofSeconds(2)), ex.problem().retryAfter());
        assertEquals("tr-busy", ex.problem().traceId());
        assertEquals(Map.of("channel", "STDOUT", "offset", "12", "limit", "64"), ex.problem().details());
        assertNull(ex.getCause());
        assertThrows(IllegalStateException.class, () -> ex.initCause(new RuntimeException("leak")));
    }

    /** Verifies unrecognized well-formed codes normalize to UNKNOWN with retryable=false. */
    @Test
    void unknownCodeNormalizesAndDropsRetryHintAndInvalidDetails() {
        Problem raw = new Problem(
                "CUSTOM_VENDOR_ERROR",
                "Bearer xyz",
                true,
                Optional.of(Duration.ofSeconds(5)),
                "tr-unk",
                Map.of("channel", "INVALID", "offset", "-1", "limit", "001", "password", "p"));
        ExecutionException ex = ExecutionException.of(raw);
        assertEquals("UNKNOWN", ex.getMessage());
        assertEquals("UNKNOWN", ex.problem().code());
        assertFalse(ex.problem().retryable());
        assertTrue(ex.problem().retryAfter().isEmpty());
        assertTrue(ex.problem().details().isEmpty());
    }

    /** Verifies malformed codes and null problems are rejected immediately. */
    @Test
    void malformedCodeAndNullRejected() {
        assertThrows(NullPointerException.class, () -> ExecutionException.of(null));
        assertThrows(
                IllegalArgumentException.class,
                () -> new Problem("bad-code", "msg", false, Optional.empty(), "tr-1", Map.of()));
        assertThrows(
                IllegalArgumentException.class,
                () -> new Problem("1BAD", "msg", false, Optional.empty(), "tr-1", Map.of()));
        assertThrows(
                IllegalArgumentException.class,
                () -> new Problem("BUSY", "msg", false, Optional.of(Duration.ofSeconds(1)), "tr-1", Map.of()));
        assertThrows(
                IllegalArgumentException.class,
                () -> new Problem("BUSY", "msg", true, Optional.of(Duration.ofSeconds(61)), "tr-1", Map.of()));
    }
}
