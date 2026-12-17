package io.github.izuloom.korda.mcp;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/** Contract tests for {@link Profile} covering MC05 enum names, order, and strict lookup. */
final class ProfileContractTest {

    /** Verifies exact constant names, declaration order, and valueOf rejections for Profile. */
    @Test
    void verifiesProfileEnumContract() {
        assertArrayEquals(
                new Profile[] {Profile.MODERN_20260728, Profile.LEGACY_20251125},
                Profile.values());
        assertEquals(Profile.MODERN_20260728, Profile.valueOf("MODERN_20260728"));
        assertEquals(Profile.LEGACY_20251125, Profile.valueOf("LEGACY_20251125"));
        assertThrows(IllegalArgumentException.class, () -> Profile.valueOf("modern_20260728"));
        assertThrows(IllegalArgumentException.class, () -> Profile.valueOf("UNKNOWN"));
        assertThrows(NullPointerException.class, () -> Profile.valueOf(null));
    }
}
