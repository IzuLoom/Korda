package io.github.izuloom.korda.release.junit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.izuloom.korda.release.ReleaseContext;
import java.lang.reflect.Executable;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.lang.reflect.Proxy;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtensionConfigurationException;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.ParameterContext;
import org.junit.jupiter.api.extension.ParameterResolutionException;

/**
 * Contract tests for {@link ReleaseExtension} verifying stateless construction, strict parameter
 * scoping, null rejection, and refusal of missing launch configuration (R13–R15).
 */
class ReleaseExtensionContractTest {

    /** Creates the contract test instance. */
    ReleaseExtensionContractTest() {}

    /** Verifies stateless construction and null checks across all lifecycle callbacks. */
    @Test
    void rejectsNullArgumentsAndConstructsStatelessly() {
        ReleaseExtension ext = new ReleaseExtension();
        assertEquals(0, ReleaseExtension.class.getDeclaredFields().length - countStaticFields());
        assertThrows(NullPointerException.class, () -> ext.beforeEach(null));
        assertThrows(NullPointerException.class, () -> ext.afterEach(null));
        assertThrows(NullPointerException.class, () -> ext.supportsParameter(null, stubContext(null)));
        assertThrows(NullPointerException.class, () -> ext.supportsParameter(stubParam(null, 0), null));
        assertThrows(NullPointerException.class, () -> ext.resolveParameter(null, stubContext(null)));
        assertThrows(NullPointerException.class, () -> ext.resolveParameter(stubParam(null, 0), null));
    }

    /** Verifies {@code supportsParameter} accepts only index 0 ReleaseContext on the active scenario method. */
    @Test
    void scopesParameterSupportStrictlyToActiveScenarioMethod() throws Exception {
        ReleaseExtension ext = new ReleaseExtension();
        Method scenarioMethod = ParamFixture.class.getDeclaredMethod("validScenario", ReleaseContext.class);
        Method lifecycleMethod = ParamFixture.class.getDeclaredMethod("setup", ReleaseContext.class);
        Method ordinaryMethod = ParamFixture.class.getDeclaredMethod("ordinary", ReleaseContext.class);
        Method wrongTypeMethod = ParamFixture.class.getDeclaredMethod("wrongType", String.class);
        Executable ctor = ParamFixture.class.getDeclaredConstructor(ReleaseContext.class);

        ExtensionContext scenarioCtx = stubContext(scenarioMethod);
        assertTrue(ext.supportsParameter(stubParam(scenarioMethod, 0), scenarioCtx));
        assertFalse(ext.supportsParameter(stubParam(scenarioMethod, 1), scenarioCtx));
        assertFalse(ext.supportsParameter(stubParam(lifecycleMethod, 0), scenarioCtx));
        assertFalse(ext.supportsParameter(stubParam(ordinaryMethod, 0), stubContext(ordinaryMethod)));
        assertFalse(ext.supportsParameter(stubParam(wrongTypeMethod, 0), stubContext(wrongTypeMethod)));
        assertFalse(ext.supportsParameter(stubParam(ctor, 0), scenarioCtx));

        // resolveParameter must throw ParameterResolutionException when unsupported or unbound.
        assertThrows(
                ParameterResolutionException.class,
                () -> ext.resolveParameter(stubParam(ordinaryMethod, 0), stubContext(ordinaryMethod)));
        assertThrows(
                ParameterResolutionException.class,
                () -> ext.resolveParameter(stubParam(scenarioMethod, 0), scenarioCtx));
    }

    /** Verifies missing launch configuration raises {@link ExtensionConfigurationException}. */
    @Test
    void missingLaunchConfigurationThrowsExtensionConfigurationException() throws Exception {
        ReleaseExtension ext = new ReleaseExtension();
        Method m = ParamFixture.class.getDeclaredMethod("validScenario", ReleaseContext.class);
        assertThrows(ExtensionConfigurationException.class, () -> ext.beforeEach(stubContext(m)));
    }

    /**
     * Counts static fields declared on {@link ReleaseExtension} so instance-field count can be
     * verified as zero.
     *
     * @return count of static declared fields
     */
    private static int countStaticFields() {
        int count = 0;
        for (var f : ReleaseExtension.class.getDeclaredFields()) {
            if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) {
                count++;
            }
        }
        return count;
    }

    /**
     * Creates a minimal {@link ParameterContext} proxy for unit testing parameter scoping.
     *
     * @param exec declaring executable or null
     * @param index parameter index
     * @return proxy {@link ParameterContext}
     */
    private static ParameterContext stubParam(Executable exec, int index) {
        return (ParameterContext)
                Proxy.newProxyInstance(
                        ParameterContext.class.getClassLoader(),
                        new Class<?>[] {ParameterContext.class},
                        (proxy, method, args) ->
                                switch (method.getName()) {
                                    case "getIndex" -> index;
                                    case "getDeclaringExecutable" -> exec;
                                    case "getParameter" ->
                                            exec == null ? null : exec.getParameters()[Math.min(index, exec.getParameterCount() - 1)];
                                    default -> null;
                                });
    }

    /**
     * Creates a minimal {@link ExtensionContext} proxy backed by an empty store.
     *
     * @param testMethod active test method or null
     * @return proxy {@link ExtensionContext}
     */
    private static ExtensionContext stubContext(Method testMethod) {
        ExtensionContext.Store emptyStore =
                (ExtensionContext.Store)
                        Proxy.newProxyInstance(
                                ExtensionContext.Store.class.getClassLoader(),
                                new Class<?>[] {ExtensionContext.Store.class},
                                (proxy, method, args) -> null);
        return (ExtensionContext)
                Proxy.newProxyInstance(
                        ExtensionContext.class.getClassLoader(),
                        new Class<?>[] {ExtensionContext.class},
                        (proxy, method, args) ->
                                switch (method.getName()) {
                                    case "getTestMethod" -> Optional.ofNullable(testMethod);
                                    case "getUniqueId" -> "[test:stub]";
                                    case "getConfigurationParameter" -> Optional.empty();
                                    case "getStore" -> emptyStore;
                                    default -> null;
                                });
    }

    /** Helper fixture providing constructor, lifecycle, ordinary, and scenario signatures. */
    private static final class ParamFixture {
        /**
         * Constructor accepting a {@link ReleaseContext} that must never be resolved.
         *
         * @param ctx unresolvable constructor parameter
         */
        ParamFixture(ReleaseContext ctx) {}

        /**
         * Lifecycle method that must not be resolved by {@link ReleaseExtension}.
         *
         * @param ctx unresolvable lifecycle parameter
         */
        @BeforeEach
        void setup(ReleaseContext ctx) {}

        /**
         * Valid release scenario method.
         *
         * @param ctx resolvable release context
         */
        @ReleaseScenario(id = "param.valid", iterations = 1)
        void validScenario(ReleaseContext ctx) {}

        /**
         * Ordinary test method that must not be resolved by {@link ReleaseExtension}.
         *
         * @param ctx unresolvable parameter
         */
        @Test
        void ordinary(ReleaseContext ctx) {}

        /**
         * Scenario method with wrong parameter type.
         *
         * @param s wrong type
         */
        @ReleaseScenario(id = "param.wrong", iterations = 1)
        void wrongType(String s) {}
    }
}
