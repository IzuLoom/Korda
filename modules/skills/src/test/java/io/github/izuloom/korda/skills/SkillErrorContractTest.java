package io.github.izuloom.korda.skills;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/**
 * Contract tests covering every enum constant and generated enum method of {@link SkillError}.
 */
final class SkillErrorContractTest {
    /** Creates the {@link SkillError} contract test suite. */
    SkillErrorContractTest() {}

    /**
     * Verifies the exact ordered error codes, {@link SkillError#values()}, and
     * {@link SkillError#valueOf(String)}.
     */
    @Test
    void exposesExactSkillErrorConstants() {
        SkillError[] expected = {
            SkillError.CLOSED,
            SkillError.CONFLICT,
            SkillError.UNSAFE_SOURCE,
            SkillError.UNTRUSTED,
            SkillError.DENIED,
            SkillError.INCOMPATIBLE,
            SkillError.MALFORMED,
            SkillError.LIMIT,
            SkillError.DIGEST_CHANGED,
            SkillError.NOT_FOUND,
            SkillError.IO
        };
        assertArrayEquals(expected, SkillError.values());
        for (SkillError code : expected) {
            assertEquals(code, SkillError.valueOf(code.name()));
        }
    }
}
