package io.github.izuloom.korda.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Contract tests for {@link Page} covering MC01 snapshotting, cursor shape, and redaction. */
final class PageContractTest {

    /** Verifies ordered immutable items, empty page support, cursor validation, and redacted toString. */
    @Test
    void snapshotsItemsAndValidatesCursor() {
        List<String> mutable = new ArrayList<>();
        mutable.add("a");
        mutable.add("b");
        Page<String> page = new Page<>(mutable, Optional.of("cursor-1"));
        mutable.clear();

        assertEquals(List.of("a", "b"), page.items());
        assertEquals(Optional.of("cursor-1"), page.next());
        assertEquals("Page", page.toString());
        assertThrows(UnsupportedOperationException.class, () -> page.items().add("c"));

        Page<String> same = new Page<>(List.of("a", "b"), Optional.of("cursor-1"));
        Page<String> empty = new Page<>(List.of(), Optional.empty());
        assertEquals(page, same);
        assertEquals(page.hashCode(), same.hashCode());
        assertNotEquals(page, empty);

        List<String> withNull = new ArrayList<>();
        withNull.add(null);
        assertThrows(NullPointerException.class, () -> new Page<String>(null, Optional.empty()));
        assertThrows(NullPointerException.class, () -> new Page<>(withNull, Optional.empty()));
        assertThrows(NullPointerException.class, () -> new Page<>(List.of("a"), null));

        assertThrows(IllegalArgumentException.class, () -> new Page<>(List.of(), Optional.of("")));
        assertThrows(IllegalArgumentException.class, () -> new Page<>(List.of(), Optional.of("bad cursor")));
        assertThrows(IllegalArgumentException.class, () -> new Page<>(List.of(), Optional.of("x".repeat(129))));
    }
}
