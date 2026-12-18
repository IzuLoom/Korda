package io.github.izuloom.korda.release.junit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Contract tests for {@link ScenarioManifest} verifying validation, defensive immutability,
 * unsigned UTF-8 ordering, alias rejection, and record semantics (R13–R15).
 */
class ScenarioManifestContractTest {

    private static final String DESC_A =
            "pkg.Suite$Inner#first(Lio/github/izuloom/korda/release/ReleaseContext;)V";
    private static final String DESC_B =
            "pkg.Suite$Inner#second(Lio/github/izuloom/korda/release/ReleaseContext;)V";

    /** Creates the contract test instance. */
    ScenarioManifestContractTest() {}

    /** Verifies canonical construction, unsigned UTF-8 ordering, defensive copies, and equality. */
    @Test
    void snapshotsImmutablyInUnsignedUtf8Order() {
        Map<String, String> inputMap = new LinkedHashMap<>();
        inputMap.put("z.case", DESC_B);
        inputMap.put("a.case", DESC_A);
        Set<String> inputSet = new LinkedHashSet<>();
        inputSet.add("z.case");
        inputSet.add("a.case");

        ScenarioManifest m1 = new ScenarioManifest(inputMap, inputSet);
        inputMap.put("c.case", "pkg.Other#m(Lio/github/izuloom/korda/release/ReleaseContext;)V");
        inputSet.add("c.case");

        assertEquals(List.of("a.case", "z.case"), new ArrayList<>(m1.methodsById().keySet()));
        assertEquals(List.of("a.case", "z.case"), new ArrayList<>(m1.requiredIds()));
        assertEquals(DESC_A, m1.methodsById().get("a.case"));
        assertThrows(UnsupportedOperationException.class, () -> m1.methodsById().put("x", DESC_A));
        assertThrows(UnsupportedOperationException.class, () -> m1.requiredIds().add("x"));

        ScenarioManifest m2 =
                new ScenarioManifest(Map.of("a.case", DESC_A, "z.case", DESC_B), Set.of("a.case", "z.case"));
        assertEquals(m1, m2);
        assertEquals(m1.hashCode(), m2.hashCode());
        assertTrue(m1.toString().contains("a.case"));

        ScenarioManifest m3 = new ScenarioManifest(Map.of("a.case", DESC_A), Set.of("a.case"));
        assertNotEquals(m1, m3);
    }

    /** Verifies null rejection, empty rejection, key mismatches, aliases, and malformed strings. */
    @Test
    void rejectsNullsAliasesMismatchesAndMalformedDescriptors() {
        assertThrows(NullPointerException.class, () -> new ScenarioManifest(null, Set.of("a")));
        assertThrows(NullPointerException.class, () -> new ScenarioManifest(Map.of("a", DESC_A), null));

        Map<String, String> nullKey = new HashMap<>();
        nullKey.put(null, DESC_A);
        assertThrows(NullPointerException.class, () -> new ScenarioManifest(nullKey, Set.of("a")));

        Map<String, String> nullVal = new HashMap<>();
        nullVal.put("a", null);
        assertThrows(NullPointerException.class, () -> new ScenarioManifest(nullVal, Set.of("a")));

        Set<String> nullElem = new HashSet<>();
        nullElem.add(null);
        assertThrows(NullPointerException.class, () -> new ScenarioManifest(Map.of("a", DESC_A), nullElem));

        assertThrows(IllegalArgumentException.class, () -> new ScenarioManifest(Map.of(), Set.of()));
        assertThrows(
                IllegalArgumentException.class,
                () -> new ScenarioManifest(Map.of("a", DESC_A), Set.of("a", "b")));
        assertThrows(
                IllegalArgumentException.class,
                () -> new ScenarioManifest(Map.of("a", DESC_A, "b", DESC_B), Set.of("a")));
        // Alias rejection: two scenario IDs pointing to the exact same method descriptor.
        assertThrows(
                IllegalArgumentException.class,
                () -> new ScenarioManifest(Map.of("a", DESC_A, "b", DESC_A), Set.of("a", "b")));
        // Malformed ID and descriptor.
        assertThrows(
                IllegalArgumentException.class,
                () -> new ScenarioManifest(Map.of("-bad", DESC_A), Set.of("-bad")));
        assertThrows(
                IllegalArgumentException.class,
                () -> new ScenarioManifest(Map.of("a", "pkg.Suite#bad()V"), Set.of("a")));
        assertThrows(
                IllegalArgumentException.class,
                () -> new ScenarioManifest(Map.of("a", "nohash"), Set.of("a")));
    }
}
