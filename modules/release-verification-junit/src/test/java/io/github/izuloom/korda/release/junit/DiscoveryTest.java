package io.github.izuloom.korda.release.junit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.release.Mode;
import io.github.izuloom.korda.release.ReleaseContext;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.launcher.Launcher;
import org.junit.platform.launcher.LauncherDiscoveryRequest;
import org.junit.platform.launcher.TagFilter;
import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestIdentifier;
import org.junit.platform.launcher.TestPlan;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;

/**
 * Acceptance tests covering R13, R14, R28, and R37 discovery and single-plan execution rules on
 * JUnit Jupiter 6.1.3.
 */
class DiscoveryTest {

    /** Creates the discovery test instance. */
    DiscoveryTest() {}

    /**
     * R28 & R37: discovers 2 release scenarios (1 enabled, 1 disabled) alongside a failing ordinary
     * test; expects discovered 2, started 1, skipped 1, ordinary uncalled, and rejects second
     * execution of the same TestPlan.
     */
    @Test
    void r28AndR37DiscoverOneEnabledOneDisabledAndIgnoreOrdinary() {
        Launcher launcher = LauncherFactory.create();
        LauncherDiscoveryRequest req =
                LauncherDiscoveryRequestBuilder.request()
                        .selectors(DiscoverySelectors.selectClass(R28DisabledFixture.class))
                        .filters(TagFilter.includeTags("release"))
                        .build();
        TestPlan plan = launcher.discover(req);
        ScenarioManifest manifest = ScenarioDiscovery.inspect(plan, Set.of("r28.one", "r28.two"));
        assertEquals(2, manifest.methodsById().size());
        assertEquals(Set.of("r28.one", "r28.two"), manifest.requiredIds());

        // Without launch files configured, the enabled leaf starts and fails configuration while the
        // disabled leaf is skipped and the ordinary failing test is never invoked.
        AtomicInteger started = new AtomicInteger();
        AtomicInteger skipped = new AtomicInteger();
        AtomicInteger finished = new AtomicInteger();
        R28DisabledFixture.ORDINARY_CALLS.set(0);
        launcher.execute(
                plan,
                new TestExecutionListener() {
                    /**
                     * Counts started test leaves.
                     *
                     * @param id started test identifier
                     */
                    @Override
                    public void executionStarted(TestIdentifier id) {
                        if (id.isTest()) {
                            started.incrementAndGet();
                        }
                    }

                    /**
                     * Counts skipped test leaves.
                     *
                     * @param id skipped test identifier
                     * @param reason skip reason
                     */
                    @Override
                    public void executionSkipped(TestIdentifier id, String reason) {
                        if (id.isTest()) {
                            skipped.incrementAndGet();
                        }
                    }

                    /**
                     * Counts finished test leaves.
                     *
                     * @param id finished test identifier
                     * @param result terminal result
                     */
                    @Override
                    public void executionFinished(TestIdentifier id, TestExecutionResult result) {
                        if (id.isTest()) {
                            finished.incrementAndGet();
                        }
                    }
                });

        assertEquals(1, started.get());
        assertEquals(1, skipped.get());
        assertEquals(1, finished.get());
        assertEquals(0, R28DisabledFixture.ORDINARY_CALLS.get());

        // R37: executing the exact same TestPlan a second time must be rejected.
        assertThrows(RuntimeException.class, () -> launcher.execute(plan));
    }

    /** R14 & R28: rejects duplicate IDs, missing/extra IDs, dynamic factories, templates, and bad shapes. */
    @Test
    void r14AndR28RejectInvalidFixturesAtDiscovery() {
        assertDiscoveryRejected(DuplicateIdFixture.class, Set.of("dup.id"));
        assertDiscoveryRejected(MissingAnnotationTagFixture.class, Set.of("missing.ann"));
        assertDiscoveryRejected(DynamicFactoryFixture.class, Set.of("dyn.id"));
        assertDiscoveryRejected(ParameterizedFixture.class, Set.of("param.id"));
        assertDiscoveryRejected(RepeatedFixture.class, Set.of("rep.id"));
        assertDiscoveryRejected(ZeroParamFixture.class, Set.of("bad.zero"));
        assertDiscoveryRejected(WrongParamFixture.class, Set.of("bad.wrongparam"));
        assertDiscoveryRejected(TwoParamFixture.class, Set.of("bad.twoparam"));
        assertDiscoveryRejected(NonVoidFixture.class, Set.of("bad.nonvoid"));
        assertDiscoveryRejected(ZeroIterationsFixture.class, Set.of("bad.zeroiter"));
        assertDiscoveryRejected(InvalidOnceModeFixture.class, Set.of("bad.once"));
        assertDiscoveryRejected(CountWithDurationFixture.class, Set.of("bad.countdur"));
        assertDiscoveryRejected(DurationWithoutSecondsFixture.class, Set.of("bad.durmiss"));
        assertDiscoveryRejected(InheritedAmbiguousChildFixture.class, Set.of("inh.child"));

        // Filtered-out required ID or extra discovered ID must fail discovery.
        assertDiscoveryRejected(R28DisabledFixture.class, Set.of("r28.one"));
        assertDiscoveryRejected(R28DisabledFixture.class, Set.of("r28.one", "r28.two", "r28.three"));
    }

    /**
     * Runs {@link ScenarioDiscovery#discover} on {@code suiteClass} and asserts an
     * {@link IllegalStateException} is thrown.
     *
     * @param suiteClass invalid fixture class
     * @param requiredIds expected required ID set
     */
    private static void assertDiscoveryRejected(Class<?> suiteClass, Set<String> requiredIds) {
        Launcher launcher = LauncherFactory.create();
        LauncherDiscoveryRequest req =
                LauncherDiscoveryRequestBuilder.request()
                        .selectors(DiscoverySelectors.selectClass(suiteClass))
                        .filters(TagFilter.includeTags("release"))
                        .build();
        IllegalStateException ex =
                assertThrows(
                        IllegalStateException.class,
                        () -> ScenarioDiscovery.discover(launcher, req, requiredIds));
        assertTrue(ex.getMessage() != null && !ex.getMessage().isBlank());
    }

    /** R28 fixture with one enabled release scenario, one disabled release scenario, and an ordinary test. */
    static final class R28DisabledFixture {
        static final AtomicInteger ORDINARY_CALLS = new AtomicInteger();

        /** Creates fixture instance. */
        R28DisabledFixture() {}

        /**
         * Enabled release scenario.
         *
         * @param ctx release context
         */
        @ReleaseScenario(id = "r28.one", iterations = 2)
        void first(ReleaseContext ctx) {
            ctx.verifyEach(op -> {});
        }

        /**
         * Disabled release scenario.
         *
         * @param ctx release context
         */
        @Disabled("R28 disabled")
        @ReleaseScenario(id = "r28.two", iterations = 2)
        void second(ReleaseContext ctx) {
            ctx.verifyEach(op -> {});
        }

        /** Ordinary untagged failing test. */
        @Test
        @Tag("fixture-ordinary")
        void ordinaryFailing() {
            ORDINARY_CALLS.incrementAndGet();
            throw new AssertionError("ordinary test must never run");
        }
    }

    /** Invalid fixture declaring duplicate scenario IDs. */
    static final class DuplicateIdFixture {
        /** Creates fixture instance. */
        DuplicateIdFixture() {}

        /**
         * First duplicate method.
         *
         * @param ctx release context
         */
        @ReleaseScenario(id = "dup.id", iterations = 1)
        void one(ReleaseContext ctx) {}

        /**
         * Second duplicate method.
         *
         * @param ctx release context
         */
        @ReleaseScenario(id = "dup.id", iterations = 1)
        void two(ReleaseContext ctx) {}
    }

    /** Invalid fixture tagged release without {@link ReleaseScenario}. */
    static final class MissingAnnotationTagFixture {
        /** Creates fixture instance. */
        MissingAnnotationTagFixture() {}

        /** Plain release-tagged test lacking {@link ReleaseScenario}. */
        @Test
        @Tag("release")
        void plainTagged() {}
    }

    /** Invalid fixture using dynamic {@link TestFactory} tagged release. */
    static final class DynamicFactoryFixture {
        /** Creates fixture instance. */
        DynamicFactoryFixture() {}

        /**
         * Dynamic test factory forbidden under release discovery.
         *
         * @return single dynamic test
         */
        @TestFactory
        @Tag("release")
        List<DynamicTest> dynamicTests() {
            return List.of(DynamicTest.dynamicTest("dyn", () -> {}));
        }
    }

    /** Invalid fixture using {@link ParameterizedTest} tagged release. */
    static final class ParameterizedFixture {
        /** Creates fixture instance. */
        ParameterizedFixture() {}

        /**
         * Parameterized test forbidden under release discovery.
         *
         * @param v input string
         */
        @ParameterizedTest
        @ValueSource(strings = {"a"})
        @Tag("release")
        void parameterized(String v) {}
    }

    /** Invalid fixture using {@link RepeatedTest} tagged release. */
    static final class RepeatedFixture {
        /** Creates fixture instance. */
        RepeatedFixture() {}

        /** Repeated test template forbidden under release discovery. */
        @RepeatedTest(2)
        @Tag("release")
        void repeated() {}
    }

    /** Invalid fixture with zero parameters. */
    static final class ZeroParamFixture {
        /** Creates fixture instance. */
        ZeroParamFixture() {}

        /** Method missing {@link ReleaseContext}. */
        @ReleaseScenario(id = "bad.zero", iterations = 1)
        void noParam() {}
    }

    /** Invalid fixture with wrong parameter type. */
    static final class WrongParamFixture {
        /** Creates fixture instance. */
        WrongParamFixture() {}

        /**
         * Method with String parameter instead of {@link ReleaseContext}.
         *
         * @param wrong wrong parameter type
         */
        @ReleaseScenario(id = "bad.wrongparam", iterations = 1)
        void wrongParam(String wrong) {}
    }

    /** Invalid fixture with two parameters. */
    static final class TwoParamFixture {
        /** Creates fixture instance. */
        TwoParamFixture() {}

        /**
         * Method taking two parameters.
         *
         * @param ctx release context
         * @param extra forbidden second parameter
         */
        @ReleaseScenario(id = "bad.twoparam", iterations = 1)
        void twoParams(ReleaseContext ctx, String extra) {}
    }

    /** Invalid fixture returning a non-void value. */
    static final class NonVoidFixture {
        /** Creates fixture instance. */
        NonVoidFixture() {}

        /**
         * Non-void method forbidden by discovery.
         *
         * @param ctx release context
         * @return dummy string
         */
        @ReleaseScenario(id = "bad.nonvoid", iterations = 1)
        String nonVoid(ReleaseContext ctx) {
            return "bad";
        }
    }

    /** Invalid fixture with {@code iterations = 0}. */
    static final class ZeroIterationsFixture {
        /** Creates fixture instance. */
        ZeroIterationsFixture() {}

        /**
         * Method specifying zero iterations.
         *
         * @param ctx release context
         */
        @ReleaseScenario(id = "bad.zeroiter", iterations = 0)
        void zeroIter(ReleaseContext ctx) {}
    }

    /** Invalid fixture combining {@link Mode#ONCE} with parallelism 2. */
    static final class InvalidOnceModeFixture {
        /** Creates fixture instance. */
        InvalidOnceModeFixture() {}

        /**
         * Invalid ONCE scenario with parallelism 2.
         *
         * @param ctx release context
         */
        @ReleaseScenario(id = "bad.once", mode = Mode.ONCE, parallelism = 2)
        void badOnce(ReleaseContext ctx) {}
    }

    /** Invalid fixture specifying durationSeconds under {@link Mode#COUNT}. */
    static final class CountWithDurationFixture {
        /** Creates fixture instance. */
        CountWithDurationFixture() {}

        /**
         * Invalid COUNT scenario specifying durationSeconds.
         *
         * @param ctx release context
         */
        @ReleaseScenario(id = "bad.countdur", mode = Mode.COUNT, durationSeconds = 5)
        void badCountDur(ReleaseContext ctx) {}
    }

    /** Invalid fixture specifying {@link Mode#DURATION} without durationSeconds. */
    static final class DurationWithoutSecondsFixture {
        /** Creates fixture instance. */
        DurationWithoutSecondsFixture() {}

        /**
         * Invalid DURATION scenario omitting durationSeconds.
         *
         * @param ctx release context
         */
        @ReleaseScenario(id = "bad.durmiss", mode = Mode.DURATION)
        void badDurMiss(ReleaseContext ctx) {}
    }

    /** Base class declaring a {@link ReleaseScenario} method overridden ambiguously. */
    static class InheritedBaseFixture {
        /** Creates base fixture instance. */
        InheritedBaseFixture() {}

        /**
         * Base scenario method.
         *
         * @param ctx release context
         */
        @ReleaseScenario(id = "inh.base", iterations = 1)
        void run(ReleaseContext ctx) {}
    }

    /** Subclass overriding the base {@link ReleaseScenario} with a conflicting ID. */
    static final class InheritedAmbiguousChildFixture extends InheritedBaseFixture {
        /** Creates child fixture instance. */
        InheritedAmbiguousChildFixture() {}

        /**
         * Conflicting overridden scenario method.
         *
         * @param ctx release context
         */
        @Override
        @ReleaseScenario(id = "inh.child", iterations = 1)
        void run(ReleaseContext ctx) {}
    }
}
