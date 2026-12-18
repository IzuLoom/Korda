package io.github.izuloom.korda.release.junit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.release.Level;
import io.github.izuloom.korda.release.Mode;
import io.github.izuloom.korda.release.ReleaseContext;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.lang.reflect.Method;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Contract tests for {@link ReleaseScenario} covering meta-annotations, default member values,
 * sentinel handling, and annotation-to-settings translation (R13–R15).
 */
class ReleaseScenarioContractTest {

    /** Creates the contract test instance. */
    ReleaseScenarioContractTest() {}

    /** Verifies retention, target, and composed Jupiter meta-annotations on {@link ReleaseScenario}. */
    @Test
    void carriesRequiredMetaAnnotations() {
        Target target = ReleaseScenario.class.getAnnotation(Target.class);
        assertNotNull(target);
        assertArrayEquals(new ElementType[] {ElementType.METHOD}, target.value());

        Retention retention = ReleaseScenario.class.getAnnotation(Retention.class);
        assertNotNull(retention);
        assertEquals(RetentionPolicy.RUNTIME, retention.value());

        assertNotNull(ReleaseScenario.class.getAnnotation(Test.class));
        Tag tag = ReleaseScenario.class.getAnnotation(Tag.class);
        assertNotNull(tag);
        assertEquals("release", tag.value());

        ExtendWith extendWith = ReleaseScenario.class.getAnnotation(ExtendWith.class);
        assertNotNull(extendWith);
        assertArrayEquals(new Class<?>[] {ReleaseExtension.class}, extendWith.value());
    }

    /** Verifies default attribute values and conversion of non-sentinel duration and rate fields. */
    @Test
    void verifiesDefaultsAndExplicitOverrides() throws Exception {
        Method defMethod = AnnotatedFixtures.class.getDeclaredMethod("defaultValues", ReleaseContext.class);
        ReleaseScenario defAnn = defMethod.getAnnotation(ReleaseScenario.class);
        assertEquals("default.case", defAnn.id());
        assertEquals(Level.NORMAL, defAnn.level());
        assertEquals(Mode.COUNT, defAnn.mode());
        assertEquals(-1L, defAnn.iterations());
        assertEquals(-1L, defAnn.durationSeconds());
        assertEquals(1, defAnn.parallelism());
        assertEquals(-1, defAnn.ratePerSecond());

        Map<String, String> defMap = ScenarioDiscovery.toAnnotationSettings(defAnn);
        assertEquals(Map.of("level", "NORMAL", "mode", "COUNT", "parallelism", "1"), defMap);

        Method expMethod = AnnotatedFixtures.class.getDeclaredMethod("explicitBoth", ReleaseContext.class);
        ReleaseScenario expAnn = expMethod.getAnnotation(ReleaseScenario.class);
        assertEquals("explicit.both", expAnn.id());
        assertEquals(Level.HIGH, expAnn.level());
        assertEquals(Mode.BOTH, expAnn.mode());
        assertEquals(100L, expAnn.iterations());
        assertEquals(15L, expAnn.durationSeconds());
        assertEquals(4, expAnn.parallelism());
        assertEquals(20, expAnn.ratePerSecond());

        Map<String, String> expMap = ScenarioDiscovery.toAnnotationSettings(expAnn);
        assertEquals("PT15S", expMap.get("duration"));
        assertEquals("100", expMap.get("iterations"));
        assertEquals("20", expMap.get("ratePerSecond"));
        assertTrue(expMap.containsKey("parallelism"));
    }

    /** Helper fixture holding annotated methods for reflection checks. */
    private static final class AnnotatedFixtures {
        /** Creates fixture container. */
        private AnnotatedFixtures() {}

        /**
         * Scenario using all default attribute values.
         *
         * @param ctx release context
         */
        @ReleaseScenario(id = "default.case")
        void defaultValues(ReleaseContext ctx) {}

        /**
         * Scenario specifying every explicit attribute value.
         *
         * @param ctx release context
         */
        @ReleaseScenario(
                id = "explicit.both",
                level = Level.HIGH,
                mode = Mode.BOTH,
                iterations = 100L,
                durationSeconds = 15L,
                parallelism = 4,
                ratePerSecond = 20)
        void explicitBoth(ReleaseContext ctx) {}
    }
}
