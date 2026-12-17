package io.github.izuloom.korda.skills;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/**
 * Contract tests covering every enum constant and generated enum method of {@link SkillOperation}.
 */
final class SkillOperationContractTest {
    /** Creates the {@link SkillOperation} contract test suite. */
    SkillOperationContractTest() {}

    /**
     * Verifies the exact ordered constants, {@link SkillOperation#values()}, and
     * {@link SkillOperation#valueOf(String)}.
     */
    @Test
    void exposesExactSkillOperationConstants() {
        SkillOperation[] expected = {
            SkillOperation.DISCOVER,
            SkillOperation.INSPECT,
            SkillOperation.VERIFY,
            SkillOperation.RESOLVE,
            SkillOperation.ACTIVATE,
            SkillOperation.DISABLE,
            SkillOperation.READ
        };
        assertArrayEquals(expected, SkillOperation.values());
        for (SkillOperation op : expected) {
            assertEquals(op, SkillOperation.valueOf(op.name()));
        }
    }
}
