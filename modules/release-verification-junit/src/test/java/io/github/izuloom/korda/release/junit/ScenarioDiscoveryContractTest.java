package io.github.izuloom.korda.release.junit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.release.ReleaseContext;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.launcher.Launcher;
import org.junit.platform.launcher.LauncherDiscoveryRequest;
import org.junit.platform.launcher.TagFilter;
import org.junit.platform.launcher.TestPlan;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;

/**
 * Contract tests for {@link ScenarioDiscovery} verifying null/empty validation, private
 * constructor refusal, and read-only {@code discover} / {@code inspect} parity (R13–R15, R37).
 */
class ScenarioDiscoveryContractTest {

    /** Creates the contract test instance. */
    ScenarioDiscoveryContractTest() {}

    /** Verifies {@link ScenarioDiscovery} cannot be instantiated even reflectively. */
    @Test
    void privateConstructorThrowsUnsupportedOperation() throws Exception {
        Constructor<ScenarioDiscovery> ctor = ScenarioDiscovery.class.getDeclaredConstructor();
        ctor.setAccessible(true);
        InvocationTargetException ex = assertThrows(InvocationTargetException.class, ctor::newInstance);
        assertTrue(ex.getCause() instanceof UnsupportedOperationException);
    }

    /** Verifies null arguments and empty or invalid required ID sets are rejected synchronously. */
    @Test
    void rejectsNullAndInvalidInputs() {
        Launcher launcher = LauncherFactory.create();
        LauncherDiscoveryRequest req =
                LauncherDiscoveryRequestBuilder.request()
                        .selectors(DiscoverySelectors.selectClass(ValidSuite.class))
                        .filters(TagFilter.includeTags("release"))
                        .build();
        TestPlan plan = launcher.discover(req);

        assertThrows(NullPointerException.class, () -> ScenarioDiscovery.inspect(null, Set.of("valid.one")));
        assertThrows(NullPointerException.class, () -> ScenarioDiscovery.inspect(plan, null));
        assertThrows(IllegalArgumentException.class, () -> ScenarioDiscovery.inspect(plan, Set.of()));
        assertThrows(IllegalArgumentException.class, () -> ScenarioDiscovery.inspect(plan, Set.of("bad id!")));

        assertThrows(NullPointerException.class, () -> ScenarioDiscovery.discover(null, req, Set.of("valid.one")));
        assertThrows(NullPointerException.class, () -> ScenarioDiscovery.discover(launcher, null, Set.of("valid.one")));
        assertThrows(NullPointerException.class, () -> ScenarioDiscovery.discover(launcher, req, null));
        assertThrows(IllegalArgumentException.class, () -> ScenarioDiscovery.discover(launcher, req, Set.of()));
    }

    /** Verifies {@code discover} and {@code inspect} return identical binary-named manifests. */
    @Test
    void discoverAndInspectProduceMatchingManifest() {
        Launcher launcher = LauncherFactory.create();
        LauncherDiscoveryRequest req =
                LauncherDiscoveryRequestBuilder.request()
                        .selectors(DiscoverySelectors.selectClass(ValidSuite.class))
                        .filters(TagFilter.includeTags("release"))
                        .build();

        ScenarioManifest m1 = ScenarioDiscovery.discover(launcher, req, Set.of("valid.one"));
        ScenarioManifest m2 = ScenarioDiscovery.inspect(launcher.discover(req), Set.of("valid.one"));
        assertEquals(m1, m2);
        assertEquals(
                ValidSuite.class.getName()
                        + "#check(Lio/github/izuloom/korda/release/ReleaseContext;)V",
                m1.methodsById().get("valid.one"));
    }

    /** Valid single-scenario nested fixture class verifying binary nested-class naming. */
    static final class ValidSuite {
        /** Creates valid fixture. */
        ValidSuite() {}

        /**
         * Valid release scenario method.
         *
         * @param ctx release context
         */
        @ReleaseScenario(id = "valid.one", iterations = 2)
        void check(ReleaseContext ctx) {
            ctx.verifyEach(op -> {});
        }
    }
}
