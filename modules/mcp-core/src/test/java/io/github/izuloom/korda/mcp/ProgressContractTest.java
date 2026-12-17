package io.github.izuloom.korda.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Contract tests for {@link Progress} covering sequence, value/total bounds, and message limits. */
final class ProgressContractTest {

    /** Verifies positive sequence, finite bounded values, 256-byte message cap, and redaction. */
    @Test
    void enforcesProgressNumericAndMessageBounds() {
        Progress p = new Progress(1L, 0.0d, Optional.of(10.0d), Optional.of("a".repeat(256)));
        assertEquals(1L, p.sequence());
        assertEquals(0.0d, p.value());
        assertEquals(Optional.of(10.0d), p.total());
        assertEquals(Optional.of("a".repeat(256)), p.message());
        assertEquals("Progress", p.toString());

        Progress same = new Progress(1L, 0.0d, Optional.of(10.0d), Optional.of("a".repeat(256)));
        Progress next = new Progress(3L, 10.0d, Optional.of(10.0d), Optional.empty());
        assertEquals(p, same);
        assertEquals(p.hashCode(), same.hashCode());
        assertNotEquals(p, next);

        assertThrows(NullPointerException.class, () -> new Progress(1L, 1.0d, null, Optional.empty()));
        assertThrows(NullPointerException.class, () -> new Progress(1L, 1.0d, Optional.empty(), null));

        assertThrows(IllegalArgumentException.class, () -> new Progress(0L, 1.0d, Optional.empty(), Optional.empty()));
        assertThrows(IllegalArgumentException.class, () -> new Progress(-5L, 1.0d, Optional.empty(), Optional.empty()));
        assertThrows(IllegalArgumentException.class, () -> new Progress(1L, -0.1d, Optional.empty(), Optional.empty()));
        assertThrows(IllegalArgumentException.class, () -> new Progress(1L, Double.NaN, Optional.empty(), Optional.empty()));
        assertThrows(IllegalArgumentException.class, () -> new Progress(1L, Double.POSITIVE_INFINITY, Optional.empty(), Optional.empty()));
        assertThrows(IllegalArgumentException.class, () -> new Progress(1L, 1.0d, Optional.of(0.0d), Optional.empty()));
        assertThrows(IllegalArgumentException.class, () -> new Progress(1L, 1.0d, Optional.of(-1.0d), Optional.empty()));
        assertThrows(IllegalArgumentException.class, () -> new Progress(1L, 1.0d, Optional.of(Double.POSITIVE_INFINITY), Optional.empty()));
        assertThrows(IllegalArgumentException.class, () -> new Progress(1L, 2.0d, Optional.of(1.0d), Optional.empty()));
        assertThrows(IllegalArgumentException.class, () -> new Progress(1L, 1.0d, Optional.empty(), Optional.of("a".repeat(257))));
        assertThrows(IllegalArgumentException.class, () -> new Progress(1L, 1.0d, Optional.empty(), Optional.of("line\nbreak")));
        assertThrows(IllegalArgumentException.class, () -> new Progress(1L, 1.0d, Optional.empty(), Optional.of("bad\uD800")));
    }
}
