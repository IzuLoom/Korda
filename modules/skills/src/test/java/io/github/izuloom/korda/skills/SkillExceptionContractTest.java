package io.github.izuloom.korda.skills;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/**
 * Contract tests covering the constructor, error code accessor, and message validation of
 * {@link SkillException}.
 */
final class SkillExceptionContractTest {
    /** Creates the {@link SkillException} contract test suite. */
    SkillExceptionContractTest() {}

    /**
     * Verifies {@link SkillException#code()} and {@link SkillException#getMessage()} preserve the
     * supplied stable error code and sanitized diagnostic text.
     */
    @Test
    void preservesCodeAndSafeDiagnosticMessage() {
        SkillException ex = new SkillException(SkillError.DENIED, "DENIED [fixture/math-a@1]: missing grant");
        assertEquals(SkillError.DENIED, ex.code());
        assertEquals("DENIED [fixture/math-a@1]: missing grant", ex.getMessage());
    }

    /**
     * Verifies null code, null message, and blank message are rejected synchronously.
     */
    @Test
    void rejectsNullOrBlankArguments() {
        assertThrows(NullPointerException.class, () -> new SkillException(null, "safe"));
        assertThrows(NullPointerException.class, () -> new SkillException(SkillError.IO, null));
        assertThrows(IllegalArgumentException.class, () -> new SkillException(SkillError.IO, "   "));
    }
}
