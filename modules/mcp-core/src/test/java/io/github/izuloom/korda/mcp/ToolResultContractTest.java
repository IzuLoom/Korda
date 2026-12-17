package io.github.izuloom.korda.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Contract tests for {@link ToolResult} covering MC04 block cap, snapshotting, and redaction. */
final class ToolResultContractTest {

    /** Verifies defensive list copy, 64 vs 65 block boundary, optional checks, and redacted toString. */
    @Test
    void snapshotsBlocksAndEnforcesBounds() {
        Block ok = new Block("text", "{\"type\":\"text\",\"text\":\"ok\"}");
        List<Block> mutable = new ArrayList<>();
        mutable.add(ok);
        ToolResult res = new ToolResult(Outcome.SUCCESS, mutable, Optional.of("{\"text\":\"ok\"}"), Optional.of("rcpt-1"));
        mutable.clear();

        assertEquals(Outcome.SUCCESS, res.outcome());
        assertEquals(List.of(ok), res.content());
        assertEquals(Optional.of("{\"text\":\"ok\"}"), res.structuredJson());
        assertEquals(Optional.of("rcpt-1"), res.receiptId());
        assertEquals("ToolResult", res.toString());
        assertThrows(UnsupportedOperationException.class, () -> res.content().add(ok));

        ToolResult same = new ToolResult(Outcome.SUCCESS, List.of(ok), Optional.of("{\"text\":\"ok\"}"), Optional.of("rcpt-1"));
        ToolResult refused = new ToolResult(Outcome.REFUSED, List.of(), Optional.empty(), Optional.empty());
        assertEquals(res, same);
        assertEquals(res.hashCode(), same.hashCode());
        assertNotEquals(res, refused);

        List<Block> blocks64 = new ArrayList<>();
        for (int i = 0; i < 64; i++) {
            blocks64.add(ok);
        }
        assertEquals(64, new ToolResult(Outcome.SUCCESS, blocks64, Optional.empty(), Optional.empty()).content().size());

        blocks64.add(ok);
        assertThrows(IllegalArgumentException.class,
                () -> new ToolResult(Outcome.SUCCESS, blocks64, Optional.empty(), Optional.empty()));

        List<Block> withNull = new ArrayList<>();
        withNull.add(null);
        assertThrows(NullPointerException.class, () -> new ToolResult(null, List.of(), Optional.empty(), Optional.empty()));
        assertThrows(NullPointerException.class, () -> new ToolResult(Outcome.UNKNOWN, null, Optional.empty(), Optional.empty()));
        assertThrows(NullPointerException.class, () -> new ToolResult(Outcome.UNKNOWN, withNull, Optional.empty(), Optional.empty()));
        assertThrows(NullPointerException.class, () -> new ToolResult(Outcome.UNKNOWN, List.of(), null, Optional.empty()));
        assertThrows(NullPointerException.class, () -> new ToolResult(Outcome.UNKNOWN, List.of(), Optional.empty(), null));

        assertThrows(IllegalArgumentException.class,
                () -> new ToolResult(Outcome.SUCCESS, List.of(), Optional.of(""), Optional.empty()));
        assertThrows(IllegalArgumentException.class,
                () -> new ToolResult(Outcome.SUCCESS, List.of(), Optional.of("bad\uD800"), Optional.empty()));
        assertThrows(IllegalArgumentException.class,
                () -> new ToolResult(Outcome.SUCCESS, List.of(), Optional.empty(), Optional.of("bad.receipt")));
    }
}
